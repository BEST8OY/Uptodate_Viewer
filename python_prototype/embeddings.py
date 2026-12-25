"""Local EmbeddingGemma 2 text embedding helpers for ClinRef.

This module is intentionally standalone from the LangGraph agent so offline index
builders and benchmarks can reuse the exact prompt formatting, chunking, MRL
truncation, quantization, and vector storage logic without pulling in LLM
dependencies.

Supported runtimes:
- ``torch``: PyTorch / sentence-transformers CUDA (or CPU) backend for batched
  workstation/Colab builds. NEVER uses ``float16`` (uses ``bfloat16`` when
  supported, otherwise ``float32``).
- ``litert``: LiteRT-LM Python package using the ``.litertlm`` bundle (same
  runtime family as the KMP app).
- ``onnx``: ONNX Runtime + Hugging Face ``tokenizers`` using the quantized
  ``onnx-community/embeddinggemma-2-ONNX`` export (CPU friendly).

Model facts (EmbeddingGemma 2 text 270M, Apache 2.0):
- 768 native dimensions, Matryoshka truncation to 512/256/128 (renormalized).
- Native 8,192-token context window; Milestone 2 builds at ``max_seq_len=2048``
  with sliding-window chunking for outliers.
- Task instruction prefixes steer query embeddings:
  - ``search``:              "task: search result | query: {query}"
  - ``question_answering``:  "task: question answering | query: {query}"
  - ``classification``:      "task: classification | query: {query}"
  - ``sentence_similarity``: "task: sentence similarity | query: {query}"
- Document prefix variants (A/B-tested in Milestone 3):
  - ``v1_plain``: "title: {title} | text: {content}"
  - ``v2_task``:  "task: search result | title: {title} | text: {content}"
"""
from __future__ import annotations

import hashlib
import sqlite3
import tempfile
import time
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

import numpy as np

PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_LITERT_MODEL = PROJECT_ROOT / "models" / "embeddinggemma-2-text-270m.litertlm"
DEFAULT_ONNX_DIR = PROJECT_ROOT / "models" / "onnx"
DEFAULT_LITERT_MODEL_FILENAME = "embeddinggemma-2-text-270m.litertlm"
DEFAULT_ONNX_FILENAME = "model_q4.onnx"

MODEL_ID = "embeddinggemma-2-text-270m"
HF_TORCH_MODEL_ID = "google/embeddinggemma-2"
MODEL_URL = (
    "https://huggingface.co/litert-community/"
    "embeddinggemma-2-text-270m-litert-lm"
)
NATIVE_DIM = 768
SUPPORTED_DIMS = (128, 256, 512, 768)
EMBEDDING_SCHEMA_VERSION = 1
TOPIC_SUMMARY_VERSION = 2  # Prioritizes "Summary and Recommendations" + H1/H2 outline

TASK_PREFIXES: dict[str, str] = {
    "search": "task: search result | query: ",
    "question_answering": "task: question answering | query: ",
    "classification": "task: classification | query: ",
    "sentence_similarity": "task: sentence similarity | query: ",
}
QUERY_TASK_PREFIX = TASK_PREFIXES["search"]

DOC_PREFIX_TEMPLATES: dict[str, str] = {
    "v1_plain": "title: {title} | text: {content}",
    "v2_task": "task: search result | title: {title} | text: {content}",
}
DEFAULT_DOC_PREFIX_MODE = "v1_plain"
DOCUMENT_PREFIX = DOC_PREFIX_TEMPLATES[DEFAULT_DOC_PREFIX_MODE]

# Subtype priority when selecting diverse parent topics for kind=2 table context.
PARENT_SUBTYPE_PRIORITY: dict[str, int] = {
    "medical_review": 0,
    "medical_society_guidelines": 1,
    "drug_general": 2,
    "drug_pediatric": 3,
    "medical_basics": 4,
    "medical_patient": 5,
    "drug_patient": 6,
    "drug_international": 7,
}

