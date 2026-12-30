"""Database layer for ClinRef Python prototype.

Connects to the same SQLite databases used by the Android app:
- utdtoc.db: Table of contents + TOCMap
- utdasset.sqlite: Compressed topic/graphic assets (bodyHtml, outlineHtml)
- unidex.en.sqlite: Curated clinical search index & titles
"""

from collections import OrderedDict
import json
import re
import sqlite3
import threading
from pathlib import Path
from typing import Any, Optional

import zstandard

# Default paths — override via environment or constructor
from clinref.paths import PROJECT_ROOT

_DB_DIR = PROJECT_ROOT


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


# Lexidrug appendix tables filtered as boilerplate across ClinRef
BOILERPLATE_GRAPHIC_IDS = frozenset({"57469", "116421"})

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
            if not path.exists() or path.stat().st_size == 0:
                return None
            conn = sqlite3.connect(str(path), check_same_thread=False)
            conn.row_factory = sqlite3.Row
            self._fts_conn = conn
            return conn

    def has_fts_db(self) -> bool:
        path = self.db_dir / "clinref_fts5.db"
        return path.exists() and path.stat().st_size > 0

    # ── Search ──────────────────────────────────────────────────────────

    def _get_replac_rules(self) -> dict[str, Any]:
        if not hasattr(self, "_replac_cache"):
            stopwords: set[str] = set()
            misspellings: dict[str, str] = {}
            misspelling_phrases: dict[str, str] = {}
            max_m_words = 1
            synonyms: dict[str, str] = {}
            synonym_phrases: dict[str, str] = {}
            max_s_words = 1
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
                        norm_toks = [w for w in inword.replace("-", " ").split() if w]
                        if len(norm_toks) > 1:
                            misspelling_phrases[" ".join(norm_toks)] = repl
                            max_m_words = max(max_m_words, len(norm_toks))
                        else:
                            misspellings[inword] = repl
                    elif rtype == "=" and repl:
                        norm_toks = [w for w in inword.replace("-", " ").split() if w]
                        if len(norm_toks) > 1:
                            norm_key = " ".join(norm_toks)
                            synonym_phrases[norm_key] = repl
                            if inword != norm_key:
                                synonym_phrases[inword] = repl
                            max_s_words = max(max_s_words, len(norm_toks))
                        else:
                            synonyms[inword] = repl
            except Exception:
                pass
            self._replac_cache = {
                "stopwords": stopwords,
                "misspellings": misspellings,
                "misspelling_phrases": misspelling_phrases,
                "max_misspelling_words": max_m_words,
                "synonyms": synonyms,
                "synonym_phrases": synonym_phrases,
                "max_synonym_words": max_s_words,
                "fillers": fillers,
            }
        return self._replac_cache

    @staticmethod
    def _apply_replac_dict(
        tokens: list[str],
        single_map: dict[str, str],
        phrase_map: dict[str, str],
        max_phrase_words: int,
    ) -> list[str]:
        if not tokens or (not single_map and not phrase_map):
            return list(tokens)
        out: list[str] = []
        i = 0
        n_toks = len(tokens)
        while i < n_toks:
            matched = False
            max_len = min(max_phrase_words, n_toks - i)
            if max_len >= 2 and phrase_map:
                for span in range(max_len, 1, -1):
                    key = " ".join(tokens[i : i + span])
                    repl = phrase_map.get(key)
                    if repl:
                        out.extend(w for w in repl.replace("-", " ").split() if w)
                        i += span
                        matched = True
                        break
            if not matched:
                tok = tokens[i]
                repl = single_map.get(tok)
                if repl:
                    out.extend(w for w in repl.replace("-", " ").split() if w)
                else:
                    out.append(tok)
                i += 1
        return out

    def _normalize_query_tokens(
        self,
        clean_text: str,
        rules: dict[str, Any],
        *,
        split_non_alnum: bool = False,
    ) -> tuple[list[str], list[str], list[str], list[str]]:
        raw = (
            [w for w in re.split(r"[^a-z0-9]+", clean_text) if w]
            if split_non_alnum
            else [w for w in clean_text.replace("-", " ").split() if w]
        )
        fixed = self._apply_replac_dict(
            raw,
            rules["misspellings"],
            rules["misspelling_phrases"],
            rules["max_misspelling_words"],
        )
        stop_free = [t for t in fixed if t not in rules["stopwords"]]
        filler_free = [t for t in stop_free if t not in rules["fillers"]]
        sig = list(dict.fromkeys(filler_free or stop_free))
        return fixed, stop_free, filler_free, sig

    @staticmethod
    def _slice_limit(items: list[Any], limit: Optional[int]) -> list[Any]:
        return items[:limit] if limit is not None else items

    def _rank_tokens_by_weight(self, tokens: list[str]) -> list[tuple[str, int]]:
        unique = list(dict.fromkeys(tokens))
        if not unique:
            return []
        weight_map: dict[str, int] = {}
        try:
            for i in range(0, len(unique), 200):
                chunk = unique[i : i + 200]
                placeholders = ",".join("?" for _ in chunk)
                rows = self.unidex.execute(
                    f"SELECT disp, max(weight) FROM query WHERE disp IN ({placeholders}) GROUP BY disp",
                    chunk,
                ).fetchall()
                for r in rows:
                    if r[0] is not None and r[1] is not None:
                        weight_map[str(r[0]).lower()] = int(r[1])
        except Exception:
            pass
        return sorted(((t, weight_map.get(t.lower(), 0)) for t in unique), key=lambda x: x[1], reverse=True)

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
                f"ORDER BY hide IS NULL DESC, weight DESC, disp ASC LIMIT {self._UNIDEX_MULTI_TOKEN_QUERY_LIMIT}",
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
                f"SELECT topic_id, title FROM topic WHERE {like_clauses} LIMIT {self._UNIDEX_TITLE_FALLBACK_LIMIT}",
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
        safe_anchor = self._sanitize_like_token(anchor).lower()
        if not safe_anchor:
            return []
        try:
            a_len = len(safe_anchor)
            if a_len == 1:
                sql = f"SELECT disp FROM query WHERE d1 = ? AND hide IS NULL ORDER BY weight DESC LIMIT {self._UNIDEX_ANCHOR_QUERY_LIMIT}"
                params: tuple[Any, ...] = (safe_anchor,)
            elif a_len == 2:
                sql = f"SELECT disp FROM query WHERE d2 = ? AND hide IS NULL ORDER BY weight DESC LIMIT {self._UNIDEX_ANCHOR_QUERY_LIMIT}"
                params = (safe_anchor,)
            else:
                sql = f"SELECT disp FROM query WHERE d3 = ? AND disp LIKE ? AND hide IS NULL ORDER BY weight DESC LIMIT {self._UNIDEX_ANCHOR_QUERY_LIMIT}"
                params = (safe_anchor[:3], f"{safe_anchor}%")
            rows = self.unidex.execute(sql, params).fetchall()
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

    _FTS_MIN_AND_HITS = 5
    _DEFAULT_SUGGESTIONS_LIMIT = 30
    _FTS_HYBRID_POOL_LIMIT = 25
    _FTS_EXTRA_TABLES_LIMIT = 4
    _FTS_MAX_SECTION_HITS = 8
    _FTS_INTERLEAVE_MIN_UNIDEX_RESULTS = 8
    _FTS_MAX_TABLE_HITS = 4
    _FTS_TOPIC_SCOPED_DEFAULT_LIMIT = 8
    _FTS_TOPIC_SCOPED_CANDIDATE_POOL = 24
    _FTS_MAX_TERMS = 8
    _FTS_TOPIC_SCOPED_MAX_TERMS = 6
    _UNIDEX_MULTI_TOKEN_QUERY_LIMIT = 8
    _UNIDEX_TITLE_FALLBACK_LIMIT = 20
    _UNIDEX_ANCHOR_QUERY_LIMIT = 5
    _UNIDEX_MAX_BLOB_HITS = 50
    _DEFAULT_ENGL_EXPANSION_LIMIT = 3

    def search_topics(self, query: str, limit: Optional[int] = None) -> list[dict]:
        """Search topics using unidex with replac normalization, gap-tolerant multi-token, and weight anchoring."""
        return self.search_topics_detailed(query, limit=limit)["results"]

    @classmethod
    def _build_fts5_match_query(cls, tokens: list[str], use_or: bool = False) -> str:
        clean_terms: list[str] = []
        seen: set[str] = set()
        for raw in tokens:
            for part in re.split(r"[^a-z0-9]+", raw.lower()):
                if (len(part) >= 2 or (len(part) == 1 and part.isdigit())) and part not in seen:
                    seen.add(part)
                    clean_terms.append(part)
                if len(clean_terms) >= cls._FTS_MAX_TERMS:
                    break
            if len(clean_terms) >= cls._FTS_MAX_TERMS:
                break
        if not clean_terms:
            return ""
        joiner = " OR " if use_or else " AND "
        return joiner.join(f'"{t}"' for t in clean_terms)

    def _should_trigger_fts(self, match_type: str, tokens: list[str]) -> bool:
        if not self.has_fts_db() or not tokens:
            return False
        return match_type in ("empty", "anchor_fallback") or len(tokens) >= 2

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
        if not fts_conn or not match_expr or limit <= 0:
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
            h["from_and_query"] = True
            if h["kind"] in (2, 4) and h["entity_id"] in parents:
                pid, ptitle = parents[h["entity_id"]]
                h["parent_topic_id"] = pid
                h["parent_topic_title"] = ptitle
        return hits

    def _lookup_unidex_engl_strings(
        self,
        term: str,
        *,
        max_term_len: int = 40,
        limit: int = _DEFAULT_ENGL_EXPANSION_LIMIT,
    ) -> list[str]:
        clean = term.strip().lower()
        if len(clean) < 2 or len(clean) > max_term_len or limit <= 0:
            return []
        try:
            rows = self.unidex.execute(
                """
                SELECT lower(engl) AS e, max(weight) AS mw
                FROM query
                WHERE engl IS NOT NULL
                  AND length(engl) <= 60
                  AND lower(engl) != ?
                  AND (disp = ? OR (disp >= ? AND disp < ?))
                GROUP BY e
                ORDER BY mw DESC
                LIMIT ?
                """,
                (clean, clean, f"{clean} (", f"{clean} )", limit),
            ).fetchall()
            return [str(r[0]).strip() for r in rows if r[0] and str(r[0]).strip()]
        except Exception:
            return []

    def _lookup_unidex_engl_expansions(self, token: str) -> list[list[str]]:
        if len(token) < 2 or len(token) > 10:
            return []
        out: list[list[str]] = []
        for engl in self._lookup_unidex_engl_strings(token, max_term_len=10, limit=4):
            words = [w for w in re.split(r"[^a-z0-9]+", engl) if len(w) >= 2]
            if words:
                out.append(words)
        return out

    def _expanded_token_alternatives(
        self,
        token: str,
        rules: dict[str, Any],
        cache: dict[str, list[list[str]]],
    ) -> list[list[str]]:
        clean = token.lower().strip()
        if clean in cache:
            return cache[clean]
        alts: list[list[str]] = [[clean]]
        syn = rules.get("synonyms", {}).get(clean)
        if syn:
            syn_words = [w for w in re.split(r"[^a-z0-9]+", syn.lower()) if len(w) >= 2]
            if syn_words and syn_words not in alts:
                alts.append(syn_words)
        for phrase in self._lookup_unidex_engl_expansions(clean):
            if phrase not in alts:
                alts.append(phrase)
        cache[clean] = alts
        return alts

    def _build_topic_scoped_match_expr(
        self,
        tokens: list[str],
        rules: dict[str, Any],
        expansion_cache: dict[str, list[list[str]]],
        *,
        use_or: bool,
        max_terms: int = 6,
    ) -> str:
        clean_terms: list[str] = []
        seen: set[str] = set()
        for raw in tokens:
            for part in re.split(r"[^a-z0-9]+", raw.lower()):
                if (len(part) >= 2 or (len(part) == 1 and part.isdigit())) and part not in seen:
                    seen.add(part)
                    clean_terms.append(part)
                if len(clean_terms) >= max_terms:
                    break
            if len(clean_terms) >= max_terms:
                break
        if not clean_terms:
            return ""
        clauses: list[str] = []
        for term in clean_terms:
            alts = self._expanded_token_alternatives(term, rules, expansion_cache)
            if len(alts) == 1:
                clauses.append(f'"{alts[0][0]}"')
            else:
                rendered = [
                    f'"{words[0]}"' if len(words) == 1 else "(" + " AND ".join(f'"{w}"' for w in words) + ")"
                    for words in alts
                ]
                clauses.append("(" + " OR ".join(rendered) + ")")
        joiner = " OR " if use_or else " AND "
        return joiner.join(clauses)

    def _query_topic_scoped_sections(
        self,
        fts_conn: sqlite3.Connection,
        topic_id: str,
        match_expr: str,
        limit: int,
    ) -> list[dict[str, Any]]:
        if limit <= 0:
            return []
        sql = """
            SELECT
                d.section_id,
                d.topic_title,
                d.heading,
                snippet(clinref_fts, 2, '', '', '…', 18) AS snip,
                d.body,
                bm25(clinref_fts, 0.0, 4.0, 3.0) AS score
            FROM clinref_fts
            JOIN fts_docs d ON d.id = clinref_fts.rowid
            WHERE d.kind = 1
              AND d.entity_id = ?
              AND d.section_id IS NOT NULL
              AND clinref_fts MATCH ?
            ORDER BY score ASC
            LIMIT ?
        """
        try:
            rows = fts_conn.execute(sql, (topic_id, match_expr, limit)).fetchall()
        except Exception:
            return []
        return [
            {
                "hint": {
                    "topicId": topic_id,
                    "topicTitle": str(r["topic_title"] or ""),
                    "sectionId": str(r["section_id"]),
                    "heading": str(r["heading"] or ""),
                    "snippet": str(r["snip"] or "").strip(),
                },
                "body": str(r["body"] or ""),
                "score": float(r["score"]),
            }
            for r in rows
        ]

    _STEM_SUFFIXES = (
        "ations", "ation", "ments", "ment", "ings", "ing", "ness",
        "ities", "ity", "ies", "ied", "ers", "er", "es", "ed", "ly", "e", "s",
    )

    @classmethod
    def _stem_word(cls, word: str) -> str:
        if len(word) <= 3:
            return word
        for suf in cls._STEM_SUFFIXES:
            if word.endswith(suf) and len(word) - len(suf) >= 3:
                return word[: -len(suf)]
        return word

    @classmethod
    def _token_matches_haystack(cls, word: str, hay_tokens: set[str], hay_stems: set[str]) -> bool:
        if word in hay_tokens:
            return True
        w_stem = cls._stem_word(word)
        if w_stem in hay_stems:
            return True
        if len(w_stem) >= 7:
            prefix = w_stem[: min(6, len(w_stem))]
            if any(ht.startswith(prefix) and abs(len(ht) - len(w_stem)) <= 4 for ht in hay_tokens):
                return True
        return False

    def search_topic_sections_fts(
        self,
        topic_id: str,
        question: str,
        *,
        search_query: str = "",
        limit: int = _FTS_TOPIC_SCOPED_DEFAULT_LIMIT,
    ) -> list[dict[str, str]]:
        """Topic-scoped two-tier FTS5 section search (`d.kind = 1 AND d.entity_id = ?`)."""
        fts_conn = self.fts
        if not fts_conn or limit <= 0:
            return []
        num_id = self._extract_numeric_id(str(topic_id))
        clean_tid = str(num_id) if num_id is not None else str(topic_id).strip()
        if not clean_tid:
            return []

        with self._lock:
            rules = self._get_replac_rules()
            expansion_cache: dict[str, list[list[str]]] = {}
            results: list[dict[str, str]] = []
            seen_sids: set[str] = set()

            def _append_hits(items: list[dict[str, str]]) -> None:
                for it in items:
                    sid = it.get("sectionId") or ""
                    if sid and sid not in seen_sids:
                        seen_sids.add(sid)
                        results.append(it)
                        if len(results) >= limit:
                            break

            clean_search = (search_query or "").strip().lower()
            tier1_hints: list[dict[str, str]] = []
            if clean_search:
                _, _, _, sig_s = self._normalize_query_tokens(clean_search, rules)
                and_expr = self._build_topic_scoped_match_expr(
                    sig_s, rules, expansion_cache, use_or=False, max_terms=self._FTS_TOPIC_SCOPED_MAX_TERMS
                )
                if and_expr:
                    tier1_hints = [x["hint"] for x in self._query_topic_scoped_sections(fts_conn, clean_tid, and_expr, limit)]

            clean_q = (question or "").strip().lower()
            if not clean_q:
                _append_hits(tier1_hints)
                return results

            _, _, _, sig_q_raw = self._normalize_query_tokens(clean_q, rules, split_non_alnum=True)
            sig_q = [part for part in sig_q_raw if len(part) >= 2 and not part.isdigit()]
            weighted_pairs = self._rank_tokens_by_weight(sig_q)
            scored_q = [
                (
                    tok,
                    w + 1
                    if (
                        w > 0
                        or tok in rules["synonyms"]
                        or len(self._expanded_token_alternatives(tok, rules, expansion_cache)) > 1
                    )
                    else 0,
                    len(tok),
                )
                for tok, w in weighted_pairs
            ]
            scored_q.sort(key=lambda item: (item[1], item[2]), reverse=True)
            top_tokens = [tok for tok, _, _ in scored_q[: self._FTS_TOPIC_SCOPED_MAX_TERMS]]
            if top_tokens:
                or_expr = self._build_topic_scoped_match_expr(
                    top_tokens, rules, expansion_cache, use_or=True, max_terms=self._FTS_TOPIC_SCOPED_MAX_TERMS
                )
                if or_expr:
                    tier1_sids = {h.get("sectionId") for h in tier1_hints if h.get("sectionId")}
                    min_overlap = min(2, len(top_tokens))
                    term_groups = [self._expanded_token_alternatives(tok, rules, expansion_cache) for tok in top_tokens]
                    cands = self._query_topic_scoped_sections(
                        fts_conn, clean_tid, or_expr, self._FTS_TOPIC_SCOPED_CANDIDATE_POOL
                    )
                    verified: list[tuple[dict[str, str], int, float]] = []
                    for cand in cands:
                        hay = f"{cand['hint']['heading']} {cand['body']}".lower()
                        hay_tokens = {w for w in re.split(r"[^a-z0-9]+", hay) if w}
                        hay_stems = {self._stem_word(ht) for ht in hay_tokens}
                        overlap = sum(
                            1
                            for alts in term_groups
                            if any(all(self._token_matches_haystack(word, hay_tokens, hay_stems) for word in phrase) for phrase in alts)
                        )
                        if overlap >= min_overlap:
                            in_tier1 = 1 if cand["hint"].get("sectionId") in tier1_sids else 0
                            verified.append((cand["hint"], (overlap * 2) + in_tier1, cand["score"]))
                    verified.sort(key=lambda x: (-x[1], x[2]))
                    _append_hits([x[0] for x in verified])

            if len(results) < limit and tier1_hints:
                _append_hits(tier1_hints)

            return results

    def _search_fts_with_and_fallback(
        self,
        tokens: list[str],
        *,
        include_media: bool = False,
        include_snippets: bool = True,
        limit: int = _FTS_HYBRID_POOL_LIMIT,
        kinds_override: Optional[str] = None,
    ) -> tuple[list[dict[str, Any]], bool]:
        if limit <= 0:
            return [], False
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
        for h in or_hits:
            h["from_and_query"] = False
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
        limit: Optional[int],
    ) -> dict[str, Any]:
        # 1. Direct exact match (never perturb valid exact keys like "a1c")
        valid = self._search_unidex_valid(clean)
        if valid:
            return {
                "results": self._slice_limit(valid, limit),
                "match_type": "exact",
                "effective_query": clean,
                "dropped_tokens": [],
            }

        # 2. Replac normalization cascade (misspellings M incl. multi-word, S, F, =, and query.engl)
        candidates: list[str] = []
        seen_cand: set[str] = {clean, ""}
        stopword_str = " ".join(stopword_free)
        syn_tokens = self._apply_replac_dict(
            stopword_free,
            rules["synonyms"],
            rules["synonym_phrases"],
            rules["max_synonym_words"],
        )
        filler_syn_tokens = self._apply_replac_dict(
            filler_free,
            rules["synonyms"],
            rules["synonym_phrases"],
            rules["max_synonym_words"],
        )
        raw_cands: list[str] = [
            " ".join(fixed_tokens),
            stopword_str,
            " ".join(filler_free),
            rules["synonyms"].get(clean) or rules["synonym_phrases"].get(clean, ""),
            rules["synonyms"].get(stopword_str) or rules["synonym_phrases"].get(stopword_str, ""),
            " ".join(syn_tokens),
            " ".join(filler_syn_tokens),
            *self._lookup_unidex_engl_strings(clean, limit=2),
        ]
        if stopword_str and stopword_str != clean:
            raw_cands.extend(self._lookup_unidex_engl_strings(stopword_str, limit=2))

        base_engl_tokens = filler_free or stopword_free
        engl_sub_token_lists: list[list[str]] = []
        if len(base_engl_tokens) >= 2:
            for idx, tok in enumerate(base_engl_tokens[:4]):
                for engl in self._lookup_unidex_engl_strings(tok, max_term_len=16, limit=2):
                    replaced = list(base_engl_tokens)
                    replaced[idx] = engl
                    raw_cands.append(" ".join(replaced))
                    expanded_toks = [
                        w
                        for part in replaced
                        for w in part.replace("-", " ").split()
                        if len(w) >= 2
                    ]
                    if len(expanded_toks) >= 2:
                        engl_sub_token_lists.append(expanded_toks)

        for cand in raw_cands:
            if cand and cand not in seen_cand:
                seen_cand.add(cand)
                candidates.append(cand)

        for cand in candidates:
            valid = self._search_unidex_valid(cand)
            if valid:
                return {
                    "results": self._slice_limit(valid, limit),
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
                        "results": self._slice_limit(valid, limit),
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
                                "results": self._slice_limit(valid, limit),
                                "match_type": "multi_token",
                                "effective_query": cq,
                                "dropped_tokens": dropped,
                            }

            for engl_tokens in engl_sub_token_lists[:3]:
                engl_queries = list(dict.fromkeys(
                    self._find_queries_containing_tokens(engl_tokens, include_hidden=False)
                    + self._find_queries_containing_tokens(engl_tokens, include_hidden=True)
                ))
                for cq in engl_queries:
                    valid = self._search_unidex_valid(cq)
                    if valid:
                        return {
                            "results": self._slice_limit(valid, limit),
                            "match_type": "multi_token",
                            "effective_query": cq,
                            "dropped_tokens": [],
                        }

            if not self.has_fts_db():
                title_hits = self._filter_existing_topic_assets(self._find_topics_by_title_tokens(sig_tokens))
                if title_hits:
                    return {
                        "results": self._slice_limit(title_hits, limit),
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
                            "results": self._slice_limit(valid, limit),
                            "match_type": "anchor_fallback",
                            "effective_query": cq,
                            "dropped_tokens": dropped,
                        }

        return {"results": [], "match_type": "empty", "effective_query": clean, "dropped_tokens": []}

    def search_topics_detailed(
        self,
        query: str,
        limit: Optional[int] = None,
        *,
        include_snippets: bool = True,
        include_tables: bool = True,
    ) -> dict[str, Any]:
        """Search topics via unidex + optional adaptive FTS5 section/table enrichment."""
        clean = query.strip().lower()
        if not clean or (limit is not None and limit <= 0):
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
            fixed_tokens, stopword_free, filler_free, sig_fts_tokens = self._normalize_query_tokens(clean, rules)

            unidex_out = self._search_unidex_cascade(
                clean, rules, fixed_tokens, stopword_free, filler_free, limit=limit
            )
            unidex_out.setdefault("matched_sections", [])
            unidex_out.setdefault("matched_tables", [])

            if not self._should_trigger_fts(unidex_out["match_type"], sig_fts_tokens):
                return unidex_out

            fts_hits, matched_all = self._search_fts_with_and_fallback(
                sig_fts_tokens,
                include_media=False,
                include_snippets=include_snippets,
                limit=self._FTS_HYBRID_POOL_LIMIT,
            )
            base_tables = [h for h in fts_hits if h["kind"] == 2] if include_tables else []
            base_and_tables = [h for h in base_tables if h.get("from_and_query", True)]
            if include_tables and len(base_and_tables) < 2:
                extra_tables, _ = self._search_fts_with_and_fallback(
                    sig_fts_tokens,
                    include_media=False,
                    include_snippets=include_snippets,
                    limit=self._FTS_EXTRA_TABLES_LIMIT,
                    kinds_override="d.kind = 2",
                )
            else:
                extra_tables = []
            seen_tbl_ids: set[str] = set()
            raw_direct_tables: list[dict[str, Any]] = []
            for h in base_tables + extra_tables:
                eid = str(h["entity_id"])
                if eid not in seen_tbl_ids:
                    seen_tbl_ids.add(eid)
                    raw_direct_tables.append(h)
            and_tables = [h for h in raw_direct_tables if h.get("from_and_query", True)]
            or_candidates = [h for h in raw_direct_tables if not h.get("from_and_query", True)]
            min_or_overlap = min(2, len(sig_fts_tokens))
            or_tables = (
                self._filter_tables_by_min_token_overlap(or_candidates, sig_fts_tokens, min_or_overlap)
                if include_tables and or_candidates and min_or_overlap >= 2
                else []
            )
            table_hits = and_tables + or_tables

            if not fts_hits and not table_hits:
                return unidex_out

            # Extract valid topic rows from FTS hits (exclude OR-only table fallbacks so tangential parents do not leak into results)
            cand_topics: dict[str, dict] = {}
            topic_source_hits = [
                h for h in fts_hits if h["kind"] != 2 or (include_tables and h.get("from_and_query", True))
            ] + and_tables
            for h in topic_source_hits:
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
                or len(primary_rows) >= self._FTS_INTERLEAVE_MIN_UNIDEX_RESULTS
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
                if h["kind"] == 1 and h.get("section_id") and h.get("from_and_query", True):
                    key = (h["entity_id"], h["section_id"])
                    if key not in seen_secs:
                        seen_secs.add(key)
                        section_cands.append(h)

            top_raw = min(section_cands, key=lambda item: item.get("raw_score", item["score"])) if section_cands else None
            selected_secs = section_cands[: self._FTS_MAX_SECTION_HITS - 1]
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
                    "topicSubtype": h.get("topic_subtype", ""),
                }
                for h in selected_secs[: self._FTS_MAX_SECTION_HITS]
            ]

            matched_tables: list[dict[str, Optional[str]]] = []
            if include_tables:
                linked_tables = self._resolve_linked_tables_for_sections(matched_sections)
                and_table_dicts = [
                    {
                        "graphicId": h["entity_id"],
                        "title": h["topic_title"],
                        "parentTopicId": h.get("parent_topic_id"),
                        "parentTopicTitle": h.get("parent_topic_title"),
                        "snippet": h["snippet"],
                    }
                    for h in table_hits
                    if h.get("from_and_query", True)
                ]
                or_table_dicts = [
                    {
                        "graphicId": h["entity_id"],
                        "title": h["topic_title"],
                        "parentTopicId": h.get("parent_topic_id"),
                        "parentTopicTitle": h.get("parent_topic_title"),
                        "snippet": h["snippet"],
                    }
                    for h in table_hits
                    if not h.get("from_and_query", True)
                ]
                seen_tbls: set[str] = set()
                # Priority: AND-matched tables -> linked (table N) tables -> qualified OR-matched tables.
                for tbl in and_table_dicts + linked_tables + or_table_dicts:
                    gid = str(tbl.get("graphicId") or "")
                    if gid and gid not in seen_tbls:
                        seen_tbls.add(gid)
                        matched_tables.append(tbl)
                        if len(matched_tables) >= self._FTS_MAX_TABLE_HITS:
                            break

            final_match = unidex_out["match_type"]
            if final_match == "empty" and merged_rows:
                final_match = "fts_hybrid"

            return {
                "results": self._slice_limit(merged_rows, limit),
                "match_type": final_match,
                "effective_query": unidex_out["effective_query"] or clean,
                "dropped_tokens": unidex_out["dropped_tokens"],
                "matched_sections": matched_sections,
                "matched_tables": matched_tables,
            }

    _TABLE_REF_RE = re.compile(r"\b(?:table|tbl\.?)\s+(\d+[a-z]?)\b", re.IGNORECASE)

    def _filter_tables_by_min_token_overlap(
        self,
        candidates: list[dict[str, Any]],
        query_tokens: list[str],
        min_overlap: int,
    ) -> list[dict[str, Any]]:
        if not candidates or self.fts is None:
            return []
        clean_terms = list(dict.fromkeys(
            part
            for raw in query_tokens
            for part in re.split(r"[^a-z0-9]+", raw.lower())
            if len(part) >= 2 or (len(part) == 1 and part.isdigit())
        ))
        if len(clean_terms) < min_overlap:
            return []
        query_stems = [(t, self._stem_word(t)) for t in clean_terms]
        ids = list(dict.fromkeys(str(h["entity_id"]) for h in candidates))
        body_by_id: dict[str, str] = {}
        for i in range(0, len(ids), 200):
            chunk = ids[i : i + 200]
            placeholders = ",".join("?" for _ in chunk)
            try:
                rows = self.fts.execute(
                    f"SELECT entity_id, body FROM fts_docs WHERE kind = 2 AND entity_id IN ({placeholders})",
                    chunk,
                ).fetchall()
                for row in rows:
                    body_by_id[str(row[0])] = str(row[1] or "")
            except sqlite3.Error:
                pass
        kept: list[dict[str, Any]] = []
        for h in candidates:
            eid = str(h["entity_id"])
            hay = f"{h.get('topic_title', '')} {h.get('heading', '')} {body_by_id.get(eid, h.get('snippet', ''))}".lower()
            hay_tokens = {p for p in re.split(r"[^a-z0-9]+", hay) if p}
            hay_stems = {self._stem_word(p) for p in hay_tokens}
            overlap = sum(1 for tok, stem in query_stems if tok in hay_tokens or stem in hay_stems)
            if overlap >= min_overlap:
                kept.append(h)
        return kept

    def _resolve_linked_tables_for_sections(
        self,
        matched_sections: list[dict[str, Any]],
    ) -> list[dict[str, Optional[str]]]:
        if not matched_sections or self.fts is None:
            return []
        refs: list[tuple[str, str]] = []
        seen_refs: set[tuple[str, str]] = set()
        topic_titles: dict[str, str] = {}
        for sec in matched_sections:
            tid = str(sec.get("topicId") or "").strip()
            if not tid:
                continue
            if sec.get("topicTitle"):
                topic_titles.setdefault(tid, str(sec["topicTitle"]))
            sid = str(sec.get("sectionId") or "").strip()
            scan_text = ""
            if sid:
                try:
                    row = self.fts.execute(
                        "SELECT body FROM fts_docs WHERE kind = 1 AND entity_id = ? AND section_id = ? LIMIT 1",
                        (tid, sid),
                    ).fetchone()
                    if row and row[0]:
                        scan_text = str(row[0])
                except sqlite3.Error:
                    pass
            if not scan_text:
                scan_text = str(sec.get("snippet") or "")
            if not scan_text:
                continue
            for m in self._TABLE_REF_RE.finditer(scan_text):
                key = (tid, f"table {m.group(1).lower()}")
                if key not in seen_refs:
                    seen_refs.add(key)
                    refs.append(key)
        if not refs:
            return []
        linked: list[dict[str, Optional[str]]] = []
        seen_gids: set[str] = set()
        for tid, label in refs:
            try:
                rows = self.fts.execute(
                    """
                    SELECT g.graphic_id, d.topic_title, d.heading
                    FROM graphic_topics g
                    JOIN fts_docs d ON d.entity_id = g.graphic_id AND d.kind = 2
                    WHERE g.topic_id = ? AND LOWER(g.table_label) = ?
                    LIMIT 2
                    """,
                    (tid, label),
                ).fetchall()
            except sqlite3.Error:
                continue
            for row in rows:
                gid = str(row[0] or "").strip()
                if not gid or gid in BOILERPLATE_GRAPHIC_IDS or gid in seen_gids:
                    continue
                seen_gids.add(gid)
                title = str(row[1] or row[2] or gid)
                linked.append({
                    "graphicId": gid,
                    "title": title,
                    "parentTopicId": tid,
                    "parentTopicTitle": topic_titles.get(tid) or self.get_topic_title(tid) or tid,
                    "snippet": f"Referenced as {label} in matched section",
                })
        return linked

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
            selected_ids = topic_ids[: self._UNIDEX_MAX_BLOB_HITS]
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

    def get_suggestions(self, query: str, limit: int = _DEFAULT_SUGGESTIONS_LIMIT) -> list[str]:
        """Get search query suggestions from unidex."""
        clean = query.strip().lower()
        if not clean or limit <= 0:
            return []

        with self._lock:
            # 1. Try the full query first
            results = self._query_suggestions(clean, limit)
            if results:
                return results

            # 2. Misspelling correction (incl. multi-word M) + gap-tolerant multi-token suggestions
            rules = self._get_replac_rules()
            fixed_tokens, tokens, _, _ = self._normalize_query_tokens(clean, rules)
            fixed_clean = " ".join(fixed_tokens)
            if fixed_clean and fixed_clean != clean:
                results = self._query_suggestions(fixed_clean, limit)
                if results:
                    return results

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

            # 4. Canonical query.engl alias suggestions when visible prefixes return empty
            engl_cands = list(dict.fromkeys(
                self._lookup_unidex_engl_strings(clean, limit=self._DEFAULT_ENGL_EXPANSION_LIMIT)
                + (
                    self._lookup_unidex_engl_strings(fixed_clean, limit=self._DEFAULT_ENGL_EXPANSION_LIMIT)
                    if fixed_clean and fixed_clean != clean
                    else []
                )
            ))
            for engl in engl_cands:
                results = self._query_suggestions(engl, limit)
                if results:
                    return results
            return engl_cands[:limit]

    def _query_suggestions(self, prefix: str, limit: int) -> list[str]:
        """Query unidex for suggestions matching a prefix."""
        p_len = len(prefix)
        if p_len == 0 or limit <= 0:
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
        """The payload's own `topicInfo.type`: 'calc', 'drug', 'medical', or 'narrative'."""
        topic_info = asset.get("topicInfo") or {}
        declared = topic_info.get("type")
        if isinstance(declared, str) and declared:
            return declared
        return "medical"

    def get_topic_overview_data(self, topic_id: str) -> Optional[dict]:
        """Load topic asset, outline, body, and canonical title in a single pass.

        Returns dict containing:
        - topic_id: canonical numeric ID string
        - title: topic title
        - topic_type: 'calc', 'drug', 'medical', or 'narrative'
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

    def _decompress_asset_json(self, table: str, key: str) -> Optional[dict]:
        with self._lock:
            row = self.asset.execute(f"SELECT payload FROM {table} WHERE id = ?", (key,)).fetchone()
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

    def _get_cached_asset(self, cache_key: tuple[str, str], loader) -> Optional[dict]:
        with self._lock:
            lru = getattr(self, "_asset_lru", None)
            if lru is None:
                lru = OrderedDict()
                self._asset_lru = lru
            cached = lru.get(cache_key)
            if cached is not None:
                lru.move_to_end(cache_key)
                return dict(cached)
        data = loader()
        if data is None:
            return None
        with self._lock:
            lru = self._asset_lru
            lru[cache_key] = data
            lru.move_to_end(cache_key)
            while len(lru) > 64:
                lru.popitem(last=False)
            return dict(data)

    def get_topic_asset(self, topic_id: str) -> Optional[dict]:
        """Load and decompress a topic asset from utdasset.sqlite (64-entry LRU).

        Returns dict with keys: topicInfo, bodyHtml, outlineHtml, etc.
        """
        if not topic_id:
            return None
        num_id = self._extract_numeric_id(topic_id)
        if num_id is None:
            return None

        def _load() -> Optional[dict]:
            data = self._decompress_asset_json("topic_asset", num_id)
            if data and "whatsNewInfo" in data and "bodyHtml" in data:
                data["bodyHtml"] = inject_whats_new_html(data["bodyHtml"], data.get("whatsNewInfo"))
            return data

        return self._get_cached_asset(("topic_asset", num_id), _load)

    def get_graphic_asset(self, graphic_id: str) -> Optional[dict]:
        """Load and decompress a graphic asset (64-entry LRU)."""
        if not graphic_id:
            return None
        raw_id = re.sub(r"(?i)^graphic-", "", str(graphic_id).strip())
        return self._get_cached_asset(("graphic_asset", raw_id), lambda: self._decompress_asset_json("graphic_asset", raw_id))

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
