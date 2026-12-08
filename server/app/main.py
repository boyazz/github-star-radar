from __future__ import annotations

import hashlib
import json
import os
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
from datetime import datetime, timedelta
from typing import Any
from zoneinfo import ZoneInfo

from dotenv import load_dotenv
from fastapi import BackgroundTasks, FastAPI, Header, HTTPException, Query, Response
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

from .db import (
    get_available_dates,
    get_cache_version_token,
    get_daily_repos,
    get_last_fetch_info,
    get_repo_readme,
    get_search_cache,
    init_db,
    save_search_cache,
)
from .fetcher import (
    fetch_and_cache_single_readme,
    run_daily_fetch,
    search_github_repos,
    translate_to_zh,
)

load_dotenv()
TZ = ZoneInfo("Asia/Shanghai")
_PRECACHE_POOL = ThreadPoolExecutor(max_workers=2)


class TranslateRequest(BaseModel):
    texts: list[str]


# Lightweight in-memory pre-serialized JSON cache (auto-invalidated on DB version change)
_MEM_CACHE_VERSION: str = ""
_MEM_CACHE: dict[str, tuple[str, bytes]] = {}


def _ensure_cache_fresh() -> None:
    global _MEM_CACHE_VERSION
    current = get_cache_version_token()
    if current != _MEM_CACHE_VERSION:
        _MEM_CACHE.clear()
        _MEM_CACHE_VERSION = current


def _cached_json_response(
    cache_key: str,
    builder: Any,
    if_none_match: str | None,
    max_age: int = 300,
) -> Response:
    _ensure_cache_fresh()
    entry = _MEM_CACHE.get(cache_key)
    if entry is None:
        payload = builder()
        raw_bytes = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        etag = f'"{hashlib.sha256(raw_bytes).hexdigest()[:16]}"'
        entry = (etag, raw_bytes)
        # Keep memory footprint tiny on 1GB VM
        if len(_MEM_CACHE) > 80:
            _MEM_CACHE.clear()
        _MEM_CACHE[cache_key] = entry

    etag, raw_bytes = entry
    headers = {
        "ETag": etag,
        "Cache-Control": f"private, max-age={max_age}",
    }
    if if_none_match and if_none_match.strip() == etag:
        return Response(status_code=304, headers=headers)
    return Response(content=raw_bytes, media_type="application/json; charset=utf-8", headers=headers)


@asynccontextmanager
async def lifespan(_: FastAPI):
    init_db()
    yield


app = FastAPI(
    title="GitHub Star Radar API",
    version="1.2.0",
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
    date: str | None = Query(default=None),
    lang: str | None = Query(default=None),
    limit: int = Query(default=25, ge=1, le=50),
    if_none_match: str | None = Header(default=None),
) -> Response:
    cache_key = f"daily:{date or 'latest'}:{(lang or 'all').lower()}:{limit}"

    def _build() -> dict[str, Any]:
        target_date, repos = get_daily_repos(snapshot_date=date, language=lang, limit=limit)
        languages = sorted({r["language"] for r in repos if r.get("language")})
        return {
            "date": target_date,
            "count": len(repos),
            "languages": languages,
            "repos": repos,
        }

    return _cached_json_response(cache_key, _build, if_none_match, max_age=300)


@app.get("/api/readme")
def cached_readme(
    repo: str = Query(..., min_length=3, max_length=160),
    if_none_match: str | None = Header(default=None),
) -> Response:
    clean_repo = repo.strip().strip("/")
    cache_key = f"readme:{clean_repo.lower()}"

    def _build() -> dict[str, Any]:
        item = get_repo_readme(clean_repo)
        # On-demand cloud fetch + full Chinese translation if not yet cached (e.g. from search)
        if not item or not item.get("readme_html"):
            try:
                item = fetch_and_cache_single_readme(clean_repo, force=False)
            except Exception:
                item = None
        if not item or not item.get("readme_html"):
            return {
                "full_name": clean_repo,
                "url": f"https://github.com/{clean_repo}",
                "has_readme": False,
                "has_zh": False,
                "readme_html": "",
                "readme_zh_html": "",
                "updated_at": "",
            }
        return {
            "full_name": item["full_name"],
            "url": f"https://github.com/{item['full_name']}",
            "has_readme": bool(item["readme_html"]),
            "has_zh": bool(item["readme_zh_html"]),
            "readme_html": item["readme_html"],
            "readme_zh_html": item["readme_zh_html"],
            "updated_at": item["updated_at"],
        }

    return _cached_json_response(cache_key, _build, if_none_match, max_age=600)


def _precache_readmes_bg(full_names: list[str]) -> None:
    for name in full_names:
        try:
            fetch_and_cache_single_readme(name, force=False)
            _MEM_CACHE.pop(f"readme:{name.lower()}", None)
        except Exception:
            continue


@app.get("/api/search")
def search_projects(
    background_tasks: BackgroundTasks,
    q: str = Query(..., min_length=1, max_length=120),
    limit: int = Query(default=12, ge=1, le=20),
) -> dict[str, Any]:
    clean_q = " ".join(q.strip().split())
    if not clean_q:
        raise HTTPException(status_code=400, detail="Empty query")

    cache_key = f"{clean_q.lower()}:{limit}"
    cached = get_search_cache(cache_key)
    if cached:
        try:
            updated_dt = datetime.fromisoformat(cached["updated_at"])
            if datetime.now(TZ) - updated_dt < timedelta(hours=6):
                payload = json.loads(cached["payload_json"])
                payload["cached"] = True
                return payload
        except Exception:
            pass

    try:
        repos = search_github_repos(clean_q, limit=limit)
    except Exception as exc:
        raise HTTPException(status_code=502, detail=f"Search failed: {exc}") from exc

    payload = {
        "query": clean_q,
        "count": len(repos),
        "cached": False,
        "repos": repos,
    }
    save_search_cache(cache_key, json.dumps(payload, ensure_ascii=False))

    # Pre-fetch & translate READMEs in background so tapping any result opens instantly
    repo_names = [r["full_name"] for r in repos[:8]]
    if repo_names:
        background_tasks.add_task(_PRECACHE_POOL.submit, _precache_readmes_bg, repo_names)

    return payload


@app.get("/api/latest-summary")
def latest_summary(if_none_match: str | None = Header(default=None)) -> Response:
    def _build() -> dict[str, Any]:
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

    return _cached_json_response("summary:latest", _build, if_none_match, max_age=300)


@app.post("/api/translate")
def translate_batch(req: TranslateRequest) -> dict[str, Any]:
    items = req.texts[:25]
    translated = [translate_to_zh(t) or t for t in items]
    return {"translations": translated}


@app.post("/api/refresh")
def trigger_refresh(x_api_key: str | None = Header(default=None)) -> dict[str, Any]:
    expected_key = os.getenv("API_KEY", "").strip()
    if expected_key and x_api_key != expected_key:
        raise HTTPException(status_code=401, detail="Invalid X-API-Key")
    try:
        res = run_daily_fetch()
        _MEM_CACHE.clear()
        return res
    except Exception as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
