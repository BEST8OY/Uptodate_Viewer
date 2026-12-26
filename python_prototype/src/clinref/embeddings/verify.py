#!/usr/bin/env python3
"""Verify integrity, norms, metadata, and cross-runtime parity of clinref_embeddings.db.

Also includes ``export-golden`` to generate a tiny ``golden_vectors.json`` fixture
locally (e.g. from ONNX or LiteRT) for checking Colab PyTorch CUDA parity (>= 0.97
cosine) without uploading the 157–654 MB model directory.

Examples:
    # 1. Export tiny golden fixture locally before uploading to Colab
    uv run python verify_embeddings.py export-golden --runtime onnx --output golden_vectors.json

    # 2. Verify a built index (on Colab or locally)
    uv run python verify_embeddings.py verify \
      --index clinref_embeddings_full.db \
      --fts-db ../clinref_fts5.db \
      --golden-vectors golden_vectors.json \
      --runtime torch --device cuda
"""
from __future__ import annotations

import argparse
import json
import shutil
import sqlite3
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Optional, Sequence

import numpy as np

from clinref.embeddings.core import (
    DEFAULT_LITERT_MODEL,
    DEFAULT_ONNX_DIR,
    EMBEDDING_SCHEMA_VERSION,
    HF_TORCH_MODEL_ID,
    NATIVE_DIM,
    create_embedder,
    dequantize_int8,
    format_query,
    init_index_schema,
    read_meta,
    truncate_mrl,
    write_meta,
)

_MERGE_COMPAT_KEYS = (
    "schema_version",
    "model_id",
    "max_seq_len",
    "doc_prefix_mode",
    "parent_context_tables",
    "storage",
)

GOLDEN_QUERIES: tuple[tuple[str, str], ...] = (
    ("search", "apixaban oral dosing renal adjustment"),
    ("search", "CURB-65 pneumonia severity score"),
    ("question_answering", "what fiber to treat constipation in pregnancy?"),
    ("question_answering", "which and when for nutrients supplement in pregnancy?"),
    ("search", "fibrilación auricular anticoagulación"),
    ("classification", "specific medication dosing, renal adjustment, or drug interactions"),
)

REQUIRED_META_KEYS = (
    "schema_version",
    "model_id",
    "dim_by_kind",
    "max_seq_len",
    "doc_prefix_mode",
    "doc_prefix_template",
    "storage",
    "parent_context_tables",
    "source_fts_size_bytes",
    "source_fts_mtime_ns",
    "fts_doc_count",
)


