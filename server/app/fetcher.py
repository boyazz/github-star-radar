from __future__ import annotations

import logging
import os
import re
from datetime import datetime, timedelta
from typing import Any
from zoneinfo import ZoneInfo

import httpx
from bs4 import BeautifulSoup
from dotenv import load_dotenv

from .db import init_db, log_fetch_error, save_snapshot

load_dotenv()

TZ = ZoneInfo("Asia/Shanghai")
LOGGER = logging.getLogger("github_star_radar.fetcher")

TRENDING_URL = "https://github.com/trending?since=daily"
SEARCH_API_URL = "https://api.github.com/search/repositories"
TRANSLATE_URL = "https://translate.googleapis.com/translate_a/single"

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    ),
    "Accept-Language": "en-US,en;q=0.9",
}

_CJK_RE = re.compile(r"[\u4e00-\u9fff]")


def _parse_int(text: str) -> int:
    digits = re.sub(r"[^0-9]", "", text or "")
    return int(digits) if digits else 0


def translate_to_zh(text: str, client: httpx.Client | None = None) -> str:
    """Translate short English text into Simplified Chinese via Google Translate endpoint."""
    cleaned = (text or "").strip()
    if not cleaned:
        return ""
    # Skip if mostly Chinese already
    cjk_count = len(_CJK_RE.findall(cleaned))
    if cjk_count >= max(4, len(cleaned) // 3):
        return cleaned

    def _do(c: httpx.Client) -> str:
        resp = c.get(
            TRANSLATE_URL,
            params={
                "client": "gtx",
                "sl": "auto",
                "tl": "zh-CN",
                "dt": "t",
                "q": cleaned[:1000],
            },
        )
        resp.raise_for_status()
        data = resp.json()
        if isinstance(data, list) and data and isinstance(data[0], list):
            parts = [seg[0] for seg in data[0] if isinstance(seg, list) and seg and seg[0]]
            return "".join(parts).strip()
        return cleaned

    try:
        if client is not None:
            return _do(client)
        with httpx.Client(timeout=10.0, headers=HEADERS) as tmp_client:
            return _do(tmp_client)
    except Exception as exc:
        LOGGER.warning("Translation skipped (%s)", exc)
        return ""


def parse_trending_html(html: str, limit: int = 30) -> list[dict[str, Any]]:
    soup = BeautifulSoup(html, "lxml")
    articles = soup.select("article.Box-row")
    repos: list[dict[str, Any]] = []

    for article in articles:
        h2_link = article.select_one("h2 a")
        if not h2_link or not h2_link.get("href"):
            continue

        href = h2_link["href"].strip()
        full_name = href.lstrip("/")
        if "/" not in full_name:
            continue

        desc_el = article.select_one("p")
        description = " ".join(desc_el.get_text(" ", strip=True).split()) if desc_el else ""

        lang_el = article.select_one('[itemprop="programmingLanguage"]')
        language = lang_el.get_text(strip=True) if lang_el else "Unknown"

        total_stars = 0
        forks = 0
        for link in article.select("a.Link--muted"):
            link_href = link.get("href", "")
            val = _parse_int(link.get_text(strip=True))
            if link_href.endswith("/stargazers"):
                total_stars = val
            elif link_href.endswith("/forks"):
                forks = val

        stars_today = 0
        today_el = article.select_one("span.d-inline-block.float-sm-right")
        if today_el:
            stars_today = _parse_int(today_el.get_text(strip=True))
        else:
            for span in article.select("span"):
                txt = span.get_text(" ", strip=True).lower()
                if "stars today" in txt:
                    stars_today = _parse_int(txt)
                    break

        repos.append(
            {
                "full_name": full_name,
                "url": f"https://github.com/{full_name}",
                "description": description,
                "description_zh": "",
                "language": language,
                "total_stars": total_stars,
                "forks": forks,
                "stars_today": stars_today,
            }
        )

    repos.sort(key=lambda r: (r["stars_today"], r["total_stars"]), reverse=True)
    return repos[:limit]


def fetch_from_trending(limit: int = 30) -> list[dict[str, Any]]:
    with httpx.Client(timeout=25.0, follow_redirects=True, headers=HEADERS) as client:
        resp = client.get(TRENDING_URL)
        resp.raise_for_status()
    return parse_trending_html(resp.text, limit=limit)


def fetch_from_search_api(limit: int = 30) -> list[dict[str, Any]]:
    since_date = (datetime.now(TZ) - timedelta(days=7)).strftime("%Y-%m-%d")
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "github-star-radar/1.1",
    }
    token = os.getenv("GITHUB_TOKEN", "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"

    params = {
        "q": f"created:>{since_date}",
        "sort": "stars",
        "order": "desc",
        "per_page": min(limit, 50),
    }
    with httpx.Client(timeout=25.0, headers=headers) as client:
        resp = client.get(SEARCH_API_URL, params=params)
        resp.raise_for_status()
        data = resp.json()

    repos: list[dict[str, Any]] = []
    for item in data.get("items", [])[:limit]:
        stars = int(item.get("stargazers_count", 0))
        repos.append(
            {
                "full_name": item["full_name"],
                "url": item["html_url"],
                "description": item.get("description") or "",
                "description_zh": "",
                "language": item.get("language") or "Unknown",
                "total_stars": stars,
                "forks": int(item.get("forks_count", 0)),
                "stars_today": max(1, stars // 7),
            }
        )
    return repos


def enrich_translations(repos: list[dict[str, Any]]) -> None:
    with httpx.Client(timeout=10.0, headers=HEADERS) as client:
        for repo in repos:
            desc = repo.get("description", "")
            if desc:
                repo["description_zh"] = translate_to_zh(desc, client=client)


def run_daily_fetch(limit: int | None = None) -> dict[str, Any]:
    init_db()
    fetch_limit = limit or int(os.getenv("FETCH_LIMIT", "30"))
    today = datetime.now(TZ).strftime("%Y-%m-%d")

    try:
        repos = fetch_from_trending(limit=fetch_limit)
        source = "github_trending_daily"
        if not repos:
            raise ValueError("Empty trending result")
    except Exception as trending_err:
        LOGGER.warning("Trending scrape failed (%s), falling back to Search API", trending_err)
        try:
            repos = fetch_from_search_api(limit=fetch_limit)
            source = "github_search_fallback"
        except Exception as fallback_err:
            err_msg = f"Trending: {trending_err}; Search API: {fallback_err}"
            log_fetch_error(today, err_msg)
            raise RuntimeError(err_msg) from fallback_err

    enrich_translations(repos)
    count = save_snapshot(today, repos, source=source)
    return {
        "date": today,
        "count": count,
        "source": source,
        "top_repo": repos[0]["full_name"] if repos else None,
        "top_stars_today": repos[0]["stars_today"] if repos else 0,
    }


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    result = run_daily_fetch()
    LOGGER.info("Daily fetch complete: %s", result)
