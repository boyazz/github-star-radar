from __future__ import annotations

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
        # Auto-migrate existing DB if description_zh column is missing
        cols = {
            r["name"]
            for r in conn.execute("PRAGMA table_info(daily_snapshots)").fetchall()
        }
        if "description_zh" not in cols:
            conn.execute(
                "ALTER TABLE daily_snapshots ADD COLUMN description_zh TEXT NOT NULL DEFAULT ''"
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
        conn.execute(
            """
            INSERT INTO fetch_logs (snapshot_date, status, repo_count, source, message, created_at)
            VALUES (?, 'ok', ?, ?, 'Fetched successfully', ?)
            """,
            (snapshot_date, len(repos), source, now_iso),
        )
    return len(repos)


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
            SELECT rank, full_name, url, description, description_zh, language,
                   total_stars, forks, stars_today, source, fetched_at
            FROM daily_snapshots
            WHERE snapshot_date = ?
        """
        params: list[Any] = [target_date]
        if language and language.lower() != "all":
            sql += " AND LOWER(language) = LOWER(?)"
            params.append(language)

        sql += " ORDER BY stars_today DESC, rank ASC LIMIT ?"
        params.append(limit)

        rows = conn.execute(sql, params).fetchall()
    return target_date, [dict(r) for r in rows]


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