def verify_index(
    index_path: Path,
    *,
    fts_db: Optional[Path] = None,
    sample_norms: int = 2000,
    min_norm: float = 0.90,
    max_norm: float = 1.10,
) -> dict[str, Any]:
    """Run structural, metadata, dimension, hash, and norm checks on an index DB."""
    if not index_path.exists():
        raise FileNotFoundError(f"Embedding index not found: {index_path}")

    errors: list[str] = []
    warnings: list[str] = []
    conn = sqlite3.connect(f"file:{index_path}?mode=ro", uri=True)
    try:
        tables = {
            str(r[0])
            for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")
        }
        required_tables = {"embedding_meta", "doc_embeddings", "topic_embeddings"}
        missing_tables = required_tables - tables
        if missing_tables:
            errors.append(f"Missing required tables: {sorted(missing_tables)}")
            return {"ok": False, "errors": errors, "warnings": warnings}

        meta = read_meta(conn)
        if meta.get("schema_version") != str(EMBEDDING_SCHEMA_VERSION):
            errors.append(
                f"schema_version mismatch: got {meta.get('schema_version')!r}, "
                f"expected {str(EMBEDDING_SCHEMA_VERSION)!r}"
            )
        missing_meta = [k for k in REQUIRED_META_KEYS if not meta.get(k)]
        if missing_meta:
            errors.append(f"Missing embedding_meta keys: {missing_meta}")

        expected_dims = json.loads(meta.get("dim_by_kind", "{}")) if meta.get("dim_by_kind") else {}

        # Row counts and dimension checks
        doc_count = int(conn.execute("SELECT COUNT(*) FROM doc_embeddings").fetchone()[0])
        topic_count = int(conn.execute("SELECT COUNT(*) FROM topic_embeddings").fetchone()[0])
        intent_count = (
            int(conn.execute("SELECT COUNT(*) FROM intent_prototypes").fetchone()[0])
            if "intent_prototypes" in tables
            else 0
        )
        kind_counts = {
            str(k): int(cnt)
            for k, cnt in conn.execute("SELECT kind, COUNT(*) FROM doc_embeddings GROUP BY kind")
        }

        for kind, dim, blob_len, cnt in conn.execute(
            "SELECT kind, dim, length(vector), COUNT(*) FROM doc_embeddings GROUP BY kind, dim, length(vector)"
        ):
            if int(dim) != int(blob_len):
                errors.append(
                    f"doc_embeddings kind={kind} dim={dim} != blob length {blob_len} ({cnt} rows)"
                )
            exp = expected_dims.get(str(kind))
            if exp is not None and int(dim) != int(exp):
                errors.append(
                    f"doc_embeddings kind={kind} has dim={dim}, expected dim_by_kind={exp} ({cnt} rows)"
                )

        for dim, blob_len, cnt in conn.execute(
            "SELECT dim, length(vector), COUNT(*) FROM topic_embeddings GROUP BY dim, length(vector)"
        ):
            if int(dim) != int(blob_len):
                errors.append(f"topic_embeddings dim={dim} != blob length {blob_len} ({cnt} rows)")
            exp_t = expected_dims.get("topic")
            if exp_t is not None and int(dim) != int(exp_t):
                errors.append(f"topic_embeddings has dim={dim}, expected {exp_t} ({cnt} rows)")

        # Non-empty content hashes check (critical for future incremental rebuilds)
        empty_doc_hashes = int(
            conn.execute(
                "SELECT COUNT(*) FROM doc_embeddings WHERE content_hash IS NULL OR content_hash = ''"
            ).fetchone()[0]
        )
        empty_topic_hashes = int(
            conn.execute(
                "SELECT COUNT(*) FROM topic_embeddings WHERE content_hash IS NULL OR content_hash = ''"
            ).fetchone()[0]
        )
        if empty_doc_hashes:
            errors.append(f"{empty_doc_hashes} doc_embeddings rows missing content_hash")
        if empty_topic_hashes:
            errors.append(f"{empty_topic_hashes} topic_embeddings rows missing content_hash")

        # Norm & scale checks on sampled rows
        bad_doc_norms = 0
        for dim, scale, raw in conn.execute(
            "SELECT dim, scale, vector FROM doc_embeddings LIMIT ?", (sample_norms,)
        ):
            if float(scale) <= 0.0:
                bad_doc_norms += 1
                continue
            vec = dequantize_int8(bytes(raw), float(scale), int(dim))
            norm = float(np.linalg.norm(vec))
            if not (min_norm <= norm <= max_norm):
                bad_doc_norms += 1
        if bad_doc_norms:
            errors.append(f"{bad_doc_norms} sampled doc_embeddings rows failed scale/norm check")

        bad_topic_norms = 0
        for dim, scale, raw in conn.execute(
            "SELECT dim, scale, vector FROM topic_embeddings LIMIT ?", (sample_norms,)
        ):
            if float(scale) <= 0.0:
                bad_topic_norms += 1
                continue
            vec = dequantize_int8(bytes(raw), float(scale), int(dim))
            norm = float(np.linalg.norm(vec))
            if not (min_norm <= norm <= max_norm):
                bad_topic_norms += 1
        if bad_topic_norms:
            errors.append(f"{bad_topic_norms} sampled topic_embeddings rows failed scale/norm check")

        # Optional compatibility check against source FTS DB
        if fts_db is not None:
            if not fts_db.exists():
                warnings.append(f"FTS DB not found for compatibility check: {fts_db}")
            else:
                fts_stat = fts_db.stat()
                if str(fts_stat.st_size) != meta.get("source_fts_size_bytes"):
                    warnings.append(
                        f"FTS size mismatch (index={meta.get('source_fts_size_bytes')}, "
                        f"disk={fts_stat.st_size}) — index may be stale"
                    )
                fts_conn = sqlite3.connect(f"file:{fts_db}?mode=ro", uri=True)
                try:
                    stub_overlap = int(
                        fts_conn.execute(
                            "SELECT COUNT(*) FROM fts_docs WHERE kind = 1 AND TRIM(body) = TRIM(heading)"
                        ).fetchone()[0]
                    )
                    if meta.get("skip_empty_stubs") == "true" and stub_overlap > 0:
                        bad_stubs = 0
                        sample_stubs = [
                            (str(r[0]), str(r[1] or ""))
                            for r in fts_conn.execute(
                                "SELECT entity_id, section_id FROM fts_docs WHERE kind = 1 AND TRIM(body) = TRIM(heading) LIMIT 200"
                            )
                        ]
                        for eid, sid in sample_stubs:
                            hit = conn.execute(
                                "SELECT 1 FROM doc_embeddings WHERE kind = 1 AND entity_id = ? AND section_id = ? LIMIT 1",
                                (eid, sid),
                            ).fetchone()
                            if hit is not None:
                                bad_stubs += 1
                        if bad_stubs:
                            errors.append(f"{bad_stubs} sampled empty heading stubs unexpectedly indexed")
                finally:
                    fts_conn.close()

        return {
            "ok": not errors,
            "errors": errors,
            "warnings": warnings,
            "counts": {
                "topics": topic_count,
                "doc_chunks": doc_count,
                "doc_chunks_by_kind": kind_counts,
                "intent_prototypes": intent_count,
            },
            "meta": meta,
        }
    finally:
        conn.close()