# Precomputed zero-LLM classification prototypes (task: classification | query: ...).
DEFAULT_INTENT_PROTOTYPES: tuple[tuple[str, str, str], ...] = (
    (
        "drug_monograph",
        "Drug dosing / monograph",
        "specific medication dosing, renal or hepatic adjustment, contraindications, adverse effects, or drug-drug interactions",
    ),
    (
        "table_criteria",
        "Reference table / criteria",
        "reference table, comparison chart, dosing table, diagnostic criteria, staging, or clinical severity score point values",
    ),
    (
        "pediatric",
        "Pediatric population",
        "infants, neonates, children, adolescents, pediatric dosing, or childhood medical management",
    ),
    (
        "pregnancy_lactation",
        "Pregnancy / lactation",
        "pregnant patients, prenatal care, obstetrics, postpartum, lactation, breastfeeding, or teratogenic safety",
    ),
    (
        "diagnostic_workup",
        "Diagnosis / workup",
        "clinical presentation, differential diagnosis, laboratory testing, imaging, diagnostic criteria, or initial evaluation",
    ),
    (
        "management",
        "Treatment / management",
        "first-line therapy, initial treatment, pharmacologic and nonpharmacologic management, or follow-up guidelines",
    ),
)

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

# Default approximate char-per-token ratios used for conservative outlier chunking.
_CHARS_PER_TOKEN_PROSE = 3.5
_CHARS_PER_TOKEN_TABLE = 2.5
DEFAULT_MAX_CHUNKS = 16


# ---------------------------------------------------------------------------
# Prompt formatting, hashing & chunking
# ---------------------------------------------------------------------------

def _trim_text(value: Optional[str]) -> str:
    return (value or "").strip()


def compute_content_hash(text: str) -> str:
    """Deterministic 64-bit SHA-256 hex digest for incremental rebuild checks."""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


def doc_natural_key(
    kind: int,
    entity_id: str,
    section_id: Optional[str],
    chunk_idx: int = 0,
) -> tuple[int, str, str, int]:
    """Stable key across ``clinref_fts5.db`` rebuilds where ``fts_docs.id`` may shift."""
    return (int(kind), str(entity_id), str(section_id or ""), int(chunk_idx))


def format_query(text: str, *, task: str = "search") -> str:
    """Format a query with EmbeddingGemma's task instruction prefix."""
    key = task.lower().strip()
    if key not in TASK_PREFIXES:
        raise ValueError(f"Unsupported task {task!r}; expected one of {tuple(TASK_PREFIXES)}")
    return f"{TASK_PREFIXES[key]}{_trim_text(text)}"


def format_document(
    title: Optional[str],
    content: Optional[str],
    *,
    doc_prefix_mode: str = DEFAULT_DOC_PREFIX_MODE,
) -> str:
    """Format a document using ``v1_plain`` or ``v2_task`` template."""
    if doc_prefix_mode not in DOC_PREFIX_TEMPLATES:
        raise ValueError(
            f"Unsupported doc_prefix_mode {doc_prefix_mode!r}; "
            f"expected one of {tuple(DOC_PREFIX_TEMPLATES)}"
        )
    clean_title = _trim_text(title) or "none"
    clean_content = _trim_text(content)
    return DOC_PREFIX_TEMPLATES[doc_prefix_mode].format(
        title=clean_title,
        content=clean_content,
    )


def _normalize_parent_label(title: str) -> str:
    clean = _trim_text(title)
    for prefix in ("Patient education: ", "patient education: "):
        if clean.startswith(prefix):
            clean = clean[len(prefix):]
    for suffix in (" (The Basics)", " (Beyond the Basics)", " (the basics)", " (beyond the basics)"):
        if clean.endswith(suffix):
            clean = clean[: -len(suffix)]
    return clean.strip()


