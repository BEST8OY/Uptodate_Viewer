# Embedding Index Rebuild Runbook (`clinref_embeddings.db`)

Whenever `clinref_fts5.db` is updated, rebuild the optional offline vector index (`clinref_embeddings.db`, schema v1) using the reproducible Kaggle `GPU T4 x2` notebook:

1. **Upload inputs** as a private Kaggle dataset:
   - Updated `clinref_fts5.db.gz`
   - **Re-zipped `python_prototype/`** (`./scripts/package_kaggle.sh` → `clinref_m2.zip`) — required so Kaggle uses the `src/clinref` layout and cleaned natural-key schema v1 (no `doc_id`, single `PRIMARY KEY (kind, entity_id, section_id, chunk_idx)`, blank `topic_title` on `kind = 1`, no `intent_prototypes`).
   - Previous `clinref_embeddings.db` *(optional — enables incremental `--prev-index` reuse via `content_hash`, matched on natural key `(kind, entity_id, section_id, chunk_idx)` even when `fts_docs.id` shifts across UpToDate updates)*
   - Local `python_prototype/artifacts/golden_vectors.json` *(optional — enables automated parity check)*
2. **Run `python_prototype/notebooks/build_embeddings_kaggle.ipynb`:**
   - Accelerator: **`GPU T4 x2`**, Internet: **On**, `MODE = "t4x2"`.
   - Builds mixed-dim MRL schema v1 (`max_seq_len = 2048`, `doc_prefix_mode = 'v1_plain'`):
     - `22,454` topics (`256-d`, carries `title` + `content_hash`)
     - `~10,166` parent-enriched tables (`768-d`) + `365` calculators (`768-d`)
     - `~456,887` non-stub sections (`256-d`, `topic_title = ''`, `heading` preserved for breadcrumb subsumption)
     - `~2,581` UI-only `graphic_algorithm` rows (`256-d`, never exposed to AI tools)
     - Single clustered `PRIMARY KEY (kind, entity_id, section_id, chunk_idx)` (no `doc_id`, no secondary indexes); `content_hash` retained for incremental UpToDate updates.
     - Pathways (`utdpathways.db`) explicitly excluded.
   - **Never use `float16`** (EmbeddingGemma 2 uses `float32` on T4 / `bfloat16` on L4/A100).
   - Full build takes ~5.5 hours on `T4 x2` (incremental rebuilds skip unchanged `content_hash` rows).
3. **Verify before deploying:**
   ```bash
   cd python_prototype
   uv run clinref-verify-embeddings verify --index ../clinref_embeddings.db --fts-db ../clinref_fts5.db
   ```
   Confirm `index_check.ok == true`, `errors == []`, `golden_parity.min_cosine >= 0.97`, and matching SHA-256 against the Kaggle manifest.
   *(Note: if passing `--prev-index` from an older pre-cleanup DB that still has `doc_id`, `load_previous_index` reads only `(kind, entity_id, section_id, chunk_idx, content_hash, dim, scale, vector)` so it remains forward-compatible automatically!)*
4. **Install locally / on device:**
   - **Desktop:** place the verified file at **`clinref_embeddings.db`** in the app's database directory (alongside `clinref_fts5.db` and `unidex.en.sqlite`), and the LiteRT-LM bundle at `models/embeddinggemma-2-text-270m.litertlm`.
   - **Android:** place everything in the app's database folder — defaults to **`/storage/emulated/0/UpToDateDB/`** (`/sdcard/UpToDateDB/`):
     - `clinref_embeddings.db`
     - `clinref_fts5.db` — must match the FTS baseline the embedding index was built from (current schema-v1 build: **501,266** `fts_docs` rows, `1,204,613,120` bytes; `content_version = 34.334.0`, `lit_review_date = Oct 2026`). If it differs, `EmbeddingDao` reports `FTS doc count mismatch` and marks the pack stale, disabling semantic retrieval.
     - `embeddinggemma-2-text-270m.litertlm` — either directly in `<dbDir>/` or `<dbDir>/models/`. (`<filesDir>/models/...` is also checked, but it is app-private and not accessible via normal file management; requires an APK built from `bfcbfaa` or later for the `<dbDir>` fallbacks.)
   - **Force-stop and relaunch** after adding the `.litertlm` bundle; the Koin `QueryEmbedder` singleton is created on first use, and the Settings **Refresh** button only re-inspects `clinref_embeddings.db`.
   - Open **AI Settings → Offline Semantic Index → Refresh** to verify status (`Full` / `Sections` / `Core`), row counts, and that no red stale/error line is shown.
   - Note: `EmbeddingDao` derives `effectiveTier` directly from actual row counts and fails open cleanly to Milestone 1 lexical search whenever missing or stale (`fts_doc_count` mismatch).
5. **Re-run calibration if model or prefix changes:**
   ```bash
   cd python_prototype
   uv run clinref-eval-embeddings full-eval --index ../clinref_embeddings.db --out-json artifacts/caches/m3_results.json
   ```

---

## Next Rebuild Checklist (Minimal, Non-Boilerplate)

Fold these into the next `build_fts5.py` + incremental Kaggle `clinref_embeddings.db` rebuild (`--prev-index` keeps unchanged `content_hash` rows, so only modified topics re-embed):

- [ ] **#1 Inject `whatsNewInfo` / PCU cards before slicing (`329` topics, `12/12` PCUs missing from raw `bodyHtml`)**
  - Call `inject_whats_new_html(body_html, data.get("whatsNewInfo"))` in `build_fts5.py` before outline parsing/slicing so FTS5 and embeddings index Practice Changing Updates (e.g., `1082`, `1335`).
- [ ] **#7 Persist `META/buildContentInfo` (`contentVersion`, `litReviewDateString`)**
  - Store `content_version` (`34.334.0`) and `lit_review_date` (`Oct 2026`) in both `clinref_fts5.db` and `clinref_embeddings.db` (`embedding_meta`) instead of relying on `fts_doc_count` alone for staleness detection.
- [ ] **Drop retired `intent_prototypes` table emission**
  - Runtime code no longer queries `intent_prototypes`.

### Optional (only if needed)
- [ ] **#3 `section_graphics` table (`section_id → graphic_id`)** — already runs at runtime in `5f5b5c2` (`97.8%` match, `0` orphans); persisting only enables pre-fetch inline-table ranking before HTML decompression.
- [ ] **#4 `drug_brands` lookup (`topicInfo.internationalBrandNames`, `4,089` drug topics)** — `87.1%` (`128/147`) of sampled non-US brands are missing from `unidex.en.sqlite`; add only if non-US brand-name search is desired.

*(Skipped as boilerplate: `#2` `topic_relations` and `#5` `topic_calculators`/`calcs.json` are already handled at runtime in `5f5b5c2`; `#6` `specialtyId`/`isDrugLandingPage`/`relatedTopicSubTypes` largely duplicates `topic_subtype`.)*
