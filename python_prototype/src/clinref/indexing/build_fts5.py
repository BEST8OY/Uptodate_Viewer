#!/usr/bin/env python3
"""Offline builder for clinref_fts5.db (section- & table-granular SQLite FTS5).

Reads utdasset.sqlite + unidex.en.sqlite and builds an external-content FTS5 index:
- kind = 1: non-overlapping outline slices for medical & drug topics
- kind = 2: graphic_table flattened cell text (AI + UI)
- kind = 3: calc & narrative topics (full cleaned body)
- kind = 4: non-table graphics (figures/algorithms/media titles & captions; UI only)
- graphic_topics: reverse lookup mapping graphic_id -> topic_id(s)

Usage:
    uv run python build_fts5.py
    uv run python build_fts5.py --output ../clinref_fts5.db --verify
"""

from __future__ import annotations

import argparse
import html as html_lib
import json
import re
import sqlite3
import sys
import time
from pathlib import Path
from typing import Optional

import zstandard

from clinref.data.database import inject_whats_new_html

# Lexidrug appendix tables filtered as boilerplate across ClinRef
EXCLUDED_GRAPHIC_IDS = {"57469", "116421"}

# Outline / heading names that carry author/bibliography/patient-handout boilerplate rather than clinical content
SKIP_SECTION_TITLES = {
    "references",
    "literature review",
    "contributor disclosures",
    "author and editor disclosures",
    "author",
    "authors",
    "contributors",
    "section editor",
    "section editors",
    "deputy editor",
    "deputy editors",
    "acknowledgment",
    "acknowledgments",
    "society guideline links",
    "society guidelines links",
    "information for patients",
    "information for patients and families",
    "patient information",
    "topic outline",
}

TAG_EVENT_RE = re.compile(
    r"(<ul\b[^>]*>|</ul\b[^>]*>|<li\b[^>]*>|<a\s+[^>]*href=['\"][^'\"]*['\"][^>]*>.*?</a>)",
    re.IGNORECASE | re.DOTALL,
)
A_TAG_RE = re.compile(r"""<a\s+[^>]*href=['"]([^'"]*)['"][^>]*>(.*?)</a>""", re.IGNORECASE | re.DOTALL)
SECTION_ATTR_RE = re.compile(r"""section(?:&quot;|"):\s*(?:&quot;|")([a-zA-Z0-9_-]+)(?:&quot;|")""", re.IGNORECASE)
LEGACY_HYPHEN_RE = re.compile(r"""<span[^>]*class=["']legacyTopicViewHyphen["'][^>]*>.*?</span>""", re.IGNORECASE | re.DOTALL)
STRIP_TAGS_RE = re.compile(r"<[^>]*>")
LEADING_BULLET_RE = re.compile(r"^[-–—•●\s]+")

NON_TEXT_BLOCKS_RE = re.compile(r"<(?:script|style|noscript|iframe|svg)\b[^>]*>.*?</(?:script|style|noscript|iframe|svg)>|<!--.*?-->", re.IGNORECASE | re.DOTALL)
GRAPHIC_TTL_RE = re.compile(r"""<div\b[^>]*class=["'][^"']*\bttl\b[^"']*["'][^>]*>.*?</div>""", re.IGNORECASE | re.DOTALL)
GRAPHIC_FTR_RE = re.compile(r"""<div\b[^>]*class=["'][^"']*\bgraphic_ftr\b[^"']*["'][^>]*>.*?</div>""", re.IGNORECASE | re.DOTALL)
GRAPHIC_VERSION_TAIL_RE = re.compile(r"\bGraphic\s+\d+\s+Version\s+\d+(?:\.\d+)?\b", re.IGNORECASE)
SDI_TABLES_RE = re.compile(r"""<(?:td|div|p)\b[^>]*(?:id=["']sdi\d+["']|class=["'][^"']*sdiTable[^"']*["'])[^>]*>.*?</(?:td|div|p)>""", re.IGNORECASE | re.DOTALL)
REF_HEADER_RE = re.compile(r"""<\w+\s+[^>]*id=["']references["'][^>]*>""", re.IGNORECASE)
TR_RE = re.compile(r"<tr\b[^>]*>(.*?)</tr>", re.IGNORECASE | re.DOTALL)
CELL_RE = re.compile(r"<(?:th|td)\b[^>]*>(.*?)</(?:th|td)>", re.IGNORECASE | re.DOTALL)
BLOCK_BREAK_RE = re.compile(r"</?(?:p|div|br|li|dt|dd|h[1-6]|tr)\b[^>]*>", re.IGNORECASE)
CITATION_BRACKETS_RE = re.compile(r"\[\s*\d+(?:\s*[-,–—]\s*\d+)*\s*\]")
WHITESPACE_RE = re.compile(r"\s+")
ID_ANCHOR_RE = re.compile(r"""<\w+\s+[^>]*id=["']([a-zA-Z0-9_-]+)["'][^>]*>""", re.IGNORECASE)