def check_golden_parity(
    golden_path: Path,
    embedder: Any,
    *,
    min_cosine: float = 0.97,
) -> dict[str, Any]:
    """Compare live embedder query vectors against exported golden vectors."""
    data = json.loads(golden_path.read_text(encoding="utf-8"))
    entries = data["entries"]
    prompts = [e["formatted_prompt"] for e in entries]
    live_vecs = embedder.embed_texts(prompts, batch_size=len(prompts))
    cosines: list[dict[str, Any]] = []
    min_seen = 1.0
    for entry, live_vec in zip(entries, live_vecs):
        ref = np.asarray(entry["vector_768"], dtype=np.float32)
        ref_norm = float(np.linalg.norm(ref)) or 1.0
        cur_norm = float(np.linalg.norm(live_vec)) or 1.0
        cos = float(np.dot(ref / ref_norm, live_vec / cur_norm))
        min_seen = min(min_seen, cos)
        cosines.append({
            "task": entry["task"],
            "query": entry["query"],
            "cosine_768": round(cos, 5),
        })
    return {
        "ok": min_seen >= min_cosine,
        "min_cosine": round(min_seen, 5),
        "threshold": min_cosine,
        "reference_runtime": data.get("runtime", ""),
        "details": cosines,
    }


def export_golden_vectors(
    output_path: Path,
    embedder: Any,
    *,
    runtime: str,
) -> Path:
    prompts = [format_query(q, task=task) for task, q in GOLDEN_QUERIES]
    vecs = embedder.embed_texts(prompts, batch_size=len(prompts))
    vecs_768 = truncate_mrl(vecs, NATIVE_DIM)
    entries = [
        {
            "task": task,
            "query": query,
            "formatted_prompt": prompt,
            "vector_768": [round(float(x), 6) for x in vec],
        }
        for (task, query), prompt, vec in zip(GOLDEN_QUERIES, prompts, vecs_768)
    ]
    payload = {
        "runtime": runtime,
        "dim": NATIVE_DIM,
        "entries": entries,
    }
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")
    return output_path


