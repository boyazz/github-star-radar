from __future__ import annotations

import json
import os
import sqlite3
from contextlib import contextmanager
from datetime import datetime
from pathlib import Path
from typing import Any, Generator
from zoneinfo import ZoneInfo

TZ = ZoneInfo("Asia/Shanghai")


def get_db_path() -> Path:
    default_path = Path(__file__).resolve().parent.parent / "data" / "radar.db"
    raw = os.getenv("DB_PATH", str(default_path))
    path = Path(raw)
    path.parent.mkdir(parents=True, exist_ok=True)
    return path


@contextmanager
def get_conn() -> Generator[sqlite3.Connection, None, None]:
    conn = sqlite3.connect(get_db_path(), timeout=15.0)
    conn.row_factory = sqlite3.Row
    try:
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        yield conn
        conn.commit()
    finally:
        conn.close()


def init_db() -> None:
    with get_conn() as conn:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS daily_snapshots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                snapshot_date TEXT NOT NULL,
                rank INTEGER NOT NULL,
                full_name TEXT NOT NULL,
                url TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                description_zh TEXT NOT NULL DEFAULT '',
                language TEXT NOT NULL DEFAULT 'Unknown',
                total_stars INTEGER NOT NULL DEFAULT 0,
                forks INTEGER NOT NULL DEFAULT 0,
                stars_today INTEGER NOT NULL DEFAULT 0,
                source TEXT NOT NULL DEFAULT 'trending',
                fetched_at TEXT NOT NULL,
                UNIQUE(snapshot_date, full_name)
            );

            CREATE INDEX IF NOT EXISTS idx_snapshots_date_stars
                ON daily_snapshots (snapshot_date, stars_today DESC, rank ASC);

            CREATE TABLE IF NOT EXISTS repo_readmes (
                full_name TEXT PRIMARY KEY,
                readme_html TEXT NOT NULL DEFAULT '',
                readme_zh_html TEXT NOT NULL DEFAULT '',
                readme_hash TEXT NOT NULL DEFAULT '',
                updated_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS search_cache (
                query_key TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS repo_releases (
                full_name TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS user_favorites (
                device_id TEXT NOT NULL,
                full_name TEXT NOT NULL,
                repo_json TEXT NOT NULL,
                created_at TEXT NOT NULL,
                PRIMARY KEY (device_id, full_name)
            );

            CREATE INDEX IF NOT EXISTS idx_user_favorites_device
                ON user_favorites (device_id, created_at DESC);

            CREATE TABLE IF NOT EXISTS user_history (
                device_id TEXT NOT NULL,
                full_name TEXT NOT NULL,
                repo_json TEXT NOT NULL,
                viewed_at TEXT NOT NULL,
                viewed_at_ms INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (device_id, full_name)
            );

            CREATE INDEX IF NOT EXISTS idx_user_history_device
                ON user_history (device_id, viewed_at_ms DESC);

            CREATE TABLE IF NOT EXISTS fetch_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                snapshot_date TEXT NOT NULL,
                status TEXT NOT NULL,
                repo_count INTEGER NOT NULL DEFAULT 0,
                source TEXT NOT NULL DEFAULT 'trending',
                message TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL
            );
            """
        )
        cols = {
            r["name"]
            for r in conn.execute("PRAGMA table_info(daily_snapshots)").fetchall()
        }
        if "description_zh" not in cols:
            conn.execute(
                "ALTER TABLE daily_snapshots ADD COLUMN description_zh TEXT NOT NULL DEFAULT ''"
            )
        readme_cols = {
            r["name"]
            for r in conn.execute("PRAGMA table_info(repo_readmes)").fetchall()
        }
        if "readme_hash" not in readme_cols:
            conn.execute(
                "ALTER TABLE repo_readmes ADD COLUMN readme_hash TEXT NOT NULL DEFAULT ''"
            )


def save_snapshot(
    snapshot_date: str,
    repos: list[dict[str, Any]],
    source: str,
) -> int:
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    with get_conn() as conn:
        conn.execute(
            "DELETE FROM daily_snapshots WHERE snapshot_date = ?",
            (snapshot_date,),
        )
        for idx, repo in enumerate(repos, start=1):
            conn.execute(
                """
                INSERT INTO daily_snapshots (
                    snapshot_date, rank, full_name, url, description, description_zh,
                    language, total_stars, forks, stars_today, source, fetched_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    snapshot_date,
                    idx,
                    repo["full_name"],
                    repo["url"],
                    repo.get("description") or "",
                    repo.get("description_zh") or "",
                    repo.get("language") or "Unknown",
                    int(repo.get("total_stars", 0)),
                    int(repo.get("forks", 0)),
                    int(repo.get("stars_today", 0)),
                    source,
                    now_iso,
                ),
            )
            if repo.get("readme_html") or repo.get("readme_zh_html"):
                new_zh = repo.get("readme_zh_html") or ""
                has_cjk = any("\u4e00" <= ch <= "\u9fff" for ch in new_zh)
                conn.execute(
                    """
                    INSERT INTO repo_readmes (full_name, readme_html, readme_zh_html, readme_hash, updated_at)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT(full_name) DO UPDATE SET
                        readme_html = excluded.readme_html,
                        readme_zh_html = CASE
                            WHEN ? = 1 THEN excluded.readme_zh_html
                            WHEN LENGTH(repo_readmes.readme_zh_html) > 0 THEN repo_readmes.readme_zh_html
                            ELSE excluded.readme_zh_html
                        END,
                        readme_hash = CASE
                            WHEN LENGTH(excluded.readme_hash) > 0 THEN excluded.readme_hash
                            ELSE repo_readmes.readme_hash
                        END,
                        updated_at = excluded.updated_at
                    """,
                    (
                        repo["full_name"],
                        repo.get("readme_html") or "",
                        new_zh,
                        repo.get("readme_hash") or "",
                        now_iso,
                        1 if has_cjk else 0,
                    ),
                )
        conn.execute(
            """
            INSERT INTO fetch_logs (snapshot_date, status, repo_count, source, message, created_at)
            VALUES (?, 'ok', ?, ?, 'Fetched successfully', ?)
            """,
            (snapshot_date, len(repos), source, now_iso),
        )
    return len(repos)


def log_fetch_ok(snapshot_date: str, repo_count: int, source: str, message: str) -> None:
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO fetch_logs (snapshot_date, status, repo_count, source, message, created_at)
            VALUES (?, 'ok', ?, ?, ?, ?)
            """,
            (snapshot_date, repo_count, source, message[:500], now_iso),
        )


def log_fetch_error(snapshot_date: str, message: str) -> None:
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO fetch_logs (snapshot_date, status, repo_count, source, message, created_at)
            VALUES (?, 'error', 0, 'none', ?, ?)
            """,
            (snapshot_date, message[:500], now_iso),
        )