def clean_plain_text(raw_html: str) -> str:
    """Convert an HTML fragment into clean, compact plain text for FTS5 indexing."""
    if not raw_html:
        return ""
    s = NON_TEXT_BLOCKS_RE.sub(" ", raw_html)
    s = SDI_TABLES_RE.sub(" ", s)
    s = LEGACY_HYPHEN_RE.sub("", s)
    s = BLOCK_BREAK_RE.sub(" ", s)
    s = STRIP_TAGS_RE.sub(" ", s)
    s = html_lib.unescape(s)
    s = CITATION_BRACKETS_RE.sub("", s)
    return WHITESPACE_RE.sub(" ", s).strip()


def clean_table_text(raw_html: str) -> str:
    """Flatten HTML table rows into pipe-delimited lines and retain table legends/footnotes."""
    if not raw_html:
        return ""
    s = NON_TEXT_BLOCKS_RE.sub(" ", raw_html)
    rows = []
    for tr_m in TR_RE.finditer(s):
        row_html = tr_m.group(1)
        cells = [
            WHITESPACE_RE.sub(" ", CITATION_BRACKETS_RE.sub("", html_lib.unescape(STRIP_TAGS_RE.sub(" ", c_m.group(1))))).strip()
            for c_m in CELL_RE.finditer(row_html)
        ]
        cells = [c for c in cells if c]
        if cells:
            rows.append(" | ".join(cells))
    outside_html = TR_RE.sub(" ", s)
    outside_html = GRAPHIC_TTL_RE.sub(" ", outside_html)
    outside_html = GRAPHIC_FTR_RE.sub(" ", outside_html)
    outside_text = GRAPHIC_VERSION_TAIL_RE.sub("", clean_plain_text(outside_html)).strip()
    outside_text = WHITESPACE_RE.sub(" ", outside_text).strip()
    if rows:
        table_body = "\n".join(rows)
        return f"{table_body}\n{outside_text}".strip() if outside_text else table_body
    return outside_text or clean_plain_text(s)


def clean_graphic_media_body(raw_html: str, alt_text: str = "") -> str:
    """Extract clinical legend/footnote body for non-table graphics without duplicating title/version."""
    cleaned_html = NON_TEXT_BLOCKS_RE.sub(" ", raw_html or "")
    cleaned_html = GRAPHIC_TTL_RE.sub(" ", cleaned_html)
    cleaned_html = GRAPHIC_FTR_RE.sub(" ", cleaned_html)
    caption = GRAPHIC_VERSION_TAIL_RE.sub("", clean_plain_text(cleaned_html))
    caption = WHITESPACE_RE.sub(" ", caption).strip()
    parts = [p.strip() for p in (alt_text, caption) if p and p.strip()]
    return " ".join(parts).strip()


