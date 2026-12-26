from __future__ import annotations

import hashlib
import json
import os
import threading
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
    add_user_favorite,
    clear_user_history,
    get_available_dates,
    get_cache_version_token,
    get_daily_repos,
    get_last_fetch_info,
    get_repo_readme,
    get_repo_release_cache,
    get_search_cache,
    get_user_favorites,
    get_user_history,
    init_db,
    remove_user_favorite,
    remove_user_history_item,
    save_repo_release_cache,
    save_search_cache,
    upsert_user_history,
)
from .fetcher import (
    fetch_and_cache_single_readme,
    fetch_latest_release,
    fetch_raw_readme_only,
    needs_readme_translation,
    run_daily_fetch,
    search_github_repos,
    translate_cached_readme_bg,
    translate_to_zh,
)

load_dotenv()
TZ = ZoneInfo("Asia/Shanghai")
_PRECACHE_POOL = ThreadPoolExecutor(max_workers=2)
_TRANSLATING_LOCK = threading.Lock()
_TRANSLATING_REPOS: set[str] = set()


class TranslateRequest(BaseModel):
    texts: list[str]


class FavoritePayload(BaseModel):
    full_name: str
    url: str
    description: str = ""
    description_zh: str = ""
    language: str = "Unknown"
    total_stars: int = 0
    forks: int = 0
    stars_today: int = 0
    fetched_at: str = ""
    has_readme: bool = True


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
    allow_methods=["GET", "POST", "DELETE"],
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


def _trigger_async_readme_translation(full_name: str) -> bool:
    key = full_name.strip().lower()
    with _TRANSLATING_LOCK:
        if key in _TRANSLATING_REPOS:
            return True
        _TRANSLATING_REPOS.add(key)

    def _worker() -> None:
        try:
            translate_cached_readme_bg(full_name)
        except Exception:
            pass
        finally:
            _MEM_CACHE.pop(f"readme:{key}", None)
            with _TRANSLATING_LOCK:
                _TRANSLATING_REPOS.discard(key)

    _PRECACHE_POOL.submit(_worker)
    return True


@app.get("/api/readme")
def cached_readme(
    repo: str = Query(..., min_length=3, max_length=160),
    if_none_match: str | None = Header(default=None),
) -> Response:
    clean_repo = repo.strip().strip("/")
    cache_key = f"readme:{clean_repo.lower()}"

    item = get_repo_readme(clean_repo)
    # Fast on-demand raw README fetch without blocking on translation
    if not item or not item.get("readme_html"):
        try:
            item = fetch_raw_readme_only(clean_repo)
            _MEM_CACHE.pop(cache_key, None)
        except Exception:
            item = None

    if not item or not item.get("readme_html"):
        empty_payload = {
            "full_name": clean_repo,
            "url": f"https://github.com/{clean_repo}",
            "has_readme": False,
            "has_zh": False,
            "translating": False,
            "readme_html": "",
            "readme_zh_html": "",
            "updated_at": "",
        }
        return Response(
            content=json.dumps(empty_payload, ensure_ascii=False).encode("utf-8"),
            media_type="application/json; charset=utf-8",
            headers={"Cache-Control": "no-store"},
        )

    zh_html = item.get("readme_zh_html") or ""
    has_zh = bool(zh_html and any("\u4e00" <= ch <= "\u9fff" for ch in zh_html))

    if not has_zh:
        translating = False
        if needs_readme_translation(item["readme_html"]):
            translating = _trigger_async_readme_translation(clean_repo)
        payload = {
            "full_name": item["full_name"],
            "url": f"https://github.com/{item['full_name']}",
            "has_readme": True,
            "has_zh": False,
            "translating": translating,
            "readme_html": item["readme_html"],
            "readme_zh_html": "",
            "updated_at": item["updated_at"],
        }
        return Response(
            content=json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8"),
            media_type="application/json; charset=utf-8",
            headers={"Cache-Control": "no-store"},
        )

    def _build() -> dict[str, Any]:
        return {
            "full_name": item["full_name"],
            "url": f"https://github.com/{item['full_name']}",
            "has_readme": True,
            "has_zh": True,
            "translating": False,
            "readme_html": item["readme_html"],
            "readme_zh_html": zh_html,
            "updated_at": item["updated_at"],
        }

    return _cached_json_response(cache_key, _build, if_none_match, max_age=600)


