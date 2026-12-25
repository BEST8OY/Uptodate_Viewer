"""Local EmbeddingGemma 2 text embedding helpers for ClinRef.

This module is intentionally standalone from the LangGraph agent so offline index
builders and benchmarks can reuse the exact prompt formatting and vector storage
logic without pulling in LLM dependencies.

Supported local runtimes:
- ``litert``: LiteRT-LM Python package using the ``.litertlm`` bundle (same
  runtime family as the KMP app).
- ``onnx``: ONNX Runtime + Hugging Face ``tokenizers`` using the quantized
  ``onnx-community/embeddinggemma-2-ONNX`` export (CPU friendly).

Model facts (EmbeddingGemma 2 text 270M):
- 768 native dimensions, Matryoshka truncation to 512/256/128 (renormalized).
- Asymmetric retrieval prefixes are mandatory for best quality:
  query   = "task: search result | query: {query}"
  document = "title: {title} | text: {content}"
"""
from __future__ import annotations

import hashlib
import sqlite3
import tempfile
from pathlib import Path
from typing import Any, Iterable, Mapping, Optional, Sequence

import numpy as np

PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_LITERT_MODEL = PROJECT_ROOT / "models" / "embeddinggemma-2-text-270m.litertlm"
DEFAULT_ONNX_DIR = PROJECT_ROOT / "models" / "onnx"
DEFAULT_LITERT_MODEL_FILENAME = "embeddinggemma-2-text-270m.litertlm"
DEFAULT_ONNX_FILENAME = "model_q4.onnx"

MODEL_ID = "embeddinggemma-2-text-270m"
MODEL_URL = (
    "https://huggingface.co/litert-community/"
    "embeddinggemma-2-text-270m-litert-lm"
)
NATIVE_DIM = 768
SUPPORTED_DIMS = (128, 256, 512, 768)
QUERY_TASK_PREFIX = "task: search result | query: "
DOCUMENT_PREFIX = "title: {title} | text: {content}"
EMBEDDING_SCHEMA_VERSION = 1

# Boilerplate headings that add little semantic signal for topic-level summaries.
_TOPIC_SKIP_HEADING_PREFIXES = (
    "alert: us boxed warning",
    "brand names",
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
    "patient information",
    "topic outline",
    "more on this topic",
    "disclaimer",
)


# ---------------------------------------------------------------------------
# Prompt formatting
# ---------------------------------------------------------------------------

def _trim_text(value: Optional[str]) -> str:
    return (value or "").strip()


def format_query(text: str) -> str:
    """Format a query with EmbeddingGemma's asymmetric search task prefix."""
    return f"{QUERY_TASK_PREFIX}{_trim_text(text)}"


def format_document(title: Optional[str], content: Optional[str]) -> str:
    """Format a document as ``title: ... | text: ...`` (trimmed)."""
    clean_title = _trim_text(title) or "none"
    clean_content = _trim_text(content)
    return f"title: {clean_title} | text: {clean_content}"


def format_fts_doc(row: Mapping[str, Any]) -> str:
    """Format an ``fts_docs`` row (kind 1/2/3) as an embedding document."""
    kind = int(row["kind"])
    topic_title = _trim_text(row["topic_title"])
    heading = _trim_text(row["heading"])
    body = _trim_text(row["body"])

    if kind == 1:
        heading_display = heading.replace(" > ", " — ")
        if heading_display and heading_display.lower() != topic_title.lower():
            title = f"{topic_title} — {heading_display}" if topic_title else heading_display
        else:
            title = topic_title or heading_display
        content = body or heading_display
    elif kind == 2:
        # Graphic table: topic_title is the table title; heading is a label.
        title = topic_title or heading
        content = body or heading
    else:
        # kind 3: calculator / narrative full body
        title = topic_title or heading
        content = body or heading
    return format_document(title, content)