def parse_outline_with_breadcrumbs(outline_html: str) -> list[tuple[str, str, str]]:
    """Parse outlineHtml depth-first into [(section_id, title, breadcrumb)], skipping sr-button dupes."""
    if not outline_html:
        return []
    depth = 0
    in_sr = False
    level_titles: dict[int, str] = {}
    raw: list[tuple[str, str, str, bool]] = []

    for m in TAG_EVENT_RE.finditer(outline_html):
        tok = m.group(1)
        low = tok.lower()
        if low.startswith("<ul"):
            depth += 1
        elif low.startswith("</ul"):
            depth = max(0, depth - 1)
        elif low.startswith("<li"):
            in_sr = "sr-button" in low
        elif low.startswith("<a"):
            am = A_TAG_RE.match(tok)
            if not am:
                continue
            sm = SECTION_ATTR_RE.search(am.group(1))
            if not sm:
                continue
            sid = sm.group(1)
            raw_title = LEGACY_HYPHEN_RE.sub("", am.group(2))
            raw_title = STRIP_TAGS_RE.sub("", raw_title)
            raw_title = html_lib.unescape(raw_title)
            title = LEADING_BULLET_RE.sub("", WHITESPACE_RE.sub(" ", raw_title).strip())
            if not title:
                continue
            level = max(1, depth)
            level_titles[level] = title
            # Clear deeper stale titles
            for k in list(level_titles.keys()):
                if k > level:
                    del level_titles[k]
            breadcrumb = " > ".join(level_titles[k] for k in sorted(level_titles.keys()))
            raw.append((sid, title, breadcrumb, in_sr))

    non_sr_ids = {sid for sid, _, _, sr in raw if not sr}
    seen: set[str] = set()
    out: list[tuple[str, str, str]] = []
    for sid, title, breadcrumb, sr in raw:
        if sr and sid in non_sr_ids:
            continue
        if sid not in seen:
            seen.add(sid)
            out.append((sid, title, breadcrumb))
    return out


def _is_boilerplate_heading(title: str, breadcrumb: str) -> bool:
    low_title = title.lower().strip()
    root = breadcrumb.split(">")[0].strip().lower()
    if root == "disclosures":
        return True
    if low_title in SKIP_SECTION_TITLES:
        return True
    return any(part.strip().lower() in SKIP_SECTION_TITLES for part in breadcrumb.split(">"))


def slice_sections_linear(body_html: str, sections: list[tuple[str, str, str]]) -> list[tuple[str, str, str, str]]:
    """Slice bodyHtml linearly between consecutive outline anchors to avoid parent-child duplication.

    Returns [(section_id, title, breadcrumb, clean_text)].
    """
    if not body_html or not sections:
        return []

    ref_match = REF_HEADER_RE.search(body_html)
    body_limit = ref_match.start() if ref_match else len(body_html)
    bounded_body = body_html[:body_limit]

    sec_ids = {sid for sid, _, _ in sections}
    anchor_positions: dict[str, int] = {}
    for m in ID_ANCHOR_RE.finditer(bounded_body):
        aid = m.group(1)
        if aid in sec_ids and aid not in anchor_positions:
            anchor_positions[aid] = m.start()

    ordered_anchors = [
        (anchor_positions[sid], sid, title, breadcrumb)
        for sid, title, breadcrumb in sections
        if sid in anchor_positions
    ]
    ordered_anchors.sort(key=lambda x: x[0])

    results: list[tuple[str, str, str, str]] = []
    for idx, (start_pos, sid, title, breadcrumb) in enumerate(ordered_anchors):
        if _is_boilerplate_heading(title, breadcrumb):
            continue
        end_pos = ordered_anchors[idx + 1][0] if idx + 1 < len(ordered_anchors) else body_limit
        if end_pos <= start_pos:
            continue
        text = clean_plain_text(bounded_body[start_pos:end_pos])
        if text:
            results.append((sid, title, breadcrumb, text))
    return results