def format_parent_context_prefix(
    parent_titles: Optional[Sequence[tuple[str, str]]],
    *,
    max_parents: int = 16,
    max_chars: int = 800,
) -> str:
    """Format diverse ``(topic_title, table_label)`` parent cues for kind=2 tables.

    Strips repetitive ``Patient education:`` / ``(The Basics)`` / ``(Beyond the Basics)``
    wrappers before deduplicating so shared tables capture far more distinct clinical
    contexts (e.g. constipation, high-fiber diet, pregnancy) inside ~100 tokens.
    """
    if not parent_titles:
        return ""
    parts: list[str] = []
    seen: set[str] = set()
    used = 0
    for title, label in parent_titles:
        clean_title = _normalize_parent_label(title)
        if not clean_title:
            continue
        low = clean_title.lower()
        if low in seen:
            continue
        seen.add(low)
        clean_label = _trim_text(label)
        piece = f"{clean_title} ({clean_label})" if clean_label else clean_title
        sep_len = 2 if parts else 0
        if parts and used + sep_len + len(piece) > max_chars:
            break
        parts.append(piece)
        used += sep_len + len(piece)
        if len(parts) >= max_parents:
            break
    if not parts:
        return ""
    return f"Related topics: {'; '.join(parts)}."


def split_text_chunks(
    text: str,
    *,
    max_chars: int,
    overlap_chars: int = 400,
    max_chunks: int = DEFAULT_MAX_CHUNKS,
) -> list[str]:
    """Split oversized text cleanly on newline/space boundaries with overlap."""
    clean = _trim_text(text)
    if not clean or max_chars <= 0 or len(clean) <= max_chars:
        return [clean]
    effective_overlap = min(max(0, overlap_chars), max_chars // 3)
    chunks: list[str] = []
    start = 0
    length = len(clean)
    while start < length and len(chunks) < max_chunks:
        end = min(length, start + max_chars)
        if end < length:
            # Prefer breaking on a newline, then space, in the trailing 25% window.
            floor = start + (max_chars * 3) // 4
            cut = clean.rfind("\n", floor, end)
            if cut == -1:
                cut = clean.rfind(" ", floor, end)
            if cut > floor:
                end = cut
        chunk = clean[start:end].strip()
        if chunk:
            chunks.append(chunk)
        if end >= length:
            break
        next_start = max(end - effective_overlap, start + 1)
        start = next_start
    return chunks or [clean[:max_chars]]


def extract_fts_doc_title_and_content(
    row: Mapping[str, Any],
    *,
    parent_titles: Optional[Sequence[tuple[str, str]]] = None,
) -> tuple[str, str]:
    """Return ``(title, content)`` for an ``fts_docs`` row (kinds 1/2/3/4)."""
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
        # Graphic table: enrich body with diverse parent-topic context from graphic_topics.
        title = topic_title or heading
        parent_prefix = format_parent_context_prefix(parent_titles)
        base_body = body or heading
        content = f"{parent_prefix} {base_body}".strip() if parent_prefix else base_body
    elif kind == 4:
        # UI-only non-table graphic (e.g. graphic_algorithm): include subtype label.
        subtype = _trim_text(row.get("topic_subtype")).replace("graphic_", "").replace("_", " ")
        title = topic_title or heading
        prefix = f"[{subtype}] " if subtype else ""
        content = f"{prefix}{body or heading}".strip()
    else:
        # kind 3: calculator / narrative full body
        title = topic_title or heading
        content = body or heading
    return title, content


def format_fts_doc(
    row: Mapping[str, Any],
    *,
    parent_titles: Optional[Sequence[tuple[str, str]]] = None,
    doc_prefix_mode: str = DEFAULT_DOC_PREFIX_MODE,
) -> str:
    """Format an ``fts_docs`` row (kind 1/2/3/4) as a single embedding document."""
    title, content = extract_fts_doc_title_and_content(row, parent_titles=parent_titles)
    return format_document(title, content, doc_prefix_mode=doc_prefix_mode)


def format_fts_doc_chunks(
    row: Mapping[str, Any],
    *,
    max_seq_len: int = 2048,
    parent_titles: Optional[Sequence[tuple[str, str]]] = None,
    doc_prefix_mode: str = DEFAULT_DOC_PREFIX_MODE,
    max_chunks: int = DEFAULT_MAX_CHUNKS,
) -> list[str]:
    """Format an ``fts_docs`` row into 1+ overlapping chunks if it exceeds ``max_seq_len``."""
    kind = int(row["kind"])
    title, content = extract_fts_doc_title_and_content(row, parent_titles=parent_titles)
    ratio = _CHARS_PER_TOKEN_TABLE if kind == 2 else _CHARS_PER_TOKEN_PROSE
    max_content_chars = max(400, int(max_seq_len * ratio) - len(title) - 64)
    # Keep parent context pinned onto every chunk of an oversized table.
    parent_prefix = format_parent_context_prefix(parent_titles) if kind == 2 else ""
    if parent_prefix and content.startswith(parent_prefix):
        raw_body = _trim_text(content[len(parent_prefix):])
        body_budget = max(256, max_content_chars - len(parent_prefix) - 1)
        body_chunks = split_text_chunks(
            raw_body,
            max_chars=body_budget,
            overlap_chars=min(360, body_budget // 4),
            max_chunks=max_chunks,
        )
        return [
            format_document(
                title,
                f"{parent_prefix} {chunk}".strip(),
                doc_prefix_mode=doc_prefix_mode,
            )
            for chunk in body_chunks
        ]
    content_chunks = split_text_chunks(
        content,
        max_chars=max_content_chars,
        overlap_chars=min(400, max_content_chars // 4),
        max_chunks=max_chunks,
    )
    return [
        format_document(title, chunk, doc_prefix_mode=doc_prefix_mode)
        for chunk in content_chunks
    ]


def build_topic_document(
    rows: Sequence[Mapping[str, Any]],
    *,
    max_chars: int = 2000,
    max_heading_chars: int = 600,
    max_headings: int = 28,
    doc_prefix_mode: str = DEFAULT_DOC_PREFIX_MODE,
) -> str:
    """Build a rich topic-level fingerprint from grouped ``fts_docs`` rows.

    Prioritizes ``Summary and Recommendations`` lead prose (present in 8,281
    topics) alongside non-boilerplate outline headings so long clinical reviews
    are represented accurately instead of only their opening 520 characters.
    """
    if not rows:
        return format_document("none", "", doc_prefix_mode=doc_prefix_mode)
    topic_title = _trim_text(rows[0]["topic_title"])

    # Calculator/narrative topics are already a single compact document.
    if any(int(r["kind"]) == 3 for r in rows):
        row3 = next(r for r in rows if int(r["kind"]) == 3)
        return format_document(
            topic_title,
            _trim_text(row3["body"])[:max_chars],
            doc_prefix_mode=doc_prefix_mode,
        )

    headings: list[str] = []
    seen_headings: set[str] = set()
    heading_budget = max_heading_chars
    summary_snippets: list[str] = []
    other_snippets: list[str] = []
    summary_budget = max_chars
    other_budget = max_chars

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
            piece = display if not headings else f"; {display}"
            if len(piece) <= heading_budget and len(headings) < max_headings:
                seen_headings.add(display)
                headings.append(display)
                heading_budget -= len(piece)

        body = _trim_text(row["body"])
        if len(body) <= 40:
            continue
        # Avoid repeating the heading at the start of the snippet.
        if body.lower().startswith(heading_lower):
            body = _trim_text(body[len(heading):]).lstrip("—–-: ")
        if not body:
            continue
        if "summary and recommendations" in heading_lower:
            if summary_budget > 0:
                take = body[:summary_budget]
                summary_snippets.append(take)
                summary_budget -= len(take)
        elif other_budget > 0:
            take = body[:other_budget]
            other_snippets.append(take)
            other_budget -= len(take)

    # Prefer Summary and Recommendations first; top up remaining budget with opening clinical sections.
    snippets: list[str] = []
    remaining = max_chars
    for chunk in summary_snippets:
        if remaining <= 0:
            break
        take = chunk[:remaining]
        snippets.append(take)
        remaining -= len(take)
    for chunk in other_snippets:
        if remaining <= 0:
            break
        take = chunk[:remaining]
        snippets.append(take)
        remaining -= len(take)

    content_parts: list[str] = []
    if headings:
        content_parts.append("; ".join(headings))
    if snippets:
        content_parts.append(" ".join(snippets))
    content = " ".join(content_parts)[: max_chars + max_heading_chars]
    return format_document(topic_title, content, doc_prefix_mode=doc_prefix_mode)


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
# Embedding engines
# ---------------------------------------------------------------------------

def resolve_torch_dtype(torch_mod: Any, *, device: str, requested: Optional[str] = None) -> str:
    """Select a safe dtype for EmbeddingGemma 2 (never ``float16``)."""
    req = (requested or "auto").lower().strip()
    dev = device.lower().strip()
    if req in ("fp16", "float16", "half"):
        raise ValueError(
            "float16 is forbidden for EmbeddingGemma 2 (causes NaN / degraded embeddings). "
            "Use 'float32' on T4 or 'bfloat16' on L4/A100/TPU v5e-1."
        )
    if req != "auto":
        if req not in ("float32", "bfloat16"):
            raise ValueError(f"Unsupported torch dtype {requested!r}; expected auto/float32/bfloat16")
        return req
    if dev in ("tpu", "xla"):
        return "bfloat16"
    if dev.startswith("cuda") and torch_mod.cuda.is_available() and torch_mod.cuda.is_bf16_supported():
        return "bfloat16"
    return "float32"


def parse_static_buckets(raw: Optional[str], *, max_seq_len: int) -> tuple[int, ...]:
    """Parse comma-separated static padding bucket lengths clamped to ``max_seq_len``."""
    if not raw:
        return ()
    buckets = sorted({
        min(max_seq_len, int(part.strip()))
        for part in raw.split(",")
        if part.strip() and int(part.strip()) > 0
    })
    if buckets and buckets[-1] < max_seq_len:
        buckets.append(max_seq_len)
    return tuple(buckets)


def pick_static_bucket(seq_len: int, buckets: Sequence[int], *, max_seq_len: int) -> int:
    """Return the smallest fixed bucket length >= ``seq_len`` (else ``max_seq_len``)."""
    for bucket in buckets:
        if seq_len <= bucket:
            return int(bucket)
    return int(max_seq_len)


class TorchEmbedder:
    """PyTorch / sentence-transformers backend for CUDA, CPU, MPS, or TPU v5e-1.

    Loads ``google/embeddinggemma-2`` text-only (``vision_config=None``,
    ``audio_config=None``) and explicitly disables ``prompt_name`` so our manual
    task/document prefixes are never double-prefixed.

    When ``device="tpu"`` (or ``"xla"``), uses ``torch_xla`` with ``bfloat16``
    and fixed static shape buckets (both sequence length and batch size) to
    prevent XLA graph recompilation stalls.
    """

    name = "torch"
    native_dim = NATIVE_DIM

    def __init__(
        self,
        model_id: str = HF_TORCH_MODEL_ID,
        *,
        device: str = "cuda",
        dtype: Optional[str] = "auto",
        max_seq_len: int = 2048,
        static_buckets: Sequence[int] = (),
    ) -> None:
        try:
            import torch
            from sentence_transformers import SentenceTransformer
        except ImportError as exc:  # pragma: no cover - optional Colab/GPU dependency
            raise RuntimeError(
                "torch and sentence-transformers are required for --runtime torch. "
                "Install with: pip install 'transformers>=5.19.0' 'sentence-transformers>=6.1.0' accelerate"
            ) from exc

        dev_lower = device.lower().strip()
        self._is_xla = dev_lower in ("tpu", "xla")
        self._torch = torch
        self._xm = None
        if self._is_xla:
            try:
                import torch_xla
                import torch_xla.core.xla_model as xm
            except ImportError as exc:  # pragma: no cover - optional Colab TPU dependency
                raise RuntimeError(
                    "torch_xla is required for --device tpu. Use a Colab TPU v5e-1 runtime "
                    "and avoid upgrading torch when installing transformers/sentence-transformers."
                ) from exc
            self._xm = xm
            runtime_device = torch_xla.device() if hasattr(torch_xla, "device") else xm.xla_device()
            default_buckets = parse_static_buckets("256,512,1024,2048", max_seq_len=max_seq_len)
            self.static_buckets = tuple(static_buckets) if static_buckets else default_buckets
        else:
            runtime_device = device
            self.static_buckets = tuple(static_buckets)

        dtype_name = resolve_torch_dtype(torch, device=dev_lower, requested=dtype)
        torch_dtype = torch.bfloat16 if dtype_name == "bfloat16" else torch.float32
        self.model_id = model_id
        self.device = str(runtime_device)
        self.device_label = dev_lower
        self.dtype_name = dtype_name
        self.max_seq_len = max_seq_len
        self._runtime_device = runtime_device
        self._model = SentenceTransformer(
            model_id,
            device=str(runtime_device) if not self._is_xla else "cpu",
            model_kwargs={"dtype": torch_dtype},
            config_kwargs={"vision_config": None, "audio_config": None},
        )
        self._model.max_seq_length = max_seq_len
        if self._is_xla:
            self._model.to(runtime_device)
            self._model.eval()
            if self._xm is not None:
                self._xm.mark_step()

    def _embed_with_static_buckets(self, cleaned: Sequence[str], *, batch_size: int) -> np.ndarray:
        torch = self._torch
        tokenizer = self._model.tokenizer
        pad_id = tokenizer.pad_token_id if tokenizer.pad_token_id is not None else 0
        # Tokenize once on CPU without padding, then group by exact static bucket length.
        encoded = tokenizer(
            list(cleaned),
            truncation=True,
            max_length=self.max_seq_len,
            padding=False,
            add_special_tokens=True,
            return_attention_mask=False,
        )
        ids_list = encoded["input_ids"]
        buckets: dict[int, list[int]] = {}
        for idx, ids in enumerate(ids_list):
            b = pick_static_bucket(len(ids), self.static_buckets, max_seq_len=self.max_seq_len)
            buckets.setdefault(b, []).append(idx)

        result = np.zeros((len(cleaned), NATIVE_DIM), dtype=np.float32)
        total = len(cleaned)
        done = 0
        started = time.time()
        last_log = started
        with torch.no_grad():
            for bucket_len in sorted(buckets):
                indices = buckets[bucket_len]
                # Auto-cap batch size on very long static buckets to avoid 16 GB HBM/VRAM OOM.
                eff_bs = batch_size
                if bucket_len >= 2048:
                    eff_bs = min(eff_bs, 16)
                elif bucket_len >= 1024:
                    eff_bs = min(eff_bs, 32)
                for start in range(0, len(indices), eff_bs):
                    slice_indices = indices[start : start + eff_bs]
                    real_count = len(slice_indices)
                    # Pad tail batch up to static eff_bs on XLA so batch dim stays constant too.
                    padded_bs = eff_bs if self._is_xla else real_count
                    input_ids = torch.full((padded_bs, bucket_len), pad_id, dtype=torch.long)
                    attention_mask = torch.zeros((padded_bs, bucket_len), dtype=torch.long)
                    for row_i, orig_idx in enumerate(slice_indices):
                        toks = ids_list[orig_idx][:bucket_len]
                        if toks:
                            t_len = len(toks)
                            input_ids[row_i, :t_len] = torch.tensor(toks, dtype=torch.long)
                            attention_mask[row_i, :t_len] = 1
                    features = {
                        "input_ids": input_ids.to(self._runtime_device),
                        "attention_mask": attention_mask.to(self._runtime_device),
                    }
                    out = self._model(features)["sentence_embedding"]
                    if self._is_xla and self._xm is not None:
                        self._xm.mark_step()
                    vec_np = out[:real_count].detach().to(dtype=torch.float32, device="cpu").numpy()
                    vec_np = normalize_matrix(vec_np)
                    for row_i, orig_idx in enumerate(slice_indices):
                        result[orig_idx] = vec_np[row_i]
                    done += real_count
                    now = time.time()
                    if done >= total or now - last_log >= 15.0:
                        elapsed = now - started
                        rate = done / elapsed if elapsed > 0 else 0.0
                        eta = (total - done) / rate if rate > 0 else 0.0
                        print(
                            f"  [torch] {done}/{total} (bucket={bucket_len}, {rate:.1f} items/s, "
                            f"elapsed={elapsed:.0f}s, eta={eta:.0f}s)",
                            flush=True,
                        )
                        last_log = now
        return result

    def embed_texts(
        self,
        texts: Sequence[str],
        *,
        batch_size: int = 32,
    ) -> np.ndarray:
        if not texts:
            return np.zeros((0, NATIVE_DIM), dtype=np.float32)
        cleaned = [_trim_text(t) for t in texts]
        if self.static_buckets:
            return self._embed_with_static_buckets(cleaned, batch_size=batch_size)
        # Length-sort across the whole bucket window to minimize padding waste on GPU.
        order = sorted(range(len(cleaned)), key=lambda idx: len(cleaned[idx]))
        total = len(order)
        result = np.zeros((total, NATIVE_DIM), dtype=np.float32)
        # Process in sub-slices so long bucket flushes emit live items/s + ETA every ~15s.
        slice_size = max(batch_size * 4, 128)
        started = time.time()
        last_log = started
        done = 0
        for start in range(0, total, slice_size):
            batch_indices = order[start : start + slice_size]
            batch_texts = [cleaned[i] for i in batch_indices]
            # Never pass prompt_name: texts are already manually prefixed in embeddings.py.
            encoded = self._model.encode(
                batch_texts,
                batch_size=batch_size,
                normalize_embeddings=True,
                convert_to_numpy=True,
                show_progress_bar=False,
            )
            arr = normalize_matrix(np.asarray(encoded, dtype=np.float32))
            for row_idx, original_idx in enumerate(batch_indices):
                result[original_idx] = arr[row_idx]
            done += len(batch_indices)
            now = time.time()
            if total > slice_size and (done >= total or now - last_log >= 15.0):
                elapsed = now - started
                rate = done / elapsed if elapsed > 0 else 0.0
                eta = (total - done) / rate if rate > 0 else 0.0
                print(
                    f"  [torch] {done}/{total} ({rate:.1f} items/s, "
                    f"elapsed={elapsed:.0f}s, eta={eta:.0f}s)",
                    flush=True,
                )
                last_log = now
        return result

    def close(self) -> None:
        self._model = None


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
        ids_list = [enc.ids[: self._max_seq_len] for enc in encodings]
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
    device: str = "cuda",
    dtype: Optional[str] = "auto",
    threads: int = 8,
    max_seq_len: int = 512,
    static_buckets: Sequence[int] = (),
    model_path: Optional[Path | str] = None,
    hf_model_id: str = HF_TORCH_MODEL_ID,
    onnx_dir: Optional[Path | str] = None,
    litert_cache_dir: Optional[Path | str] = None,
) -> TorchEmbedder | LiteRtEmbedder | OnnxEmbedder:
    runtime = runtime.lower()
    if runtime == "torch":
        return TorchEmbedder(
            hf_model_id,
            device=device,
            dtype=dtype,
            max_seq_len=max_seq_len,
            static_buckets=static_buckets,
        )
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
# Optional SQLite vector cache for evaluation / ad-hoc scripts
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
# Finalized SQLite index schema (version 1)
# ---------------------------------------------------------------------------

INDEX_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS embedding_meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS doc_embeddings (
    doc_id INTEGER NOT NULL,
    chunk_idx INTEGER NOT NULL DEFAULT 0,
    kind INTEGER NOT NULL,
    entity_id TEXT NOT NULL,
    section_id TEXT,
    topic_subtype TEXT NOT NULL,
    topic_title TEXT NOT NULL,
    heading TEXT NOT NULL,
    content_hash TEXT NOT NULL,
    dim INTEGER NOT NULL,
    scale REAL NOT NULL,
    vector BLOB NOT NULL,
    PRIMARY KEY (doc_id, chunk_idx)
);

CREATE INDEX IF NOT EXISTS idx_doc_embeddings_entity_kind
    ON doc_embeddings(kind, entity_id);

CREATE INDEX IF NOT EXISTS idx_doc_embeddings_natural
    ON doc_embeddings(kind, entity_id, section_id, chunk_idx);

CREATE TABLE IF NOT EXISTS topic_embeddings (
    topic_id TEXT PRIMARY KEY,
    topic_subtype TEXT NOT NULL DEFAULT '',
    title TEXT NOT NULL,
    content_hash TEXT NOT NULL,
    dim INTEGER NOT NULL,
    scale REAL NOT NULL,
    vector BLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS intent_prototypes (
    intent_id TEXT PRIMARY KEY,
    label TEXT NOT NULL,
    prompt_text TEXT NOT NULL,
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
