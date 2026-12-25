"""FTS5 / unidex lexical baseline helpers for EmbeddingGemma 2 evaluations."""
from __future__ import annotations

import sqlite3
from typing import Any, Optional, Sequence

from clinref.data.database import ClinRefDatabase
from clinref.paths import PROJECT_ROOT

def _open_fts() -> sqlite3.Connection:
    fts_path = PROJECT_ROOT / "clinref_fts5.db"
    if not fts_path.exists():
        raise FileNotFoundError(f"FTS database not found: {fts_path}")
    conn = sqlite3.connect(str(fts_path))
    conn.row_factory = sqlite3.Row
    return conn


def _lookup_topic_titles(conn: sqlite3.Connection, topic_ids: Sequence[str]) -> dict[str, str]:
    titles: dict[str, str] = {}
    unique_ids = list(dict.fromkeys(str(t) for t in topic_ids if str(t)))
    for start in range(0, len(unique_ids), 400):
        chunk = unique_ids[start : start + 400]
        placeholders = ",".join("?" for _ in chunk)
        rows = conn.execute(
            f"SELECT DISTINCT entity_id, topic_title FROM fts_docs "
            f"WHERE entity_id IN ({placeholders})",
            chunk,
        ).fetchall()
        for row in rows:
            titles.setdefault(str(row["entity_id"]), str(row["topic_title"]))
    return titles


def _lookup_section_doc_ids(
    conn: sqlite3.Connection, pairs: Sequence[tuple[str, str]]
) -> dict[tuple[str, str], int]:
    out: dict[tuple[str, str], int] = {}
    unique_pairs = list(dict.fromkeys((str(t), str(s)) for t, s in pairs))
    for start in range(0, len(unique_pairs), 200):
        chunk = unique_pairs[start : start + 200]
        clause = " OR ".join("(entity_id = ? AND section_id = ?)" for _ in chunk)
        params: list[str] = []
        for t, s in chunk:
            params.extend([t, s])
        rows = conn.execute(
            f"SELECT id, entity_id, section_id FROM fts_docs "
            f"WHERE kind = 1 AND ({clause})",
            params,
        ).fetchall()
        for row in rows:
            out[(str(row["entity_id"]), str(row["section_id"]))] = int(row["id"])
    return out


def _lexical_search(db: ClinRefDatabase, query: str, limit: int = 50) -> dict[str, Any]:
    return db.search_topics_detailed(query, limit=limit)


def _lexical_table_search(
    db: ClinRefDatabase, query: str, limit: int = 50
) -> list[dict[str, Any]]:
    """Run production kind-2 FTS5 table ranking for a query."""
    clean = query.strip().lower()
    if not clean:
        return []
    with db._lock:  # mirrors ClinRefDatabase.search_topics_detailed internals
        rules = db._get_replac_rules()
        _, _, _, sig_tokens = db._normalize_query_tokens(clean, rules)
        if not sig_tokens:
            return []
        hits, _ = db._search_fts_with_and_fallback(
            sig_tokens,
            include_media=False,
            include_snippets=False,
            limit=limit,
            kinds_override="d.kind = 2",
        )
        return hits



def _pre_m1_lexical_search(
    db: ClinRefDatabase,
    query: str,
    *,
    m1_out: Optional[dict[str, Any]] = None,
    limit: int = 50,
) -> dict[str, Any]:
    """Reconstruct pre-Milestone-1 lexical output (no OR-table fallback, no linked tables)."""
    clean = query.strip().lower()
    if not clean:
        return {"results": [], "match_type": "empty", "matched_sections": [], "matched_tables": []}
    with db._lock:
        rules = db._get_replac_rules()
        fixed_tokens, stopword_free, filler_free, sig_fts_tokens = db._normalize_query_tokens(clean, rules)
        unidex_out = db._search_unidex_cascade(clean, rules, fixed_tokens, stopword_free, filler_free, limit=limit)
        unidex_out.setdefault("matched_sections", [])
        unidex_out.setdefault("matched_tables", [])
        if not db._should_trigger_fts(unidex_out["match_type"], sig_fts_tokens):
            return unidex_out
        fts_hits, matched_all = db._search_fts_with_and_fallback(
            sig_fts_tokens, include_media=False, include_snippets=True, limit=db._FTS_HYBRID_POOL_LIMIT
        )
        # Pre-M1 bug: dropped non-AND table hits when section hits satisfied AND.
        base_tables = [h for h in fts_hits if h["kind"] == 2 and (not matched_all or h.get("from_and_query", True))]
        matched_tables = [
            {
                "graphicId": h["entity_id"],
                "title": h["topic_title"],
                "parentTopicId": h.get("parent_topic_id"),
                "parentTopicTitle": h.get("parent_topic_title"),
                "snippet": h["snippet"],
            }
            for h in base_tables[: db._FTS_MAX_TABLE_HITS]
        ]
        base_out = m1_out if m1_out is not None else db.search_topics_detailed(query, limit=limit)
        return {
            **base_out,
            "matched_tables": matched_tables,
        }