@app.get("/api/releases")
def repo_releases(
    repo: str = Query(..., min_length=3, max_length=160),
) -> dict[str, Any]:
    clean_repo = repo.strip().strip("/")
    if "/" not in clean_repo:
        raise HTTPException(status_code=400, detail="Invalid repo name")

    cached = get_repo_release_cache(clean_repo)
    if cached:
        try:
            updated_dt = datetime.fromisoformat(cached["updated_at"])
            if datetime.now(TZ) - updated_dt < timedelta(hours=6):
                return json.loads(cached["payload_json"])
        except Exception:
            pass

    try:
        payload = fetch_latest_release(clean_repo)
        save_repo_release_cache(clean_repo, json.dumps(payload, ensure_ascii=False))
        return payload
    except Exception:
        if cached:
            try:
                return json.loads(cached["payload_json"])
            except Exception:
                pass
        return {
            "full_name": clean_repo,
            "has_release": False,
            "tag_name": "",
            "name": "",
            "published_at": "",
            "html_url": f"https://github.com/{clean_repo}/releases",
            "prerelease": False,
            "assets": [],
        }


def _validate_device_id(x_device_id: str | None) -> str:
    dev = (x_device_id or "").strip().lower()
    if len(dev) < 16 or len(dev) > 128 or not all(c in "0123456789abcdef-_" for c in dev):
        raise HTTPException(status_code=400, detail="Invalid device identity")
    return dev


@app.get("/api/favorites")
def list_favorites(x_device_id: str | None = Header(default=None)) -> dict[str, Any]:
    dev = _validate_device_id(x_device_id)
    raw_list = get_user_favorites(dev)
    repos = []
    for idx, raw in enumerate(raw_list, start=1):
        try:
            obj = json.loads(raw)
            obj["rank"] = idx
            repos.append(obj)
        except Exception:
            continue
    return {"count": len(repos), "repos": repos}


@app.post("/api/favorites")
def save_favorite(
    payload: FavoritePayload,
    background_tasks: BackgroundTasks,
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    dev = _validate_device_id(x_device_id)
    clean_name = payload.full_name.strip().strip("/")
    if "/" not in clean_name:
        raise HTTPException(status_code=400, detail="Invalid repo name")
    record = payload.model_dump()
    record["full_name"] = clean_name
    add_user_favorite(dev, clean_name, json.dumps(record, ensure_ascii=False))
    background_tasks.add_task(_PRECACHE_POOL.submit, _precache_readmes_bg, [clean_name])
    return {"status": "ok", "full_name": clean_name}


@app.delete("/api/favorites")
def delete_favorite(
    repo: str = Query(..., min_length=3, max_length=160),
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    dev = _validate_device_id(x_device_id)
    clean_name = repo.strip().strip("/")
    remove_user_favorite(dev, clean_name)
    return {"status": "ok", "full_name": clean_name}


@app.get("/api/history")
def list_history(
    limit: int = Query(default=100, ge=1, le=100),
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    dev = _validate_device_id(x_device_id)
    rows = get_user_history(dev, limit=limit)
    items = []
    for idx, row in enumerate(rows, start=1):
        try:
            repo_obj = json.loads(row["repo_json"])
            repo_obj["rank"] = idx
            items.append(
                {
                    "viewed_at": row["viewed_at"],
                    "viewed_at_ms": int(row["viewed_at_ms"] or 0),
                    "repo": repo_obj,
                }
            )
        except Exception:
            continue
    return {"count": len(items), "items": items}


@app.post("/api/history")
def record_history(
    payload: FavoritePayload,
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    dev = _validate_device_id(x_device_id)
    clean_name = payload.full_name.strip().strip("/")
    if "/" not in clean_name:
        raise HTTPException(status_code=400, detail="Invalid repo name")
    record = payload.model_dump()
    record["full_name"] = clean_name
    viewed_at, viewed_at_ms = upsert_user_history(
        dev,
        clean_name,
        json.dumps(record, ensure_ascii=False),
        max_items=100,
    )
    return {
        "status": "ok",
        "full_name": clean_name,
        "viewed_at": viewed_at,
        "viewed_at_ms": viewed_at_ms,
    }


@app.delete("/api/history")
def delete_history(
    repo: str | None = Query(default=None, min_length=3, max_length=160),
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    dev = _validate_device_id(x_device_id)
    if repo:
        clean_name = repo.strip().strip("/")
        remove_user_history_item(dev, clean_name)
        return {"status": "ok", "full_name": clean_name}
    removed = clear_user_history(dev)
    return {"status": "ok", "cleared": removed}


def _precache_readmes_bg(full_names: list[str]) -> None:
    for name in full_names:
        key = name.strip().lower()
        with _TRANSLATING_LOCK:
            if key in _TRANSLATING_REPOS:
                continue
            _TRANSLATING_REPOS.add(key)
        try:
            fetch_and_cache_single_readme(name, force=False)
            _MEM_CACHE.pop(f"readme:{key}", None)
        except Exception:
            continue
        finally:
            with _TRANSLATING_LOCK:
                _TRANSLATING_REPOS.discard(key)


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
