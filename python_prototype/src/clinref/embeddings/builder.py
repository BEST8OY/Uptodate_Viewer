#!/usr/bin/env python3
"""Offline builder for clinref_embeddings.db (finalized EmbeddingGemma 2 index).

Reads ONLY ``clinref_fts5.db`` (no ``unidex.en.sqlite`` or ``utdasset.sqlite``
required, so Colab uploads stay minimal) and writes an optional SQLite index
with mixed-dim Matryoshka int8 vectors:

- Tier ``core``:
  - ``topic_embeddings``: compact/Summary-and-Recommendations topic fingerprints (256-d)
  - ``doc_embeddings`` kind=2: parent-enriched graphic tables (768-d)
  - ``doc_embeddings`` kind=3: calculators and lab-interpretation narratives (768-d)
- Tier ``sections``:
  - ``doc_embeddings`` kind=1: non-stub outline sections (256-d; skips ``body == heading``)
- Tier ``media`` (strictly UI-only; never exposed to AI Stage 1/2):
  - ``doc_embeddings`` kind=4: defaults to ``graphic_algorithm`` only (2,581 rows, 0.66 MB)

Supports **incremental rebuilds** across future ``clinref_fts5.db`` updates via
``--prev-index <old_embeddings.db>``: unchanged rows whose natural stable key
(``(kind, entity_id, section_id, chunk_idx)`` or ``topic_id``), ``content_hash``,
and ``dim`` match are copied directly and re-keyed to the new ``fts_docs.id``
with zero GPU compute; deleted items are pruned automatically.

Also supports ``--resume`` to recover seamlessly from interrupted Colab runs.
Pathways (``utdpathways.db``) are explicitly excluded.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import random
import sqlite3
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

from clinref.embeddings.core import (
    DEFAULT_DOC_PREFIX_MODE,
    DEFAULT_INTENT_PROTOTYPES,
    DEFAULT_LITERT_MODEL,
    DEFAULT_MAX_CHUNKS,
    DEFAULT_ONNX_DIR,
    DOC_PREFIX_TEMPLATES,
    EMBEDDING_SCHEMA_VERSION,
    HF_TORCH_MODEL_ID,
    MODEL_ID,
    MODEL_URL,
    NATIVE_DIM,
    PARENT_SUBTYPE_PRIORITY,
    PROJECT_ROOT,
    SUPPORTED_DIMS,
    TASK_PREFIXES,
    TOPIC_SUMMARY_VERSION,
    build_topic_document,
    compute_content_hash,
    create_embedder,
    doc_natural_key,
    format_fts_doc_chunks,
    format_query,
    init_index_schema,
    parse_static_buckets,
    quantize_int8,
    read_meta,
    truncate_mrl,
    write_meta,
)

_DOC_COLUMNS = (
    "id, kind, entity_id, section_id, topic_subtype, topic_title, heading, body"
)

# Metadata keys that must match to safely reuse vectors from --prev-index.
_INCREMENTAL_COMPAT_KEYS = (
    "schema_version",
    "model_id",
    "max_seq_len",
    "doc_prefix_mode",
    "parent_context_tables",
    "storage",
)


def _parse_id_file(path: Path) -> list[str]:
    raw = path.read_text(encoding="utf-8").strip()
    if not raw:
        return []
    if raw.startswith("["):
        data = json.loads(raw)
        if not isinstance(data, list):
            raise ValueError(f"Expected JSON list of IDs in {path}")
        return [str(x).strip() for x in data if str(x).strip()]
    tokens = []
    for piece in raw.replace(",", " ").split():
        cleaned = piece.strip().strip('"').strip("'")
        if cleaned:
            tokens.append(cleaned)
    return list(dict.fromkeys(tokens))


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _model_metadata(args: argparse.Namespace) -> dict[str, Any]:
    meta: dict[str, Any] = {
        "model_id": MODEL_ID,
        "model_url": MODEL_URL,
        "runtime": args.runtime,
        "backend": (
            args.device if args.runtime == "torch"
            else (args.backend if args.runtime == "litert" else "cpu")
        ),
        "max_seq_len": args.max_seq_len,
    }
    if args.runtime == "torch":
        meta["hf_model_id"] = args.hf_model_id
        meta["torch_dtype_requested"] = args.dtype
    elif args.runtime == "litert":
        model_path = Path(args.model_path)
        meta["model_path"] = str(model_path)
        if model_path.exists():
            meta["model_sha256"] = _sha256_file(model_path)
    else:
        onnx_dir = Path(args.onnx_dir)
        for filename in ("model_q4.onnx", "model_q4.onnx_data", "tokenizer.json"):
            candidate = onnx_dir / filename
            if candidate.exists():
                meta[f"onnx_{filename}_sha256"] = _sha256_file(candidate)
    return meta


def _resolve_dims_by_kind(args: argparse.Namespace) -> dict[int, int]:
    if args.dim is not None:
        return {1: args.dim, 2: args.dim, 3: args.dim, 4: args.dim}
    return {
        1: args.section_dim,
        2: args.table_dim,
        3: args.calc_dim,
        4: args.media_dim,
    }


def _resolve_topic_dim(args: argparse.Namespace) -> int:
    return args.dim if args.dim is not None else args.topic_dim


def _resolve_media_subtypes(raw: str) -> list[str]:
    clean = (raw or "").strip().lower()
    if not clean or clean == "none":
        return []
    if clean == "all":
        return ["*"]
    return [part.strip() for part in clean.split(",") if part.strip()]


def _resolve_scope_flags(
    tier: Optional[str],
    scope: Optional[str],
    media_subtypes_arg: str,
) -> tuple[list[int], bool, list[str], str]:
    """Return ``(doc_kinds, include_topics, media_subtypes, effective_tier_label)``."""
    effective_tier = tier
    if effective_tier is None:
        legacy = scope or "all"
        if legacy == "docs":
            return [1, 2, 3], False, [], "legacy_docs"
        if legacy == "topics":
            return [], True, [], "legacy_topics"
        return [1, 2, 3], True, [], "legacy_all"

    media_subtypes = _resolve_media_subtypes(media_subtypes_arg)
    if effective_tier == "core":
        return [2, 3], True, [], "core"
    if effective_tier == "sections":
        return [1], False, [], "sections"
    if effective_tier == "media":
        return ([4] if media_subtypes else []), False, media_subtypes, "media"
    # "all": core + sections + configured media (Pathways excluded)
    kinds = [1, 2, 3] + ([4] if media_subtypes else [])
    return kinds, True, media_subtypes, "all"


def _open_fts_db(path: Path) -> sqlite3.Connection:
    if not path.exists():
        raise FileNotFoundError(f"FTS database not found: {path}")
    conn = sqlite3.connect(str(path))
    conn.row_factory = sqlite3.Row
    return conn


def _load_parent_context_map(fts_conn: sqlite3.Connection) -> dict[str, list[tuple[str, str]]]:
    """Build ``graphic_id -> [(parent_topic_title, table_label), ...]`` sorted by subtype priority.

    Uses only ``clinref_fts5.db`` (``graphic_topics`` + ``fts_docs``) so Colab
    never needs ``unidex.en.sqlite``.
    """
    has_table = fts_conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='graphic_topics'"
    ).fetchone()
    if not has_table:
        return {}

    topic_titles: dict[str, str] = {}
    for entity_id, title in fts_conn.execute(
        "SELECT DISTINCT entity_id, topic_title FROM fts_docs WHERE kind IN (1, 3)"
    ):
        if entity_id and title:
            topic_titles.setdefault(str(entity_id), str(title))

    raw_by_graphic: dict[str, list[tuple[int, str, str]]] = {}
    for graphic_id, topic_id, table_label, topic_subtype in fts_conn.execute(
        "SELECT graphic_id, topic_id, table_label, topic_subtype FROM graphic_topics"
    ):
        gid = str(graphic_id or "").strip()
        tid = str(topic_id or "").strip()
        if not gid or not tid:
            continue
        title = topic_titles.get(tid)
        if not title:
            continue
        priority = PARENT_SUBTYPE_PRIORITY.get(str(topic_subtype or "").strip(), 99)
        label = str(table_label or "").strip()
        raw_by_graphic.setdefault(gid, []).append((priority, title, label))

    result: dict[str, list[tuple[str, str]]] = {}
    for gid, entries in raw_by_graphic.items():
        entries.sort(key=lambda item: (item[0], item[1].lower()))
        result[gid] = [(title, label) for _, title, label in entries]
    return result


def _select_doc_ids(
    fts_conn: sqlite3.Connection,
    *,
    doc_kinds: Sequence[int],
    media_subtypes: Sequence[str],
    skip_empty_stubs: bool,
    doc_ids_file: Optional[Path],
    sample_docs: int,
    seed: int,
) -> list[int]:
    if not doc_kinds:
        return []

    def _kind_filter_sql() -> tuple[str, list[Any]]:
        params: list[Any] = []
        clauses: list[str] = []
        non_media = [k for k in doc_kinds if k != 4]
        if non_media:
            placeholders = ",".join("?" for _ in non_media)
            kind_clause = f"kind IN ({placeholders})"
            params.extend(non_media)
            if skip_empty_stubs and 1 in non_media:
                kind_clause = f"({kind_clause} AND NOT (kind = 1 AND TRIM(body) = TRIM(heading)))"
            clauses.append(kind_clause)
        if 4 in doc_kinds and media_subtypes:
            if "*" in media_subtypes:
                clauses.append("(kind = 4)")
            else:
                placeholders = ",".join("?" for _ in media_subtypes)
                clauses.append(f"(kind = 4 AND topic_subtype IN ({placeholders}))")
                params.extend(media_subtypes)
        return (" OR ".join(clauses) if clauses else "0 = 1"), params

    where_sql, params = _kind_filter_sql()

    if doc_ids_file:
        explicit_ids = {int(x) for x in _parse_id_file(doc_ids_file)}
        if explicit_ids:
            placeholders = ",".join("?" for _ in explicit_ids)
            found = {
                int(r[0])
                for r in fts_conn.execute(
                    f"SELECT id FROM fts_docs WHERE id IN ({placeholders})",
                    sorted(explicit_ids),
                )
            }
            missing = explicit_ids - found
            if missing:
                sample = sorted(missing)[:10]
                raise ValueError(
                    f"doc-ids-file contains {len(missing)} missing IDs "
                    f"(first: {sample})"
                )
    else:
        explicit_ids = set()

    if sample_docs > 0:
        all_ids = [
            int(r[0])
            for r in fts_conn.execute(
                f"SELECT id FROM fts_docs WHERE {where_sql} ORDER BY id",
                params,
            )
        ]
        rng = random.Random(seed)
        sampled = set(rng.sample(all_ids, min(sample_docs, len(all_ids))))
        selected = explicit_ids | sampled
    elif explicit_ids:
        selected = explicit_ids
    else:
        selected = {
            int(r[0])
            for r in fts_conn.execute(
                f"SELECT id FROM fts_docs WHERE {where_sql} ORDER BY id",
                params,
            )
        }
    return sorted(selected)


def _select_topic_ids(
    fts_conn: sqlite3.Connection,
    *,
    topic_ids_file: Optional[Path],
    sample_topics: int,
    seed: int,
) -> list[str]:
    all_topic_ids = [
        str(r[0])
        for r in fts_conn.execute(
            "SELECT DISTINCT entity_id FROM fts_docs WHERE kind IN (1, 3) ORDER BY entity_id"
        )
    ]
    available = set(all_topic_ids)
    if topic_ids_file:
        explicit = {str(x) for x in _parse_id_file(topic_ids_file)}
        missing = explicit - available
        if missing:
            sample = sorted(missing)[:10]
            raise ValueError(
                f"topic-ids-file contains {len(missing)} missing topic IDs "
                f"(first: {sample})"
            )
    else:
        explicit = set()

    if sample_topics > 0:
        pool = [tid for tid in all_topic_ids if tid not in explicit]
        rng = random.Random(seed + 1)
        sampled = set(rng.sample(pool, min(sample_topics, len(pool))))
        selected = explicit | sampled
    elif explicit:
        selected = explicit
    else:
        selected = set(all_topic_ids)
    return sorted(selected, key=lambda x: (int(x) if x.isdigit() else 0, x))


def _fetch_doc_rows(
    fts_conn: sqlite3.Connection, doc_ids: Sequence[int]
) -> list[sqlite3.Row]:
    rows: list[sqlite3.Row] = []
    for start in range(0, len(doc_ids), 400):
        chunk = doc_ids[start : start + 400]
        placeholders = ",".join("?" for _ in chunk)
        rows.extend(
            fts_conn.execute(
                f"SELECT {_DOC_COLUMNS} FROM fts_docs WHERE id IN ({placeholders}) ORDER BY id",
                chunk,
            ).fetchall()
        )
    rows.sort(key=lambda r: int(r["id"]))
    return rows


def _fetch_topic_rows(
    fts_conn: sqlite3.Connection, topic_ids: Sequence[str]
) -> dict[str, list[sqlite3.Row]]:
    grouped: dict[str, list[sqlite3.Row]] = {}
    for start in range(0, len(topic_ids), 120):
        chunk = topic_ids[start : start + 120]
        placeholders = ",".join("?" for _ in chunk)
        rows = fts_conn.execute(
            f"SELECT {_DOC_COLUMNS} FROM fts_docs "
            f"WHERE kind IN (1, 3) AND entity_id IN ({placeholders}) "
            f"ORDER BY entity_id, id",
            chunk,
        ).fetchall()
        for row in rows:
            grouped.setdefault(str(row["entity_id"]), []).append(row)
    return grouped


def _prepare_output_db(path: Path, *, resume: bool, overwrite: bool) -> sqlite3.Connection:
    if path.exists():
        if resume and overwrite:
            raise ValueError("Use either --resume or --overwrite, not both")
        if not resume and not overwrite:
            raise FileExistsError(
                f"Output database already exists: {path}. Pass --overwrite for a "
                "fresh build or --resume to continue."
            )
        if overwrite:
            path.unlink()
            for suffix in ("-wal", "-shm"):
                sidecar = Path(str(path) + suffix)
                if sidecar.exists():
                    sidecar.unlink()
    conn = sqlite3.connect(str(path))
    conn.execute("PRAGMA synchronous = NORMAL")
    init_index_schema(conn)
    return conn


def _check_resume_meta(conn: sqlite3.Connection, expected: Mapping[str, Any]) -> None:
    existing = read_meta(conn)
    if not existing:
        return
    for key in _INCREMENTAL_COMPAT_KEYS:
        if key in existing and key in expected and str(existing[key]) != str(expected[key]):
            raise ValueError(
                f"Cannot resume: existing index has {key}={existing[key]!r}, "
                f"current build expects {expected[key]!r}"
            )


def load_previous_index(
    prev_path: Path,
    expected_meta: Mapping[str, Any],
) -> tuple[dict[tuple[int, str, str, int], tuple[str, int, float, bytes]], dict[str, tuple[str, int, float, bytes]], dict[str, str]]:
    """Load reusable vectors from a previous ``clinref_embeddings.db``.

    Validates model/prefix/max_seq_len/parent-context compatibility so stale
    embedding spaces are never mixed silently.
    """
    if not prev_path.exists():
        raise FileNotFoundError(f"Previous embedding index not found: {prev_path}")
    prev_conn = sqlite3.connect(f"file:{prev_path}?mode=ro", uri=True)
    try:
        prev_meta = read_meta(prev_conn)
        for key in _INCREMENTAL_COMPAT_KEYS:
            if key in expected_meta and str(prev_meta.get(key)) != str(expected_meta[key]):
                raise ValueError(
                    f"Cannot reuse --prev-index {prev_path}: {key} mismatch "
                    f"(previous={prev_meta.get(key)!r}, current={expected_meta[key]!r}). "
                    "Omit --prev-index for a clean rebuild."
                )

        doc_cache: dict[tuple[int, str, str, int], tuple[str, int, float, bytes]] = {}
        for kind, entity_id, section_id, chunk_idx, content_hash, dim, scale, raw in prev_conn.execute(
            "SELECT kind, entity_id, section_id, chunk_idx, content_hash, dim, scale, vector "
            "FROM doc_embeddings"
        ):
            key = doc_natural_key(kind, entity_id, section_id, chunk_idx)
            doc_cache[key] = (str(content_hash), int(dim), float(scale), bytes(raw))

        topic_cache: dict[str, tuple[str, int, float, bytes]] = {}
        if prev_meta.get("topic_summary_version") == str(expected_meta.get("topic_summary_version")):
            for topic_id, content_hash, dim, scale, raw in prev_conn.execute(
                "SELECT topic_id, content_hash, dim, scale, vector FROM topic_embeddings"
            ):
                topic_cache[str(topic_id)] = (str(content_hash), int(dim), float(scale), bytes(raw))
        return doc_cache, topic_cache, prev_meta
    finally:
        prev_conn.close()


def _topic_summary_budgets(max_seq_len: int) -> tuple[int, int, int]:
    if max_seq_len >= 1024:
        return (2000, 600, 28)
    return (520, 240, 12)


def build_doc_index(
    *,
    conn: sqlite3.Connection,
    fts_conn: sqlite3.Connection,
    embedder: Any,
    doc_ids: Sequence[int],
    dims_by_kind: Mapping[int, int],
    batch_size: int,
    max_seq_len: int,
    doc_prefix_mode: str,
    parent_context_map: Optional[Mapping[str, Sequence[tuple[str, str]]]] = None,
    prev_doc_cache: Optional[Mapping[tuple[int, str, str, int], tuple[str, int, float, bytes]]] = None,
    processed_kinds: Optional[set[int]] = None,
    bucket_window: int = 4096,
    resume: bool,
    progress_every: int,
) -> dict[str, int]:
    existing_doc_keys: set[tuple[int, str, str, int]] = set()
    existing_chunk0: set[tuple[int, str, str]] = set()
    if resume:
        for k, eid, sid, cidx in conn.execute(
            "SELECT kind, entity_id, section_id, chunk_idx FROM doc_embeddings"
        ):
            nat = doc_natural_key(k, eid, sid, cidx)
            existing_doc_keys.add(nat)
            if int(cidx) == 0:
                existing_chunk0.add((int(k), str(eid), str(sid or "")))

    # Skip scanning docs whose chunk 0 already exists when resuming (via natural key).
    pending_ids: list[int] = list(doc_ids)
    if existing_chunk0:
        pending_ids = []
        for start in range(0, len(doc_ids), 400):
            batch = doc_ids[start : start + 400]
            placeholders = ",".join("?" for _ in batch)
            for row_id, k, eid, sid in fts_conn.execute(
                f"SELECT id, kind, entity_id, section_id FROM fts_docs WHERE id IN ({placeholders})",
                batch,
            ):
                if (int(k), str(eid), str(sid or "")) not in existing_chunk0:
                    pending_ids.append(int(row_id))
    total = len(pending_ids)
    if total == 0:
        print(f"[docs] nothing to process ({len(doc_ids)} already present)", flush=True)
        return {"embedded_chunks": 0, "reused_chunks": 0, "pruned_chunks": 0}

    print(
        f"[docs] processing {total} docs ({len(existing_chunk0)} already indexed, "
        f"prev_cache={len(prev_doc_cache or {})})",
        flush=True,
    )
    embedded_chunks = 0
    reused_chunks = 0
    seen_prev_keys: set[tuple[int, str, str, int]] = set()
    processed_docs = 0
    started = time.time()
    last_report = started

    # Accumulate chunks across doc batches to maximize GPU utilization on Colab.
    pending_embed_items: list[tuple[tuple[Any, ...], str, int]] = []
    pending_copy_rows: list[tuple[Any, ...]] = []

    def _flush_copies() -> None:
        if not pending_copy_rows:
            return
        conn.executemany(
            "INSERT OR REPLACE INTO doc_embeddings("
            "kind, entity_id, section_id, chunk_idx, topic_subtype, "
            "topic_title, heading, content_hash, dim, scale, vector) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            pending_copy_rows,
        )
        conn.commit()
        pending_copy_rows.clear()

    def _flush_embeds(force: bool = False) -> None:
        nonlocal embedded_chunks
        min_window = 1 if force else max(batch_size, bucket_window)
        if not pending_embed_items or len(pending_embed_items) < min_window:
            return
        # Global length-sort across the window before embedding so short sections
        # never get padded to 2,048 tokens by one long outlier (huge win on T4/L4/TPU).
        batch_items = sorted(pending_embed_items, key=lambda item: len(item[1]))
        pending_embed_items.clear()
        texts = [item[1] for item in batch_items]
        vectors = embedder.embed_texts(texts, batch_size=batch_size)
        inserts = []
        for (meta_cols, _, target_dim), vec in zip(batch_items, vectors):
            sliced = truncate_mrl(vec, target_dim)[0]
            raw, scale = quantize_int8(sliced)
            inserts.append((*meta_cols, int(target_dim), float(scale), raw))
        conn.executemany(
            "INSERT OR REPLACE INTO doc_embeddings("
            "kind, entity_id, section_id, chunk_idx, topic_subtype, "
            "topic_title, heading, content_hash, dim, scale, vector) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            inserts,
        )
        conn.commit()
        embedded_chunks += len(inserts)

    for start in range(0, total, 200):
        chunk_ids = pending_ids[start : start + 200]
        rows = _fetch_doc_rows(fts_conn, chunk_ids)
        for row in rows:
            kind = int(row["kind"])
            entity_id = str(row["entity_id"])
            section_id = str(row["section_id"] or "")
            topic_subtype = str(row["topic_subtype"])
            # Embed full row (including real topic_title), then omit duplicate topic_title
            # in SQLite for kind=1 (titles are already in RAM from topic_embeddings.title).
            stored_topic_title = "" if kind == 1 else str(row["topic_title"])
            heading = str(row["heading"])
            target_dim = int(dims_by_kind[kind])
            parents = (parent_context_map or {}).get(entity_id) if kind == 2 else None
            texts = format_fts_doc_chunks(
                dict(row),
                max_seq_len=max_seq_len,
                parent_titles=parents,
                doc_prefix_mode=doc_prefix_mode,
                max_chunks=DEFAULT_MAX_CHUNKS,
            )
            for chunk_idx, formatted_text in enumerate(texts):
                nat_key = doc_natural_key(kind, entity_id, section_id, chunk_idx)
                if nat_key in existing_doc_keys:
                    continue
                content_hash = compute_content_hash(formatted_text)
                cached = prev_doc_cache.get(nat_key) if prev_doc_cache is not None else None
                if cached is not None:
                    seen_prev_keys.add(nat_key)
                    c_hash, c_dim, c_scale, c_vec = cached
                    if c_hash == content_hash and c_dim == target_dim:
                        pending_copy_rows.append(
                            (
                                kind,
                                entity_id,
                                section_id,
                                chunk_idx,
                                topic_subtype,
                                stored_topic_title,
                                heading,
                                content_hash,
                                c_dim,
                                c_scale,
                                c_vec,
                            )
                        )
                        reused_chunks += 1
                        continue
                pending_embed_items.append(
                    (
                        (
                            kind,
                            entity_id,
                            section_id,
                            chunk_idx,
                            topic_subtype,
                            stored_topic_title,
                            heading,
                            content_hash,
                        ),
                        formatted_text,
                        target_dim,
                    )
                )
            processed_docs += 1
        _flush_copies()
        _flush_embeds(force=False)
        now = time.time()
        if (
            processed_docs % progress_every < 200
            or processed_docs >= total
            or now - last_report >= 15
        ):
            elapsed = now - started
            rate = processed_docs / elapsed if elapsed > 0 else 0.0
            print(
                f"[docs] {processed_docs}/{total} docs "
                f"(embedded={embedded_chunks}, reused={reused_chunks}, "
                f"{rate:.1f} docs/s, elapsed {elapsed:.0f}s)",
                flush=True,
            )
            last_report = now

    _flush_copies()
    _flush_embeds(force=True)
    if prev_doc_cache is not None:
        if processed_kinds is not None:
            pruned_chunks = sum(
                1 for key in prev_doc_cache
                if key[0] in processed_kinds and key not in seen_prev_keys
            )
        else:
            pruned_chunks = len(set(prev_doc_cache) - seen_prev_keys)
    else:
        pruned_chunks = 0
    elapsed = time.time() - started
    print(
        f"[docs] done in {elapsed:.1f}s: embedded={embedded_chunks} chunks, "
        f"reused={reused_chunks} chunks, pruned_from_prev={pruned_chunks}",
        flush=True,
    )
    return {
        "embedded_chunks": embedded_chunks,
        "reused_chunks": reused_chunks,
        "pruned_chunks": pruned_chunks,
    }


def build_topic_index(
    *,
    conn: sqlite3.Connection,
    fts_conn: sqlite3.Connection,
    embedder: Any,
    topic_ids: Sequence[str],
    topic_dim: int,
    batch_size: int,
    max_seq_len: int,
    doc_prefix_mode: str,
    prev_topic_cache: Optional[Mapping[str, tuple[str, int, float, bytes]]] = None,
    bucket_window: int = 2048,
    resume: bool,
    progress_every: int,
) -> dict[str, int]:
    existing_ids: set[str] = set()
    if resume:
        existing_ids = {
            str(r[0]) for r in conn.execute("SELECT topic_id FROM topic_embeddings")
        }
    pending_ids = [tid for tid in topic_ids if tid not in existing_ids]
    total = len(pending_ids)
    if total == 0:
        print(f"[topics] nothing to process ({len(topic_ids)} already present)", flush=True)
        return {"embedded_topics": 0, "reused_topics": 0, "pruned_topics": 0}

    max_chars, max_heading_chars, max_headings = _topic_summary_budgets(max_seq_len)
    print(
        f"[topics] processing {total} topics ({len(existing_ids)} already indexed, "
        f"prev_cache={len(prev_topic_cache or {})}, dim={topic_dim})",
        flush=True,
    )
    embedded_topics = 0
    reused_topics = 0
    seen_prev_ids: set[str] = set()
    processed = 0
    started = time.time()
    last_report = started

    pending_embed: list[tuple[str, str, str, str, str]] = []  # tid, subtype, title, hash, text
    pending_copies: list[tuple[Any, ...]] = []

    def _flush_copies() -> None:
        if not pending_copies:
            return
        conn.executemany(
            "INSERT OR REPLACE INTO topic_embeddings("
            "topic_id, topic_subtype, title, content_hash, dim, scale, vector) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            pending_copies,
        )
        conn.commit()
        pending_copies.clear()

    def _flush_embeds(force: bool = False) -> None:
        nonlocal embedded_topics
        min_window = 1 if force else max(batch_size, bucket_window)
        if not pending_embed or len(pending_embed) < min_window:
            return
        batch_items = sorted(pending_embed, key=lambda x: len(x[4]))
        pending_embed.clear()
        vectors = embedder.embed_texts([x[4] for x in batch_items], batch_size=batch_size)
        vectors = truncate_mrl(vectors, topic_dim)
        inserts = []
        for (tid, subtype, title, content_hash, _), vec in zip(batch_items, vectors):
            raw, scale = quantize_int8(vec)
            inserts.append((tid, subtype, title, content_hash, int(topic_dim), float(scale), raw))
        conn.executemany(
            "INSERT OR REPLACE INTO topic_embeddings("
            "topic_id, topic_subtype, title, content_hash, dim, scale, vector) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            inserts,
        )
        conn.commit()
        embedded_topics += len(inserts)

    for start in range(0, total, 120):
        chunk_ids = pending_ids[start : start + 120]
        grouped = _fetch_topic_rows(fts_conn, chunk_ids)
        for tid in chunk_ids:
            rows = grouped.get(tid)
            if not rows:
                continue
            row_dicts = [dict(r) for r in rows]
            title = str(row_dicts[0]["topic_title"])
            subtype = str(row_dicts[0]["topic_subtype"])
            text = build_topic_document(
                row_dicts,
                max_chars=max_chars,
                max_heading_chars=max_heading_chars,
                max_headings=max_headings,
                doc_prefix_mode=doc_prefix_mode,
            )
            content_hash = compute_content_hash(text)
            cached = prev_topic_cache.get(tid) if prev_topic_cache is not None else None
            if cached is not None:
                seen_prev_ids.add(tid)
                c_hash, c_dim, c_scale, c_vec = cached
                if c_hash == content_hash and c_dim == topic_dim:
                    pending_copies.append((tid, subtype, title, content_hash, c_dim, c_scale, c_vec))
                    reused_topics += 1
                    processed += 1
                    continue
            pending_embed.append((tid, subtype, title, content_hash, text))
            processed += 1
        _flush_copies()
        _flush_embeds(force=False)
        now = time.time()
        if processed % progress_every < 120 or processed >= total or now - last_report >= 15:
            elapsed = now - started
            rate = processed / elapsed if elapsed > 0 else 0.0
            print(
                f"[topics] {processed}/{total} "
                f"(embedded={embedded_topics}, reused={reused_topics}, "
                f"{rate:.1f} topics/s, elapsed {elapsed:.0f}s)",
                flush=True,
            )
            last_report = now

    _flush_copies()
    _flush_embeds(force=True)
    pruned_topics = len(set(prev_topic_cache or {}) - seen_prev_ids) if prev_topic_cache is not None else 0
    elapsed = time.time() - started
    print(
        f"[topics] done in {elapsed:.1f}s: embedded={embedded_topics}, "
        f"reused={reused_topics}, pruned_from_prev={pruned_topics}",
        flush=True,
    )
    return {
        "embedded_topics": embedded_topics,
        "reused_topics": reused_topics,
        "pruned_topics": pruned_topics,
    }


def emit_intent_prototypes(
    *,
    conn: sqlite3.Connection,
    embedder: Any,
    dim: int = NATIVE_DIM,
) -> int:
    """Precompute ``task: classification | query:`` prototype vectors."""
    texts = [format_query(prompt, task="classification") for _, _, prompt in DEFAULT_INTENT_PROTOTYPES]
    vectors = embedder.embed_texts(texts, batch_size=len(texts))
    vectors = truncate_mrl(vectors, dim)
    inserts = []
    for (intent_id, label, prompt), vec in zip(DEFAULT_INTENT_PROTOTYPES, vectors):
        raw, scale = quantize_int8(vec)
        inserts.append((intent_id, label, prompt, int(dim), float(scale), raw))
    conn.executemany(
        "INSERT OR REPLACE INTO intent_prototypes("
        "intent_id, label, prompt_text, dim, scale, vector) VALUES (?, ?, ?, ?, ?, ?)",
        inserts,
    )
    conn.commit()
    print(f"[intents] wrote {len(inserts)} classification prototypes ({dim}-d int8)", flush=True)
    return len(inserts)


def write_manifest(output_path: Path, manifest_path: Path, conn: sqlite3.Connection) -> Path:
    meta = read_meta(conn)
    kind_counts = {
        str(k): int(cnt)
        for k, cnt in conn.execute("SELECT kind, COUNT(*) FROM doc_embeddings GROUP BY kind")
    }
    doc_rows = int(conn.execute("SELECT COUNT(*) FROM doc_embeddings").fetchone()[0])
    topic_rows = int(conn.execute("SELECT COUNT(*) FROM topic_embeddings").fetchone()[0])
    tables = {str(r[0]) for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    intent_rows = (
        int(conn.execute("SELECT COUNT(*) FROM intent_prototypes").fetchone()[0])
        if "intent_prototypes" in tables
        else 0
    )
    manifest = {
        "file": output_path.name,
        "size_bytes": output_path.stat().st_size if output_path.exists() else 0,
        "sha256": _sha256_file(output_path) if output_path.exists() else "",
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "counts": {
            "topics": topic_rows,
            "doc_chunks": doc_rows,
            "doc_chunks_by_kind": kind_counts,
            "intent_prototypes": intent_rows,
        },
        "meta": meta,
    }
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(json.dumps(manifest, indent=2, sort_keys=True), encoding="utf-8")
    print(f"[manifest] wrote {manifest_path}", flush=True)
    return manifest_path


def parse_shard_spec(raw: Optional[str]) -> Optional[tuple[int, int]]:
    """Parse ``i/N`` shard specification (0-indexed ``0 <= i < N``)."""
    if not raw:
        return None
    parts = raw.strip().split("/")
    if len(parts) != 2:
        raise ValueError(f"Invalid --shard {raw!r}; expected 'index/total' (e.g. '0/2' or '3/8')")
    idx, total = int(parts[0].strip()), int(parts[1].strip())
    if total < 1 or idx < 0 or idx >= total:
        raise ValueError(f"Invalid --shard {raw!r}; require 0 <= index < total and total >= 1")
    return (idx, total)


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Build clinref_embeddings.db with EmbeddingGemma 2 mixed-dim int8 vectors."
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=PROJECT_ROOT / "clinref_embeddings.db",
        help="Output SQLite index path",
    )
    parser.add_argument(
        "--fts-db",
        type=Path,
        default=PROJECT_ROOT / "clinref_fts5.db",
        help="Source clinref_fts5.db path",
    )
    parser.add_argument(
        "--tier",
        choices=("core", "sections", "media", "all"),
        default=None,
        help="Index tier: core (topics+tables+calcs), sections (non-stub kind=1), media (UI-only kind=4), all",
    )
    parser.add_argument(
        "--scope",
        choices=("docs", "topics", "all"),
        default="all",
        help="Legacy scope flag used only when --tier is omitted",
    )
    parser.add_argument(
        "--media-subtypes",
        type=str,
        default="graphic_algorithm",
        help="Comma-separated kind=4 subtypes for UI-only media tier (default: graphic_algorithm; 'all' for all 29.8k)",
    )
    parser.add_argument(
        "--dim",
        type=int,
        choices=SUPPORTED_DIMS,
        default=None,
        help="Optional uniform dimension override (omit to use mixed-dim MRL defaults)",
    )
    parser.add_argument("--topic-dim", type=int, choices=SUPPORTED_DIMS, default=256)
    parser.add_argument("--table-dim", type=int, choices=SUPPORTED_DIMS, default=768)
    parser.add_argument("--calc-dim", type=int, choices=SUPPORTED_DIMS, default=768)
    parser.add_argument("--section-dim", type=int, choices=SUPPORTED_DIMS, default=256)
    parser.add_argument("--media-dim", type=int, choices=SUPPORTED_DIMS, default=256)
    parser.add_argument(
        "--doc-prefix-mode",
        choices=tuple(DOC_PREFIX_TEMPLATES),
        default=DEFAULT_DOC_PREFIX_MODE,
        help="Document formatting template (A/B-tested in Milestone 3)",
    )
    parser.add_argument(
        "--no-parent-context-tables",
        action="store_true",
        help="Disable graphic_topics parent-title enrichment on kind=2 tables",
    )
    parser.add_argument(
        "--include-empty-stubs",
        action="store_true",
        help="Include kind=1 rows where TRIM(body) == TRIM(heading) (skipped by default)",
    )
    parser.add_argument(
        "--runtime",
        choices=("torch", "litert", "onnx"),
        default="litert",
        help="Inference backend (use 'torch' on Colab/CUDA GPU)",
    )
    parser.add_argument(
        "--device",
        type=str,
        default="cuda",
        help="PyTorch device: cuda, cpu, mps, or tpu (Colab v5e-1 via torch_xla)",
    )
    parser.add_argument(
        "--static-buckets",
        type=str,
        default="",
        help="Optional comma-separated static pad buckets (e.g. '256,512,1024,2048'). Auto-enabled on --device tpu.",
    )
    parser.add_argument(
        "--bucket-window",
        type=int,
        default=4096,
        help="Accumulate this many items before length-sorting into batches (reduces padding waste dramatically)",
    )
    parser.add_argument(
        "--dtype",
        type=str,
        default="auto",
        help="PyTorch dtype: auto (bf16 if supported else fp32), float32, or bfloat16 (float16 forbidden)",
    )
    parser.add_argument(
        "--hf-model-id",
        type=str,
        default=HF_TORCH_MODEL_ID,
        help="Hugging Face model ID for --runtime torch",
    )
    parser.add_argument(
        "--backend",
        choices=("cpu", "gpu"),
        default="cpu",
        help="LiteRT-LM backend (ignored for torch/onnx)",
    )
    parser.add_argument("--threads", type=int, default=8, help="CPU threads")
    parser.add_argument(
        "--max-seq-len",
        type=int,
        default=2048,
        help="Max tokens per document/chunk (2048 recommended for torch GPU)",
    )
    parser.add_argument("--batch-size", type=int, default=32, help="Texts per model call")
    parser.add_argument("--model-path", type=Path, default=DEFAULT_LITERT_MODEL)
    parser.add_argument("--onnx-dir", type=Path, default=DEFAULT_ONNX_DIR)
    parser.add_argument("--litert-cache-dir", type=Path, default=None)
    parser.add_argument(
        "--prev-index",
        type=Path,
        default=None,
        help="Previous clinref_embeddings.db to reuse unchanged vectors from (incremental rebuild)",
    )
    parser.add_argument(
        "--emit-intent-prototypes",
        action="store_true",
        help="Write zero-LLM task:classification prototype vectors to intent_prototypes",
    )
    parser.add_argument(
        "--emit-manifest",
        action="store_true",
        help="Write manifest JSON with SHA-256, size, counts, and metadata",
    )
    parser.add_argument("--manifest-path", type=Path, default=None)
    parser.add_argument("--sample-docs", type=int, default=0)
    parser.add_argument("--doc-ids-file", type=Path, default=None)
    parser.add_argument("--sample-topics", type=int, default=0)
    parser.add_argument("--topic-ids-file", type=Path, default=None)
    parser.add_argument(
        "--shard",
        type=str,
        default=None,
        help="Optional deterministic shard 'i/N' (0 <= i < N) for Kaggle 2x T4 / TPU v5e-8 parallel runs",
    )
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--overwrite", action="store_true")
    parser.add_argument("--progress-every", type=int, default=500)
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    doc_kinds, include_topics, media_subtypes, effective_tier = _resolve_scope_flags(
        args.tier, args.scope, args.media_subtypes
    )
    dims_by_kind = _resolve_dims_by_kind(args)
    topic_dim = _resolve_topic_dim(args)
    shard_spec = parse_shard_spec(args.shard)
    parent_context_tables = not args.no_parent_context_tables
    skip_empty_stubs = not args.include_empty_stubs

    output_path = args.output
    output_path.parent.mkdir(parents=True, exist_ok=True)
    conn = _prepare_output_db(output_path, resume=args.resume, overwrite=args.overwrite)
    fts_conn = _open_fts_db(args.fts_db)

    base_meta: dict[str, Any] = {
        "schema_version": EMBEDDING_SCHEMA_VERSION,
        "topic_summary_version": TOPIC_SUMMARY_VERSION,
        "tier": effective_tier,
        "model_id": MODEL_ID,
        "model_url": MODEL_URL,
        "runtime": args.runtime,
        "storage": "int8_per_vector_symmetric_scale",
        "max_seq_len": args.max_seq_len,
        "doc_prefix_mode": args.doc_prefix_mode,
        "doc_prefix_template": DOC_PREFIX_TEMPLATES[args.doc_prefix_mode],
        "query_task_prefixes": json.dumps(TASK_PREFIXES, sort_keys=True),
        "dim_by_kind": json.dumps(
            {
                "topic": topic_dim,
                "1": dims_by_kind[1],
                "2": dims_by_kind[2],
                "3": dims_by_kind[3],
                "4": dims_by_kind[4],
            },
            sort_keys=True,
        ),
        "parent_context_tables": "true" if parent_context_tables else "false",
        "skip_empty_stubs": "true" if skip_empty_stubs else "false",
        "media_subtypes": ",".join(media_subtypes) if media_subtypes else "",
        "shard": f"{shard_spec[0]}/{shard_spec[1]}" if shard_spec else "",
        "source_fts_path": str(args.fts_db),
    }
    _check_resume_meta(conn, base_meta)

    prev_doc_cache = None
    prev_topic_cache = None
    if args.prev_index is not None:
        print(f"[incremental] loading previous index {args.prev_index}...", flush=True)
        prev_doc_cache, prev_topic_cache, prev_meta = load_previous_index(args.prev_index, base_meta)
        base_meta["prev_index_path"] = str(args.prev_index)
        base_meta["prev_index_sha256"] = _sha256_file(args.prev_index)
        base_meta["prev_index_built_at"] = prev_meta.get("built_at", "")
        print(
            f"[incremental] loaded {len(prev_doc_cache)} doc vectors and "
            f"{len(prev_topic_cache)} topic vectors",
            flush=True,
        )

    if not args.resume:
        stat = args.fts_db.stat()
        fts_doc_count = int(fts_conn.execute("SELECT COUNT(*) FROM fts_docs").fetchone()[0])
        fts_meta_extra: dict[str, str] = {}
        fts_tables = {r[0] for r in fts_conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        if "fts_meta" in fts_tables:
            for k, v in fts_conn.execute("SELECT key, value FROM fts_meta"):
                if k in ("content_version", "lit_review_date", "expiration_date_ms"):
                    fts_meta_extra[str(k)] = str(v)
        base_meta.update(
            {
                "created_at": datetime.now(timezone.utc).isoformat(),
                "source_fts_size_bytes": stat.st_size,
                "source_fts_mtime_ns": stat.st_mtime_ns,
                "fts_doc_count": fts_doc_count,
                "sample_seed": args.seed,
                **fts_meta_extra,
                **_model_metadata(args),
            }
        )
        write_meta(conn, base_meta)

    embedder = None
    try:
        doc_ids = _select_doc_ids(
            fts_conn,
            doc_kinds=doc_kinds,
            media_subtypes=media_subtypes,
            skip_empty_stubs=skip_empty_stubs,
            doc_ids_file=args.doc_ids_file,
            sample_docs=args.sample_docs,
            seed=args.seed,
        )
        topic_ids = (
            _select_topic_ids(
                fts_conn,
                topic_ids_file=args.topic_ids_file,
                sample_topics=args.sample_topics,
                seed=args.seed,
            )
            if include_topics
            else []
        )
        if shard_spec is not None:
            shard_idx, shard_total = shard_spec
            doc_ids = doc_ids[shard_idx::shard_total]
            topic_ids = topic_ids[shard_idx::shard_total]
        parent_context_map = (
            _load_parent_context_map(fts_conn)
            if parent_context_tables and 2 in doc_kinds
            else {}
        )

        print(
            f"Tier={effective_tier}: {len(doc_ids)} docs (kinds={doc_kinds}), "
            f"{len(topic_ids)} topics; runtime={args.runtime} max_seq_len={args.max_seq_len} "
            f"dims={base_meta['dim_by_kind']}",
            flush=True,
        )

        static_buckets = parse_static_buckets(args.static_buckets, max_seq_len=args.max_seq_len)

        # Lazy-instantiate embedder so an incremental run with 0 changes avoids even loading the GPU model.
        class _LazyEmbedder:
            def __init__(self) -> None:
                self._inner = None

            def embed_texts(self, texts: Sequence[str], *, batch_size: int = 32):
                if self._inner is None:
                    self._inner = create_embedder(
                        args.runtime,
                        backend=args.backend,
                        device=args.device,
                        dtype=args.dtype,
                        threads=args.threads,
                        max_seq_len=args.max_seq_len,
                        static_buckets=static_buckets,
                        model_path=args.model_path,
                        hf_model_id=args.hf_model_id,
                        onnx_dir=args.onnx_dir,
                        litert_cache_dir=args.litert_cache_dir,
                    )
                return self._inner.embed_texts(texts, batch_size=batch_size)

            def close(self) -> None:
                if self._inner is not None:
                    self._inner.close()

        embedder = _LazyEmbedder()
        doc_stats = {"embedded_chunks": 0, "reused_chunks": 0, "pruned_chunks": 0}
        topic_stats = {"embedded_topics": 0, "reused_topics": 0, "pruned_topics": 0}

        if doc_ids:
            doc_stats = build_doc_index(
                conn=conn,
                fts_conn=fts_conn,
                embedder=embedder,
                doc_ids=doc_ids,
                dims_by_kind=dims_by_kind,
                batch_size=args.batch_size,
                max_seq_len=args.max_seq_len,
                doc_prefix_mode=args.doc_prefix_mode,
                parent_context_map=parent_context_map,
                prev_doc_cache=prev_doc_cache,
                processed_kinds=set(doc_kinds),
                bucket_window=args.bucket_window,
                resume=args.resume,
                progress_every=args.progress_every,
            )
        if topic_ids:
            topic_stats = build_topic_index(
                conn=conn,
                fts_conn=fts_conn,
                embedder=embedder,
                topic_ids=topic_ids,
                topic_dim=topic_dim,
                batch_size=args.batch_size,
                max_seq_len=args.max_seq_len,
                doc_prefix_mode=args.doc_prefix_mode,
                prev_topic_cache=prev_topic_cache,
                bucket_window=min(args.bucket_window, 2048),
                resume=args.resume,
                progress_every=args.progress_every,
            )
        if args.emit_intent_prototypes:
            print("[deprecated] intent_prototypes is retired and no longer emitted.", flush=True)

        total_docs = int(conn.execute("SELECT COUNT(*) FROM doc_embeddings").fetchone()[0])
        total_topics = int(conn.execute("SELECT COUNT(*) FROM topic_embeddings").fetchone()[0])
        write_meta(
            conn,
            {
                "built_at": datetime.now(timezone.utc).isoformat(),
                "docs_embedded": total_docs,
                "topics_embedded": total_topics,
                "docs_embedded_this_run": doc_stats["embedded_chunks"],
                "docs_reused_this_run": doc_stats["reused_chunks"],
                "docs_pruned_this_run": doc_stats["pruned_chunks"],
                "topics_embedded_this_run": topic_stats["embedded_topics"],
                "topics_reused_this_run": topic_stats["reused_topics"],
                "topics_pruned_this_run": topic_stats["pruned_topics"],
            },
        )
        conn.commit()
        if args.emit_manifest:
            manifest_path = args.manifest_path or output_path.with_suffix(".manifest.json")
            write_manifest(output_path, manifest_path, conn)

        size_bytes = output_path.stat().st_size if output_path.exists() else 0
        print(
            f"Done: {output_path} ({size_bytes / (1024 * 1024):.2f} MB), "
            f"{total_docs} doc chunk vectors, {total_topics} topic vectors",
            flush=True,
        )
    finally:
        if embedder is not None:
            embedder.close()
        conn.close()
        fts_conn.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
