# Embedding Index Rebuild Runbook (`clinref_embeddings.db`)

Whenever `clinref_fts5.db` is updated, rebuild the optional offline vector index (`clinref_embeddings.db`, schema v1) using the reproducible Kaggle `GPU T4 x2` notebook:

1. **Upload inputs** as a private Kaggle dataset:
   - Updated `clinref_fts5.db.gz`
   - Previous `clinref_embeddings.db` *(optional — enables incremental `--prev-index` reuse via `content_hash`)*
   - Local `python_prototype/embedding_phase0/golden_vectors.json` *(optional — enables automated parity check)*
2. **Run `python_prototype/build_embeddings_kaggle.ipynb`:**
   - Accelerator: **`GPU T4 x2`**, Internet: **On**, `MODE = "t4x2"`.
   - Builds mixed-dim MRL schema v1 (`max_seq_len = 2048`, `doc_prefix_mode = 'v1_plain'`):
     - `22,454` topics (`256-d`)
     - `~10,166` parent-enriched tables (`768-d`) + `365` calculators (`768-d`)
     - `~446,430` non-stub sections (`256-d`, `14,168` empty stubs excluded)
     - `~2,581` UI-only `graphic_algorithm` rows (`256-d`, never exposed to AI tools)
     - `6` `intent_prototypes` (`768-d`)
     - Pathways (`utdpathways.db`) explicitly excluded.
   - **Never use `float16`** (EmbeddingGemma 2 uses `float32` on T4 / `bfloat16` on L4/A100).
   - Full build takes ~5.5 hours on `T4 x2` (incremental rebuilds skip unchanged `content_hash` rows).
3. **Verify before deploying:**
   ```bash
   cd python_prototype
   uv run python verify_embeddings.py --index ../clinref_embeddings.db
   ```
   Confirm `index_check.ok == true`, `errors == []`, `golden_parity.min_cosine >= 0.97`, and matching SHA-256 against the Kaggle manifest.
4. **Install locally / on device:**
   - Place the verified file at **`clinref_embeddings.db`** in the app's database directory (alongside `clinref_fts5.db` and `unidex.en.sqlite`).
   - Place the LiteRT-LM bundle at `models/embeddinggemma-2-text-270m.litertlm` (Desktop) or `<filesDir>/models/embeddinggemma-2-text-270m.litertlm` (Android).
   - Open **AI Settings → Offline Semantic Index → Refresh** to verify status (`Full` / `Sections` / `Core`) and row counts.
   - Note: `EmbeddingDao` derives `effectiveTier` directly from actual row counts and fails open cleanly to Milestone 1 lexical search whenever missing or stale (`fts_doc_count` mismatch).
5. **Re-run calibration if model or prefix changes:**
   ```bash
   cd python_prototype
   uv run python eval_embeddings.py full-eval --index ../clinref_embeddings.db --out-json embedding_phase0/m3_results.json
   ```
