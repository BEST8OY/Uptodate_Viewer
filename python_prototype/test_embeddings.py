"""Unit tests for EmbeddingGemma 2 helpers, Milestone 2 builder, verifier, and eval harness."""

import json
import sqlite3
from pathlib import Path

import numpy as np
import pytest

import build_embeddings
import embeddings
import eval_embeddings
import verify_embeddings


class _FakeEmbedder:
    """Deterministic unit-norm 768-d fake embedder counting every embedded text."""

    def __init__(self, marker_dim: int = 0) -> None:
        self.calls: list[str] = []
        self.marker_dim = marker_dim

    def embed_texts(self, texts, *, batch_size=16):
        self.calls.extend(texts)
        arr = np.zeros((len(texts), 768), dtype=np.float32)
        for i, text in enumerate(texts):
            # Spread signal across dims 0..3 so MRL truncation preserves unit norm.
            idx = (self.marker_dim + sum(ord(ch) for ch in text[:16])) % 64
            arr[i, idx] = 1.0
        return arr

    def close(self) -> None:
        pass


def _make_fts_db(path: Path, docs: list[tuple], graphic_topics: list[tuple] = ()) -> sqlite3.Connection:
    conn = sqlite3.connect(str(path))
    conn.row_factory = sqlite3.Row
    conn.executescript(
        """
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
    conn.executemany("INSERT INTO fts_docs VALUES (?, ?, ?, ?, ?, ?, ?, ?)", docs)
    if graphic_topics:
        conn.executemany("INSERT INTO graphic_topics VALUES (?, ?, ?, ?)", graphic_topics)
    conn.commit()
    return conn


class TestPromptFormatting:
    def test_format_query_supports_all_tasks(self):
        assert (
            embeddings.format_query("  atrial fibrillation  ")
            == "task: search result | query: atrial fibrillation"
        )
        assert (
            embeddings.format_query("fiber in pregnancy?", task="question_answering")
            == "task: question answering | query: fiber in pregnancy?"
        )
        assert (
            embeddings.format_query("renal dosing", task="classification")
            == "task: classification | query: renal dosing"
        )
        assert (
            embeddings.format_query("a", task="sentence_similarity")
            == "task: sentence similarity | query: a"
        )
        with pytest.raises(ValueError):
            embeddings.format_query("x", task="bogus")

    def test_format_document_v1_plain_and_v2_task(self):
        assert embeddings.format_document("", " some body ") == "title: none | text: some body"
        assert embeddings.format_document("Apixaban", None) == "title: Apixaban | text: "
        assert (
            embeddings.format_document("Apixaban", "Dosing", doc_prefix_mode="v2_task")
            == "task: search result | title: Apixaban | text: Dosing"
        )
        with pytest.raises(ValueError):
            embeddings.format_document("A", "B", doc_prefix_mode="invalid")

    def test_format_fts_doc_kind1_combines_title_and_heading(self):
        row = {
            "kind": 1,
            "topic_title": "Atrial fibrillation in adults: Use of oral anticoagulants",
            "heading": "APPROACH TO ANTICOAGULATION > Dosing > DOACs",
            "body": "DOACs — Dosing recommendations...",
        }
        text = embeddings.format_fts_doc(row)
        assert text.startswith(
            "title: Atrial fibrillation in adults: Use of oral anticoagulants — "
            "APPROACH TO ANTICOAGULATION — Dosing — DOACs | text: DOACs"
        )

    def test_format_fts_doc_kind2_enriches_with_parent_context(self):
        row = {
            "kind": 2,
            "topic_title": "Amount of fiber in different foods",
            "heading": "Fiber in foods PI",
            "body": "Food | Serving | Grams of fiber",
        }
        text = embeddings.format_fts_doc(
            row,
            parent_titles=[
                ("Taking medicines during pregnancy", "table 1"),
                ("Taking medicines during pregnancy", "table 1"),  # duplicate ignored
                ("Chronic constipation in adults", "table 2"),
            ],
        )
        assert text.startswith("title: Amount of fiber in different foods | text: Related topics: ")
        assert "Taking medicines during pregnancy (table 1)" in text
        assert "Chronic constipation in adults (table 2)" in text
        assert text.count("Taking medicines during pregnancy") == 1
        assert text.endswith("Food | Serving | Grams of fiber")

    def test_format_fts_doc_kind3_uses_calculator_body(self):
        row = {
            "kind": 3,
            "topic_title": "Calculator: CURB-65 pneumonia severity score",
            "heading": "Calculator: CURB-65 pneumonia severity score",
            "body": "C onfusion (1 point) U rea >20 mg/dL",
        }
        text = embeddings.format_fts_doc(row)
        assert text.startswith("title: Calculator: CURB-65")
        assert "C onfusion (1 point)" in text

    def test_format_fts_doc_kind4_includes_media_subtype_label(self):
        row = {
            "kind": 4,
            "topic_subtype": "graphic_algorithm",
            "topic_title": "Management algorithm for bacterial meningitis",
            "heading": "Algorithm 1",
            "body": "STAT antibiotics and CSF analysis",
        }
        text = embeddings.format_fts_doc(row)
        assert text == (
            "title: Management algorithm for bacterial meningitis | "
            "text: [algorithm] STAT antibiotics and CSF analysis"
        )

    def test_format_fts_doc_chunks_splits_outliers_and_pins_table_parents(self):
        long_body = "\n".join(f"Row {i} | Dose {i} mg | Adjustment details text" for i in range(300))
        row = {
            "kind": 2,
            "topic_title": "Large dosing table",
            "heading": "Dosing table",
            "body": long_body,
        }
        chunks = embeddings.format_fts_doc_chunks(
            row,
            max_seq_len=512,
            parent_titles=[("Severe sepsis in adults", "table 3")],
        )
        assert len(chunks) >= 2
        for chunk in chunks:
            assert "Related topics: Severe sepsis in adults (table 3)." in chunk

    def test_build_topic_document_prioritizes_summary_and_recommendations(self):
        rows = [
            {
                "kind": 1,
                "topic_title": "Example topic",
                "heading": "ALERT: US Boxed Warning",
                "body": "black box warning text should be skipped from topic summary",
            },
            {
                "kind": 1,
                "topic_title": "Example topic",
                "heading": "INTRODUCTION",
                "body": "INTRODUCTION — " + ("background filler " * 40),
            },
            {
                "kind": 1,
                "topic_title": "Example topic",
                "heading": "SUMMARY AND RECOMMENDATIONS",
                "body": "SUMMARY AND RECOMMENDATIONS — KEY_SUMMARY_RECOMMENDATION_GUIDANCE first line therapy.",
            },
        ]
        doc = embeddings.build_topic_document(rows, max_chars=120, max_heading_chars=120)
        assert doc.startswith("title: Example topic | text: ")
        assert "black box warning" not in doc
        assert "KEY_SUMMARY_RECOMMENDATION_GUIDANCE" in doc

    def test_build_topic_document_handles_calculator_kind3(self):
        rows = [
            {
                "kind": 3,
                "topic_title": "Calculator: CHA2DS2-VASc",
                "heading": "Calculator: CHA2DS2-VASc",
                "body": "Congestive heart failure 1 point",
            }
        ]
        doc = embeddings.build_topic_document(rows)
        assert doc == (
            "title: Calculator: CHA2DS2-VASc | text: "
            "Congestive heart failure 1 point"
        )


class TestMatryoshkaQuantizationAndDtype:
    def test_truncate_mrl_normalizes_rows(self):
        vecs = np.array([[3.0, 4.0], [0.0, 5.0]], dtype=np.float32)
        padded = np.pad(vecs, ((0, 0), (0, 126)))
        out = embeddings.truncate_mrl(padded, 128)
        assert out.shape == (2, 128)
        assert np.allclose(np.linalg.norm(out, axis=1), 1.0, atol=1e-6)
        expected_prefix = embeddings.normalize_matrix(vecs)
        assert np.allclose(out[:, :2], expected_prefix, atol=1e-6)
        assert np.allclose(out[:, 2:], 0.0, atol=1e-6)

    def test_truncate_mrl_rejects_unsupported_dimensions(self):
        with pytest.raises(ValueError):
            embeddings.truncate_mrl(np.ones((1, 768), dtype=np.float32), 300)

    def test_int8_quantization_roundtrip_is_accurate(self):
        rng = np.random.default_rng(7)
        vec = rng.normal(size=128).astype(np.float32)
        vec /= np.linalg.norm(vec)
        raw, scale = embeddings.quantize_int8(vec)
        restored = embeddings.dequantize_int8(raw, scale, 128)
        max_error = float(np.max(np.abs(vec - restored)))
        assert max_error < 0.01
        assert np.allclose(restored, vec, atol=0.01)

    def test_quantize_zero_vector(self):
        raw, scale = embeddings.quantize_int8(np.zeros(4, dtype=np.float32))
        assert scale == 0.0
        assert raw == bytes(4)
        assert np.allclose(embeddings.dequantize_int8(raw, scale, 4), np.zeros(4))

    def test_resolve_torch_dtype_rejects_float16_and_selects_safe_auto(self):
        class _FakeCuda:
            def __init__(self, bf16: bool) -> None:
                self._bf16 = bf16

            def is_available(self) -> bool:
                return True

            def is_bf16_supported(self) -> bool:
                return self._bf16

        class _FakeTorch:
            def __init__(self, bf16: bool) -> None:
                self.cuda = _FakeCuda(bf16)

        with pytest.raises(ValueError, match="float16 is forbidden"):
            embeddings.resolve_torch_dtype(_FakeTorch(True), device="cuda", requested="float16")
        assert embeddings.resolve_torch_dtype(_FakeTorch(False), device="cuda", requested="auto") == "float32"
        assert embeddings.resolve_torch_dtype(_FakeTorch(True), device="cuda", requested="auto") == "bfloat16"
        assert embeddings.resolve_torch_dtype(_FakeTorch(False), device="tpu", requested="auto") == "bfloat16"

    def test_static_bucket_parsing_and_selection(self):
        buckets = embeddings.parse_static_buckets("256, 512, 1024", max_seq_len=2048)
        assert buckets == (256, 512, 1024, 2048)
        assert embeddings.pick_static_bucket(120, buckets, max_seq_len=2048) == 256
        assert embeddings.pick_static_bucket(256, buckets, max_seq_len=2048) == 256
        assert embeddings.pick_static_bucket(257, buckets, max_seq_len=2048) == 512
        assert embeddings.pick_static_bucket(3000, buckets, max_seq_len=2048) == 2048
        assert embeddings.parse_static_buckets("", max_seq_len=2048) == ()


class TestSchemaBuilderIncrementalAndVerifier:
    def test_index_schema_v1_contains_all_tables_and_hash_columns(self):
        conn = sqlite3.connect(":memory:")
        embeddings.init_index_schema(conn)
        embeddings.write_meta(conn, {"dim_by_kind": '{"1": 256}', "runtime": "torch"})
        meta = embeddings.read_meta(conn)
        assert meta["runtime"] == "torch"
        tables = {
            row[0]
            for row in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table'")
        }
        assert {"embedding_meta", "doc_embeddings", "topic_embeddings", "intent_prototypes"} <= tables
        doc_cols = {r[1] for r in conn.execute("PRAGMA table_info(doc_embeddings)")}
        assert {"doc_id", "chunk_idx", "content_hash", "dim", "scale", "vector"} <= doc_cols
        topic_cols = {r[1] for r in conn.execute("PRAGMA table_info(topic_embeddings)")}
        assert {"topic_id", "topic_subtype", "content_hash", "dim", "scale", "vector"} <= topic_cols

    def test_parse_id_file_supports_json_and_whitespace(self, tmp_path):
        json_file = tmp_path / "ids.json"
        json_file.write_text(json.dumps(["1022", " 16316 ", ""]), encoding="utf-8")
        assert build_embeddings._parse_id_file(json_file) == ["1022", "16316"]

        txt_file = tmp_path / "ids.txt"
        txt_file.write_text("1022, 16316\n85642 1022\n", encoding="utf-8")
        assert build_embeddings._parse_id_file(txt_file) == ["1022", "16316", "85642"]

    def test_select_doc_ids_skips_stubs_and_filters_media_subtypes(self, tmp_path):
        fts = _make_fts_db(
            tmp_path / "fts.db",
            docs=[
                (1, 1, "10", "H1", "medical_review", "AF", "INTRO", "Real clinical content"),
                (2, 1, "10", "H2", "medical_review", "AF", "TREATMENT", "TREATMENT"),  # empty stub
                (3, 2, "20", None, "graphic_table", "AF table", "Table", "a | b"),
                (4, 3, "30", None, "calc_professional", "CURB-65", "CURB-65", "Score details"),
                (5, 4, "40", None, "graphic_algorithm", "Alg 1", "Alg", "Step 1"),
                (6, 4, "41", None, "graphic_picture", "Photo 1", "Photo", "Rash photo"),
            ],
        )
        try:
            core_ids = build_embeddings._select_doc_ids(
                fts, doc_kinds=[2, 3], media_subtypes=[], skip_empty_stubs=True,
                doc_ids_file=None, sample_docs=0, seed=42,
            )
            assert core_ids == [3, 4]

            sec_ids = build_embeddings._select_doc_ids(
                fts, doc_kinds=[1], media_subtypes=[], skip_empty_stubs=True,
                doc_ids_file=None, sample_docs=0, seed=42,
            )
            assert sec_ids == [1]

            alg_ids = build_embeddings._select_doc_ids(
                fts, doc_kinds=[4], media_subtypes=["graphic_algorithm"], skip_empty_stubs=True,
                doc_ids_file=None, sample_docs=0, seed=42,
            )
            assert alg_ids == [5]
        finally:
            fts.close()

    def test_mixed_dim_incremental_rebuild_reuses_rekeys_and_prunes(self, tmp_path, monkeypatch):
        fts_v1_path = tmp_path / "fts_v1.db"
        fts_v1 = _make_fts_db(
            fts_v1_path,
            docs=[
                (1, 1, "10", "H1", "medical_review", "AF", "INTRO", "Unchanged section body text"),
                (2, 1, "10", "H2", "medical_review", "AF", "DOSING", "Old dosing body text"),
                (3, 1, "20", "H9", "medical_review", "Gout", "OLD", "Deleted section text"),
                (4, 2, "50", None, "graphic_table", "AF table", "Table", "Drug | Dose"),
                (5, 4, "60", None, "graphic_algorithm", "AF alg", "Alg", "Step 1 -> Step 2"),
            ],
            graphic_topics=[("50", "10", "table 1", "medical_review")],
        )
        fts_v1.close()

        fake1 = _FakeEmbedder()
        monkeypatch.setattr(build_embeddings, "create_embedder", lambda *a, **kw: fake1)
        idx_v1 = tmp_path / "idx_v1.db"
        rc = build_embeddings.main([
            "--fts-db", str(fts_v1_path),
            "--output", str(idx_v1),
            "--tier", "all",
            "--overwrite",
            "--emit-intent-prototypes",
            "--emit-manifest",
            "--runtime", "litert",
            "--max-seq-len", "2048",
        ])
        assert rc == 0
        # Verify mixed dimensions: kind 1/4/topic = 256, kind 2 = 768
        report_v1 = verify_embeddings.verify_index(idx_v1, fts_db=fts_v1_path)
        assert report_v1["ok"] is True, report_v1["errors"]
        assert report_v1["counts"]["intent_prototypes"] == len(embeddings.DEFAULT_INTENT_PROTOTYPES)
        assert report_v1["counts"]["doc_chunks_by_kind"] == {"1": 3, "2": 1, "4": 1}

        # Build FTS v2: doc (10, H1) shifted id 1 -> 101 (unchanged), (10, H2) changed,
        # (20, H9) deleted, (10, H3) added, table (50) unchanged, alg (60) unchanged.
        fts_v2_path = tmp_path / "fts_v2.db"
        fts_v2 = _make_fts_db(
            fts_v2_path,
            docs=[
                (101, 1, "10", "H1", "medical_review", "AF", "INTRO", "Unchanged section body text"),
                (102, 1, "10", "H2", "medical_review", "AF", "DOSING", "Updated dosing body text"),
                (103, 1, "10", "H3", "medical_review", "AF", "NEW", "Brand new section text"),
                (104, 2, "50", None, "graphic_table", "AF table", "Table", "Drug | Dose"),
                (105, 4, "60", None, "graphic_algorithm", "AF alg", "Alg", "Step 1 -> Step 2"),
            ],
            graphic_topics=[("50", "10", "table 1", "medical_review")],
        )
        fts_v2.close()

        fake2 = _FakeEmbedder()
        monkeypatch.setattr(build_embeddings, "create_embedder", lambda *a, **kw: fake2)
        idx_v2 = tmp_path / "idx_v2.db"
        rc2 = build_embeddings.main([
            "--fts-db", str(fts_v2_path),
            "--output", str(idx_v2),
            "--tier", "all",
            "--overwrite",
            "--prev-index", str(idx_v1),
            "--emit-intent-prototypes",
            "--runtime", "litert",
            "--max-seq-len", "2048",
        ])
        assert rc2 == 0

        conn2 = sqlite3.connect(str(idx_v2))
        try:
            meta2 = embeddings.read_meta(conn2)
            # Reused: (10, H1), table 50, alg 60 = 3 doc chunks.
            assert meta2["docs_reused_this_run"] == "3"
            # Embedded: (10, H2) changed + (10, H3) new = 2 doc chunks.
            assert meta2["docs_embedded_this_run"] == "2"
            # Pruned: (20, H9) deleted = 1 doc chunk.
            assert meta2["docs_pruned_this_run"] == "1"
            # Topic 10 changed (H2/H3 updated, H9 deleted -> topic 20 pruned).
            assert meta2["topics_pruned_this_run"] == "1"
            # Confirm shifted doc_id 101 is stored properly.
            row_101 = conn2.execute(
                "SELECT entity_id, section_id, dim FROM doc_embeddings WHERE doc_id = 101"
            ).fetchone()
            assert row_101 == ("10", "H1", 256)
            row_104 = conn2.execute("SELECT dim FROM doc_embeddings WHERE doc_id = 104").fetchone()
            assert row_104 == (768,)
        finally:
            conn2.close()

        # Incompatible --prev-index (different max_seq_len) must fail loudly.
        with pytest.raises(ValueError, match="max_seq_len mismatch"):
            build_embeddings.main([
                "--fts-db", str(fts_v2_path),
                "--output", str(tmp_path / "idx_bad.db"),
                "--tier", "all",
                "--overwrite",
                "--prev-index", str(idx_v1),
                "--runtime", "litert",
                "--max-seq-len", "512",
            ])

    def test_verify_golden_parity_and_notebook_structure(self, tmp_path):
        fake = _FakeEmbedder()
        golden = tmp_path / "golden_vectors.json"
        verify_embeddings.export_golden_vectors(golden, fake, runtime="onnx")
        ok_res = verify_embeddings.check_golden_parity(golden, fake, min_cosine=0.99)
        assert ok_res["ok"] is True

        shifted = _FakeEmbedder(marker_dim=7)
        bad_res = verify_embeddings.check_golden_parity(golden, shifted, min_cosine=0.97)
        assert bad_res["ok"] is False

        nb_path = Path(__file__).resolve().parent / "build_embeddings_gpu.ipynb"
        nb = json.loads(nb_path.read_text(encoding="utf-8"))
        assert nb["nbformat"] == 4
        all_source = "\n".join("".join(c["source"]) for c in nb["cells"])
        assert "--prev-index" in all_source
        assert "--resume" in all_source
        assert "graphic_algorithm" in all_source
        assert "--dtype auto" in all_source
        assert "torch.float16" not in all_source

    def test_shard_partition_merge_shards_and_kaggle_notebook(self, tmp_path, monkeypatch):
        assert build_embeddings.parse_shard_spec("0/2") == (0, 2)
        assert build_embeddings.parse_shard_spec("7/8") == (7, 8)
        assert build_embeddings.parse_shard_spec(None) is None
        for bad in ("2/2", "-1/2", "0/0", "0"):
            with pytest.raises(ValueError):
                build_embeddings.parse_shard_spec(bad)

        fts_path = tmp_path / "fts.db"
        _make_fts_db(
            fts_path,
            docs=[
                (1, 1, "10", "H1", "medical_review", "AF", "S1", "Body one"),
                (2, 1, "10", "H2", "medical_review", "AF", "S2", "Body two"),
                (3, 1, "20", "H3", "medical_review", "HF", "S3", "Body three"),
                (4, 2, "50", None, "graphic_table", "AF tbl", "T1", "a | b"),
            ],
        ).close()

        monkeypatch.setattr(build_embeddings, "create_embedder", lambda *a, **kw: _FakeEmbedder())
        core_db = tmp_path / "core.db"
        assert build_embeddings.main([
            "--fts-db", str(fts_path), "--output", str(core_db),
            "--tier", "core", "--overwrite", "--emit-intent-prototypes",
            "--runtime", "litert", "--max-seq-len", "2048",
        ]) == 0

        shard0 = tmp_path / "s0.db"
        shard1 = tmp_path / "s1.db"
        assert build_embeddings.main([
            "--fts-db", str(fts_path), "--output", str(shard0),
            "--tier", "sections", "--shard", "0/2", "--overwrite",
            "--runtime", "litert", "--max-seq-len", "2048",
        ]) == 0
        assert build_embeddings.main([
            "--fts-db", str(fts_path), "--output", str(shard1),
            "--tier", "sections", "--shard", "1/2", "--overwrite",
            "--runtime", "litert", "--max-seq-len", "2048",
        ]) == 0

        merged = tmp_path / "full.db"
        summary = verify_embeddings.merge_shards(merged, [shard0, shard1], base_db=core_db, overwrite=True)
        assert summary["docs"] == 4
        assert summary["topics"] == 2
        assert summary["intent_prototypes"] == len(embeddings.DEFAULT_INTENT_PROTOTYPES)
        rep = verify_embeddings.verify_index(merged, fts_db=fts_path)
        assert rep["ok"] is True, rep["errors"]

        # Mismatched shard max_seq_len must fail loudly.
        bad_shard = tmp_path / "bad.db"
        assert build_embeddings.main([
            "--fts-db", str(fts_path), "--output", str(bad_shard),
            "--tier", "sections", "--shard", "0/2", "--overwrite",
            "--runtime", "litert", "--max-seq-len", "512",
        ]) == 0
        with pytest.raises(ValueError, match="max_seq_len mismatch"):
            verify_embeddings.merge_shards(tmp_path / "bad_out.db", [bad_shard], base_db=core_db, overwrite=True)

        k_nb_path = Path(__file__).resolve().parent / "build_embeddings_kaggle.ipynb"
        k_nb = json.loads(k_nb_path.read_text(encoding="utf-8"))
        assert k_nb["nbformat"] == 4
        k_src = "\n".join("".join(c["source"]) for c in k_nb["cells"])
        assert "tpu_v5e8" in k_src
        assert "t4x2" in k_src
        assert "merge-shards" in k_src
        assert "torch.float16" not in k_src


class TestEvalHarness:
    def test_query_set_ids_are_unique_and_categories_valid(self):
        ids = [q["id"] for q in eval_embeddings.QUERIES]
        assert len(ids) == len(set(ids))
        allowed = {
            "eval_retrieval",
            "lay",
            "abbrev",
            "multilingual",
            "negation",
            "table",
            "section",
            "negative",
        }
        assert {q["category"] for q in eval_embeddings.QUERIES} <= allowed

    def test_compute_metrics_supports_any_of_and_multi_group(self):
        single = eval_embeddings.compute_metrics(["b", "a", "c"], [["a", "z"]])
        assert single["hit@1"] is False
        assert single["hit@3"] is True
        assert single["mrr@10"] == pytest.approx(0.5)

        multi = eval_embeddings.compute_metrics(["a", "b", "c"], [["a"], ["c"]])
        assert multi["hit@1"] is False
        assert multi["hit@3"] is True
        assert multi["mrr@10"] == pytest.approx(1 / 3)

        missing = eval_embeddings.compute_metrics(["a"], [["z"]])
        assert missing["hit@10"] is False
        assert missing["mrr@10"] == 0.0

    def test_reciprocal_rank_fusion_merges_rankings(self):
        fused = eval_embeddings.reciprocal_rank_fusion(["a", "b", "c"], ["c", "b", "d"])
        assert set(fused[:2]) == {"b", "c"}
        assert fused[-1] in {"a", "d"}

    def test_abstention_auc_and_best_threshold(self):
        auc = eval_embeddings._roc_auc([0.8, 0.7, 0.6], [0.2, 0.3])
        assert auc == 1.0
        best = eval_embeddings._best_threshold([0.8, 0.7, 0.6], [0.2, 0.3])
        assert best is not None
        assert best["balanced_accuracy"] == 1.0
        assert 0.3 < best["threshold"] <= 0.6
        assert best["false_accepts"] == 0
        assert best["false_rejects"] == 0
