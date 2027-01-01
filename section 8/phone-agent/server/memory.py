"""Gateway memory: device facts, compiled skills, failure lessons, vector search.

Usage:
    memory = Memory()            # path comes from DB_PATH
    match = memory.lookup("send hi to Asha")
    # None, or a SkillMatch with .skill, .match_type, .slots, .distance

Safe to share between threads (FastAPI runs sync routes in a thread pool).
"""

import json
import logging
import math
import os
import re
import sqlite3
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

import sqlite_vec

log = logging.getLogger(__name__)

EMBED_MODEL = "gemini-embedding-2"
EMBED_DIM = 768
# Cosine distance: 0 = same meaning. Lower is stricter. Tune with real commands.
DEFAULT_MAX_DISTANCE = 0.25
QUARANTINE_AFTER = 3

SCHEMA = (
    """CREATE TABLE IF NOT EXISTS device_facts (
        key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_at INTEGER NOT NULL)""",
    """CREATE TABLE IF NOT EXISTS skills (
        id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL,
        intent_pattern TEXT NOT NULL, regex TEXT NOT NULL, target_pkg TEXT NOT NULL,
        steps_json TEXT NOT NULL, success_count INTEGER DEFAULT 1,
        fail_count INTEGER DEFAULT 0, last_used INTEGER, status TEXT DEFAULT 'active')""",
    """CREATE TABLE IF NOT EXISTS failures (
        id INTEGER PRIMARY KEY AUTOINCREMENT, pkg TEXT NOT NULL,
        context_sig TEXT NOT NULL, lesson TEXT NOT NULL, hits INTEGER DEFAULT 1)""",
    f"CREATE VIRTUAL TABLE IF NOT EXISTS skill_embeddings USING vec0(embedding float[{EMBED_DIM}])",
)

_client = None


def embed_text(text: str, kind: str = "query") -> list[float]:
    """Return a 768-D unit vector. kind is "query" or "document".

    gemini-embedding-2 has no task_type setting; the task goes in the text.
    """
    global _client
    if kind not in ("query", "document"):
        raise ValueError(f"unknown kind: {kind}")
    if not text.strip():
        raise ValueError("cannot embed empty text")

    from google import genai
    from google.genai import types

    if _client is None:
        _client = genai.Client()  # reads GEMINI_API_KEY

    prompt = (
        f"task: search result | query: {text}"
        if kind == "query"
        else f"title: none | text: {text}"
    )
    result = _client.models.embed_content(
        model=EMBED_MODEL,
        contents=prompt,
        config=types.EmbedContentConfig(output_dimensionality=EMBED_DIM),
    )
    return _normalize(result.embeddings[0].values)


def _normalize(vector: list[float]) -> list[float]:
    if len(vector) != EMBED_DIM:
        raise ValueError(f"expected {EMBED_DIM} numbers, got {len(vector)}")
    norm = math.sqrt(sum(x * x for x in vector))
    if not math.isfinite(norm) or norm == 0:
        raise ValueError("embedding is zero or not finite")
    return [x / norm for x in vector]


@dataclass
class SkillMatch:
    skill: dict
    match_type: str  # "regex" or "semantic"
    slots: dict[str, str]  # empty for semantic matches: the caller must fill them
    distance: float  # 0.0 for regex matches