def get_available_dates(limit: int = 30) -> list[str]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT DISTINCT snapshot_date
            FROM daily_snapshots
            ORDER BY snapshot_date DESC
            LIMIT ?
            """,
            (limit,),
        ).fetchall()
    return [r["snapshot_date"] for r in rows]


def get_daily_repos(
    snapshot_date: str | None = None,
    language: str | None = None,
    limit: int = 30,
) -> tuple[str | None, list[dict[str, Any]]]:
    with get_conn() as conn:
        target_date = snapshot_date
        if not target_date:
            row = conn.execute(
                "SELECT MAX(snapshot_date) AS latest FROM daily_snapshots"
            ).fetchone()
            target_date = row["latest"] if row else None

        if not target_date:
            return None, []

        sql = """
            SELECT d.rank, d.full_name, d.url, d.description, d.description_zh, d.language,
                   d.total_stars, d.forks, d.stars_today, d.source, d.fetched_at,
                   CASE WHEN r.readme_html IS NOT NULL AND LENGTH(r.readme_html) > 0 THEN 1 ELSE 0 END AS has_readme
            FROM daily_snapshots d
            LEFT JOIN repo_readmes r ON r.full_name = d.full_name
            WHERE d.snapshot_date = ?
        """
        params: list[Any] = [target_date]
        if language and language.lower() != "all":
            sql += " AND LOWER(d.language) = LOWER(?)"
            params.append(language)

        sql += " ORDER BY d.stars_today DESC, d.rank ASC LIMIT ?"
        params.append(limit)

        rows = conn.execute(sql, params).fetchall()
    return target_date, [dict(r) for r in rows]


def get_repo_readme(full_name: str) -> dict[str, Any] | None:
    with get_conn() as conn:
        row = conn.execute(
            """
            SELECT full_name, readme_html, readme_zh_html, readme_hash, updated_at
            FROM repo_readmes
            WHERE full_name = ?
            """,
            (full_name,),
        ).fetchone()
    return dict(row) if row else None


def save_repo_readme(
    full_name: str,
    readme_html: str,
    readme_zh_html: str,
    readme_hash: str = "",
) -> None:
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    has_cjk = any("\u4e00" <= ch <= "\u9fff" for ch in (readme_zh_html or ""))
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO repo_readmes (full_name, readme_html, readme_zh_html, readme_hash, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(full_name) DO UPDATE SET
                readme_html = excluded.readme_html,
                readme_zh_html = CASE
                    WHEN ? = 1 THEN excluded.readme_zh_html
                    WHEN LENGTH(repo_readmes.readme_zh_html) > 0 THEN repo_readmes.readme_zh_html
                    ELSE excluded.readme_zh_html
                END,
                readme_hash = CASE
                    WHEN LENGTH(excluded.readme_hash) > 0 THEN excluded.readme_hash
                    ELSE repo_readmes.readme_hash
                END,
                updated_at = excluded.updated_at
            """,
            (full_name, readme_html, readme_zh_html, readme_hash, now_iso, 1 if has_cjk else 0),
        )


