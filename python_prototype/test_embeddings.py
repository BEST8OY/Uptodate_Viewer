"""Unit tests for local EmbeddingGemma helpers and Phase 0 eval harness."""

import json
import sqlite3

import numpy as np
import pytest

import build_embeddings
import embeddings
import eval_embeddings


class TestPromptFormatting:
    def test_format_query_uses_search_result_task_prefix(self):
        assert (
            embeddings.format_query("  atrial fibrillation  ")
            == "task: search result | query: atrial fibrillation"
        )

    def test_format_document_trims_and_defaults_title(self):
        assert (
            embeddings.format_document("", " some body ")
            == "title: none | text: some body"
        )
        assert (
            embeddings.format_document("Apixaban", None)
            == "title: Apixaban | text: "
        )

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

    def test_format_fts_doc_kind2_uses_table_title(self):
        row = {
            "kind": 2,
            "topic_title": "Medications and doses for ventricular rate control",
            "heading": "Urgent rate control medications",
            "body": "Medication | IV dosing",
        }
        text = embeddings.format_fts_doc(row)
        assert (
            text
            == "title: Medications and doses for ventricular rate control | "
            "text: Medication | IV dosing"
        )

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

    def test_build_topic_document_skips_boilerplate_and_limits_content(self):
        rows = [
            {
                "kind": 1,
                "topic_title": "Example topic",
                "heading": "ALERT: US Boxed Warning",
                "body": "black box warning text",
            },
            {
                "kind": 1,
                "topic_title": "Example topic",
                "heading": "CLINICAL MANIFESTATIONS",
                "body": "CLINICAL MANIFESTATIONS — fever and cough",
            },
            {
                "kind": 1,
                "topic_title": "Example topic",
                "heading": "MANAGEMENT > Antibiotics",
                "body": "Antibiotics — first line therapy",
            },
        ]
        doc = embeddings.build_topic_document(rows, max_chars=60, max_heading_chars=80)
        assert doc.startswith("title: Example topic | text: ")
        assert "black box warning" not in doc
        assert "CLINICAL MANIFESTATIONS" in doc
        assert "MANAGEMENT: Antibiotics" in doc
        assert "fever and cough" in doc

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


class TestMatryoshkaAndQuantization:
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
        assert np.allclose(
            embeddings.dequantize_int8(raw, scale, 4), np.zeros(4)
        )


class TestIndexSchemaAndHelpers:
    def test_index_schema_meta_roundtrip(self):
        conn = sqlite3.connect(":memory:")
        embeddings.init_index_schema(conn)
        embeddings.write_meta(conn, {"dim": 256, "runtime": "onnx"})
        meta = embeddings.read_meta(conn)
        assert meta == {"dim": "256", "runtime": "onnx"}
        tables = {
            row[0]
            for row in conn.execute(
                "SELECT name FROM sqlite_master WHERE type = 'table'"
            )
        }
        assert {"embedding_meta", "doc_embeddings", "topic_embeddings"} <= tables

    def test_parse_id_file_supports_json_and_whitespace(self, tmp_path):
        json_file = tmp_path / "ids.json"
        json_file.write_text(json.dumps(["1022", " 16316 ", ""]), encoding="utf-8")
        assert build_embeddings._parse_id_file(json_file) == ["1022", "16316"]

        txt_file = tmp_path / "ids.txt"
        txt_file.write_text("1022, 16316\n85642 1022\n", encoding="utf-8")
        assert build_embeddings._parse_id_file(txt_file) == [
            "1022",
            "16316",
            "85642",
        ]

    def test_build_doc_index_with_fake_embedder(self, tmp_path):
        fts = sqlite3.connect(":memory:")
        fts.row_factory = sqlite3.Row
        fts.execute(
            """
            CREATE TABLE fts_docs (
                id INTEGER PRIMARY KEY, kind INTEGER, entity_id TEXT,
                section_id TEXT, topic_subtype TEXT, topic_title TEXT,
                heading TEXT, body TEXT
            )
            """
        )
        fts.executemany(
            "INSERT INTO fts_docs VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            [
                (1, 1, "10", "H1", "medical_review", "AF topic", "INTRO", "body one"),
                (2, 2, "20", None, "graphic_table", "AF table", "Table", "a | b"),
            ],
        )
        fts.commit()

        out = tmp_path / "index.db"
        conn = build_embeddings._prepare_output_db(out, resume=False, overwrite=False)
        embeddings.init_index_schema(conn)

        class FakeEmbedder:
            def embed_texts(self, texts, *, batch_size=16):
                assert len(texts) == 2
                arr = np.zeros((2, 768), dtype=np.float32)
                arr[0, 0] = 1.0
                arr[1, 1] = 1.0
                return arr

        written = build_embeddings.build_doc_index(
            conn=conn,
            fts_conn=fts,
            embedder=FakeEmbedder(),
            doc_ids=[1, 2],
            dim=256,
            batch_size=2,
            resume=False,
            progress_every=64,
        )
        assert written == 2
        rows = conn.execute(
            "SELECT doc_id, kind, dim, scale, length(vector) FROM doc_embeddings ORDER BY doc_id"
        ).fetchall()
        assert [tuple(r) for r in rows] == [
            (1, 1, 256, 1.0 / 127.0, 256),
            (2, 2, 256, 1.0 / 127.0, 256),
        ]
        # Resume should skip already embedded IDs.
        assert (
            build_embeddings.build_doc_index(
                conn=conn,
                fts_conn=fts,
                embedder=FakeEmbedder(),
                doc_ids=[1, 2],
                dim=256,
                batch_size=2,
                resume=True,
                progress_every=64,
            )
            == 0
        )
        conn.close()
        fts.close()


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
        for q in eval_embeddings.QUERIES:
            assert q["category"] in allowed
            if q["category"] == "negative":
                assert q["expect_abstain"] is True
                assert not q["topic_targets"]
            elif q["category"] == "table":
                assert q["table_targets"]
            elif q["category"] == "section":
                assert q["section_target"]
            else:
                assert q["topic_targets"]
            assert q["query"].strip()

    def test_compute_metrics_single_and_multi_group(self):
        metrics = eval_embeddings.compute_metrics(
            ["a", "b", "c", "d"], [["c"]]
        )
        assert metrics["hit@1"] is False
        assert metrics["hit@3"] is True
        assert metrics["hit@10"] is True
        assert metrics["mrr@10"] == pytest.approx(1 / 3)

        # Any-of group allows alternatives.
        alt_metrics = eval_embeddings.compute_metrics(
            ["x", "b"], [["a", "b"]]
        )
        assert alt_metrics["hit@1"] is False
        assert alt_metrics["hit@3"] is True
        assert alt_metrics["mrr@10"] == pytest.approx(0.5)

        # Multi-group requires every group.
        multi = eval_embeddings.compute_metrics(
            ["a", "b", "c"], [["a"], ["c"]]
        )
        assert multi["hit@1"] is False
        assert multi["hit@3"] is True
        assert multi["mrr@10"] == pytest.approx(1 / 3)

        # Missing target yields zero.
        missing = eval_embeddings.compute_metrics(["a"], [["z"]])
        assert missing["hit@10"] is False
        assert missing["mrr@10"] == 0.0

    def test_reciprocal_rank_fusion_merges_rankings(self):
        fused = eval_embeddings.reciprocal_rank_fusion(
            ["a", "b", "c"], ["c", "b", "d"]
        )
        # 'b' and 'c' appear high in both lists and beat single-list 'a'/'d'.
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
