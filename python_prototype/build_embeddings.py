#!/usr/bin/env python3
"""Offline builder for clinref_embeddings.db (optional EmbeddingGemma 2 index).

Reads ``clinref_fts5.db`` and writes a separate optional SQLite index with
int8-quantized embeddings for:
- retrieval documents (``fts_docs`` kinds 1/2/3: outline sections, tables,
  calculators/narratives), keyed by ``fts_docs.id``.
- compact topic summaries (grouped ``kind 1/3`` rows per topic), keyed by
  ``entity_id``.

The builder mirrors ``build_fts5.py``: run offline on a workstation, never on
device. Use ``--sample-docs`` / ``--sample-topics`` (plus optional ID files) to
build partial benchmark indexes; omit them for a full corpus build.

Examples:
    # Small smoke index (100 random docs + 50 random topics)
    uv run python build_embeddings.py --overwrite --sample-docs 100 --sample-topics 50

    # Full index with LiteRT GPU backend (requires local .litertlm model)
    uv run python build_embeddings.py --runtime litert --backend gpu --dim 256

    # CPU ONNX Runtime backend
    uv run python build_embeddings.py --runtime onnx --dim 512
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import random
import sqlite3
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable, Optional, Sequence

import numpy as np

from embeddings import (
    DEFAULT_LITERT_MODEL,
    DEFAULT_ONNX_DIR,
    EMBEDDING_SCHEMA_VERSION,
    MODEL_ID,
    MODEL_URL,
    PROJECT_ROOT,
    QUERY_TASK_PREFIX,
    SUPPORTED_DIMS,
    build_topic_document,
    create_embedder,
    format_fts_doc,
    init_index_schema,
    quantize_int8,
    read_meta,
    truncate_mrl,
    write_meta,
)

_DOC_COLUMNS = (
    "id, kind, entity_id, section_id, topic_subtype, topic_title, heading, body"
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
        "backend": args.backend if args.runtime == "litert" else "cpu",
        "max_seq_len": args.max_seq_len,
    }
    if args.runtime == "litert":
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


def _open_fts_db(path: Path) -> sqlite3.Connection:
    if not path.exists():
        raise FileNotFoundError(f"FTS database not found: {path}")
    conn = sqlite3.connect(str(path))
    conn.row_factory = sqlite3.Row
    return conn


def _select_doc_ids(
    fts_conn: sqlite3.Connection,
    *,
    doc_ids_file: Optional[Path],
    sample_docs: int,
    seed: int,
) -> list[int]:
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
                "SELECT id FROM fts_docs WHERE kind IN (1, 2, 3) ORDER BY id"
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
                "SELECT id FROM fts_docs WHERE kind IN (1, 2, 3) ORDER BY id"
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
        # Exclude explicit targets from the random sample so union is exact.
        pool = [tid for tid in all_topic_ids if tid not in explicit]
        rng = random.Random(seed + 1)
        sampled = set(rng.sample(pool, min(sample_topics, len(pool))))
        selected = explicit | sampled
    elif explicit:
        selected = explicit
    else:
        selected = set(all_topic_ids)
    # Keep deterministic natural ordering for resume stability.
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


def _check_resume_meta(conn: sqlite3.Connection, expected: dict[str, Any]) -> None:
    existing = read_meta(conn)
    if not existing:
        return
    for key in (
        "schema_version",
        "model_id",
        "runtime",
        "dim",
        "max_seq_len",
    ):
        if key in existing and str(existing[key]) != str(expected[key]):
            raise ValueError(
                f"Cannot resume: existing index has {key}={existing[key]!r}, "
                f"current build expects {expected[key]!r}"
            )


def build_doc_index(
    *,
    conn: sqlite3.Connection,
    fts_conn: sqlite3.Connection,
    embedder: Any,
    doc_ids: Sequence[int],
    dim: int,
    batch_size: int,
    resume: bool,
    progress_every: int,
) -> int:
    existing_ids: set[int] = set()
    if resume:
        existing_ids = {int(r[0]) for r in conn.execute("SELECT doc_id FROM doc_embeddings")}
    pending_ids = [doc_id for doc_id in doc_ids if doc_id not in existing_ids]
    total = len(pending_ids)
    if total == 0:
        print(f"[docs] nothing to embed ({len(doc_ids)} already present)", flush=True)
        return 0

    print(
        f"[docs] embedding {total} documents ({len(existing_ids)} already indexed)",
        flush=True,
    )
    embedded = 0
    started = time.time()
    last_report = started
    for start in range(0, total, batch_size):
        chunk_ids = pending_ids[start : start + batch_size]
        rows = _fetch_doc_rows(fts_conn, chunk_ids)
        if not rows:
            continue
        texts = [format_fts_doc(dict(row)) for row in rows]
        vectors = embedder.embed_texts(texts, batch_size=batch_size)
        vectors = truncate_mrl(vectors, dim)
        inserts = []
        for row, vector in zip(rows, vectors):
            raw, scale = quantize_int8(vector)
            inserts.append(
                (
                    int(row["id"]),
                    int(row["kind"]),
                    str(row["entity_id"]),
                    row["section_id"],
                    str(row["topic_subtype"]),
                    str(row["topic_title"]),
                    str(row["heading"]),
                    int(dim),
                    float(scale),
                    raw,
                )
            )
        conn.executemany(
            "INSERT OR REPLACE INTO doc_embeddings("
            "doc_id, kind, entity_id, section_id, topic_subtype, topic_title, "
            "heading, dim, scale, vector) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            inserts,
        )
        conn.commit()
        embedded += len(rows)
        now = time.time()
        if embedded % progress_every < batch_size or embedded >= total or now - last_report >= 15:
            elapsed = now - started
            rate = embedded / elapsed if elapsed > 0 else 0.0
            print(
                f"[docs] {embedded}/{total} ({rate:.2f} docs/s, "
                f"elapsed {elapsed:.0f}s)",
                flush=True,
            )
            last_report = now
    elapsed = time.time() - started
    print(
        f"[docs] embedded {embedded} docs in {elapsed:.1f}s "
        f"({embedded / elapsed:.2f} docs/s)",
        flush=True,
    )
    return embedded


def build_topic_index(
    *,
    conn: sqlite3.Connection,
    fts_conn: sqlite3.Connection,
    embedder: Any,
    topic_ids: Sequence[str],
    dim: int,
    batch_size: int,
    resume: bool,
    progress_every: int,
) -> int:
    existing_ids: set[str] = set()
    if resume:
        existing_ids = {
            str(r[0]) for r in conn.execute("SELECT topic_id FROM topic_embeddings")
        }
    pending_ids = [tid for tid in topic_ids if tid not in existing_ids]
    total = len(pending_ids)
    if total == 0:
        print(f"[topics] nothing to embed ({len(topic_ids)} already present)", flush=True)
        return 0

    print(
        f"[topics] embedding {total} topic summaries "
        f"({len(existing_ids)} already indexed)",
        flush=True,
    )
    embedded = 0
    started = time.time()
    last_report = started
    for start in range(0, total, batch_size):
        chunk_ids = pending_ids[start : start + batch_size]
        grouped = _fetch_topic_rows(fts_conn, chunk_ids)
        ordered_ids = [tid for tid in chunk_ids if tid in grouped]
        if not ordered_ids:
            continue
        texts = [
            build_topic_document(grouped[tid]) for tid in ordered_ids
        ]
        titles = [str(grouped[tid][0]["topic_title"]) for tid in ordered_ids]
        vectors = embedder.embed_texts(texts, batch_size=batch_size)
        vectors = truncate_mrl(vectors, dim)
        inserts = []
        for topic_id, title, vector in zip(ordered_ids, titles, vectors):
            raw, scale = quantize_int8(vector)
            inserts.append(
                (str(topic_id), title, int(dim), float(scale), raw)
            )
        conn.executemany(
            "INSERT OR REPLACE INTO topic_embeddings("
            "topic_id, title, dim, scale, vector) VALUES (?, ?, ?, ?, ?)",
            inserts,
        )
        conn.commit()
        embedded += len(ordered_ids)
        now = time.time()
        if embedded % progress_every < batch_size or embedded >= total or now - last_report >= 15:
            elapsed = now - started
            rate = embedded / elapsed if elapsed > 0 else 0.0
            print(
                f"[topics] {embedded}/{total} ({rate:.2f} topics/s, "
                f"elapsed {elapsed:.0f}s)",
                flush=True,
            )
            last_report = now
    elapsed = time.time() - started
    print(
        f"[topics] embedded {embedded} topics in {elapsed:.1f}s "
        f"({embedded / elapsed:.2f} topics/s)",
        flush=True,
    )
    return embedded


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Build clinref_embeddings.db with EmbeddingGemma 2 vectors."
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=PROJECT_ROOT / "clinref_embeddings.db",
        help="Output SQLite index path (default: project root clinref_embeddings.db)",
    )
    parser.add_argument(
        "--fts-db",
        type=Path,
        default=PROJECT_ROOT / "clinref_fts5.db",
        help="Source fts5 database path",
    )
    parser.add_argument(
        "--scope",
        choices=("docs", "topics", "all"),
        default="all",
        help="Which vector tables to build",
    )
    parser.add_argument(
        "--dim",
        type=int,
        choices=SUPPORTED_DIMS,
        default=256,
        help="MRL output dimension stored per vector (int8 quantized)",
    )
    parser.add_argument(
        "--runtime",
        choices=("litert", "onnx"),
        default="litert",
        help="Local inference runtime",
    )
    parser.add_argument(
        "--backend",
        choices=("cpu", "gpu"),
        default="cpu",
        help="LiteRT-LM backend (ignored for ONNX)",
    )
    parser.add_argument("--threads", type=int, default=8, help="CPU threads")
    parser.add_argument(
        "--max-seq-len",
        type=int,
        default=512,
        help="Max tokens per document/query",
    )
    parser.add_argument(
        "--batch-size",
        type=int,
        default=16,
        help="Texts embedded per model call",
    )
    parser.add_argument(
        "--model-path",
        type=Path,
        default=DEFAULT_LITERT_MODEL,
        help="Path to embeddinggemma-2-text-270m.litertlm",
    )
    parser.add_argument(
        "--onnx-dir",
        type=Path,
        default=DEFAULT_ONNX_DIR,
        help="Directory containing ONNX model_q4.onnx (+_data) and tokenizer.json",
    )
    parser.add_argument(
        "--litert-cache-dir",
        type=Path,
        default=None,
        help="LiteRT-LM compile cache directory (default: temp dir)",
    )
    parser.add_argument(
        "--sample-docs",
        type=int,
        default=0,
        help="Random number of fts docs to embed (0 = all eligible unless ID file)",
    )
    parser.add_argument(
        "--doc-ids-file",
        type=Path,
        default=None,
        help="JSON/whitespace-separated list of fts_docs.id values to include",
    )
    parser.add_argument(
        "--sample-topics",
        type=int,
        default=0,
        help="Random number of topics to embed (0 = all eligible unless ID file)",
    )
    parser.add_argument(
        "--topic-ids-file",
        type=Path,
        default=None,
        help="JSON/whitespace-separated list of topic IDs to include",
    )
    parser.add_argument("--seed", type=int, default=42, help="Sampling seed")
    parser.add_argument(
        "--resume",
        action="store_true",
        help="Continue an interrupted build, skipping existing IDs",
    )
    parser.add_argument(
        "--overwrite",
        action="store_true",
        help="Delete an existing output database first",
    )
    parser.add_argument(
        "--progress-every",
        type=int,
        default=64,
        help="Progress print frequency in embedded items",
    )
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.dim not in SUPPORTED_DIMS:
        raise ValueError(f"Unsupported dim: {args.dim}")

    output_path = args.output
    output_path.parent.mkdir(parents=True, exist_ok=True)
    conn = _prepare_output_db(
        output_path, resume=args.resume, overwrite=args.overwrite
    )
    fts_conn = _open_fts_db(args.fts_db)

    base_meta: dict[str, Any] = {
        "schema_version": EMBEDDING_SCHEMA_VERSION,
        "model_id": MODEL_ID,
        "model_url": MODEL_URL,
        "runtime": args.runtime,
        "backend": args.backend if args.runtime == "litert" else "cpu",
        "dim": args.dim,
        "storage": "int8_per_vector_symmetric_scale",
        "max_seq_len": args.max_seq_len,
        "query_task_prefix": QUERY_TASK_PREFIX,
        "document_template": "title: {title} | text: {content}",
        "source_fts_path": str(args.fts_db),
    }
    _check_resume_meta(conn, base_meta)

    if not args.resume:
        stat = args.fts_db.stat()
        base_meta.update(
            {
                "created_at": datetime.now(timezone.utc).isoformat(),
                "source_fts_size_bytes": stat.st_size,
                "source_fts_mtime_ns": stat.st_mtime_ns,
                "sample_seed": args.seed,
                **_model_metadata(args),
            }
        )
        write_meta(conn, base_meta)

    embedder = None
    doc_ids: list[int] = []
    topic_ids: list[str] = []
    try:
        if args.scope in ("docs", "topics", "all"):
            if args.scope in ("docs", "all"):
                doc_ids = _select_doc_ids(
                    fts_conn,
                    doc_ids_file=args.doc_ids_file,
                    sample_docs=args.sample_docs,
                    seed=args.seed,
                )
            if args.scope in ("topics", "all"):
                topic_ids = _select_topic_ids(
                    fts_conn,
                    topic_ids_file=args.topic_ids_file,
                    sample_topics=args.sample_topics,
                    seed=args.seed,
                )

        print(
            f"Selected scope={args.scope}: {len(doc_ids)} docs, "
            f"{len(topic_ids)} topics; runtime={args.runtime} "
            f"backend={args.backend} dim={args.dim}",
            flush=True,
        )
        if doc_ids or topic_ids:
            embedder = create_embedder(
                args.runtime,
                backend=args.backend,
                threads=args.threads,
                max_seq_len=args.max_seq_len,
                model_path=args.model_path,
                onnx_dir=args.onnx_dir,
                litert_cache_dir=args.litert_cache_dir,
            )
            embedder_name = getattr(embedder, "name", args.runtime)
            write_meta(conn, {"runtime": embedder_name})

        docs_written = 0
        topics_written = 0
        if embedder is not None and args.scope in ("docs", "all") and doc_ids:
            docs_written = build_doc_index(
                conn=conn,
                fts_conn=fts_conn,
                embedder=embedder,
                doc_ids=doc_ids,
                dim=args.dim,
                batch_size=args.batch_size,
                resume=args.resume,
                progress_every=args.progress_every,
            )
        if embedder is not None and args.scope in ("topics", "all") and topic_ids:
            topics_written = build_topic_index(
                conn=conn,
                fts_conn=fts_conn,
                embedder=embedder,
                topic_ids=topic_ids,
                dim=args.dim,
                batch_size=args.batch_size,
                resume=args.resume,
                progress_every=args.progress_every,
            )

        total_docs = int(conn.execute("SELECT COUNT(*) FROM doc_embeddings").fetchone()[0])
        total_topics = int(
            conn.execute("SELECT COUNT(*) FROM topic_embeddings").fetchone()[0]
        )
        write_meta(
            conn,
            {
                "built_at": datetime.now(timezone.utc).isoformat(),
                "docs_embedded": total_docs,
                "topics_embedded": total_topics,
                "docs_written_this_run": docs_written,
                "topics_written_this_run": topics_written,
            },
        )
        conn.commit()
        size_bytes = output_path.stat().st_size if output_path.exists() else 0
        print(
            f"Done: {output_path} ({size_bytes / (1024 * 1024):.2f} MB), "
            f"{total_docs} doc vectors, {total_topics} topic vectors",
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
