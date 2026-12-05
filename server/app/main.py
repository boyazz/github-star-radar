from __future__ import annotations

import os
from contextlib import asynccontextmanager
from typing import Any

from dotenv import load_dotenv
from fastapi import FastAPI, Header, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

from .db import (
    get_available_dates,
    get_daily_repos,
    get_last_fetch_info,
    init_db,
)
from .fetcher import run_daily_fetch, translate_to_zh

load_dotenv()


class TranslateRequest(BaseModel):
    texts: list[str]


@asynccontextmanager
async def lifespan(_: FastAPI):
    init_db()
    yield


app = FastAPI(
    title="GitHub Star Radar API",
    version="1.1.0",
    lifespan=lifespan,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["GET", "POST"],
    allow_headers=["*"],
)


@app.get("/api/health")
def health() -> dict[str, Any]:
    return {
        "status": "ok",
        "last_fetch": get_last_fetch_info(),
        "available_dates_count": len(get_available_dates(limit=30)),
    }


@app.get("/api/dates")
def list_dates(limit: int = Query(default=30, ge=1, le=90)) -> dict[str, Any]:
    return {"dates": get_available_dates(limit=limit)}


@app.get("/api/daily")
def daily_ranking(
    date: str | None = Query(default=None, description="YYYY-MM-DD, defaults to latest"),
    lang: str | None = Query(default=None, description="Optional language filter"),
    limit: int = Query(default=25, ge=1, le=50),
) -> dict[str, Any]:
    target_date, repos = get_daily_repos(snapshot_date=date, language=lang, limit=limit)
    languages = sorted({r["language"] for r in repos if r.get("language")})
    return {
        "date": target_date,
        "count": len(repos),
        "languages": languages,
        "repos": repos,
    }


@app.get("/api/latest-summary")
def latest_summary() -> dict[str, Any]:
    target_date, repos = get_daily_repos(snapshot_date=None, language=None, limit=5)
    if not target_date or not repos:
        return {
            "has_data": False,
            "digest_id": "",
            "date": None,
            "top_repos": [],
        }

    top_items = [
        {
            "rank": r["rank"],
            "full_name": r["full_name"],
            "stars_today": r["stars_today"],
            "total_stars": r["total_stars"],
            "language": r["language"],
            "url": r["url"],
            "description": r["description"],
            "description_zh": r.get("description_zh") or "",
        }
        for r in repos[:3]
    ]
    digest_id = f"{target_date}:{repos[0]['full_name']}:{repos[0]['stars_today']}"
    return {
        "has_data": True,
        "digest_id": digest_id,
        "date": target_date,
        "top_repos": top_items,
    }


@app.post("/api/translate")
def translate_batch(req: TranslateRequest) -> dict[str, Any]:
    """Batch translate snippets (used by in-app browser page translation)."""
    items = req.texts[:25]
    translated = [translate_to_zh(t) or t for t in items]
    return {"translations": translated}


@app.post("/api/refresh")
def trigger_refresh(x_api_key: str | None = Header(default=None)) -> dict[str, Any]:
    expected_key = os.getenv("API_KEY", "").strip()
    if expected_key and x_api_key != expected_key:
        raise HTTPException(status_code=401, detail="Invalid X-API-Key")
    try:
        return run_daily_fetch()
    except Exception as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