def get_search_cache(query_key: str) -> dict[str, Any] | None:
    with get_conn() as conn:
        row = conn.execute(
            "SELECT query_key, payload_json, updated_at FROM search_cache WHERE query_key = ?",
            (query_key,),
        ).fetchone()
    return dict(row) if row else None


def save_search_cache(query_key: str, payload_json: str) -> None:
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO search_cache (query_key, payload_json, updated_at)
            VALUES (?, ?, ?)
            ON CONFLICT(query_key) DO UPDATE SET
                payload_json = excluded.payload_json,
                updated_at = excluded.updated_at
            """,
            (query_key, payload_json, now_iso),
        )


def get_repo_release_cache(full_name: str) -> dict[str, Any] | None:
    with get_conn() as conn:
        row = conn.execute(
            """
            SELECT full_name, payload_json, updated_at
            FROM repo_releases
            WHERE LOWER(full_name) = LOWER(?)
            """,
            (full_name,),
        ).fetchone()
    return dict(row) if row else None


def save_repo_release_cache(full_name: str, payload_json: str) -> None:
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO repo_releases (full_name, payload_json, updated_at)
            VALUES (?, ?, ?)
            ON CONFLICT(full_name) DO UPDATE SET
                payload_json = excluded.payload_json,
                updated_at = excluded.updated_at
            """,
            (full_name.lower(), payload_json, now_iso),
        )


def get_user_favorites(device_id: str) -> list[str]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT repo_json
            FROM user_favorites
            WHERE device_id = ?
            ORDER BY created_at DESC
            """,
            (device_id,),
        ).fetchall()
    return [r["repo_json"] for r in rows]


def add_user_favorite(device_id: str, full_name: str, repo_json: str) -> None:
    now_iso = datetime.now(TZ).isoformat(timespec="seconds")
    with get_conn() as conn:
        conn.execute(
            """
            INSERT INTO user_favorites (device_id, full_name, repo_json, created_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(device_id, full_name) DO UPDATE SET
                repo_json = excluded.repo_json,
                created_at = excluded.created_at
            """,
            (device_id, full_name, repo_json, now_iso),
        )


def remove_user_favorite(device_id: str, full_name: str) -> None:
    with get_conn() as conn:
        conn.execute(
            "DELETE FROM user_favorites WHERE device_id = ? AND LOWER(full_name) = LOWER(?)",
            (device_id, full_name),
        )


def get_user_history(device_id: str, limit: int = 100) -> list[dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT full_name, repo_json, viewed_at, viewed_at_ms
            FROM user_history
            WHERE device_id = ?
            ORDER BY viewed_at_ms DESC, viewed_at DESC
            LIMIT ?
            """,
            (device_id, limit),
        ).fetchall()
    return [dict(r) for r in rows]