def build_topic_document(
    rows: Sequence[Mapping[str, Any]],
    *,
    max_chars: int = 520,
    max_heading_chars: int = 240,
    max_headings: int = 12,
) -> str:
    """Build a compact topic-level summary document from grouped fts_docs rows.

    Concatenating early clinical sections and headings gives a cheap semantic
    fingerprint for the topic without embedding the full article on device.
    """
    if not rows:
        return format_document("none", "")
    topic_title = _trim_text(rows[0]["topic_title"])

    # Calculator/narrative topics are already a single compact document.
    if any(int(r["kind"]) == 3 for r in rows):
        row3 = next(r for r in rows if int(r["kind"]) == 3)
        return format_document(topic_title, _trim_text(row3["body"])[:max_chars])

    headings: list[str] = []
    seen_headings: set[str] = set()
    heading_budget = max_heading_chars
    snippets: list[str] = []
    body_budget = max_chars

    for row in rows:
        heading = _trim_text(row["heading"])
        heading_lower = heading.lower()
        if not heading or any(
            heading_lower == prefix or heading_lower.startswith(prefix + ":")
            for prefix in _TOPIC_SKIP_HEADING_PREFIXES
        ):
            continue
        display = heading.replace(" > ", ": ")
        if display not in seen_headings:
            piece = display
            if headings:
                piece = "; " + piece
            if len(piece) <= heading_budget and len(headings) < max_headings:
                seen_headings.add(display)
                headings.append(display)
                heading_budget -= len(piece)
        body = _trim_text(row["body"])
        if len(body) > 40 and body_budget > 0:
            # Avoid repeating the heading at the start of the snippet.
            if body.lower().startswith(heading_lower):
                body = _trim_text(body[len(heading):])
            if body:
                take = body[:body_budget]
                snippets.append(take)
                body_budget -= len(take)
        if body_budget <= 0 and heading_budget <= 20:
            break

    content_parts: list[str] = []
    if headings:
        content_parts.append("; ".join(headings))
    if snippets:
        content_parts.append(" ".join(snippets))
    content = " ".join(content_parts)[: max_chars + max_heading_chars]
    return format_document(topic_title, content)


# ---------------------------------------------------------------------------
# Matryoshka truncation and int8 vector storage
# ---------------------------------------------------------------------------

def normalize_matrix(vectors: np.ndarray) -> np.ndarray:
    arr = np.asarray(vectors, dtype=np.float32)
    if arr.ndim == 1:
        arr = arr[None, :]
    norms = np.linalg.norm(arr, axis=1, keepdims=True)
    norms[norms == 0] = 1.0
    return arr / norms


def truncate_mrl(vectors: np.ndarray, dim: int) -> np.ndarray:
    """Apply MRL truncation to ``dim`` and re-normalize each row."""
    if dim not in SUPPORTED_DIMS:
        raise ValueError(f"Unsupported dimension {dim}; expected one of {SUPPORTED_DIMS}")
    arr = np.asarray(vectors, dtype=np.float32)
    if arr.ndim == 1:
        arr = arr[None, :]
    if arr.shape[1] < dim:
        raise ValueError(f"Cannot truncate {arr.shape[1]}d vectors to {dim}d")
    return normalize_matrix(arr[:, :dim])


def quantize_int8(vector: np.ndarray) -> tuple[bytes, float]:
    """Per-vector symmetric int8 quantization; returns (bytes, dequant scale)."""
    arr = np.asarray(vector, dtype=np.float32).reshape(-1)
    max_abs = float(np.max(np.abs(arr))) if arr.size else 0.0
    if max_abs == 0.0:
        return bytes(arr.size), 0.0
    scale = max_abs / 127.0
    q = np.clip(np.rint(arr / scale), -127, 127).astype(np.int8)
    return q.tobytes(), scale


def dequantize_int8(raw: bytes, scale: float, dim: int) -> np.ndarray:
    q = np.frombuffer(raw, dtype=np.int8, count=dim).astype(np.float32)
    return q * float(scale)


# ---------------------------------------------------------------------------
# Local embedding engines
# ---------------------------------------------------------------------------

class LiteRtEmbedder:
    """LiteRT-LM local text embedder (CPU or GPU/WebGPU backend)."""

    name = "litert"
    native_dim = NATIVE_DIM

    def __init__(
        self,
        model_path: Path | str = DEFAULT_LITERT_MODEL,
        *,
        backend: str = "cpu",
        threads: int = 8,
        max_seq_len: int = 512,
        cache_dir: Optional[Path | str] = None,
    ) -> None:
        try:
            from litert_lm import (
                Backend,
                EmbeddingEngine,
                EmbeddingOptions,
                InputOverflowStrategy,
                LogSeverity,
                set_min_log_severity,
            )
        except ImportError as exc:  # pragma: no cover - optional dependency
            raise RuntimeError(
                "litert-lm is required for --runtime litert. Install with: "
                "pip install 'litert-lm>=0.21.0'"
            ) from exc

        self.model_path = Path(model_path)
        if not self.model_path.exists():
            raise FileNotFoundError(
                f"LiteRT-LM model not found: {self.model_path}. Download "
                "embeddinggemma-2-text-270m.litertlm from "
                "litert-community/embeddinggemma-2-text-270m-litert-lm."
            )
        self.backend_name = backend.lower()
        if self.backend_name == "gpu":
            backend_obj = Backend.GPU()
        elif self.backend_name == "cpu":
            backend_obj = Backend.CPU(thread_count=threads)
        else:
            raise ValueError(f"Unknown LiteRT backend: {backend}")

        set_min_log_severity(LogSeverity.ERROR)

        if cache_dir is None:
            cache_dir = (
                Path(tempfile.gettempdir())
                / "opencode"
                / f"clinref-litert-{self.backend_name}-{max_seq_len}"
            )
        cache_path = Path(cache_dir)
        cache_path.mkdir(parents=True, exist_ok=True)

        self._options_cls = EmbeddingOptions
        self._overflow_strategy = InputOverflowStrategy.TRUNCATE
        self._engine = EmbeddingEngine(
            model_path=str(self.model_path),
            backend=backend_obj,
            cache_dir=str(cache_path),
            max_input_length=max_seq_len,
        )

    def embed_texts(
        self,
        texts: Sequence[str],
        *,
        batch_size: int = 16,
    ) -> np.ndarray:
        if not texts:
            return np.zeros((0, NATIVE_DIM), dtype=np.float32)
        options = self._options_cls(
            normalize=True,
            output_size=NATIVE_DIM,
            input_overflow_strategy=self._overflow_strategy,
        )
        chunks: list[np.ndarray] = []
        for start in range(0, len(texts), batch_size):
            batch = [_trim_text(t) for t in texts[start : start + batch_size]]
            responses = self._engine.compute_embedding_batch(batch, options)
            arr = np.asarray([r.embedding for r in responses], dtype=np.float32)
            chunks.append(normalize_matrix(arr))
        return np.concatenate(chunks, axis=0)

    def close(self) -> None:
        self._engine.close()