class Memory:
    def __init__(
        self,
        db_path: str | None = None,
        embedder: Callable[[str, str], list[float]] = embed_text,
        max_distance: float = DEFAULT_MAX_DISTANCE,
    ):
        path = db_path or os.getenv("DB_PATH") or "./agent_memory.db"
        if path != ":memory:":
            # Relative paths are relative to server/, not the current folder.
            path = str(Path(__file__).parent / Path(path).expanduser())
        self._embed = embedder
        self.max_distance = max_distance
        self._lock = threading.RLock()

        self._db = sqlite3.connect(path, check_same_thread=False, timeout=10)
        self._db.row_factory = sqlite3.Row
        self._db.enable_load_extension(True)
        sqlite_vec.load(self._db)
        self._db.enable_load_extension(False)
        self._db.execute("PRAGMA journal_mode=WAL")
        with self._db:
            for statement in SCHEMA:
                self._db.execute(statement)

    def close(self) -> None:
        with self._lock:
            self._db.close()

    # ---- device facts ----

    def upsert_fact(self, key: str, value: str) -> None:
        with self._lock, self._db:
            self._db.execute(
                "INSERT INTO device_facts (key, value, updated_at) VALUES (?, ?, ?) "
                "ON CONFLICT(key) DO UPDATE SET value = excluded.value, "
                "updated_at = excluded.updated_at",
                (key, value, int(time.time())),
            )

    def get_facts(self) -> dict[str, str]:
        with self._lock:
            rows = self._db.execute("SELECT key, value FROM device_facts ORDER BY key")
            return {r["key"]: r["value"] for r in rows}

    # ---- failure lessons ----

    def record_failure(self, pkg: str, context_sig: str, lesson: str) -> None:
        """Save a lesson. The same lesson again only raises its hit count."""
        with self._lock, self._db:
            updated = self._db.execute(
                "UPDATE failures SET hits = hits + 1 "
                "WHERE pkg = ? AND context_sig = ? AND lesson = ?",
                (pkg, context_sig, lesson),
            ).rowcount
            if not updated:
                self._db.execute(
                    "INSERT INTO failures (pkg, context_sig, lesson) VALUES (?, ?, ?)",
                    (pkg, context_sig, lesson),
                )

    def get_failures(self, pkg: str, limit: int = 5) -> list[dict]:
        with self._lock:
            rows = self._db.execute(
                "SELECT * FROM failures WHERE pkg = ? ORDER BY hits DESC, id DESC LIMIT ?",
                (pkg, limit),
            )
            return [dict(r) for r in rows]

    # ---- skills ----

    def add_skill(
        self,
        name: str,
        intent_pattern: str,
        regex: str,
        target_pkg: str,
        steps_json: str,
    ) -> int:
        """Store a verified skill and its vector. Returns the skill id.

        A skill with the same regex and app is replaced, not duplicated.
        Raises on a bad regex, bad JSON or a failed embedding; nothing is saved.
        """
        re.compile(regex)
        json.loads(steps_json)
        # Network call: done before taking the lock.
        vector = sqlite_vec.serialize_float32(
            _normalize(self._embed(intent_pattern, "document"))
        )
        with self._lock, self._db:
            row = self._db.execute(
                "SELECT id FROM skills WHERE regex = ? AND target_pkg = ?",
                (regex, target_pkg),
            ).fetchone()
            if row:
                skill_id = row["id"]
                self._db.execute(
                    "UPDATE skills SET name = ?, intent_pattern = ?, steps_json = ?, "
                    "fail_count = 0, status = 'active' WHERE id = ?",
                    (name, intent_pattern, steps_json, skill_id),
                )
                self._db.execute("DELETE FROM skill_embeddings WHERE rowid = ?", (skill_id,))
            else:
                skill_id = self._db.execute(
                    "INSERT INTO skills (name, intent_pattern, regex, target_pkg, steps_json) "
                    "VALUES (?, ?, ?, ?, ?)",
                    (name, intent_pattern, regex, target_pkg, steps_json),
                ).lastrowid
            self._db.execute(
                "INSERT INTO skill_embeddings (rowid, embedding) VALUES (?, ?)",
                (skill_id, vector),
            )
        return skill_id

    def get_skill(self, skill_id: int) -> dict | None:
        with self._lock:
            row = self._db.execute("SELECT * FROM skills WHERE id = ?", (skill_id,)).fetchone()
            return dict(row) if row else None

    def get_active_skills(self) -> list[dict]:
        with self._lock:
            rows = self._db.execute(
                "SELECT * FROM skills WHERE status = 'active' "
                "ORDER BY success_count DESC, id DESC"
            )
            return [dict(r) for r in rows]

    def record_success(self, skill_id: int) -> bool:
        """Returns False if the skill does not exist."""
        with self._lock, self._db:
            return bool(
                self._db.execute(
                    "UPDATE skills SET success_count = success_count + 1, last_used = ? "
                    "WHERE id = ?",
                    (int(time.time()), skill_id),
                ).rowcount
            )

    def record_fail(self, skill_id: int) -> bool:
        """Count a failed replay; quarantine at 3. Returns False if unknown."""
        with self._lock, self._db:
            # SQLite reads the old fail_count on the right side, hence the + 1.
            return bool(
                self._db.execute(
                    "UPDATE skills SET fail_count = fail_count + 1, last_used = ?, "
                    "status = CASE WHEN fail_count + 1 >= ? THEN 'quarantined' "
                    "ELSE status END WHERE id = ?",
                    (int(time.time()), QUARANTINE_AFTER, skill_id),
                ).rowcount
            )

    def quarantine(self, skill_id: int) -> bool:
        with self._lock, self._db:
            return bool(
                self._db.execute(
                    "UPDATE skills SET status = 'quarantined' WHERE id = ?", (skill_id,)
                ).rowcount
            )

    # ---- 3-tier lookup ----

    def lookup(self, command: str) -> SkillMatch | None:
        """1) regex, 2) vector search, 3) None. Only active skills."""
        command = command.strip()
        if not command:
            return None
        return self._match_regex(command) or self._match_semantic(command)

    def _match_regex(self, command: str) -> SkillMatch | None:
        for skill in self.get_active_skills():
            try:
                found = re.fullmatch(skill["regex"], command, re.IGNORECASE)
            except re.error:
                log.warning("skill %s has a bad regex", skill["id"])
                continue
            if found:
                slots = {k: v for k, v in found.groupdict().items() if v is not None}
                return SkillMatch(skill, "regex", slots, 0.0)
        return None

    def _match_semantic(self, command: str) -> SkillMatch | None:
        if not self.get_active_skills():
            return None  # nothing to find, so skip the API call
        try:
            vector = sqlite_vec.serialize_float32(_normalize(self._embed(command, "query")))
        except Exception:
            # Offline, quota, no API key: a miss lets the caller reason instead.
            log.warning("embedding failed; treating as a miss", exc_info=True)
            return None
        # Full scan, so quarantined skills can never hide an active one.
        # Fast enough for the few thousand skills one phone can make.
        with self._lock:
            row = self._db.execute(
                "SELECT s.*, vec_distance_cosine(e.embedding, ?) AS distance "
                "FROM skills s JOIN skill_embeddings e ON e.rowid = s.id "
                "WHERE s.status = 'active' ORDER BY distance LIMIT 1",
                (vector,),
            ).fetchone()
        if row is None or row["distance"] > self.max_distance:
            return None
        skill = dict(row)
        distance = skill.pop("distance")
        return SkillMatch(skill, "semantic", {}, distance)