def load_unidex_titles(unidex_path: Path) -> dict[str, str]:
    """Load canonical English topic titles from unidex.en.sqlite."""
    titles: dict[str, str] = {}
    if not unidex_path.exists():
        return titles
    conn = sqlite3.connect(str(unidex_path))
    try:
        for tid, title in conn.execute("SELECT topic_id, title FROM topic"):
            if tid is not None and title:
                clean = WHITESPACE_RE.sub(" ", html_lib.unescape(STRIP_TAGS_RE.sub("", str(title)))).strip()
                if clean:
                    titles[str(tid)] = clean
    finally:
        conn.close()
    return titles


def create_schema(conn: sqlite3.Connection, contentless: bool = False) -> None:
    conn.executescript(
        """
        PRAGMA journal_mode = OFF;
        PRAGMA synchronous = OFF;
        PRAGMA temp_store = MEMORY;
        PRAGMA cache_size = -131072;

        DROP TABLE IF EXISTS clinref_fts;
        DROP TABLE IF EXISTS fts_docs;
        DROP TABLE IF EXISTS graphic_topics;
        DROP TABLE IF EXISTS fts_meta;

        CREATE TABLE fts_meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );

        CREATE TABLE fts_docs (
            id INTEGER PRIMARY KEY,
            kind INTEGER NOT NULL,
            entity_id TEXT NOT NULL,
            section_id TEXT,
            topic_subtype TEXT NOT NULL,
            topic_title TEXT NOT NULL,
            heading TEXT NOT NULL,
            body TEXT NOT NULL
        );

        CREATE TABLE graphic_topics (
            graphic_id TEXT NOT NULL,
            topic_id TEXT NOT NULL,
            table_label TEXT,
            topic_subtype TEXT,
            PRIMARY KEY (graphic_id, topic_id)
        );
        """
    )
    content_opt = "content=''" if contentless else "content='fts_docs'"
    conn.execute(
        f"""
        CREATE VIRTUAL TABLE clinref_fts USING fts5(
            topic_title,
            heading,
            body,
            {content_opt},
            content_rowid='id',
            tokenize='porter unicode61 remove_diacritics 2'
        );
        """
    )