class OnnxEmbedder:
    """Quantized ONNX Runtime embedder using the community ONNX export."""

    name = "onnx"
    native_dim = NATIVE_DIM

    def __init__(
        self,
        model_dir: Path | str = DEFAULT_ONNX_DIR,
        *,
        threads: int = 8,
        max_seq_len: int = 512,
        model_filename: str = DEFAULT_ONNX_FILENAME,
    ) -> None:
        try:
            import onnxruntime as ort
            from tokenizers import Tokenizer
        except ImportError as exc:  # pragma: no cover - optional dependency
            raise RuntimeError(
                "onnxruntime and tokenizers are required for --runtime onnx. "
                "Install with: pip install onnxruntime tokenizers"
            ) from exc

        model_dir = Path(model_dir)
        model_path = model_dir / model_filename
        tokenizer_path = model_dir / "tokenizer.json"
        if not model_path.exists() or not tokenizer_path.exists():
            raise FileNotFoundError(
                f"ONNX model files not found in {model_dir}. Expected "
                f"{model_filename} (+ _data) and tokenizer.json from "
                "onnx-community/embeddinggemma-2-ONNX."
            )

        session_options = ort.SessionOptions()
        session_options.intra_op_num_threads = threads
        session_options.inter_op_num_threads = 1
        self._session = ort.InferenceSession(
            str(model_path),
            sess_options=session_options,
            providers=["CPUExecutionProvider"],
        )
        self._input_names = {i.name for i in self._session.get_inputs()}
        self._tokenizer = Tokenizer.from_file(str(tokenizer_path))
        self._tokenizer.enable_truncation(max_length=max_seq_len)
        self._max_seq_len = max_seq_len
        self.model_path = model_path

    def embed_texts(
        self,
        texts: Sequence[str],
        *,
        batch_size: int = 32,
    ) -> np.ndarray:
        if not texts:
            return np.zeros((0, NATIVE_DIM), dtype=np.float32)
        encodings = self._tokenizer.encode_batch([_trim_text(t) for t in texts])
        ids_list = [enc.ids[: self._max_seq_len] for encodings_item in encodings
                    for enc in [encodings_item]]
        order = sorted(range(len(ids_list)), key=lambda idx: len(ids_list[idx]))
        result = np.zeros((len(texts), NATIVE_DIM), dtype=np.float32)

        for start in range(0, len(order), batch_size):
            batch_indices = order[start : start + batch_size]
            batch_ids = [ids_list[i] for i in batch_indices]
            max_len = max(1, max(len(ids) for ids in batch_ids))
            input_ids = np.zeros((len(batch_indices), max_len), dtype=np.int64)
            attention_mask = np.zeros_like(input_ids)
            for row_idx, ids in enumerate(batch_ids):
                if ids:
                    input_ids[row_idx, : len(ids)] = ids
                    attention_mask[row_idx, : len(ids)] = 1
            feeds: dict[str, np.ndarray] = {
                "input_ids": input_ids,
                "attention_mask": attention_mask,
            }
            empty_features = np.zeros((0, 512), dtype=np.float32)
            for feature_name in ("image_features", "video_features", "audio_features"):
                if feature_name in self._input_names:
                    feeds[feature_name] = empty_features
            outputs = self._session.run(["sentence_embedding"], feeds)
            embeddings = normalize_matrix(outputs[0])
            for row_idx, original_idx in enumerate(batch_indices):
                result[original_idx] = embeddings[row_idx]
        return result

    def close(self) -> None:
        self._session = None  # type: ignore[assignment]


