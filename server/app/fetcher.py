from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
from typing import Any
from urllib.parse import urljoin
from zoneinfo import ZoneInfo

import httpx
import markdown
from bs4 import BeautifulSoup, NavigableString
from dotenv import load_dotenv

from .db import (
    get_all_favorited_repos,
    get_repo_readme,
    init_db,
    log_fetch_error,
    log_fetch_ok,
    save_repo_readme,
    save_snapshot,
    update_favorite_repo_metadata,
)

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
_LATIN_RE = re.compile(r"[A-Za-z]{2,}")
_SKIP_TAGS = {"pre", "code", "script", "style", "svg", "kbd", "samp"}


def _parse_int(text: str) -> int:
    digits = re.sub(r"[^0-9]", "", text or "")
    return int(digits) if digits else 0


def _is_mostly_chinese(text: str) -> bool:
    cjk_count = len(_CJK_RE.findall(text))
    return cjk_count >= max(4, len(text) // 3)


def _translate_google_post(text: str, client: httpx.Client) -> str:
    """Use POST to translate up to 4500 chars in a single request (avoids URL length & 429 bursts)."""
    resp = client.post(
        TRANSLATE_URL,
        params={"client": "gtx", "sl": "auto", "tl": "zh-CN", "dt": "t"},
        data={"q": text[:4500]},
    )
    resp.raise_for_status()
    data = resp.json()
    if isinstance(data, list) and data and isinstance(data[0], list):
        parts = [seg[0] for seg in data[0] if isinstance(seg, list) and seg and seg[0]]
        return "".join(parts).strip()
    return ""


def _translate_mymemory(text: str, client: httpx.Client) -> str:
    """Reliable free fallback translator via MyMemory API (500-char safe slices)."""
    lines = text.splitlines()
    out_lines: list[str] = []
    buf: list[str] = []
    buf_len = 0

    def _flush_mm() -> None:
        nonlocal buf, buf_len
        if not buf:
            return
        chunk = "\n".join(buf)
        resp = client.get(
            "https://api.mymemory.translated.net/get",
            params={"q": chunk[:480], "langpair": "en|zh-CN"},
        )
        resp.raise_for_status()
        data = resp.json()
        tr = (data.get("responseData") or {}).get("translatedText") or ""
        if tr and "MYMEMORY WARNING" not in tr.upper():
            out_lines.append(tr.strip())
        else:
            out_lines.append(chunk)
        time.sleep(0.15)
        buf = []
        buf_len = 0

    for ln in lines:
        if len(ln) > 450:
            _flush_mm()
            buf = [ln[:450]]
            buf_len = len(buf[0])
            _flush_mm()
            continue
        if buf_len + len(ln) + 1 > 450:
            _flush_mm()
        buf.append(ln)
        buf_len += len(ln) + 1
    _flush_mm()
    return "\n".join(out_lines).strip()


def _translate_youdao_mobile(text: str, client: httpx.Client) -> str:
    """Fast, reliable Chinese translation via m.youdao.com (~250ms, preserves newlines)."""
    resp = client.post(
        "https://m.youdao.com/translate",
        data={"inputtext": text[:3500], "type": "EN2ZH_CN"},
    )
    resp.raise_for_status()
    m = re.search(r'<ul id="translateResult">\s*(.*?)\s*</ul>', resp.text, re.S)
    if not m:
        return ""
    items = re.findall(r"<li>(.*?)</li>", m.group(1), re.S)
    if not items:
        return ""
    soup = BeautifulSoup("\n".join(items), "lxml")
    return soup.get_text("\n").strip()


def _translate_transmart_batch(texts: list[str], client: httpx.Client) -> list[str] | None:
    """Native 1-to-1 JSON array neural translation via Tencent TranSmart."""
    if not texts:
        return []
    try:
        with httpx.Client(timeout=5.0, verify=False, headers=HEADERS) as tm_client:
            resp = tm_client.post(
                "https://transmart.qq.com/api/imt",
                json={
                    "header": {
                        "fn": "auto_translation",
                        "client_key": "browser-chrome-131.0.0-Linux-1",
                    },
                    "type": "plain",
                    "model_category": "normal",
                    "source": {"lang": "en", "text_list": texts},
                    "target": {"lang": "zh"},
                },
            )
            resp.raise_for_status()
            data = resp.json()
            if (data.get("header") or {}).get("ret_code") == "succ":
                out = data.get("auto_translation")
                if isinstance(out, list) and len(out) == len(texts):
                    return [str(x or "").strip() for x in out]
    except Exception as exc:
        LOGGER.warning("TranSmart batch fallback (%s)", exc)
    return None


def translate_to_zh(text: str, client: httpx.Client | None = None) -> str:
    """Translate a single string into Simplified Chinese (Youdao -> TranSmart -> Google -> MyMemory)."""
    cleaned = (text or "").strip()
    if not cleaned:
        return ""
    if _is_mostly_chinese(cleaned) or not _LATIN_RE.search(cleaned):
        return cleaned

    def _do(c: httpx.Client) -> str:
        try:
            yd = _translate_youdao_mobile(cleaned, c)
            if yd:
                return yd
        except Exception as y_err:
            LOGGER.warning("Youdao translate fallback (%s)", y_err)
        tm = _translate_transmart_batch([cleaned[:1800]], c)
        if tm and tm[0]:
            return tm[0]
        try:
            res = _translate_google_post(cleaned, c)
            if res:
                return res
        except Exception as g_err:
            LOGGER.warning("Google translate fallback (%s)", g_err)
        try:
            return _translate_mymemory(cleaned, c)
        except Exception as m_err:
            LOGGER.warning("MyMemory translate skipped (%s)", m_err)
            return ""

    if client is not None:
        return _do(client)
    with httpx.Client(timeout=10.0, headers=HEADERS) as tmp_client:
        return _do(tmp_client)


def _translate_single_batch(batch_buf: list[str]) -> list[str]:
    """Translate a small batch (<= 10 items, <= 1200 chars) with accurate 1-to-1 line alignment."""
    if not batch_buf:
        return []
    joined = "\n".join(batch_buf)
    with httpx.Client(timeout=12.0, headers=HEADERS) as client:
        # 1. Primary: m.youdao.com (fast ~250ms, clean Chinese)
        try:
            translated = _translate_youdao_mobile(joined, client)
            if translated:
                lines = [ln.strip() for ln in translated.splitlines() if ln.strip()]
                if len(lines) == len(batch_buf):
                    return lines
                # If Youdao merged/split lines in a multi-item batch, translate items cleanly in smaller pairs
                if len(batch_buf) > 1:
                    mid = len(batch_buf) // 2
                    return _translate_single_batch(batch_buf[:mid]) + _translate_single_batch(batch_buf[mid:])
                return [translated.replace("\n", " ").strip()]
        except Exception as y_err:
            LOGGER.warning("Youdao batch fallback (%s)", y_err)

        # 2. Secondary: TranSmart native 1-to-1 JSON array
        tm_out = _translate_transmart_batch(batch_buf, client)
        if tm_out and len(tm_out) == len(batch_buf):
            return tm_out

        # 3. Tertiary: Google POST
        try:
            g_out = _translate_google_post(joined, client)
            if g_out:
                lines = [ln.strip() for ln in g_out.splitlines() if ln.strip()]
                if len(lines) == len(batch_buf):
                    return lines
        except Exception:
            pass
    return list(batch_buf)


def _translate_batch_chunked(texts: list[str], client: httpx.Client | None = None) -> list[str]:
    """Translate text segments concurrently in small batches for 100% completeness & speed."""
    if not texts:
        return []
    sanitized = [re.sub(r"\s*\n+\s*", " ", t).strip() for t in texts]
    results = list(texts)

    batches: list[tuple[list[int], list[str]]] = []
    cur_idx: list[int] = []
    cur_buf: list[str] = []
    cur_len = 0

    for i, seg in enumerate(sanitized):
        if not seg:
            continue
        clipped = seg[:900]
        if cur_len + len(clipped) + 1 > 1100 or len(cur_buf) >= 8:
            batches.append((cur_idx, cur_buf))
            cur_idx, cur_buf, cur_len = [], [], 0
        cur_idx.append(i)
        cur_buf.append(clipped)
        cur_len += len(clipped) + 1
    if cur_buf:
        batches.append((cur_idx, cur_buf))

    if len(batches) == 1:
        idxs, buf = batches[0]
        for i, tr in zip(idxs, _translate_single_batch(buf)):
            if tr:
                results[i] = tr
        return results

    with ThreadPoolExecutor(max_workers=4) as pool:
        futures = [(idxs, pool.submit(_translate_single_batch, buf)) for idxs, buf in batches]
        for idxs, fut in futures:
            try:
                translated_items = fut.result(timeout=25.0)
                for i, tr in zip(idxs, translated_items):
                    if tr:
                        results[i] = tr
            except Exception as exc:
                LOGGER.warning("Batch future error (%s)", exc)
    return results


def _fetch_raw_readme(full_name: str, client: httpx.Client) -> tuple[str, str]:
    """Fetch raw README.md from GitHub raw CDN without burning GitHub API quota."""
    candidates = [
        ("HEAD", "README.md"),
        ("main", "README.md"),
        ("master", "README.md"),
        ("HEAD", "readme.md"),
    ]
    for branch, filename in candidates:
        url = f"https://raw.githubusercontent.com/{full_name}/{branch}/{filename}"
        try:
            resp = client.get(url, follow_redirects=True)
            if resp.status_code == 200 and len(resp.text.strip()) > 30:
                return resp.text[:45000], branch
        except Exception:
            continue
    return "", "main"


def _rewrite_relative_urls(soup: BeautifulSoup, full_name: str, branch: str) -> None:
    raw_base = f"https://raw.githubusercontent.com/{full_name}/{branch}/"
    blob_base = f"https://github.com/{full_name}/blob/{branch}/"
    for img in soup.find_all("img"):
        src = (img.get("src") or "").strip()
        if src and not src.startswith(("http://", "https://", "data:")):
            img["src"] = urljoin(raw_base, src.lstrip("./"))
    for a in soup.find_all("a"):
        href = (a.get("href") or "").strip()
        if href and not href.startswith(("http://", "https://", "#", "mailto:")):
            a["href"] = urljoin(blob_base, href.lstrip("./"))


def _wrap_mobile_html(body_html: str) -> str:
    return (
        "<!doctype html><html><head><meta charset='utf-8'>"
        "<meta name='viewport' content='width=device-width,initial-scale=1'>"
        "<style>"
        "body{background:#0B1120;color:#E2E8F0;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;"
        "line-height:1.68;padding:14px 16px 36px;margin:0;font-size:15px;word-wrap:break-word;}"
        "h1,h2,h3,h4{color:#F8FAFC;border-bottom:1px solid #1E293B;padding-bottom:6px;margin-top:20px;}"
        "a{color:#38BDF8;text-decoration:none;}"
        "pre{background:#111827;border:1px solid #1E293B;border-radius:8px;padding:12px;overflow-x:auto;font-size:13px;}"
        "code{background:#1E293B;border-radius:4px;padding:2px 5px;font-size:13px;font-family:monospace;}"
        "pre code{background:transparent;padding:0;}"
        "img{max-width:100%;height:auto;border-radius:6px;}"
        "blockquote{border-left:3px solid #F59E0B;margin:12px 0;padding:4px 12px;color:#94A3B8;background:#111827;}"
        "table{border-collapse:collapse;width:100%;display:block;overflow-x:auto;margin:12px 0;}"
        "th,td{border:1px solid #334155;padding:6px 10px;text-align:left;font-size:13px;}"
        "th{background:#1E293B;}"
        "hr{border:none;border-top:1px solid #1E293B;margin:16px 0;}"
        "</style></head><body>"
        f"{body_html}"
        "</body></html>"
    )


def _translate_html_to_zh(raw_body_html: str, client: httpx.Client) -> str:
    """Translate all readable text nodes in rendered README HTML while preserving code blocks."""
    soup = BeautifulSoup(raw_body_html, "lxml")
    nodes: list[NavigableString] = []
    texts: list[str] = []

    for node in soup.find_all(string=True):
        if not isinstance(node, NavigableString):
            continue
        if any(parent.name in _SKIP_TAGS for parent in node.parents if parent and parent.name):
            continue
        txt = str(node)
        stripped = txt.strip()
        if len(stripped) < 2 or not _LATIN_RE.search(stripped) or _is_mostly_chinese(stripped):
            continue
        # Skip pure URLs
        if stripped.startswith(("http://", "https://")) and " " not in stripped:
            continue
        nodes.append(node)
        texts.append(stripped)

    if not texts:
        return raw_body_html

    translated_list = _translate_batch_chunked(texts, client=client)
    for node, orig, tr in zip(nodes, texts, translated_list):
        if tr and tr != orig:
            # Preserve leading/trailing whitespace around inline tags
            raw_str = str(node)
            lead = raw_str[: len(raw_str) - len(raw_str.lstrip())]
            trail = raw_str[len(raw_str.rstrip()) :]
            node.replace_with(f"{lead}{tr}{trail}")

    body = soup.body
    return body.decode_contents() if body else str(soup)


def _compute_readme_hash(raw_md: str) -> str:
    return hashlib.sha256((raw_md or "").encode("utf-8")).hexdigest()


def _has_cjk(text: str) -> bool:
    return bool(_CJK_RE.search(text or ""))


def needs_readme_translation(readme_html: str) -> bool:
    """Return True if rendered README HTML contains substantial English text needing Chinese translation."""
    if not readme_html:
        return False
    soup = BeautifulSoup(readme_html, "lxml")
    for tag in soup.find_all(list(_SKIP_TAGS)):
        tag.decompose()
    plain = soup.get_text(" ", strip=True)
    if not plain or _is_mostly_chinese(plain):
        return False
    return bool(_LATIN_RE.search(plain))


def fetch_raw_readme_only(full_name: str) -> dict[str, Any]:
    """Fast-fetch & render raw README HTML without blocking on translation."""
    clean_name = full_name.strip().strip("/")
    md = markdown.Markdown(extensions=["fenced_code", "tables", "nl2br"])
    with httpx.Client(timeout=15.0, headers=HEADERS) as client:
        raw_md, branch = _fetch_raw_readme(clean_name, client)
        if not raw_md:
            return {
                "full_name": clean_name,
                "readme_html": "",
                "readme_zh_html": "",
                "readme_hash": "",
                "updated_at": "",
            }
        readme_hash = _compute_readme_hash(raw_md)
        body_html = md.convert(raw_md)
        soup = BeautifulSoup(body_html, "lxml")
        for bad in soup.find_all(["script", "iframe", "object", "embed"]):
            bad.decompose()
        _rewrite_relative_urls(soup, clean_name, branch)
        clean_body = soup.body.decode_contents() if soup.body else str(soup)
        en_wrapped = _wrap_mobile_html(clean_body)
        save_repo_readme(clean_name, en_wrapped, "", readme_hash=readme_hash)
        return get_repo_readme(clean_name) or {
            "full_name": clean_name,
            "readme_html": en_wrapped,
            "readme_zh_html": "",
            "readme_hash": readme_hash,
            "updated_at": datetime.now(TZ).isoformat(timespec="seconds"),
        }


def translate_cached_readme_bg(full_name: str) -> bool:
    """Translate an already-cached raw README HTML into Simplified Chinese in background."""
    clean_name = full_name.strip().strip("/")
    existing = get_repo_readme(clean_name)
    if not existing or not existing.get("readme_html"):
        res = fetch_and_cache_single_readme(clean_name, force=True)
        return _has_cjk(res.get("readme_zh_html") or "")

    if _has_cjk(existing.get("readme_zh_html") or ""):
        return True

    en_html = existing["readme_html"]
    soup = BeautifulSoup(en_html, "lxml")
    clean_body = soup.body.decode_contents() if soup.body else en_html
    with httpx.Client(timeout=15.0, headers=HEADERS) as client:
        zh_body = _translate_html_to_zh(clean_body, client=client)
    if not _has_cjk(zh_body):
        return False
    zh_wrapped = _wrap_mobile_html(zh_body)
    save_repo_readme(
        clean_name,
        en_html,
        zh_wrapped,
        readme_hash=existing.get("readme_hash") or "",
    )
    return True


def fetch_and_cache_single_readme(full_name: str, force: bool = False) -> dict[str, Any]:
    """Fetch, render, translate to Chinese, and persist a single repo's README."""
    clean_name = full_name.strip().strip("/")
    if not force:
        existing = get_repo_readme(clean_name)
        if existing and existing.get("readme_html"):
            return existing

    md = markdown.Markdown(extensions=["fenced_code", "tables", "nl2br"])
    with httpx.Client(timeout=15.0, headers=HEADERS) as client:
        raw_md, branch = _fetch_raw_readme(clean_name, client)
        if not raw_md:
            return {
                "full_name": clean_name,
                "readme_html": "",
                "readme_zh_html": "",
                "readme_hash": "",
                "updated_at": "",
            }
        readme_hash = _compute_readme_hash(raw_md)
        body_html = md.convert(raw_md)
        soup = BeautifulSoup(body_html, "lxml")
        for bad in soup.find_all(["script", "iframe", "object", "embed"]):
            bad.decompose()
        _rewrite_relative_urls(soup, clean_name, branch)
        clean_body = soup.body.decode_contents() if soup.body else str(soup)

        zh_body = _translate_html_to_zh(clean_body, client=client)
        en_wrapped = _wrap_mobile_html(clean_body)
        zh_wrapped = _wrap_mobile_html(zh_body)
        save_repo_readme(clean_name, en_wrapped, zh_wrapped, readme_hash=readme_hash)
        return get_repo_readme(clean_name) or {
            "full_name": clean_name,
            "readme_html": en_wrapped,
            "readme_zh_html": zh_wrapped,
            "readme_hash": readme_hash,
            "updated_at": datetime.now(TZ).isoformat(timespec="seconds"),
        }


def _asset_sort_key(asset: dict[str, Any]) -> tuple[int, str]:
    name_l = (asset.get("name") or "").lower()
    if name_l.endswith(".apk"):
        return (0, name_l)
    if name_l.endswith((".exe", ".msi", ".dmg", ".appimage", ".deb", ".rpm")):
        return (1, name_l)
    if name_l.endswith((".zip", ".tar.gz", ".tgz", ".7z")):
        return (2, name_l)
    return (3, name_l)


def fetch_latest_release(full_name: str) -> dict[str, Any]:
    """Fetch latest GitHub release & downloadable assets for a repository."""
    clean_name = full_name.strip().strip("/")
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "github-star-radar/1.6",
    }
    token = os.getenv("GITHUB_TOKEN", "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"

    empty = {
        "full_name": clean_name,
        "has_release": False,
        "tag_name": "",
        "name": "",
        "published_at": "",
        "html_url": f"https://github.com/{clean_name}/releases",
        "prerelease": False,
        "assets": [],
    }

    with httpx.Client(timeout=15.0, headers=headers) as client:
        resp = client.get(f"https://api.github.com/repos/{clean_name}/releases/latest")
        release_obj: dict[str, Any] | None = None
        if resp.status_code == 200:
            release_obj = resp.json()
        elif resp.status_code == 404:
            # Fallback to newest release (e.g., prerelease-only repos)
            list_resp = client.get(
                f"https://api.github.com/repos/{clean_name}/releases",
                params={"per_page": 1},
            )
            if list_resp.status_code == 200:
                arr = list_resp.json()
                if isinstance(arr, list) and arr:
                    release_obj = arr[0]
        else:
            resp.raise_for_status()

    if not release_obj:
        return empty

    raw_assets = release_obj.get("assets") or []
    assets: list[dict[str, Any]] = []
    for a in raw_assets:
        dl_url = (a.get("browser_download_url") or "").strip()
        if not dl_url:
            continue
        assets.append(
            {
                "name": (a.get("name") or "").strip(),
                "size": int(a.get("size") or 0),
                "download_count": int(a.get("download_count") or 0),
                "download_url": dl_url,
            }
        )
    assets.sort(key=_asset_sort_key)

    return {
        "full_name": clean_name,
        "has_release": True,
        "tag_name": (release_obj.get("tag_name") or "").strip(),
        "name": (release_obj.get("name") or release_obj.get("tag_name") or "").strip(),
        "published_at": (release_obj.get("published_at") or "").strip(),
        "html_url": (release_obj.get("html_url") or f"https://github.com/{clean_name}/releases").strip(),
        "prerelease": bool(release_obj.get("prerelease", False)),
        "assets": assets[:30],
    }


def search_github_repos(query: str, limit: int = 12) -> list[dict[str, Any]]:
    """Search GitHub repositories by keyword without translating results (on-demand translation happens on open)."""
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "github-star-radar/1.7",
    }
    token = os.getenv("GITHUB_TOKEN", "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"

    params = {
        "q": query.strip(),
        "sort": "stars",
        "order": "desc",
        "per_page": min(max(limit, 1), 20),
    }
    with httpx.Client(timeout=20.0, headers=headers) as client:
        resp = client.get(SEARCH_API_URL, params=params)
        resp.raise_for_status()
        data = resp.json()

    repos: list[dict[str, Any]] = []
    for idx, item in enumerate(data.get("items", [])[:limit], start=1):
        desc = (item.get("description") or "").strip()
        repos.append(
            {
                "rank": idx,
                "full_name": item["full_name"],
                "url": item["html_url"],
                "description": desc,
                "description_zh": "",
                "language": item.get("language") or "Unknown",
                "total_stars": int(item.get("stargazers_count", 0)),
                "forks": int(item.get("forks_count", 0)),
                "stars_today": 0,
                "fetched_at": datetime.now(TZ).isoformat(timespec="seconds"),
                "has_readme": 1,
            }
        )

    return repos


def build_cached_readmes(repos: list[dict[str, Any]]) -> None:
    """Pre-fetch & pre-translate complete README HTML for every trending repo on the cloud host."""
    md = markdown.Markdown(extensions=["fenced_code", "tables", "nl2br"])
    with httpx.Client(timeout=15.0, headers=HEADERS) as client:
        for repo in repos:
            full_name = repo["full_name"]
            raw_md, branch = _fetch_raw_readme(full_name, client)
            if not raw_md:
                repo["readme_html"] = ""
                repo["readme_zh_html"] = ""
                repo["readme_hash"] = ""
                continue
            repo["readme_hash"] = _compute_readme_hash(raw_md)
            md.reset()
            body_html = md.convert(raw_md)
            soup = BeautifulSoup(body_html, "lxml")
            for bad in soup.find_all(["script", "iframe", "object", "embed"]):
                bad.decompose()
            _rewrite_relative_urls(soup, full_name, branch)
            clean_body = soup.body.decode_contents() if soup.body else str(soup)

            zh_body = _translate_html_to_zh(clean_body, client=client)
            repo["readme_html"] = _wrap_mobile_html(clean_body)
            repo["readme_zh_html"] = _wrap_mobile_html(zh_body)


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
        "User-Agent": "github-star-radar/1.2",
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
    with httpx.Client(timeout=12.0, headers=HEADERS) as client:
        for repo in repos:
            desc = repo.get("description", "")
            if desc:
                repo["description_zh"] = translate_to_zh(desc, client=client)


def refresh_favorited_repos() -> dict[str, Any]:
    """Check all user-bookmarked repos for metadata/README changes and update content + Chinese translations."""
    init_db()
    today = datetime.now(TZ).strftime("%Y-%m-%d")
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    favorites = get_all_favorited_repos()
    if not favorites:
        return {
            "date": today,
            "checked": 0,
            "meta_updated": 0,
            "readme_updated": 0,
            "skipped_readme": 0,
            "details": [],
        }

    gh_headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "github-star-radar/1.5",
    }
    token = os.getenv("GITHUB_TOKEN", "").strip()
    if token:
        gh_headers["Authorization"] = f"Bearer {token}"

    md = markdown.Markdown(extensions=["fenced_code", "tables", "nl2br"])
    meta_updated = 0
    readme_updated = 0
    skipped_readme = 0
    details: list[dict[str, Any]] = []

    with (
        httpx.Client(timeout=15.0, headers=gh_headers) as gh_client,
        httpx.Client(timeout=15.0, headers=HEADERS) as raw_client,
    ):
        for fav in favorites:
            full_name = fav["full_name"].strip().strip("/")
            try:
                old_obj = json.loads(fav.get("repo_json") or "{}")
            except Exception:
                old_obj = {}

            repo_meta_changed = False
            repo_readme_changed = False
            readme_status = "unchanged"

            # 1. Check & refresh repository metadata (stars, forks, language, description + zh)
            try:
                resp = gh_client.get(f"https://api.github.com/repos/{full_name}")
                if resp.status_code == 200:
                    item = resp.json()
                    new_stars = int(item.get("stargazers_count", old_obj.get("total_stars", 0)))
                    new_forks = int(item.get("forks_count", old_obj.get("forks", 0)))
                    new_lang = item.get("language") or old_obj.get("language") or "Unknown"
                    new_desc = (item.get("description") or "").strip()
                    new_url = item.get("html_url") or old_obj.get("url") or f"https://github.com/{full_name}"

                    old_desc = (old_obj.get("description") or "").strip()
                    old_desc_zh = (old_obj.get("description_zh") or "").strip()

                    desc_needs_tr = bool(
                        new_desc
                        and (
                            new_desc != old_desc
                            or (not old_desc_zh)
                            or (not _has_cjk(old_desc_zh) and _LATIN_RE.search(new_desc))
                        )
                    )
                    if desc_needs_tr:
                        new_desc_zh = translate_to_zh(new_desc, client=raw_client) or new_desc
                    elif new_desc:
                        new_desc_zh = old_desc_zh
                    else:
                        new_desc_zh = ""

                    if (
                        new_stars != int(old_obj.get("total_stars", 0))
                        or new_forks != int(old_obj.get("forks", 0))
                        or new_lang != (old_obj.get("language") or "Unknown")
                        or new_desc != old_desc
                        or new_desc_zh != old_desc_zh
                        or new_url != old_obj.get("url")
                    ):
                        update_favorite_repo_metadata(
                            full_name,
                            {
                                "url": new_url,
                                "description": new_desc,
                                "description_zh": new_desc_zh,
                                "language": new_lang,
                                "total_stars": new_stars,
                                "forks": new_forks,
                                "fetched_at": now_iso,
                                "has_readme": True,
                            },
                        )
                        meta_updated += 1
                        repo_meta_changed = True
                else:
                    LOGGER.warning(
                        "Favorite metadata check skipped for %s (HTTP %s)",
                        full_name,
                        resp.status_code,
                    )
            except Exception as exc:
                LOGGER.warning("Favorite metadata check failed for %s (%s)", full_name, exc)

            # 2. Check raw README.md content hash & translation completeness
            try:
                raw_md, branch = _fetch_raw_readme(full_name, raw_client)
                if raw_md:
                    new_hash = _compute_readme_hash(raw_md)
                    existing = get_repo_readme(full_name)
                    existing_html = (existing or {}).get("readme_html") or ""
                    existing_zh = (existing or {}).get("readme_zh_html") or ""
                    existing_hash = (existing or {}).get("readme_hash") or ""

                    missing_zh = bool(_LATIN_RE.search(raw_md) and not _has_cjk(existing_zh))
                    needs_readme_refresh = (
                        not existing_html
                        or existing_hash != new_hash
                        or missing_zh
                    )

                    if needs_readme_refresh:
                        md.reset()
                        body_html = md.convert(raw_md)
                        soup = BeautifulSoup(body_html, "lxml")
                        for bad in soup.find_all(["script", "iframe", "object", "embed"]):
                            bad.decompose()
                        _rewrite_relative_urls(soup, full_name, branch)
                        clean_body = soup.body.decode_contents() if soup.body else str(soup)

                        zh_body = _translate_html_to_zh(clean_body, client=raw_client)
                        en_wrapped = _wrap_mobile_html(clean_body)
                        zh_wrapped = _wrap_mobile_html(zh_body)
                        save_repo_readme(full_name, en_wrapped, zh_wrapped, readme_hash=new_hash)
                        readme_updated += 1
                        repo_readme_changed = True
                        readme_status = "updated"
                    else:
                        skipped_readme += 1
                        readme_status = "unchanged"
                else:
                    readme_status = "no_readme"
            except Exception as exc:
                LOGGER.warning("Favorite README check failed for %s (%s)", full_name, exc)
                readme_status = f"error:{exc}"

            details.append(
                {
                    "full_name": full_name,
                    "meta_updated": repo_meta_changed,
                    "readme_updated": repo_readme_changed,
                    "readme_status": readme_status,
                }
            )

    if meta_updated > 0 or readme_updated > 0:
        log_fetch_ok(
            today,
            len(favorites),
            "favorites_refresh",
            f"Checked {len(favorites)} favorites: {meta_updated} meta updated, {readme_updated} README updated",
        )

    return {
        "date": today,
        "checked": len(favorites),
        "meta_updated": meta_updated,
        "readme_updated": readme_updated,
        "skipped_readme": skipped_readme,
        "details": details,
    }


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
    build_cached_readmes(repos)
    count = save_snapshot(today, repos, source=source)

    fav_summary: dict[str, Any] = {}
    try:
        fav_summary = refresh_favorited_repos()
        LOGGER.info("Favorites daily refresh complete: %s", fav_summary)
    except Exception as fav_err:
        LOGGER.warning("Favorites daily refresh failed (%s)", fav_err)
        fav_summary = {"error": str(fav_err)}

    return {
        "date": today,
        "count": count,
        "source": source,
        "top_repo": repos[0]["full_name"] if repos else None,
        "top_stars_today": repos[0]["stars_today"] if repos else 0,
        "favorites_refresh": fav_summary,
    }


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    if "--favorites-only" in sys.argv:
        result = refresh_favorited_repos()
        LOGGER.info("Favorites refresh complete: %s", result)
    else:
        result = run_daily_fetch()
        LOGGER.info("Daily fetch complete: %s", result)
