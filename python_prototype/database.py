"""Database layer for ClinRef Python prototype.

Connects to the same SQLite databases used by the Android app:
- utdtoc.db: Table of contents + TOCMap
- utdasset.sqlite: Compressed topic/graphic assets (bodyHtml, outlineHtml)
- unidex.en.sqlite: Curated clinical search index & titles
"""

import json
import re
import sqlite3
import threading
from pathlib import Path
from typing import Any, Optional

import zstandard

# Default paths — override via environment or constructor
_DB_DIR = Path(__file__).parent.parent

_ZSTD_DECOMPRESSOR = zstandard.ZstdDecompressor()


def clean_html_text(raw: Optional[str]) -> str:
    """Strips HTML tags and unescapes common HTML entities (e.g., &nbsp;, &amp;)."""
    if not raw:
        return ""
    text = re.sub(r"<[^>]+>", "", raw)
    text = (
        text.replace("&nbsp;", " ")
        .replace("&#160;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", '"')
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
    )
    return re.sub(r"\s+", " ", text).strip()


def inject_whats_new_html(body_html: str, whats_new_info: Optional[list]) -> str:
    """Inject What's New and Practice Changing Update (PCU) HTML cards into #topicWhatsNewContainer.

    Ensures:
    1. Readers see active clinical updates at the top of the article.
    2. TOC outline anchors (PCU0, WhatsNew0) scroll directly to their respective cards.
    3. extract_section_html can extract update text using standard outline boundaries.
    """
    if not body_html or not whats_new_info or not isinstance(whats_new_info, list):
        return body_html

    pcus = [x for x in whats_new_info if isinstance(x, dict) and x.get("pcu")]
    wns = [x for x in whats_new_info if isinstance(x, dict) and not x.get("pcu")]

    parts = []
    if pcus:
        inner = "".join(x.get("html", "") for x in pcus if x.get("html"))
        if inner:
            parts.append(
                f'<div id="PCU0" class="utdCallout utdPCU"><div class="calloutBadge">PRACTICE CHANGING UPDATE</div>{inner}</div>'
            )
    if wns:
        inner = "".join(x.get("html", "") for x in wns if x.get("html"))
        if inner:
            parts.append(
                f'<div id="WhatsNew0" class="utdCallout utdWhatsNew"><div class="calloutBadge">WHAT\'S NEW</div>{inner}</div>'
            )

    if not parts:
        return body_html

    injected = "".join(parts)
    if '<div id="topicWhatsNewContainer"></div>' in body_html:
        return body_html.replace(
            '<div id="topicWhatsNewContainer"></div>',
            f'<div id="topicWhatsNewContainer">{injected}</div>',
        )
    elif 'id="topicWhatsNewContainer"' in body_html:
        return re.sub(
            r'<div\s+[^>]*id=["\']topicWhatsNewContainer["\'][^>]*>(\s*</div>)?',
            f'<div id="topicWhatsNewContainer">{injected}</div>',
            body_html,
            count=1,
            flags=re.IGNORECASE,
        )
    else:
        return f'<div id="topicWhatsNewContainer">{injected}</div>{body_html}'