def create_embedder(
    runtime: str = "litert",
    *,
    backend: str = "cpu",
    threads: int = 8,
    max_seq_len: int = 512,
    model_path: Optional[Path | str] = None,
    onnx_dir: Optional[Path | str] = None,
    litert_cache_dir: Optional[Path | str] = None,
) -> LiteRtEmbedder | OnnxEmbedder:
    runtime = runtime.lower()
    if runtime == "litert":
        return LiteRtEmbedder(
            model_path or DEFAULT_LITERT_MODEL,
            backend=backend,
            threads=threads,
            max_seq_len=max_seq_len,
            cache_dir=litert_cache_dir,
        )
    if runtime == "onnx":
        return OnnxEmbedder(
            onnx_dir or DEFAULT_ONNX_DIR,
            threads=threads,
            max_seq_len=max_seq_len,
        )
    raise ValueError(f"Unknown embedding runtime: {runtime}")


# ---------------------------------------------------------------------------
# Optional SQLite vector cache for evaluation / incremental builds
# ---------------------------------------------------------------------------

class VectorCache:
    """Tiny SQLite-backed float32 768d vector cache keyed by namespace+text hash."""

    def __init__(self, path: Path | str) -> None:
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._conn = sqlite3.connect(str(self.path))
        self._conn.execute(
            """
            CREATE TABLE IF NOT EXISTS embedding_cache (
                cache_key TEXT PRIMARY KEY,
                dim INTEGER NOT NULL,
                vector BLOB NOT NULL
            )
            """
        )
        self._conn.commit()

    @staticmethod
    def make_key(namespace: str, text: str) -> str:
        digest = hashlib.sha1(text.encode("utf-8")).hexdigest()
        return f"{namespace}|{digest}"

    def get_many(self, keys: Sequence[str]) -> dict[str, np.ndarray]:
        found: dict[str, np.ndarray] = {}
        unique = list(dict.fromkeys(keys))
        for start in range(0, len(unique), 500):
            chunk = unique[start : start + 500]
            placeholders = ",".join("?" for _ in chunk)
            rows = self._conn.execute(
                f"SELECT cache_key, dim, vector FROM embedding_cache "
                f"WHERE cache_key IN ({placeholders})",
                chunk,
            ).fetchall()
            for key, dim, raw in rows:
                found[key] = np.frombuffer(raw, dtype=np.float32, count=int(dim)).copy()
        return found

    def put_many(self, entries: Mapping[str, np.ndarray]) -> None:
        if not entries:
            return
        rows = []
        for key, vec in entries.items():
            arr = np.asarray(vec, dtype=np.float32).reshape(-1)
            rows.append((key, int(arr.size), arr.tobytes()))
        self._conn.executemany(
            "INSERT OR REPLACE INTO embedding_cache(cache_key, dim, vector) "
            "VALUES (?, ?, ?)",
            rows,
        )
        self._conn.commit()

    def close(self) -> None:
        self._conn.close()


# ---------------------------------------------------------------------------
# SQLite index schema
# ---------------------------------------------------------------------------

INDEX_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS embedding_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS doc_embeddings (
    doc_id INTEGER PRIMARY KEY,
    kind INTEGER NOT NULL,
    entity_id TEXT NOT NULL,
    section_id TEXT,
    topic_subtype TEXT NOT NULL,
    topic_title TEXT NOT NULL,
    heading TEXT NOT NULL,
    dim INTEGER NOT NULL,
    scale REAL NOT NULL,
    vector BLOB NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_doc_embeddings_entity_kind
    ON doc_embeddings(kind, entity_id);

CREATE TABLE IF NOT EXISTS topic_embeddings (
    topic_id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    dim INTEGER NOT NULL,
    scale REAL NOT NULL,
    vector BLOB NOT NULL
);
"""


def init_index_schema(conn: sqlite3.Connection) -> None:
    conn.executescript(INDEX_SCHEMA_SQL)


def write_meta(conn: sqlite3.Connection, meta: Mapping[str, Any]) -> None:
    conn.executemany(
        "INSERT OR REPLACE INTO embedding_meta(key, value) VALUES (?, ?)",
        [(str(k), str(v)) for k, v in meta.items()],
    )
    conn.commit()


def read_meta(conn: sqlite3.Connection) -> dict[str, str]:
    return {
        str(key): str(value)
        for key, value in conn.execute("SELECT key, value FROM embedding_meta")
    }
