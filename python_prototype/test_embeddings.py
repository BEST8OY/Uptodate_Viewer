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

    def test_verify_golden_parity(self, tmp_path):
        fake = _FakeEmbedder()
        golden = tmp_path / "golden_vectors.json"
        verify_embeddings.export_golden_vectors(golden, fake, runtime="onnx")
        ok_res = verify_embeddings.check_golden_parity(golden, fake, min_cosine=0.99)
        assert ok_res["ok"] is True

        shifted = _FakeEmbedder(marker_dim=7)
        bad_res = verify_embeddings.check_golden_parity(golden, shifted, min_cosine=0.97)
        assert bad_res["ok"] is False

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
            "pregnancy",
            "population",
            "audience",
            "multi_entity",
            "algorithm",
            "negative_near",
        }
        assert {q["category"] for q in eval_embeddings.QUERIES} <= allowed
        full_ids = [q["id"] for q in eval_embeddings.FULL_QUERIES]
        assert len(full_ids) == len(set(full_ids))
        assert {q["category"] for q in eval_embeddings.FULL_QUERIES} <= allowed
        assert len(full_ids) >= 200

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


class TestHybridRetrieval:
    def test_select_diverse_sections_caps_per_topic_and_backfills(self):
        import hybrid_retrieval as hr

        hits = [
            hr.VectorHit(id="t1#s1", score=0.95, topic_id="t1", section_id="s1"),
            hr.VectorHit(id="t1#s2", score=0.94, topic_id="t1", section_id="s2"),
            hr.VectorHit(id="t1#s3", score=0.93, topic_id="t1", section_id="s3"),
            hr.VectorHit(id="t1#s4", score=0.92, topic_id="t1", section_id="s4"),
            hr.VectorHit(id="t2#s1", score=0.90, topic_id="t2", section_id="s1"),
            hr.VectorHit(id="t2#s2", score=0.89, topic_id="t2", section_id="s2"),
            hr.VectorHit(id="t1#s5", score=0.88, topic_id="t1", section_id="s5"),
        ]
        selected = hr.select_diverse_sections(hits)
        assert [h.id for h in selected] == [
            "t1#s1", "t1#s2", "t1#s3", "t2#s1", "t2#s2", "t1#s4",
        ]

    def test_select_prefetch_tables_prioritizes_m1_linked_tables(self):
        import hybrid_retrieval as hr

        sem_tables = [
            hr.VectorHit(id="tbl_sem1", score=0.91, kind=hr.KIND_TABLE),
            hr.VectorHit(id="52349", score=0.89, kind=hr.KIND_TABLE),
            hr.VectorHit(id="tbl_sem2", score=0.88, kind=hr.KIND_TABLE),
            hr.VectorHit(id="tbl_sem3", score=0.87, kind=hr.KIND_TABLE),
            hr.VectorHit(id="tbl_sem4", score=0.86, kind=hr.KIND_TABLE),
        ]
        picked = hr.select_prefetch_tables(["52349"], sem_tables, needs_table_data=False)
        assert picked[0] == "52349"
        assert len(picked) == 4
        assert len(set(picked)) == 4

    def test_extract_section_excerpts_and_manifest_preserve_each_section(self):
        import hybrid_retrieval as hr

        md = (
            "=== Section: H1 ===\n"
            + ("Long first section prose. " * 40)
            + "\n\n=== Section: H2 ===\nSecond section fiber dosing 25 to 30 g/day."
        )
        excerpts = hr.extract_section_excerpts(md, ["H1", "H2"], {"H1": "Overview", "H2": "Fiber"})
        assert "Long first section" in excerpts["H1"]
        assert "25 to 30 g/day" in excerpts["H2"]

        triage = hr.LocalRetrievalTriage(
            is_low_confidence=False,
            needs_drug_monograph=False,
            needs_table_data=False,
            is_pediatric=False,
            is_pregnancy_or_lactation=True,
            max_topic_sim=0.86,
            top_margin=0.05,
            prefetched_section_count=2,
        )
        manifest = hr.build_local_prefetch_manifest(
            candidate_topics=[{"id": "112420", "title": "Constipation in pregnancy"}],
            prefetched_sections=[
                hr.PrefetchedSectionEntry("112420", "Constipation in pregnancy", "H1", "Overview", excerpts["H1"]),
                hr.PrefetchedSectionEntry("112420", "Constipation in pregnancy", "H2", "Fiber", excerpts["H2"]),
            ],
            prefetched_tables=[
                hr.PrefetchedTableEntry("52349", "Amount of fiber in foods", "Food | Fiber (g)"),
            ],
            triage=triage,
            excerpt_chars=120,
        )
        assert "<local_prefetch_manifest>" in manifest
        assert "sectionId=H1" in manifest
        assert "sectionId=H2" in manifest
        assert "25 to 30 g/day" in manifest
        assert "graphicId=52349" in manifest

    def test_retriever_fails_open_when_db_missing_or_stale(self, tmp_path: Path):
        import hybrid_retrieval as hr

        missing = hr.LocalHybridRetriever(tmp_path / "nope.db", embedder=_FakeEmbedder())
        assert not missing.is_ready
        assert missing.prefetch("constipation") is None

        stale_db = tmp_path / "stale.db"
        conn = sqlite3.connect(str(stale_db))
        embeddings.init_index_schema(conn)
        embeddings.write_meta(conn, {"schema_version": 99})
        conn.close()
        stale = hr.LocalHybridRetriever(stale_db, embedder=_FakeEmbedder())
        assert not stale.is_ready
        assert "schema_version=99" in (stale.disabled_reason or "")

    def test_retriever_excludes_kind4_and_derives_full_tier(self, tmp_path: Path):
        import hybrid_retrieval as hr

        db_path = tmp_path / "mini.db"
        conn = sqlite3.connect(str(db_path))
        embeddings.init_index_schema(conn)
        embeddings.write_meta(conn, {"schema_version": 1, "tier": "core"})

        vec256 = np.zeros(256, dtype=np.float32)
        vec256[0] = 1.0
        q256, s256 = embeddings.quantize_int8(vec256)

        vec768 = np.zeros(768, dtype=np.float32)
        vec768[0] = 1.0
        q768, s768 = embeddings.quantize_int8(vec768)

        conn.execute(
            "INSERT INTO topic_embeddings VALUES (?, ?, ?, ?, ?, ?, ?)",
            ("100", "medical_review", "Fiber therapy", "h1", 256, s256, q256),
        )
        conn.execute(
            "INSERT INTO doc_embeddings VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (1, 0, 1, "100", "H1", "medical_review", "Fiber therapy", "Dosing", "h2", 256, s256, q256),
        )
        conn.execute(
            "INSERT INTO doc_embeddings VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (2, 0, 2, "52349", "", "graphic_table", "Fiber in foods", "", "h3", 768, s768, q768),
        )
        # kind = 4 UI-only algorithm — MUST NOT leak into AI retrieval.
        conn.execute(
            "INSERT INTO doc_embeddings VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (3, 0, 4, "999999", "", "graphic_algorithm", "SECRET UI ALGORITHM", "", "h4", 256, s256, q256),
        )
        conn.execute(
            "INSERT INTO intent_prototypes VALUES (?, ?, ?, ?, ?, ?)",
            ("pregnancy_lactation", "Pregnancy", "pregnant", 768, s768, q768),
        )
        conn.commit()
        conn.close()

        retriever = hr.LocalHybridRetriever(db_path, embedder=_FakeEmbedder())
        assert retriever.is_ready
        assert retriever.status is not None
        assert retriever.status.effective_tier == "full"
        assert retriever.status.ui_media_count == 1

        outcome = retriever.rerank_topics_and_sections(
            lexical=[], match_type="empty", query_vec_768=vec768
        )
        assert "100" in outcome.ranked_topic_ids
        assert "999999" not in outcome.ranked_topic_ids
        assert all(h.id != "999999" for h in outcome.top_sections)
        assert all(h.id != "999999" for h in outcome.top_tables)
        assert outcome.triage.is_pregnancy_or_lactation is True
        retriever.close()

    def test_agent_local_prefetch_seeds_turn_context_and_isolates_manifest(self):
        from langchain_core.messages import AIMessage
        import agent as ag
        import hybrid_retrieval as hr

        captured_stage1_msgs = []
        captured_stage2_msgs = []

        class _Stage1LLM:
            def invoke(self, messages, config=None):
                captured_stage1_msgs.extend(messages)
                return AIMessage(content="Evidence retrieved.")

        class _Stage2LLM:
            def invoke(self, messages, config=None):
                captured_stage2_msgs.extend(messages)
                return AIMessage(content="**Fiber intake of 25 to 30 g/day is suggested.**")

        class _FakeRetriever:
            is_ready = True

            def prefetch(self, question):
                triage = hr.LocalRetrievalTriage(
                    is_low_confidence=False,
                    needs_drug_monograph=False,
                    needs_table_data=False,
                    is_pediatric=False,
                    is_pregnancy_or_lactation=True,
                    max_topic_sim=0.88,
                    top_margin=0.04,
                    prefetched_section_count=1,
                )
                return hr.PreRunLocalPrefetchResult(
                    manifest="<local_prefetch_manifest>\ntopicId=100 sectionId=H1\n</local_prefetch_manifest>",
                    deferred_calls=[
                        (
                            "get_topic_sections_text",
                            {"topic_id": "100", "section_ids": ["H1"]},
                            {
                                "topicId": "100",
                                "topicTitle": "Constipation in pregnancy",
                                "sectionTitles": {"H1": "Fiber"},
                                "markdown": "=== Section: H1 ===\nFiber intake 25 to 30 g/day.",
                            },
                            json.dumps({
                                "topicId": "100",
                                "topicTitle": "Constipation in pregnancy",
                                "sectionTitles": {"H1": "Fiber"},
                                "markdown": "=== Section: H1 ===\nFiber intake 25 to 30 g/day.",
                            }),
                            True,
                        )
                    ],
                    inspected_topic_ids=["100"],
                    prefetched_sections=[],
                    prefetched_tables=[],
                    triage=triage,
                    search_result_json=json.dumps({
                        "results": [{"id": "100", "title": "Constipation in pregnancy"}],
                        "matchedTables": [],
                    }),
                    telemetry={"total_ms": 12.0, "max_topic_sim": 0.88},
                )

        graph = ag.create_clinical_agent(
            tools=[],
            llm_with_tools=_Stage1LLM(),
            llm_tool_free=_Stage2LLM(),
            hybrid_retriever=_FakeRetriever(),
        )
        state = ag.create_initial_state("fiber in pregnancy?", "SYS")
        out = graph.invoke(state)

        assert any("<local_prefetch_manifest>" in str(m.content) for m in captured_stage1_msgs)
        assert all("<local_prefetch_manifest>" not in str(m.content) for m in captured_stage2_msgs)
        assert out["turn_context"]["fetched_sections"][0]["topic_id"] == "100"
        assert "25 to 30 g/day" in out["messages"][-1].content

    def test_collapse_subsumed_candidates_drops_children_of_selected_ancestor(self):
        import hybrid_retrieval as hr

        hits = [
            hr.VectorHit(
                id="2636#H4220371780",
                score=0.854,
                topic_id="2636",
                section_id="H4220371780",
                heading="INITIAL MEASURES > Optimizing fiber > Strategies > Fiber supplementation",
            ),
            hr.VectorHit(
                id="2636#H3894129084",
                score=0.847,
                topic_id="2636",
                section_id="H3894129084",
                heading="INITIAL MEASURES > Optimizing fiber > Strategies > High-fiber foods",
            ),
            hr.VectorHit(
                id="2636#H808981831",
                score=0.836,
                topic_id="2636",
                section_id="H808981831",
                heading="INITIAL MEASURES > Optimizing fiber",
            ),
            hr.VectorHit(
                id="112420#H3652078498",
                score=0.820,
                topic_id="112420",
                section_id="H3652078498",
                heading="Prenatal care > Constipation",
            ),
        ]
        selected = hr.select_diverse_sections(hits)
        assert [h.id for h in selected] == ["2636#H808981831", "112420#H3652078498"]

    def test_select_prefetch_tables_filters_low_semantic_m1_tables_and_fails_open(self):
        import hybrid_retrieval as hr

        sem_tables = [
            hr.VectorHit(id="59746", score=0.784, kind=hr.KIND_TABLE),
            hr.VectorHit(id="62957", score=0.765, kind=hr.KIND_TABLE),
            hr.VectorHit(id="103146", score=0.764, kind=hr.KIND_TABLE),
        ]
        m1_scores = {
            "52349": 0.746,
            "59746": 0.784,
            "90186": 0.671,
            "91103": 0.548,
        }
        picked = hr.select_prefetch_tables(
            ["52349", "59746", "90186", "91103", "unindexed_new"],
            sem_tables,
            needs_table_data=False,
            m1_table_scores=m1_scores,
        )
        assert picked == ["52349", "59746", "unindexed_new", "62957"]

    def test_prefetch_gates_sections_and_tables_on_low_confidence(self, tmp_path: Path):
        import hybrid_retrieval as hr

        db_path = tmp_path / "lowconf.db"
        conn = sqlite3.connect(str(db_path))
        embeddings.init_index_schema(conn)
        embeddings.write_meta(conn, {"schema_version": 1})

        # Orthogonal query vs topic -> cosine ~0.0 (< 0.76 lowConf threshold).
        vec256 = np.zeros(256, dtype=np.float32)
        vec256[1] = 1.0
        q256, s256 = embeddings.quantize_int8(vec256)
        vec768 = np.zeros(768, dtype=np.float32)
        vec768[1] = 1.0
        q768, s768 = embeddings.quantize_int8(vec768)
        conn.execute(
            "INSERT INTO topic_embeddings VALUES (?, ?, ?, ?, ?, ?, ?)",
            ("100", "medical_review", "Unrelated topic", "h1", 256, s256, q256),
        )
        conn.execute(
            "INSERT INTO doc_embeddings VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (1, 0, 1, "100", "H1", "medical_review", "Unrelated", "Body", "h2", 256, s256, q256),
        )
        conn.execute(
            "INSERT INTO doc_embeddings VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (2, 0, 2, "52349", "", "graphic_table", "Table", "", "h3", 768, s768, q768),
        )
        conn.commit()
        conn.close()

        class _ZeroDimEmbedder:
            def embed_texts(self, texts, *, batch_size=1):
                arr = np.zeros((len(texts), 768), dtype=np.float32)
                arr[:, 0] = 1.0
                return arr

            def close(self):
                pass

        class _FakeDb:
            def search_topics_detailed(self, query, limit=50):
                return {
                    "results": [{"id": "100", "title": "Unrelated topic"}],
                    "match_type": "anchor_fallback",
                    "matched_sections": [],
                    "matched_tables": [{"graphicId": "52349", "title": "Table"}],
                }

        retriever = hr.LocalHybridRetriever(db_path, embedder=_ZeroDimEmbedder())
        res = retriever.prefetch("paxlovid simvastatin", db=_FakeDb())
        assert res is not None
        assert res.triage.is_low_confidence is True
        assert res.telemetry["skipped_prefetch_low_conf"] is True
        assert res.deferred_calls == []
        assert res.prefetched_sections == []
        assert res.prefetched_tables == []
        assert "lowConfidence=true" in res.manifest
        retriever.close()