class ClinRefDatabase:
    """Unified access to all ClinRef SQLite databases."""

    def __init__(self, db_dir: Optional[Path] = None):
        self.db_dir = db_dir or _DB_DIR
        self._lock = threading.RLock()
        self._decompressor = zstandard.ZstdDecompressor()
        self._toc_conn: Optional[sqlite3.Connection] = None
        self._asset_conn: Optional[sqlite3.Connection] = None
        self._unidex_conn: Optional[sqlite3.Connection] = None
        self._fts_conn: Optional[sqlite3.Connection] = None

    def _get_conn(self, attr: str, filename: str) -> sqlite3.Connection:
        with self._lock:
            conn = getattr(self, attr)
            if conn is None:
                path = self.db_dir / filename
                if not path.exists():
                    raise FileNotFoundError(f"Database not found: {path}")
                conn = sqlite3.connect(str(path), check_same_thread=False)
                conn.row_factory = sqlite3.Row
                setattr(self, attr, conn)
            return conn

    @property
    def toc(self) -> sqlite3.Connection:
        return self._get_conn("_toc_conn", "utdtoc.db")

    @property
    def asset(self) -> sqlite3.Connection:
        return self._get_conn("_asset_conn", "utdasset.sqlite")

    def close(self):
        with self._lock:
            for attr in ("_toc_conn", "_asset_conn", "_unidex_conn", "_fts_conn"):
                conn = getattr(self, attr)
                if conn:
                    conn.close()
                    setattr(self, attr, None)

    @property
    def fts(self) -> Optional[sqlite3.Connection]:
        """Optional connection to clinref_fts5.db (returns None if not built/present)."""
        with self._lock:
            if self._fts_conn is not None:
                return self._fts_conn
            path = self.db_dir / "clinref_fts5.db"
            if not path.exists():
                return None
            conn = sqlite3.connect(str(path), check_same_thread=False)
            conn.row_factory = sqlite3.Row
            self._fts_conn = conn
            return conn

    def has_fts_db(self) -> bool:
        return (self.db_dir / "clinref_fts5.db").exists()

    # ── Search ──────────────────────────────────────────────────────────

    def _get_replac_rules(self) -> dict[str, Any]:
        if not hasattr(self, "_replac_cache"):
            stopwords: set[str] = set()
            misspellings: dict[str, str] = {}
            synonyms: dict[str, str] = {}
            fillers: set[str] = set()
            try:
                rows = self.unidex.execute("SELECT rtype, inword, replacmnt FROM replac").fetchall()
                for r in rows:
                    rtype = (r["rtype"] or "").strip()
                    inword = (r["inword"] or "").strip().lower()
                    repl = (r["replacmnt"] or "").strip().lower()
                    if not inword:
                        continue
                    if rtype == "S":
                        stopwords.add(inword)
                    elif rtype == "F":
                        fillers.add(inword)
                    elif rtype == "M" and repl:
                        misspellings[inword] = repl
                    elif rtype == "=" and repl:
                        synonyms[inword] = repl
            except Exception:
                pass
            self._replac_cache = {
                "stopwords": stopwords,
                "misspellings": misspellings,
                "synonyms": synonyms,
                "fillers": fillers,
            }
        return self._replac_cache

    def _rank_tokens_by_weight(self, tokens: list[str]) -> list[tuple[str, int]]:
        weighted = []
        for t in tokens:
            try:
                row = self.unidex.execute("SELECT max(weight) FROM query WHERE disp = ?", (t,)).fetchone()
                w = row[0] if row and row[0] is not None else 0
            except Exception:
                w = 0
            weighted.append((t, w))
        return sorted(weighted, key=lambda x: x[1], reverse=True)

    @staticmethod
    def _sanitize_like_token(token: str) -> str:
        return token.replace("%", "").replace("_", "").strip()

    def _find_queries_containing_tokens(self, tokens: list[str], *, include_hidden: bool = False) -> list[str]:
        safe_tokens = list(dict.fromkeys(
            st for st in (self._sanitize_like_token(t) for t in tokens) if len(st) >= 2
        ))[:4]
        if not safe_tokens:
            return []
        like_clauses = " AND ".join("disp LIKE ?" for _ in safe_tokens)
        hide_clause = "" if include_hidden else "AND hide IS NULL "
        params = [f"%{t}%" for t in safe_tokens]
        try:
            rows = self.unidex.execute(
                f"SELECT disp FROM query WHERE {like_clauses} {hide_clause}"
                "ORDER BY hide IS NULL DESC, weight DESC, disp ASC LIMIT 8",
                params,
            ).fetchall()
            return [r["disp"] for r in rows if r["disp"]]
        except Exception:
            return []

    def _find_topics_by_title_tokens(self, tokens: list[str]) -> list[dict]:
        safe_tokens = list(dict.fromkeys(
            st for st in (self._sanitize_like_token(t) for t in tokens) if len(st) >= 3
        ))[:4]
        if len(safe_tokens) < 2:
            return []
        like_clauses = " AND ".join("title LIKE ?" for _ in safe_tokens)
        params = [f"%{t}%" for t in safe_tokens]
        try:
            rows = self.unidex.execute(
                f"SELECT topic_id, title FROM topic WHERE {like_clauses} LIMIT 20",
                params,
            ).fetchall()
            return [
                {"id": str(r["topic_id"]), "title": r["title"], "url": f"Topic-{r['topic_id']}"}
                for r in rows
                if r["topic_id"] and r["title"]
            ]
        except Exception:
            return []

    def _find_queries_by_anchor(self, anchor: str) -> list[str]:
        safe_anchor = self._sanitize_like_token(anchor)
        if not safe_anchor:
            return []
        try:
            rows = self.unidex.execute(
                "SELECT disp FROM query WHERE disp LIKE ? AND hide IS NULL ORDER BY weight DESC LIMIT 5",
                (f"{safe_anchor}%",),
            ).fetchall()
            return [r["disp"] for r in rows if r["disp"]]
        except Exception:
            return []

    def _filter_existing_topic_assets(self, results: list[dict]) -> list[dict]:
        """Batch-filter search hits to those with existing topic assets in utdasset.sqlite."""
        titled = [r for r in results if r.get("title") and r.get("id")]
        if not titled:
            return []
        num_ids = list(dict.fromkeys(
            nid for nid in (self._extract_numeric_id(str(r["id"])) for r in titled) if nid is not None
        ))
        if not num_ids:
            return []
        existing: set[str] = set()
        with self._lock:
            for i in range(0, len(num_ids), 500):
                chunk = num_ids[i : i + 500]
                placeholders = ",".join("?" for _ in chunk)
                rows = self.asset.execute(
                    f"SELECT id FROM topic_asset WHERE id IN ({placeholders})",
                    chunk,
                ).fetchall()
                existing.update(str(row[0]) for row in rows)
        return [
            r for r in titled
            if (nid := self._extract_numeric_id(str(r["id"]))) is not None and nid in existing
        ]

    def _search_unidex_valid(self, query: str) -> list[dict]:
        return self._filter_existing_topic_assets(self._search_unidex(query))

    def search_topics(self, query: str, limit: int = 10) -> list[dict]:
        """Search topics using unidex with replac normalization, gap-tolerant multi-token, and weight anchoring."""
        return self.search_topics_detailed(query, limit=limit)["results"]

    _TABLE_INTENT_TOKENS = frozenset({
        "table", "tables", "food", "foods", "fiber", "score", "scores",
        "criteria", "staging", "classification", "comparison", "chart", "regimen", "regimens"
    })
    _FTS_MIN_AND_HITS = 5

    @staticmethod
    def _build_fts5_match_query(tokens: list[str], use_or: bool = False) -> str:
        clean_terms: list[str] = []
        seen: set[str] = set()
        for raw in tokens:
            for part in re.split(r"[^a-z0-9]+", raw.lower()):
                if (len(part) >= 2 or (len(part) == 1 and part.isdigit())) and part not in seen:
                    seen.add(part)
                    clean_terms.append(part)
                if len(clean_terms) >= 8:
                    break
            if len(clean_terms) >= 8:
                break
        if not clean_terms:
            return ""
        joiner = " OR " if use_or else " AND "
        return joiner.join(f'"{t}"' for t in clean_terms)

    def _should_trigger_fts(self, match_type: str, tokens: list[str]) -> bool:
        if not self.has_fts_db() or not tokens:
            return False
        return (
            match_type in ("empty", "anchor_fallback")
            or len(tokens) >= 2
            or any(t in self._TABLE_INTENT_TOKENS for t in tokens)
        )

    def _resolve_primary_parents_for_graphics(
        self, graphic_ids: list[str], query_tokens: Optional[list[str]] = None
    ) -> dict[str, tuple[str, str]]:
        fts_conn = self.fts
        if not fts_conn or not graphic_ids:
            return {}
        clean_tokens = list(dict.fromkeys(
            part
            for raw in (query_tokens or [])
            for part in re.split(r"[^a-z0-9]+", raw.lower())
            if len(part) >= 3
        ))
        candidates_by_graphic: dict[str, list[tuple[str, int]]] = {}
        for i in range(0, len(graphic_ids), 200):
            chunk = graphic_ids[i : i + 200]
            placeholders = ",".join("?" for _ in chunk)
            try:
                rows = fts_conn.execute(
                    f"""
                    SELECT graphic_id, topic_id, CASE topic_subtype
                        WHEN 'medical_review' THEN 0
                        WHEN 'medical_society_guidelines' THEN 1
                        WHEN 'drug_general' THEN 2
                        WHEN 'medical_patient' THEN 3
                        WHEN 'medical_basics' THEN 4
                        ELSE 5
                    END AS subtype_rank
                    FROM graphic_topics
                    WHERE graphic_id IN ({placeholders})
                    ORDER BY subtype_rank ASC
                    """,
                    chunk,
                ).fetchall()
                for r in rows:
                    gid = str(r["graphic_id"])
                    tid = str(r["topic_id"])
                    subtype_rank = int(r["subtype_rank"])
                    candidates_by_graphic.setdefault(gid, []).append((tid, subtype_rank))
            except Exception:
                pass

        title_cache: dict[str, str] = {}
        out: dict[str, tuple[str, str]] = {}
        for gid, candidates in candidates_by_graphic.items():
            if not candidates:
                continue
            if not clean_tokens or len(candidates) == 1:
                tid = candidates[0][0]
                title = title_cache.setdefault(tid, self.get_topic_title(tid) or tid)
                out[gid] = (tid, title)
                continue
            best_tid = candidates[0][0]
            best_title = ""
            best_matches = -1
            best_subtype_rank = 99
            for tid, subtype_rank in candidates:
                title = title_cache.setdefault(tid, self.get_topic_title(tid) or tid)
                lower_title = title.lower()
                matches = sum(1 for tok in clean_tokens if tok in lower_title)
                if matches > best_matches or (matches == best_matches and subtype_rank < best_subtype_rank):
                    best_tid = tid
                    best_title = title
                    best_matches = matches
                    best_subtype_rank = subtype_rank
            out[gid] = (best_tid, best_title)
        return out

    def _execute_fts5_query(
        self,
        match_expr: str,
        *,
        include_media: bool = False,
        include_snippets: bool = True,
        limit: int = 25,
        kinds_override: Optional[str] = None,
        query_tokens: Optional[list[str]] = None,
    ) -> list[dict[str, Any]]:
        fts_conn = self.fts
        if not fts_conn or not match_expr:
            return []
        kinds = kinds_override or ("d.kind IN (1, 2, 3, 4)" if include_media else "d.kind IN (1, 2, 3)")
        snip_col = "snippet(clinref_fts, 2, '', '', '…', 18) AS snip" if include_snippets else "'' AS snip"
        sql = f"""
            SELECT
                d.kind,
                d.entity_id,
                d.section_id,
                d.topic_subtype,
                d.topic_title,
                d.heading,
                bm25(clinref_fts, 10.0, 6.0, 1.0) * (
                    CASE d.topic_subtype
                        WHEN 'medical_review' THEN 1.15
                        WHEN 'medical_society_guidelines' THEN 1.15
                        WHEN 'calc_professional' THEN 1.15
                        WHEN 'drug_general' THEN 1.10
                        WHEN 'graphic_table' THEN 1.10
                        WHEN 'drug_pediatric' THEN 1.05
                        WHEN 'medical_basics' THEN 0.90
                        WHEN 'medical_patient' THEN 0.85
                        ELSE 1.0
                    END
                ) AS weighted_score,
                {snip_col},
                bm25(clinref_fts, 10.0, 6.0, 1.0) AS raw_score
            FROM clinref_fts
            JOIN fts_docs d ON d.id = clinref_fts.rowid
            WHERE {kinds} AND clinref_fts MATCH ?
            ORDER BY weighted_score ASC
            LIMIT ?
        """
        try:
            rows = fts_conn.execute(sql, (match_expr, limit)).fetchall()
        except Exception:
            return []
        hits = [
            {
                "kind": int(r["kind"]),
                "entity_id": str(r["entity_id"]),
                "section_id": str(r["section_id"]) if r["section_id"] is not None else None,
                "topic_subtype": str(r["topic_subtype"]),
                "topic_title": str(r["topic_title"]),
                "heading": str(r["heading"]),
                "score": float(r["weighted_score"]),
                "raw_score": float(r["raw_score"]),
                "snippet": str(r["snip"] or "").strip(),
            }
            for r in rows
        ]
        gids = list(dict.fromkeys(h["entity_id"] for h in hits if h["kind"] in (2, 4)))
        parents = self._resolve_primary_parents_for_graphics(gids, query_tokens=query_tokens)
        for h in hits:
            if h["kind"] in (2, 4) and h["entity_id"] in parents:
                pid, ptitle = parents[h["entity_id"]]
                h["parent_topic_id"] = pid
                h["parent_topic_title"] = ptitle
        return hits

    def _search_fts_with_and_fallback(
        self,
        tokens: list[str],
        *,
        include_media: bool = False,
        include_snippets: bool = True,
        limit: int = 25,
        kinds_override: Optional[str] = None,
    ) -> tuple[list[dict[str, Any]], bool]:
        and_expr = self._build_fts5_match_query(tokens, use_or=False)
        if not and_expr:
            return [], False
        and_hits = self._execute_fts5_query(
            and_expr,
            include_media=include_media,
            include_snippets=include_snippets,
            limit=limit,
            kinds_override=kinds_override,
            query_tokens=tokens,
        )
        if len(and_hits) >= self._FTS_MIN_AND_HITS or len(tokens) <= 1:
            return and_hits, bool(and_hits)
        or_expr = self._build_fts5_match_query(tokens, use_or=True)
        if not or_expr or or_expr == and_expr:
            return and_hits, bool(and_hits)
        or_hits = self._execute_fts5_query(
            or_expr,
            include_media=include_media,
            include_snippets=include_snippets,
            limit=limit,
            kinds_override=kinds_override,
            query_tokens=tokens,
        )
        seen: set[tuple[int, str, str]] = set()
        merged: list[dict[str, Any]] = []
        for h in and_hits + or_hits:
            key = (h["kind"], h["entity_id"], h["section_id"] or "")
            if key not in seen:
                seen.add(key)
                merged.append(h)
            if len(merged) >= limit:
                break
        return merged, bool(and_hits)

    def _search_unidex_cascade(
        self,
        clean: str,
        rules: dict[str, Any],
        fixed_tokens: list[str],
        stopword_free: list[str],
        filler_free: list[str],
        limit: int,
    ) -> dict[str, Any]:
        # 1. Direct exact match (never perturb valid exact keys like "a1c")
        valid = self._search_unidex_valid(clean)
        if valid:
            return {
                "results": valid[:limit],
                "match_type": "exact",
                "effective_query": clean,
                "dropped_tokens": [],
            }

        # 2. Replac normalization cascade (misspellings M, stopwords S, fillers F, synonyms =)
        candidates: list[str] = []
        seen_cand: set[str] = {clean, ""}
        for cand in (
            " ".join(fixed_tokens),
            " ".join(stopword_free),
            " ".join(filler_free),
            rules["synonyms"].get(clean, ""),
            rules["synonyms"].get(" ".join(stopword_free), ""),
            " ".join(rules["synonyms"].get(t, t) for t in stopword_free),
        ):
            if cand not in seen_cand:
                seen_cand.add(cand)
                candidates.append(cand)

        for cand in candidates:
            valid = self._search_unidex_valid(cand)
            if valid:
                return {
                    "results": valid[:limit],
                    "match_type": "normalized",
                    "effective_query": cand,
                    "dropped_tokens": [],
                }

        # 3. Gap-tolerant multi-token matching BEFORE single-token anchor fallback
        tokens = filler_free or stopword_free
        if len(tokens) >= 2:
            weighted = self._rank_tokens_by_weight(tokens)
            sig_tokens = [t for t, _ in weighted if len(t) >= 2]

            all_tok_queries = list(dict.fromkeys(
                self._find_queries_containing_tokens(sig_tokens, include_hidden=False)
                + self._find_queries_containing_tokens(sig_tokens, include_hidden=True)
            ))
            for cq in all_tok_queries:
                valid = self._search_unidex_valid(cq)
                if valid:
                    dropped = [t for t in sig_tokens if t not in cq.lower()]
                    return {
                        "results": valid[:limit],
                        "match_type": "multi_token",
                        "effective_query": cq,
                        "dropped_tokens": dropped,
                    }

            if len(weighted) >= 3 and weighted[0][1] > 0:
                anchor = weighted[0][0]
                other_tokens = [t for t, _ in weighted[1:] if len(t) > 2]
                for other in other_tokens:
                    for cq in self._find_queries_containing_tokens([anchor, other], include_hidden=False):
                        valid = self._search_unidex_valid(cq)
                        if valid:
                            dropped = [t for t in sig_tokens if t not in cq.lower()]
                            return {
                                "results": valid[:limit],
                                "match_type": "multi_token",
                                "effective_query": cq,
                                "dropped_tokens": dropped,
                            }

            title_hits = self._filter_existing_topic_assets(self._find_topics_by_title_tokens(sig_tokens))
            if title_hits:
                return {
                    "results": title_hits[:limit],
                    "match_type": "multi_token",
                    "effective_query": " ".join(sig_tokens),
                    "dropped_tokens": [],
                }

        # 4. Single-token clinical-weight anchor fallback (explicitly surfaces dropped_tokens)
        if tokens:
            weighted = self._rank_tokens_by_weight(tokens)
            if weighted and weighted[0][1] > 0:
                anchor = weighted[0][0]
                dropped = [t for t, _ in weighted[1:] if len(t) >= 2 and t != anchor]
                for cq in self._find_queries_by_anchor(anchor):
                    valid = self._search_unidex_valid(cq)
                    if valid:
                        return {
                            "results": valid[:limit],
                            "match_type": "anchor_fallback",
                            "effective_query": cq,
                            "dropped_tokens": dropped,
                        }

        return {"results": [], "match_type": "empty", "effective_query": clean, "dropped_tokens": []}

    def search_topics_detailed(self, query: str, limit: int = 10) -> dict[str, Any]:
        """Search topics via unidex + optional adaptive FTS5 section/table enrichment."""
        clean = query.strip().lower()
        if not clean:
            return {
                "results": [],
                "match_type": "empty",
                "effective_query": "",
                "dropped_tokens": [],
                "matched_sections": [],
                "matched_tables": [],
            }

        with self._lock:
            rules = self._get_replac_rules()
            raw_tokens = [w for w in clean.replace("-", " ").split() if w]
            fixed_tokens = [rules["misspellings"].get(t, t) for t in raw_tokens]
            stopword_free = [t for t in fixed_tokens if t not in rules["stopwords"]]
            filler_free = [t for t in stopword_free if t not in rules["fillers"]]
            sig_fts_tokens = list(dict.fromkeys(filler_free or stopword_free))

            unidex_out = self._search_unidex_cascade(
                clean, rules, fixed_tokens, stopword_free, filler_free, limit=limit
            )
            unidex_out.setdefault("matched_sections", [])
            unidex_out.setdefault("matched_tables", [])

            if not self._should_trigger_fts(unidex_out["match_type"], sig_fts_tokens):
                return unidex_out

            fts_hits, matched_all = self._search_fts_with_and_fallback(
                sig_fts_tokens, include_media=False, include_snippets=True, limit=25
            )
            base_tables = [h for h in fts_hits if h["kind"] == 2]
            if len(base_tables) < 2:
                extra_tables, _ = self._search_fts_with_and_fallback(
                    sig_fts_tokens,
                    include_media=False,
                    include_snippets=True,
                    limit=4,
                    kinds_override="d.kind = 2",
                )
                seen_tbl_ids = {h["entity_id"] for h in base_tables}
                table_hits = base_tables + [h for h in extra_tables if h["entity_id"] not in seen_tbl_ids]
            else:
                table_hits = base_tables

            if not fts_hits and not table_hits:
                return unidex_out

            # Extract valid topic rows from FTS hits
            cand_topics: dict[str, dict] = {}
            for h in fts_hits + table_hits:
                if h["kind"] in (1, 3):
                    tid = h["entity_id"]
                    if tid not in cand_topics:
                        cand_topics[tid] = {"id": tid, "title": h["topic_title"], "url": f"Topic-{tid}"}
                elif h["kind"] == 2 and h.get("parent_topic_id"):
                    pid = h["parent_topic_id"]
                    if pid not in cand_topics:
                        ptitle = h.get("parent_topic_title") or self.get_topic_title(pid) or pid
                        cand_topics[pid] = {"id": pid, "title": ptitle, "url": f"Topic-{pid}"}
            fts_topic_rows = self._filter_existing_topic_assets(list(cand_topics.values()))

            primary_rows = list(unidex_out["results"])
            should_interleave = matched_all and (
                bool(unidex_out["dropped_tokens"])
                or unidex_out["match_type"] == "anchor_fallback"
                or len(primary_rows) >= 8
            )
            if should_interleave:
                ordered_source = primary_rows[:2] + fts_topic_rows[:2] + primary_rows[2:] + fts_topic_rows[2:]
            else:
                ordered_source = primary_rows + fts_topic_rows

            seen_ids: set[str] = set()
            merged_rows: list[dict] = []
            for r in ordered_source:
                rid = str(r.get("id") or "")
                if rid and rid not in seen_ids:
                    seen_ids.add(rid)
                    merged_rows.append(r)

            section_cands: list[dict[str, Any]] = []
            seen_secs: set[tuple[str, str]] = set()
            for h in fts_hits:
                if h["kind"] == 1 and h.get("section_id"):
                    key = (h["entity_id"], h["section_id"])
                    if key not in seen_secs:
                        seen_secs.add(key)
                        section_cands.append(h)

            top_raw = min(section_cands, key=lambda item: item.get("raw_score", item["score"])) if section_cands else None
            selected_secs = section_cands[:7]
            if top_raw is not None and not any(
                s["entity_id"] == top_raw["entity_id"] and s["section_id"] == top_raw["section_id"]
                for s in selected_secs
            ):
                selected_secs.append(top_raw)
            matched_sections = [
                {
                    "topicId": h["entity_id"],
                    "topicTitle": h["topic_title"],
                    "sectionId": h["section_id"],
                    "heading": h["heading"],
                    "snippet": h["snippet"],
                }
                for h in selected_secs[:8]
            ]

            matched_tables: list[dict[str, Optional[str]]] = []
            seen_tbls: set[str] = set()
            for h in table_hits:
                if h["entity_id"] not in seen_tbls:
                    seen_tbls.add(h["entity_id"])
                    matched_tables.append({
                        "graphicId": h["entity_id"],
                        "title": h["topic_title"],
                        "parentTopicId": h.get("parent_topic_id"),
                        "parentTopicTitle": h.get("parent_topic_title"),
                        "snippet": h["snippet"],
                    })
                    if len(matched_tables) >= 4:
                        break

            final_match = unidex_out["match_type"]
            if final_match == "empty" and merged_rows:
                final_match = "fts_hybrid"

            return {
                "results": merged_rows[:limit],
                "match_type": final_match,
                "effective_query": unidex_out["effective_query"] or clean,
                "dropped_tokens": unidex_out["dropped_tokens"],
                "matched_sections": matched_sections,
                "matched_tables": matched_tables,
            }

    def _search_unidex(self, query: str) -> list[dict]:
        """Search unidex.en.sqlite for exact query → topic hits."""
        try:
            row = self.unidex.execute(
                "SELECT x.topic_hits FROM query q, query_topic x "
                "WHERE q.disp = ? AND x.nqid = q.nqid AND x.pref = 'X'",
                (query,),
            ).fetchone()

            if not row or not row["topic_hits"]:
                return []

            # Parse binary blob (matches Kotlin parseHitsBlob)
            hits_blob = row["topic_hits"]
            hex_string = hits_blob.hex()
            topic_ids = []

            i = 4  # Skip first 4 bytes (header)
            while i < len(hex_string):
                chunk = hex_string[i : i + 8]
                if len(chunk) < 8:
                    break
                topic_id = int(chunk, 16)
                if topic_id > 0:
                    topic_ids.append(str(topic_id))
                i += 8

            if not topic_ids:
                return []

            # Fetch titles for topic IDs using fast indexed batch lookup from unidex
            results = []
            selected_ids = topic_ids[:20]
            placeholders = ",".join("?" for _ in selected_ids)
            title_map = {}
            try:
                rows = self.unidex.execute(
                    f"SELECT topic_id, title FROM topic WHERE topic_id IN ({placeholders})",
                    selected_ids,
                ).fetchall()
                title_map = {str(r["topic_id"]): r["title"] for r in rows if r["title"]}
            except Exception:
                pass

            for tid in selected_ids:
                title = title_map.get(tid) or self.get_topic_title(tid) or ""
                results.append({"id": tid, "title": title, "url": f"Topic-{tid}"})

            return results

        except Exception:
            return []

    # ── Suggestions ────────────────────────────────────────────────────

    @property
    def unidex(self) -> sqlite3.Connection:
        return self._get_conn("_unidex_conn", "unidex.en.sqlite")

    def get_suggestions(self, query: str, limit: int = 30) -> list[str]:
        """Get search query suggestions from unidex."""
        clean = query.strip().lower()
        if not clean:
            return []

        with self._lock:
            # 1. Try the full query first
            results = self._query_suggestions(clean, limit)
            if results:
                return results

            # 2. Misspelling correction + gap-tolerant multi-token suggestions
            rules = self._get_replac_rules()
            raw_tokens = [w for w in clean.replace("-", " ").split() if w]
            fixed_tokens = [rules["misspellings"].get(t, t) for t in raw_tokens]
            fixed_clean = " ".join(fixed_tokens)
            if fixed_clean and fixed_clean != clean:
                results = self._query_suggestions(fixed_clean, limit)
                if results:
                    return results

            tokens = [w for w in fixed_tokens if w and w not in rules["stopwords"]]
            if len(tokens) >= 2:
                multi_sugg = self._find_queries_containing_tokens(tokens[:3], include_hidden=False)
                if multi_sugg:
                    return multi_sugg[:limit]

            if tokens:
                weighted = self._rank_tokens_by_weight(tokens)
                for token, weight in weighted:
                    if weight > 0:
                        results = self._query_suggestions(token, limit)
                        if results:
                            return results

            # 3. Try progressively shorter word prefixes
            words = fixed_tokens
            for i in range(len(words) - 1, 0, -1):
                prefix = " ".join(words[:i])
                results = self._query_suggestions(prefix, limit)
                if results:
                    return results

            return []

    def _query_suggestions(self, prefix: str, limit: int) -> list[str]:
        """Query unidex for suggestions matching a prefix."""
        p_len = len(prefix)
        if p_len == 0:
            return []

        try:
            if p_len == 1:
                rows = self.unidex.execute(
                    "SELECT disp, weight FROM query WHERE d1 = ? AND hide IS NULL ORDER BY weight DESC, disp ASC LIMIT ?",
                    (prefix, limit),
                ).fetchall()
            elif p_len == 2:
                rows = self.unidex.execute(
                    "SELECT disp, weight FROM query WHERE d2 = ? AND hide IS NULL ORDER BY weight DESC, disp ASC LIMIT ?",
                    (prefix, limit),
                ).fetchall()
            elif p_len == 3:
                rows = self.unidex.execute(
                    "SELECT disp, weight FROM query WHERE d3 = ? AND hide IS NULL ORDER BY weight DESC, disp ASC LIMIT ?",
                    (prefix, limit),
                ).fetchall()
            else:
                rows = self.unidex.execute(
                    "SELECT disp, weight FROM query WHERE disp LIKE ? AND hide IS NULL ORDER BY weight DESC, disp ASC LIMIT ?",
                    (f"{prefix}%", limit),
                ).fetchall()

            return list(dict.fromkeys(r["disp"] for r in rows if r["disp"]))
        except Exception:
            return []



    # ── Topic Assets ────────────────────────────────────────────────────

    @staticmethod
    def _extract_numeric_id(topic_id: str) -> Optional[str]:
        if topic_id is None:
            return None
        s = str(topic_id).strip()
        m = re.fullmatch(r'(?:topic-)?(\d+)', s, re.IGNORECASE)
        if not m:
            return None
        return m.group(1)

    def has_topic_asset(self, topic_id: str) -> bool:
        """Check if a topic exists in utdasset.sqlite."""
        if not topic_id:
            return False
        num_id = self._extract_numeric_id(topic_id)
        if num_id is None:
            return False
        with self._lock:
            row = self.asset.execute(
                "SELECT 1 FROM topic_asset WHERE id = ? LIMIT 1", (num_id,)
            ).fetchone()
            return row is not None

    @staticmethod
    def get_topic_type(asset: dict) -> str:
        """The payload's own `topicInfo.type`: 'calc', 'drug', 'medical', or 'narrative'.

        Falls back to content shape only when the payload omits it.
        """
        topic_info = asset.get("topicInfo") or {}
        declared = topic_info.get("type")
        if isinstance(declared, str) and declared:
            return declared
        return "calc" if not asset.get("outlineHtml") else "medical"

    def get_topic_overview_data(self, topic_id: str) -> Optional[dict]:
        """Load topic asset, outline, body, and canonical title in a single pass.

        Returns dict containing:
        - topic_id: canonical numeric ID string
        - title: topic title
        - topic_type: 'calc' or 'article'
        - asset: decompressed asset dict (with bodyHtml, outlineHtml, etc.)
        Or None if the topic does not exist.
        """
        if not topic_id:
            return None
        num_id = self._extract_numeric_id(topic_id)
        if num_id is None:
            return None
        with self._lock:
            asset = self.get_topic_asset(num_id)
            if not asset or not isinstance(asset, dict):
                return None
            title = self.get_topic_title(num_id) or num_id
            t_type = self.get_topic_type(asset)
            return {
                "topic_id": num_id,
                "title": title,
                "topic_type": t_type,
                "asset": asset,
            }

    def get_topic_asset(self, topic_id: str) -> Optional[dict]:
        """Load and decompress a topic asset from utdasset.sqlite.

        Returns dict with keys: topicInfo, bodyHtml, outlineHtml, etc.
        """
        if not topic_id:
            return None
        num_id = self._extract_numeric_id(topic_id)
        if num_id is None:
            return None
        with self._lock:
            row = self.asset.execute(
                "SELECT payload FROM topic_asset WHERE id = ?", (num_id,)
            ).fetchone()
            if not row or not row["payload"]:
                return None
            try:
                try:
                    decompressed = self._decompressor.decompress(row["payload"])
                except Exception:
                    decompressed = self._decompressor.decompressobj().decompress(row["payload"])
                data = json.loads(decompressed)
                if data and "whatsNewInfo" in data and "bodyHtml" in data:
                    data["bodyHtml"] = inject_whats_new_html(data["bodyHtml"], data.get("whatsNewInfo"))
                return data
            except (zstandard.ZstdError, json.JSONDecodeError):
                return None

    def get_graphic_asset(self, graphic_id: str) -> Optional[dict]:
        """Load and decompress a graphic asset."""
        if not graphic_id:
            return None
        clean_id = str(graphic_id).strip()
        raw_id = re.sub(r"(?i)^graphic-", "", clean_id)
        with self._lock:
            row = self.asset.execute(
                "SELECT payload FROM graphic_asset WHERE id = ?", (raw_id,)
            ).fetchone()
            if not row or not row["payload"]:
                return None
            try:
                try:
                    decompressed = self._decompressor.decompress(row["payload"])
                except Exception:
                    decompressed = self._decompressor.decompressobj().decompress(row["payload"])
                return json.loads(decompressed)
            except (zstandard.ZstdError, json.JSONDecodeError):
                return None

    def get_topic_title(self, topic_id: str) -> Optional[str]:
        """Get English title for a topic ID: indexed unidex lookup -> utdasset ground truth."""
        if not topic_id:
            return None
        num_id = self._extract_numeric_id(topic_id)
        if num_id is None:
            return None

        with self._lock:
            # 1. Try unidex.en.sqlite (fast indexed primary-key lookup)
            try:
                row = self.unidex.execute(
                    "SELECT title FROM topic WHERE topic_id = ? LIMIT 1", (num_id,)
                ).fetchone()
                if row and row["title"]:
                    return clean_html_text(row["title"])
            except Exception:
                pass

            # 2. Authoritative ground truth: try utdasset.sqlite (payload decompression)
            try:
                asset = self.get_topic_asset(num_id)
                if asset:
                    info = asset.get("topicInfo", {})
                    for t in info.get("translatedTopicInfos", []):
                        if t.get("languageCode") == "en-US" and t.get("title"):
                            return clean_html_text(t.get("title"))
                    if info.get("title"):
                        return clean_html_text(info.get("title"))
            except Exception:
                pass

            return None

    def get_topic_outline(self, topic_id: str) -> Optional[str]:
        """Get raw outlineHtml for a topic."""
        asset = self.get_topic_asset(topic_id)
        return asset.get("outlineHtml") if asset else None

    def get_topic_body(self, topic_id: str) -> Optional[str]:
        """Get raw bodyHtml for a topic."""
        asset = self.get_topic_asset(topic_id)
        return asset.get("bodyHtml") if asset else None

    def get_topic_graphics(self, topic_id: str) -> list[dict]:
        """Get related graphics metadata for a topic."""
        asset = self.get_topic_asset(topic_id)
        if not asset:
            return []
        return asset.get("relatedGraphics", [])

    def get_topic_related_topics(self, topic_id: str) -> list[dict]:
        """Get related topic IDs/titles for a topic."""
        asset = self.get_topic_asset(topic_id)
        if not asset:
            return []
        return asset.get("relatedTopics", [])