def merge_shards(
    output_path: Path,
    shard_paths: Sequence[Path],
    *,
    base_db: Optional[Path] = None,
    overwrite: bool = False,
) -> dict[str, Any]:
    """Merge multiple compatible shard DBs (from Kaggle 2x T4 / TPU v5e-8) into one DB."""
    if not shard_paths:
        raise ValueError("Provide at least one shard DB to merge")
    for p in shard_paths:
        if not p.exists():
            raise FileNotFoundError(f"Shard DB not found: {p}")
    if base_db is not None and not base_db.exists():
        raise FileNotFoundError(f"Base DB not found: {base_db}")
    if output_path.exists():
        if not overwrite:
            raise FileExistsError(f"Output DB already exists: {output_path}. Pass --overwrite to replace.")
        output_path.unlink()

    output_path.parent.mkdir(parents=True, exist_ok=True)
    if base_db is not None:
        shutil.copy2(base_db, output_path)
        out_conn = sqlite3.connect(str(output_path))
        init_index_schema(out_conn)
    else:
        out_conn = sqlite3.connect(str(output_path))
        init_index_schema(out_conn)

    try:
        ref_meta = read_meta(out_conn)
        for shard_path in shard_paths:
            shard_conn = sqlite3.connect(f"file:{shard_path}?mode=ro", uri=True)
            try:
                shard_meta = read_meta(shard_conn)
                if not ref_meta:
                    ref_meta = dict(shard_meta)
                    write_meta(out_conn, ref_meta)
                else:
                    for key in _MERGE_COMPAT_KEYS:
                        if key in ref_meta and key in shard_meta and str(ref_meta[key]) != str(shard_meta[key]):
                            raise ValueError(
                                f"Cannot merge {shard_path}: {key} mismatch "
                                f"(reference={ref_meta[key]!r}, shard={shard_meta[key]!r})"
                            )
                doc_rows = shard_conn.execute(
                    "SELECT kind, entity_id, section_id, chunk_idx, topic_subtype, "
                    "topic_title, heading, content_hash, dim, scale, vector FROM doc_embeddings"
                ).fetchall()
                if doc_rows:
                    out_conn.executemany(
                        "INSERT OR REPLACE INTO doc_embeddings("
                        "kind, entity_id, section_id, chunk_idx, topic_subtype, "
                        "topic_title, heading, content_hash, dim, scale, vector) "
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        doc_rows,
                    )
                topic_rows = shard_conn.execute(
                    "SELECT topic_id, topic_subtype, title, content_hash, dim, scale, vector "
                    "FROM topic_embeddings"
                ).fetchall()
                if topic_rows:
                    out_conn.executemany(
                        "INSERT OR REPLACE INTO topic_embeddings("
                        "topic_id, topic_subtype, title, content_hash, dim, scale, vector) "
                        "VALUES (?, ?, ?, ?, ?, ?, ?)",
                        topic_rows,
                    )
                shard_tables = {
                    str(r[0])
                    for r in shard_conn.execute("SELECT name FROM sqlite_master WHERE type='table'")
                }
                if "intent_prototypes" in shard_tables:
                    intent_rows = shard_conn.execute(
                        "SELECT intent_id, label, prompt_text, dim, scale, vector FROM intent_prototypes"
                    ).fetchall()
                    if intent_rows:
                        out_conn.execute(
                            "CREATE TABLE IF NOT EXISTS intent_prototypes ("
                            "intent_id TEXT PRIMARY KEY, label TEXT NOT NULL, prompt_text TEXT NOT NULL, "
                            "dim INTEGER NOT NULL, scale REAL NOT NULL, vector BLOB NOT NULL)"
                        )
                        out_conn.executemany(
                            "INSERT OR REPLACE INTO intent_prototypes("
                            "intent_id, label, prompt_text, dim, scale, vector) VALUES (?, ?, ?, ?, ?, ?)",
                            intent_rows,
                        )
                out_conn.commit()
            finally:
                shard_conn.close()

        total_docs = int(out_conn.execute("SELECT COUNT(*) FROM doc_embeddings").fetchone()[0])
        total_sec = int(out_conn.execute("SELECT COUNT(*) FROM doc_embeddings WHERE kind = 1").fetchone()[0])
        total_topics = int(out_conn.execute("SELECT COUNT(*) FROM topic_embeddings").fetchone()[0])
        out_tables = {
            str(r[0])
            for r in out_conn.execute("SELECT name FROM sqlite_master WHERE type='table'")
        }
        total_intents = (
            int(out_conn.execute("SELECT COUNT(*) FROM intent_prototypes").fetchone()[0])
            if "intent_prototypes" in out_tables
            else 0
        )
        eff_tier = "full" if total_sec > 0 else "core"
        write_meta(
            out_conn,
            {
                "built_at": datetime.now(timezone.utc).isoformat(),
                "docs_embedded": total_docs,
                "topics_embedded": total_topics,
                "tier": eff_tier,
                "shard": "",
                "merged_shards": len(shard_paths),
            },
        )
        out_conn.commit()
        return {
            "output": str(output_path),
            "shards_merged": len(shard_paths),
            "docs": total_docs,
            "topics": total_topics,
            "intent_prototypes": total_intents,
        }
    finally:
        out_conn.close()


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Verify clinref_embeddings.db or export golden vectors.")
    sub = parser.add_subparsers(dest="command", required=True)

    p_exp = sub.add_parser("export-golden", help="Export golden query vectors for cross-runtime parity.")
    p_exp.add_argument("--output", type=Path, default=Path("golden_vectors.json"))
    p_exp.add_argument("--runtime", choices=("onnx", "litert", "torch"), default="onnx")
    p_exp.add_argument("--backend", choices=("cpu", "gpu"), default="cpu")
    p_exp.add_argument("--device", type=str, default="cuda")
    p_exp.add_argument("--dtype", type=str, default="auto")
    p_exp.add_argument("--hf-model-id", type=str, default=HF_TORCH_MODEL_ID)
    p_exp.add_argument("--model-path", type=Path, default=DEFAULT_LITERT_MODEL)
    p_exp.add_argument("--onnx-dir", type=Path, default=DEFAULT_ONNX_DIR)
    p_exp.add_argument("--max-seq-len", type=int, default=512)
    p_exp.add_argument("--threads", type=int, default=8)

    p_ver = sub.add_parser("verify", help="Verify an embedding index DB.")
    p_ver.add_argument("--index", type=Path, required=True)
    p_ver.add_argument("--fts-db", type=Path, default=None)
    p_ver.add_argument("--sample-norms", type=int, default=2000)
    p_ver.add_argument("--golden-vectors", type=Path, default=None)
    p_ver.add_argument("--min-cosine", type=float, default=0.97)
    p_ver.add_argument("--runtime", choices=("onnx", "litert", "torch"), default="torch")
    p_ver.add_argument("--backend", choices=("cpu", "gpu"), default="cpu")
    p_ver.add_argument("--device", type=str, default="cuda")
    p_ver.add_argument("--dtype", type=str, default="auto")
    p_ver.add_argument("--hf-model-id", type=str, default=HF_TORCH_MODEL_ID)
    p_ver.add_argument("--model-path", type=Path, default=DEFAULT_LITERT_MODEL)
    p_ver.add_argument("--onnx-dir", type=Path, default=DEFAULT_ONNX_DIR)
    p_ver.add_argument("--max-seq-len", type=int, default=2048)
    p_ver.add_argument("--threads", type=int, default=8)

    p_mrg = sub.add_parser("merge-shards", help="Merge shard DBs into a single clinref_embeddings.db.")
    p_mrg.add_argument("--output", type=Path, required=True)
    p_mrg.add_argument("--base-db", type=Path, default=None, help="Optional core DB to seed output from")
    p_mrg.add_argument("--shards", type=Path, nargs="+", required=True)
    p_mrg.add_argument("--overwrite", action="store_true")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.command == "merge-shards":
        summary = merge_shards(
            args.output,
            args.shards,
            base_db=args.base_db,
            overwrite=args.overwrite,
        )
        print(json.dumps(summary, indent=2))
        return 0
    if args.command == "export-golden":
        embedder = create_embedder(
            args.runtime,
            backend=args.backend,
            device=args.device,
            dtype=args.dtype,
            threads=args.threads,
            max_seq_len=args.max_seq_len,
            model_path=args.model_path,
            hf_model_id=args.hf_model_id,
            onnx_dir=args.onnx_dir,
        )
        try:
            out = export_golden_vectors(args.output, embedder, runtime=args.runtime)
            print(f"Exported {len(GOLDEN_QUERIES)} golden query vectors to {out}")
        finally:
            embedder.close()
        return 0

    report = verify_index(
        args.index,
        fts_db=args.fts_db,
        sample_norms=args.sample_norms,
    )
    print(json.dumps({"index_check": {k: v for k, v in report.items() if k != "meta"}}, indent=2))
    ok = bool(report["ok"])

    if args.golden_vectors is not None:
        embedder = create_embedder(
            args.runtime,
            backend=args.backend,
            device=args.device,
            dtype=args.dtype,
            threads=args.threads,
            max_seq_len=args.max_seq_len,
            model_path=args.model_path,
            hf_model_id=args.hf_model_id,
            onnx_dir=args.onnx_dir,
        )
        try:
            parity = check_golden_parity(
                args.golden_vectors,
                embedder,
                min_cosine=args.min_cosine,
            )
            print(json.dumps({"golden_parity": parity}, indent=2))
            ok = ok and bool(parity["ok"])
        finally:
            embedder.close()

    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