def upsert_user_history(
    device_id: str,
    full_name: str,
    repo_json: str,
    max_items: int = 100,
) -> tuple[str, int]:
    now_dt = datetime.now(TZ)
    now_iso = now_dt.isoformat(timespec="seconds")
    now_ms = int(now_dt.timestamp() * 1000)
    with get_conn() as conn:
        existing = conn.execute(
            """
            SELECT full_name, repo_json
            FROM user_history
            WHERE device_id = ? AND LOWER(full_name) = LOWER(?)
            LIMIT 1
            """,
            (device_id, full_name),
        ).fetchone()

        merged_json = repo_json
        if existing:
            try:
                old_obj = json.loads(existing["repo_json"] or "{}")
                new_obj = json.loads(repo_json or "{}")
                if not (new_obj.get("description_zh") or "").strip() and (old_obj.get("description_zh") or "").strip():
                    new_obj["description_zh"] = old_obj["description_zh"]
                merged_json = json.dumps(new_obj, ensure_ascii=False)
            except Exception:
                pass
            if existing["full_name"] != full_name:
                conn.execute(
                    "DELETE FROM user_history WHERE device_id = ? AND full_name = ?",
                    (device_id, existing["full_name"]),
                )

        conn.execute(
            """
            INSERT INTO user_history (device_id, full_name, repo_json, viewed_at, viewed_at_ms)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(device_id, full_name) DO UPDATE SET
                repo_json = excluded.repo_json,
                viewed_at = excluded.viewed_at,
                viewed_at_ms = excluded.viewed_at_ms
            """,
            (device_id, full_name, merged_json, now_iso, now_ms),
        )
        conn.execute(
            """
            DELETE FROM user_history
            WHERE device_id = ?
              AND full_name NOT IN (
                  SELECT full_name
                  FROM user_history
                  WHERE device_id = ?
                  ORDER BY viewed_at_ms DESC, viewed_at DESC
                  LIMIT ?
              )
            """,
            (device_id, device_id, max_items),
        )
    return now_iso, now_ms


def remove_user_history_item(device_id: str, full_name: str) -> None:
    with get_conn() as conn:
        conn.execute(
            "DELETE FROM user_history WHERE device_id = ? AND LOWER(full_name) = LOWER(?)",
            (device_id, full_name),
        )


def clear_user_history(device_id: str) -> int:
    with get_conn() as conn:
        cur = conn.execute(
            "DELETE FROM user_history WHERE device_id = ?",
            (device_id,),
        )
    return cur.rowcount or 0


def get_all_favorited_repos() -> list[dict[str, Any]]:
    """Return distinct bookmarked repositories across all devices."""
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT full_name, repo_json
            FROM user_favorites
            GROUP BY LOWER(full_name)
            ORDER BY MAX(created_at) DESC
            """
        ).fetchall()
    return [dict(r) for r in rows]


def update_favorite_repo_metadata(full_name: str, updated_fields: dict[str, Any]) -> int:
    """Merge refreshed repository metadata into all users' favorites for this repo."""
    updated_count = 0
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT device_id, full_name, repo_json
            FROM user_favorites
            WHERE LOWER(full_name) = LOWER(?)
            """,
            (full_name,),
        ).fetchall()
        for row in rows:
            try:
                obj = json.loads(row["repo_json"])
            except Exception:
                obj = {"full_name": row["full_name"]}
            obj.update(updated_fields)
            conn.execute(
                """
                UPDATE user_favorites
                SET repo_json = ?
                WHERE device_id = ? AND full_name = ?
                """,
                (json.dumps(obj, ensure_ascii=False), row["device_id"], row["full_name"]),
            )
            updated_count += 1
    return updated_count


def get_last_fetch_info() -> dict[str, Any] | None:
    with get_conn() as conn:
        row = conn.execute(
            """
            SELECT snapshot_date, status, repo_count, source, message, created_at
            FROM fetch_logs
            ORDER BY id DESC
            LIMIT 1
            """
        ).fetchone()
    return dict(row) if row else None


def get_cache_version_token() -> str:
    """Fast token reflecting the latest DB write, used to auto-invalidate in-memory cache."""
    with get_conn() as conn:
        row = conn.execute(
            "SELECT COALESCE(MAX(id), 0) AS max_id, COALESCE(MAX(created_at), '') AS ts FROM fetch_logs WHERE status = 'ok'"
        ).fetchone()
    if not row:
        return "0"
    return f"{row['max_id']}:{row['ts']}"