def build_fts5_database(
    db_dir: Path,
    output_path: Path,
    contentless: bool = False,
    limit: Optional[int] = None,
) -> dict[str, int]:
    asset_path = db_dir / "utdasset.sqlite"
    unidex_path = db_dir / "unidex.en.sqlite"
    if not asset_path.exists():
        raise FileNotFoundError(f"Missing {asset_path}")

    t0 = time.time()
    print(f"Loading topic titles from {unidex_path}...")
    unidex_titles = load_unidex_titles(unidex_path)
    print(f"Loaded {len(unidex_titles)} topic titles in {time.time() - t0:.1f}s")

    tmp_output = output_path.with_suffix(".db.tmp")
    if tmp_output.exists():
        tmp_output.unlink()

    src_conn = sqlite3.connect(str(asset_path))
    dst_conn = sqlite3.connect(str(tmp_output))
    create_schema(dst_conn, contentless=contentless)

    dctx = zstandard.ZstdDecompressor()

    def decompress(payload: bytes) -> bytes:
        try:
            return dctx.decompress(payload)
        except Exception:
            return dctx.decompressobj().decompress(payload)

    # Record UpToDate build signature (#7 META/buildContentInfo) for deterministic staleness checks.
    build_meta: dict[str, str] = {}
    try:
        row = src_conn.execute("SELECT payload FROM other_asset WHERE id = 'META/buildContentInfo' LIMIT 1").fetchone()
        if row and row[0]:
            raw_meta = row[0].encode("latin1") if isinstance(row[0], str) else row[0]
            info = json.loads(decompress(raw_meta).decode("utf-8"))
            cv = info.get("contentVersion") or {}
            if cv:
                build_meta["content_version"] = f"{cv.get('major', 0)}.{cv.get('minor', 0)}.{cv.get('increment', 0)}"
            if info.get("litReviewDateString"):
                build_meta["lit_review_date"] = str(info["litReviewDateString"])
            if info.get("expirationDateMs"):
                build_meta["expiration_date_ms"] = str(info["expirationDateMs"])
    except Exception as exc:
        print(f"Warning: could not read META/buildContentInfo: {exc}", file=sys.stderr)
    if build_meta:
        dst_conn.executemany(
            "INSERT OR REPLACE INTO fts_meta (key, value) VALUES (?, ?)",
            list(build_meta.items()),
        )
        print("Build metadata:", build_meta)

    stats = {"topics_processed": 0, "sections_indexed": 0, "calc_narrative_indexed": 0,
             "tables_indexed": 0, "media_indexed": 0, "graphic_topic_links": 0, "skipped_bad": 0}

    doc_batch: list[tuple] = []
    fts_batch: list[tuple] = []
    gt_batch: list[tuple] = []
    next_id = 1
    BATCH_SIZE = 2000

    def flush_batches():
        if doc_batch:
            dst_conn.executemany(
                "INSERT INTO fts_docs (id, kind, entity_id, section_id, topic_subtype, topic_title, heading, body) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                doc_batch,
            )
            dst_conn.executemany(
                "INSERT INTO clinref_fts (rowid, topic_title, heading, body) VALUES (?, ?, ?, ?)",
                fts_batch,
            )
            doc_batch.clear()
            fts_batch.clear()
        if gt_batch:
            dst_conn.executemany(
                "INSERT OR IGNORE INTO graphic_topics (graphic_id, topic_id, table_label, topic_subtype) VALUES (?, ?, ?, ?)",
                gt_batch,
            )
            gt_batch.clear()

    # 1. Process topic_asset
    print("Indexing topic_asset...")
    topic_sql = "SELECT id, payload FROM topic_asset" + (f" LIMIT {int(limit)}" if limit else "")
    for tid_val, payload in src_conn.execute(topic_sql):
        if not payload:
            continue
        try:
            data = json.loads(decompress(payload))
        except Exception:
            stats["skipped_bad"] += 1
            continue

        tid = str(tid_val)
        ti = data.get("topicInfo") or {}
        t_type = (ti.get("type") or "medical").strip()
        t_subtype = (ti.get("subtype") or t_type).strip()
        title = unidex_titles.get(tid) or WHITESPACE_RE.sub(" ", html_lib.unescape(STRIP_TAGS_RE.sub("", ti.get("title") or tid))).strip()

        # Record graphic -> topic reverse links
        for group in data.get("relatedGraphics") or []:
            if not isinstance(group, dict):
                continue
            for g in group.get("graphics") or []:
                if not isinstance(g, dict):
                    continue
                gi = g.get("graphicInfo") or {}
                gid = str(gi.get("id") or "").strip()
                if not gid or gid in EXCLUDED_GRAPHIC_IDS:
                    continue
                label = (g.get("label") or "").strip() or None
                gt_batch.append((gid, tid, label, t_subtype))
                stats["graphic_topic_links"] += 1

        # #1 Inject What's New / Practice Changing Update cards before slicing so FTS5 & embeddings index PCUs.
        body_html = inject_whats_new_html(data.get("bodyHtml") or "", data.get("whatsNewInfo"))
        outline_html = data.get("outlineHtml") or ""

        if t_type in ("calc", "narrative") or not outline_html:
            clean_body = clean_plain_text(REF_HEADER_RE.split(body_html, maxsplit=1)[0])
            if clean_body or title:
                stored_body = "" if contentless else clean_body
                doc_batch.append((next_id, 3, tid, None, t_subtype, title, title, stored_body))
                fts_batch.append((next_id, title, title, clean_body))
                next_id += 1
                stats["calc_narrative_indexed"] += 1
        else:
            sections = parse_outline_with_breadcrumbs(outline_html)
            sec_id_set = {sid for sid, _, _ in sections}
            if 'id="PCU0"' in body_html and "PCU0" not in sec_id_set:
                sections.insert(0, ("PCU0", "Practice Changing Update", "Practice Changing Update"))
            if 'id="WhatsNew0"' in body_html and "WhatsNew0" not in sec_id_set:
                sections.insert(0, ("WhatsNew0", "What's New", "What's New"))
            sliced = slice_sections_linear(body_html, sections)
            if not sliced:
                clean_body = clean_plain_text(REF_HEADER_RE.split(body_html, maxsplit=1)[0])
                if clean_body:
                    stored_body = "" if contentless else clean_body
                    doc_batch.append((next_id, 1, tid, None, t_subtype, title, title, stored_body))
                    fts_batch.append((next_id, title, title, clean_body))
                    next_id += 1
                    stats["sections_indexed"] += 1
            else:
                for sid, _sec_title, breadcrumb, clean_body in sliced:
                    stored_body = "" if contentless else clean_body
                    doc_batch.append((next_id, 1, tid, sid, t_subtype, title, breadcrumb, stored_body))
                    fts_batch.append((next_id, title, breadcrumb, clean_body))
                    next_id += 1
                    stats["sections_indexed"] += 1

        stats["topics_processed"] += 1
        if len(doc_batch) >= BATCH_SIZE:
            flush_batches()
            if stats["topics_processed"] % 5000 == 0:
                print(f"  processed {stats['topics_processed']} topics ({next_id - 1} docs)...")

    flush_batches()

    # 2. Process graphic_asset
    print("Indexing graphic_asset...")
    graphic_sql = "SELECT id, payload FROM graphic_asset" + (f" LIMIT {int(limit)}" if limit else "")
    for gid_val, payload in src_conn.execute(graphic_sql):
        if not payload:
            continue
        gid = str(gid_val)
        if gid in EXCLUDED_GRAPHIC_IDS:
            continue
        try:
            data = json.loads(decompress(payload))
        except Exception:
            stats["skipped_bad"] += 1
            continue

        gi = data.get("graphicInfo") or {}
        g_subtype = (gi.get("subtype") or "graphic_unknown").strip()
        title = WHITESPACE_RE.sub(
            " ",
            CITATION_BRACKETS_RE.sub("", html_lib.unescape(STRIP_TAGS_RE.sub("", gi.get("title") or gi.get("displayName") or gid))),
        ).strip()
        display_name = WHITESPACE_RE.sub(
            " ",
            CITATION_BRACKETS_RE.sub("", html_lib.unescape(STRIP_TAGS_RE.sub("", gi.get("displayName") or ""))),
        ).strip()
        heading = display_name if display_name and display_name.lower() != title.lower() else title

        if g_subtype == "graphic_table":
            clean_body = clean_table_text(data.get("imageHtml") or "")
            if not clean_body and not title:
                continue
            stored_body = "" if contentless else clean_body
            doc_batch.append((next_id, 2, gid, None, g_subtype, title, heading, stored_body))
            fts_batch.append((next_id, title, heading, clean_body))
            next_id += 1
            stats["tables_indexed"] += 1
        else:
            alt_text = WHITESPACE_RE.sub(" ", (gi.get("altText") or "")).strip()
            clean_body = clean_graphic_media_body(data.get("imageHtml") or "", alt_text=alt_text)
            if not title and not clean_body:
                continue
            stored_body = "" if contentless else clean_body
            doc_batch.append((next_id, 4, gid, None, g_subtype, title, heading, stored_body))
            fts_batch.append((next_id, title, heading, clean_body))
            next_id += 1
            stats["media_indexed"] += 1

        if len(doc_batch) >= BATCH_SIZE:
            flush_batches()

    flush_batches()

    print("Creating indexes and optimizing FTS5...")
    dst_conn.executescript(
        """
        CREATE INDEX idx_fts_docs_entity ON fts_docs(kind, entity_id);
        CREATE INDEX idx_fts_docs_subtype ON fts_docs(kind, topic_subtype);
        CREATE INDEX idx_graphic_topics_topic ON graphic_topics(topic_id);
        INSERT INTO clinref_fts(clinref_fts) VALUES('optimize');
        """
    )
    dst_conn.commit()
    dst_conn.execute("VACUUM")
    dst_conn.close()
    src_conn.close()

    if output_path.exists():
        output_path.unlink()
    tmp_output.rename(output_path)

    elapsed = time.time() - t0
    size_mb = output_path.stat().st_size / (1024 * 1024)
    print(f"Built {output_path} ({size_mb:.1f} MB) in {elapsed:.1f}s")
    print("Stats:", json.dumps(stats, indent=2))
    return stats


