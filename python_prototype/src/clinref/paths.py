"""Centralized filesystem paths for the ClinRef Python prototype."""

from __future__ import annotations

from pathlib import Path

# src/clinref/paths.py -> src/clinref -> src -> python_prototype -> Uptodate_Viewer
PACKAGE_ROOT = Path(__file__).resolve().parent
PROTOTYPE_ROOT = PACKAGE_ROOT.parent.parent
PROJECT_ROOT = PROTOTYPE_ROOT.parent

# Core SQLite databases at project root
EMBEDDINGS_DB_PATH = PROJECT_ROOT / "clinref_embeddings.db"
FTS_DB_PATH = PROJECT_ROOT / "clinref_fts5.db"

# Local embedding model bundles (gitignored)
MODELS_DIR = PROJECT_ROOT / "models"
DEFAULT_LITERT_MODEL = MODELS_DIR / "embeddinggemma-2-text-270m.litertlm"
DEFAULT_ONNX_DIR = MODELS_DIR / "onnx"

# Local gitignored artifacts & caches
ARTIFACTS_DIR = PROTOTYPE_ROOT / "artifacts"
CACHES_DIR = ARTIFACTS_DIR / "caches"
GOLDEN_VECTORS_PATH = ARTIFACTS_DIR / "golden_vectors.json"

# Checked-in evaluation fixtures
EVAL_DATA_DIR = PACKAGE_ROOT / "evals" / "data"
EVAL_CASES_PATH = EVAL_DATA_DIR / "eval_cases.jsonl"