def verify_database(db_path: Path) -> bool:
    conn = sqlite3.connect(str(db_path))
    ok = True
    try:
        tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if "fts_meta" in tables:
            print("fts_meta:", dict(conn.execute("SELECT key, value FROM fts_meta").fetchall()))
        counts = dict(conn.execute("SELECT kind, COUNT(*) FROM fts_docs GROUP BY kind").fetchall())
        print("Row counts by kind:", counts)
        gt_52349 = [
            r[0] for r in conn.execute("SELECT topic_id FROM graphic_topics WHERE graphic_id = '52349' ORDER BY CAST(topic_id AS INTEGER)").fetchall()
        ]
        print(f"graphic_topics['52349'] count = {len(gt_52349)} -> {gt_52349}")
        if len(gt_52349) != 26:
            print("WARNING: expected 26 topics for Graphic 52349!", file=sys.stderr)
            ok = False

        test_queries = [
            '"fiber" AND "constipation" AND "pregnanc"',
            '"fiber" AND "food"',
            '"constipation" AND "pregnanc"',
        ]
        for q in test_queries:
            t0 = time.perf_counter()
            rows = conn.execute(
                """
                SELECT d.kind, d.entity_id, d.section_id, d.topic_subtype, d.topic_title, d.heading,
                       bm25(clinref_fts, 10.0, 6.0, 1.0) * (
                           CASE d.topic_subtype
                               WHEN 'medical_review' THEN 1.35
                               WHEN 'medical_society_guidelines' THEN 1.30
                               WHEN 'calc_professional' THEN 1.25
                               WHEN 'drug_general' THEN 1.20
                               WHEN 'graphic_table' THEN 1.15
                               WHEN 'drug_pediatric' THEN 1.10
                               WHEN 'medical_basics' THEN 0.75
                               WHEN 'medical_patient' THEN 0.70
                               ELSE 1.0
                           END
                       ) AS score
                FROM clinref_fts
                JOIN fts_docs d ON d.id = clinref_fts.rowid
                WHERE d.kind IN (1, 2, 3) AND clinref_fts MATCH ?
                ORDER BY score ASC
                LIMIT 8
                """,
                (q,),
            ).fetchall()
            ms = (time.perf_counter() - t0) * 1000
            print(f"\nQuery {q} ({ms:.1f} ms):")
            for r in rows:
                print(f"  kind={r[0]} id={r[1]} sec={r[2]} ({r[3]}) | {r[4]} :: {r[5]} | score={r[6]:.2f}")
    finally:
        conn.close()
    return ok


def main() -> int:
    parser = argparse.ArgumentParser(description="Build clinref_fts5.db from utdasset.sqlite")
    from clinref.paths import PROJECT_ROOT

    parser.add_argument("--db-dir", type=Path, default=PROJECT_ROOT)
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--contentless", action="store_true", help="Omit body storage from fts_docs")
    parser.add_argument("--limit", type=int, default=None, help="Limit topics/graphics for smoke test")
    parser.add_argument("--verify", action="store_true", help="Run verification queries after build")
    args = parser.parse_args()

    out = args.output or (args.db_dir / "clinref_fts5.db")
    build_fts5_database(args.db_dir, out, contentless=args.contentless, limit=args.limit)
    if args.verify:
        if not verify_database(out):
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
