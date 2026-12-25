#!/usr/bin/env python3
"""Offline Phase 0 benchmark for local EmbeddingGemma 2 retrieval in ClinRef.

This script compares three retrieval modes without any online LLM/API calls:

1. ``lexical``: the current production baseline in ``ClinRefDatabase``
   (``search_topics_detailed`` for topics, topic-scoped FTS5 for sections,
   kind-2 FTS5 for tables).
2. ``semantic``: cosine similarity of local EmbeddingGemma 2 embeddings over
   a shared candidate pool (topics, table graphics, or topic sections).
3. ``hybrid``: Reciprocal Rank Fusion (RRF, k=60) of the lexical ranking and
   the semantic ranking.

Because embedding the full 21.7k-topic / 500k-doc corpus on this laptop would
take many hours, Phase 0 evaluates a candidate-pool benchmark:

- all ground-truth target topics/docs/tables;
- lexical candidates surfaced by the production search for every benchmark
  query (top-N topics, matched sections, matched tables);
- every non-empty section for a small set of long multi-section topics (for
  unbiased topic-scoped section pinpointing);
- seeded random distractors (topics, docs, tables, calculators).

Usage
-----
1. Prepare the benchmark candidate pool (runs production lexical search and
   writes ``topic_ids.json`` / ``doc_ids.json`` for the index builder)::

       uv run python eval_embeddings.py prepare --out-dir /tmp/opencode/embedding_phase0

2. Build the benchmark embedding index using the regular builder::

       uv run python build_embeddings.py \\
           --output /tmp/opencode/embedding_phase0/clinref_embeddings_bench.db \\
           --overwrite --scope all --dim 768 --runtime onnx \\
           --topic-ids-file /tmp/opencode/embedding_phase0/topic_ids.json \\
           --doc-ids-file /tmp/opencode/embedding_phase0/doc_ids.json

3. Run the evaluation and write JSON results::

       uv run python eval_embeddings.py run \\
           --index /tmp/opencode/embedding_phase0/clinref_embeddings_bench.db \\
           --out-json /tmp/opencode/embedding_phase0/results.json
"""
from __future__ import annotations

import argparse
import json
import math
import random
import sqlite3
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

import numpy as np

from database import ClinRefDatabase
from embeddings import (
    DEFAULT_LITERT_MODEL,
    DEFAULT_ONNX_DIR,
    PROJECT_ROOT,
    SUPPORTED_DIMS,
    create_embedder,
    dequantize_int8,
    format_query,
    normalize_matrix,
    read_meta,
    truncate_mrl,
)

RRF_K = 60
HYBRID_VARIANTS = (
    "balanced",
    "lex12_semall",
    "lex12_sem12",
    "lex50_semall",
    "weighted_lex05",
)
DEFAULT_OUT_DIR = Path("/tmp/opencode/embedding_phase0")


# ---------------------------------------------------------------------------
# Curated Phase 0 query set
# ---------------------------------------------------------------------------

def _q(
    qid: str,
    category: str,
    query: str,
    *,
    topics: Optional[Sequence[Sequence[str]]] = None,
    tables: Optional[Sequence[Sequence[str]]] = None,
    section: Optional[dict[str, Any]] = None,
    expect_abstain: bool = False,
    diagnostic_topics: Optional[Sequence[str]] = None,
    notes: str = "",
) -> dict[str, Any]:
    return {
        "id": qid,
        "category": category,
        "query": query,
        "topic_targets": [list(group) for group in (topics or [])],
        "table_targets": [list(group) for group in (tables or [])],
        "section_target": section,
        "expect_abstain": expect_abstain,
        "diagnostic_topics": list(diagnostic_topics or []),
        "notes": notes,
    }


QUERIES: list[dict[str, Any]] = [
    # --- eval_retrieval.py parity cases (topic-level retrieval targets) ---
    _q(
        "eval-afib-rate-control",
        "eval_retrieval",
        "initial rate control medication and dose for new onset atrial fibrillation",
        topics=[["1022"]],
        notes="eval_retrieval.py afib-rate-control-sanitization",
    ),
    _q(
        "eval-curb65",
        "eval_retrieval",
        "CURB-65 severity score criteria point values community acquired pneumonia",
        topics=[["16316"]],
        notes="eval_retrieval.py curb65-calculator-short-circuit",
    ),
    _q(
        "eval-paxlovid",
        "eval_retrieval",
        "nirmatrelvir ritonavir Paxlovid COVID-19 dosing",
        topics=[["134695"]],
        notes="Paxlovid is a brand name; monograph title uses nirmatrelvir and ritonavir",
    ),
    _q(
        "eval-simvastatin",
        "eval_retrieval",
        "simvastatin drug information dosing interactions",
        topics=[["9923"]],
        notes="eval_retrieval.py paxlovid-simvastatin-multi-drug",
    ),
    _q(
        "eval-apixaban",
        "eval_retrieval",
        "apixaban oral dosing renal dose adjustment nonvalvular atrial fibrillation",
        topics=[["85642"]],
        notes="eval_retrieval.py apixaban-monograph-dosing",
    ),
    _q(
        "eval-copd-exacerbation",
        "eval_retrieval",
        "acute exacerbation of COPD inpatient management ventilatory support",
        topics=[["1461"]],
        notes="eval_retrieval.py copd-exacerbation-long-article-pinpoint",
    ),
    _q(
        "eval-gout-flare",
        "eval_retrieval",
        "acute gout flare treatment colchicine NSAIDs glucocorticoids",
        topics=[["1666"]],
        notes="eval_retrieval.py gout-colchicine-conversational-sanitization",
    ),
    _q(
        "eval-cha2ds2-vasc",
        "eval_retrieval",
        "CHA2DS2-VASc score nonvalvular atrial fibrillation stroke risk",
        topics=[["99815"]],
        notes="eval_retrieval.py cha2ds2-vasc-calculator-short-circuit",
    ),
    _q(
        "eval-methotrexate",
        "eval_retrieval",
        "methotrexate oral dosing rheumatoid arthritis boxed warning",
        topics=[["9630"]],
        notes="eval_retrieval.py methotrexate-boxed-warning-monograph",
    ),
    _q(
        "eval-enoxaparin",
        "eval_retrieval",
        "enoxaparin renal dose adjustment CrCl less than 30 deep vein thrombosis",
        topics=[["9407"]],
        notes="eval_retrieval.py enoxaparin-in-topic-section-search",
    ),
    # --- lay / consumer phrasing & semantic synonyms ---
    _q(
        "lay-blood-thinner-af",
        "lay",
        "blood thinner for irregular heartbeat",
        topics=[["1031", "1022"]],
        notes="AF oral anticoagulants preferred; AF overview also acceptable",
    ),
    _q(
        "lay-bladder-infection",
        "lay",
        "antibiotics for bladder infection in young woman",
        topics=[["8063"]],
    ),
    _q(
        "lay-furosemide",
        "lay",
        "water pill furosemide side effects and dose",
        topics=[["2310"]],
    ),
    _q(
        "lay-steroid-side-effects",
        "lay",
        "steroid medication side effects",
        topics=[["7988", "132212"]],
        notes="Major adverse effects review preferred; systemic glucocorticoid drug info acceptable",
    ),
    _q(
        "lay-low-platelets",
        "lay",
        "low platelet count treatment",
        topics=[["6677", "6678"]],
        notes="ITP treatment topics; diagnostic approach 6680 is less specific",
    ),
    _q(
        "lay-high-potassium-emergency",
        "lay",
        "high potassium emergency treatment",
        topics=[["2332"]],
    ),
    _q(
        "lay-high-potassium-ecg",
        "lay",
        "high potassium ECG changes",
        topics=[["2342"]],
    ),
    _q(
        "lay-pregnancy-seizures-mag",
        "lay",
        "seizures in pregnancy magnesium sulfate",
        topics=[["1662"]],
    ),
    _q(
        "lay-migraine-acute",
        "lay",
        "acute migraine attack medication",
        topics=[["3347"]],
    ),
    _q(
        "lay-smoking-cessation-varenicline",
        "lay",
        "stop smoking medication varenicline",
        topics=[["16635"]],
    ),
    _q(
        "lay-shingles-vaccine",
        "lay",
        "shingles vaccine age",
        topics=[["8343"]],
    ),
    _q(
        "lay-kidney-stones-prevention",
        "lay",
        "prevent kidney stones from coming back",
        topics=[["7373"]],
    ),
    _q(
        "lay-doac-bleeding",
        "lay",
        "reversal of bleeding from blood thinners",
        topics=[["94788"]],
    ),
    _q(
        "lay-preeclampsia-delivery",
        "lay",
        "when to deliver baby with preeclampsia",
        topics=[["6825"]],
    ),
    _q(
        "lay-thyroid-storm",
        "lay",
        "thyroid storm treatment beta blocker",
        topics=[["7885"]],
    ),
    _q(
        "lay-dka",
        "lay",
        "diabetic ketoacidosis fluids insulin",
        topics=[["1795"]],
    ),
    _q(
        "lay-asthma-home",
        "lay",
        "asthma attack home treatment steroid",
        topics=[["528"]],
    ),
    _q(
        "lay-asthma-severe",
        "lay",
        "severe asthma attack emergency treatment",
        topics=[["119093"]],
    ),
    _q(
        "lay-brainstem-migraine",
        "lay",
        "migraine with brainstem aura treatment",
        topics=[["3352"]],
    ),
    _q(
        "lay-smoking-overview",
        "lay",
        "best way to help patient quit smoking",
        topics=[["16634"]],
    ),
    _q(
        "lay-shingles-vaccine-drug",
        "lay",
        "shingles vaccine drug information",
        topics=[["115325"]],
    ),
    # --- clinical abbreviations / acronyms ---
    _q("abbrev-af-anticoag", "abbrev", "AF oral anticoagulant choice", topics=[["1031"]]),
    _q("abbrev-doac-reversal", "abbrev", "DOAC bleeding reversal", topics=[["94788"]]),
    _q("abbrev-cap-inpatient", "abbrev", "CAP antibiotics inpatient", topics=[["7027"]]),
    _q("abbrev-copd-nippv", "abbrev", "COPD exacerbation NIPPV", topics=[["1461"]]),
    _q("abbrev-dka", "abbrev", "DKA treatment protocol", topics=[["1795"]]),
    _q("abbrev-itp", "abbrev", "ITP treatment adults", topics=[["6677", "6678"]]),
    _q("abbrev-hzv-vaccine", "abbrev", "HZV vaccine", topics=[["8343", "115325"]]),
    _q("abbrev-afib-rate", "abbrev", "AFib rate control", topics=[["1022"]]),
    _q("abbrev-enoxaparin", "abbrev", "enoxaparin renal dosing", topics=[["9407"]]),
    # --- multilingual (Spanish) ---
    _q(
        "ml-es-af-anticoag",
        "multilingual",
        "fibrilación auricular anticoagulación",
        topics=[["1031"]],
    ),
    _q(
        "ml-es-migraine",
        "multilingual",
        "tratamiento de la migraña aguda",
        topics=[["3347"]],
    ),
    _q(
        "ml-es-shingles-vaccine",
        "multilingual",
        "vacuna contra el herpes zóster",
        topics=[["8343"]],
    ),
    _q(
        "ml-es-hyperkalemia",
        "multilingual",
        "hiperpotasemia tratamiento de emergencia",
        topics=[["2332"]],
    ),
    _q(
        "ml-es-heart-failure-diuretic",
        "multilingual",
        "insuficiencia cardíaca aguda diurético",
        topics=[["3450"]],
    ),
    # --- negation / constraint-sensitive (tracked separately for diagnostics) ---
    _q(
        "neg-af-no-inr",
        "negation",
        "blood thinner for AF without INR monitoring",
        topics=[["1031"]],
        diagnostic_topics=["10050", "1022"],
        notes="Ideal answer is DOAC-capable AF anticoagulation topic; warfarin monograph is tracked",
    ),
    _q(
        "neg-gout-no-nsaid",
        "negation",
        "treat gout flare without NSAIDs",
        topics=[["1666"]],
        notes="Ideal answer is gout flare treatment (NSAID alternatives); pure lexical may surface generic gout",
    ),
    # --- table graphics retrieval ---
    _q(
        "table-af-rate-control",
        "table",
        "urgent rate control IV doses atrial fibrillation table",
        tables=[["141646"]],
    ),
    _q(
        "table-cap-inpatient",
        "table",
        "empiric antibiotics community acquired pneumonia hospitalized adults table",
        tables=[["150234"]],
    ),
    _q(
        "table-hyperkalemia",
        "table",
        "rapid overview emergency management hyperkalemia adults",
        tables=[["74169"]],
    ),
    _q(
        "table-asthma-emergency",
        "table",
        "severe asthma exacerbation adults emergency management rapid overview",
        tables=[["54125"]],
    ),
    _q(
        "table-dka",
        "table",
        "diabetic ketoacidosis adults rapid overview emergency management",
        tables=[["57723"]],
    ),
    _q(
        "table-glucocorticoid-adverse",
        "table",
        "major adverse effects systemic glucocorticoid therapy table",
        tables=[["65998"]],
    ),
    _q(
        "table-preeclampsia-delivery",
        "table",
        "indications for delivery in preeclampsia table",
        tables=[["53763"]],
    ),
    _q(
        "table-migraine-criteria",
        "table",
        "diagnostic criteria migraine with and without aura table",
        tables=[["50876"]],
    ),
    # --- topic-scoped section pinpointing ---
    _q(
        "sec-1031-doac-dosing",
        "section",
        "DOAC dosing in atrial fibrillation",
        section={
            "topic_id": "1031",
            "section_ids": ["H535082484"],
        },
    ),
    _q(
        "sec-1031-anticoag-choice",
        "section",
        "how to choose anticoagulant for atrial fibrillation",
        section={
            "topic_id": "1031",
            "section_ids": ["H2876030080"],
        },
    ),
    _q(
        "sec-1662-magnesium",
        "section",
        "magnesium sulfate prophylaxis for eclampsia seizures",
        section={
            "topic_id": "1662",
            "section_ids": ["H3541225572"],
        },
    ),
    _q(
        "sec-1461-nippv",
        "section",
        "noninvasive positive pressure ventilation indications in COPD exacerbation",
        section={
            "topic_id": "1461",
            "section_ids": ["H2599434515"],
        },
    ),
    _q(
        "sec-9407-renal-dosing",
        "section",
        "enoxaparin dose adjustment severe renal impairment CrCl below 30",
        section={
            "topic_id": "9407",
            "section_ids": ["F50991262"],
        },
    ),
    _q(
        "sec-8063-first-line-cystitis",
        "section",
        "first line antibiotic for acute simple cystitis",
        section={
            "topic_id": "8063",
            "section_ids": ["H207461713", "H3563888118", "H2761251353"],
        },
    ),
    # --- non-medical negatives (abstention calibration) ---
    _q("neg-car-tire", "negative", "flat car tire repair", expect_abstain=True),
    _q("neg-sourdough", "negative", "best sourdough bread recipe", expect_abstain=True),
    _q("neg-stock-market", "negative", "stock market crash prediction", expect_abstain=True),
    _q("neg-python", "negative", "python asyncio tutorial", expect_abstain=True),
    _q("neg-weather", "negative", "weather forecast tomorrow", expect_abstain=True),
    _q("neg-puppy", "negative", "how to train a puppy to sit", expect_abstain=True),
    _q("neg-flights", "negative", "cheap flights to Paris", expect_abstain=True),
    _q("neg-faucet", "negative", "how to fix a leaking faucet", expect_abstain=True),
]

# ---------------------------------------------------------------------------
# Milestone 3 expanded full-corpus query suite (~215 queries total)
# ---------------------------------------------------------------------------

def _qm3(
    qid: str,
    category: str,
    query: str,
    *,
    topics: Optional[Sequence[Sequence[str]]] = None,
    tables: Optional[Sequence[Sequence[str]]] = None,
    algorithms: Optional[Sequence[Sequence[str]]] = None,
    section: Optional[dict[str, Any]] = None,
    expect_abstain: bool = False,
    intent_labels: Optional[Sequence[str]] = None,
    preferred_subtypes: Optional[Sequence[str]] = None,
    diagnostic_topics: Optional[Sequence[str]] = None,
    notes: str = "",
) -> dict[str, Any]:
    row = _q(
        qid,
        category,
        query,
        topics=topics,
        tables=tables,
        section=section,
        expect_abstain=expect_abstain,
        diagnostic_topics=diagnostic_topics,
        notes=notes,
    )
    row["algorithm_targets"] = [list(group) for group in (algorithms or [])]
    row["intent_labels"] = list(intent_labels or [])
    row["preferred_subtypes"] = list(preferred_subtypes or [])
    return row


# Attach optional intent labels to the original 69 Phase 0 queries (non-breaking).
_PHASE0_INTENT_LABELS: dict[str, list[str]] = {
    "eval-afib-rate-control": ["management", "drug_monograph"],
    "eval-curb65": ["table_criteria"],
    "eval-paxlovid": ["drug_monograph"],
    "eval-simvastatin": ["drug_monograph"],
    "eval-apixaban": ["drug_monograph"],
    "eval-copd-exacerbation": ["management"],
    "eval-gout-flare": ["management"],
    "eval-cha2ds2-vasc": ["table_criteria"],
    "eval-methotrexate": ["drug_monograph"],
    "eval-enoxaparin": ["drug_monograph"],
    "lay-blood-thinner-af": ["management", "drug_monograph"],
    "lay-bladder-infection": ["management", "drug_monograph"],
    "lay-furosemide": ["drug_monograph"],
    "lay-steroid-side-effects": ["drug_monograph"],
    "lay-low-platelets": ["management"],
    "lay-high-potassium-emergency": ["management"],
    "lay-high-potassium-ecg": ["diagnostic_workup"],
    "lay-pregnancy-seizures-mag": ["pregnancy_lactation", "management", "drug_monograph"],
    "lay-migraine-acute": ["management", "drug_monograph"],
    "lay-smoking-cessation-varenicline": ["drug_monograph", "management"],
    "lay-kidney-stones-prevention": ["management"],
    "lay-doac-bleeding": ["management"],
    "lay-preeclampsia-delivery": ["pregnancy_lactation", "management"],
    "lay-thyroid-storm": ["management"],
    "lay-dka": ["management"],
    "lay-asthma-home": ["management"],
    "lay-asthma-severe": ["management"],
    "lay-brainstem-migraine": ["management"],
    "lay-smoking-overview": ["management"],
    "lay-shingles-vaccine-drug": ["drug_monograph"],
    "abbrev-af-anticoag": ["management", "drug_monograph"],
    "abbrev-doac-reversal": ["management"],
    "abbrev-cap-inpatient": ["management", "drug_monograph"],
    "abbrev-copd-nippv": ["management"],
    "abbrev-dka": ["management"],
    "abbrev-itp": ["management"],
    "abbrev-enoxaparin": ["drug_monograph"],
    "ml-es-af-anticoag": ["management", "drug_monograph"],
    "ml-es-migraine": ["management"],
    "ml-es-hyperkalemia": ["management"],
    "ml-es-heart-failure-diuretic": ["management", "drug_monograph"],
    "table-af-rate-control": ["table_criteria", "drug_monograph"],
    "table-cap-inpatient": ["table_criteria", "management"],
    "table-hyperkalemia": ["table_criteria", "management"],
    "table-asthma-emergency": ["table_criteria", "management"],
    "table-dka": ["table_criteria", "management"],
    "table-glucocorticoid-adverse": ["table_criteria", "drug_monograph"],
    "table-preeclampsia-delivery": ["table_criteria", "pregnancy_lactation"],
    "table-migraine-criteria": ["table_criteria", "diagnostic_workup"],
    "sec-1031-doac-dosing": ["drug_monograph"],
    "sec-1031-anticoag-choice": ["management"],
    "sec-1662-magnesium": ["pregnancy_lactation", "drug_monograph"],
    "sec-1461-nippv": ["management"],
    "sec-9407-renal-dosing": ["drug_monograph"],
    "sec-8063-first-line-cystitis": ["management", "drug_monograph"],
}
for _orig_q in QUERIES:
    _orig_q.setdefault("algorithm_targets", [])
    _orig_q.setdefault("intent_labels", _PHASE0_INTENT_LABELS.get(_orig_q["id"], []))
    _orig_q.setdefault("preferred_subtypes", [])

MILESTONE3_QUERIES: list[dict[str, Any]] = [
    # --- Pregnancy / constipation / nutrients (key Milestone 1/2/3 regression cases) ---
    _qm3(
        "preg-constipation-fiber",
        "pregnancy",
        "what fiber to treat constipation in pregnancy?",
        topics=[["16659", "112420"]],
        tables=[["52349"]],
        section={"topic_id": "16659", "section_ids": ["H6761904"]},
        intent_labels=["pregnancy_lactation", "management"],
        notes="Must surface 16659, section H6761904, and linked/OR-matched table 52349",
    ),
    _qm3(
        "preg-constipation-meds",
        "pregnancy",
        "safe laxatives medications for constipation during pregnancy",
        topics=[["16659", "112420"]],
        tables=[["59746"]],
        section={"topic_id": "112420", "section_ids": ["H3652078498"]},
        intent_labels=["pregnancy_lactation", "management", "drug_monograph"],
        notes="Tests buried section H3652078498 in long topic 112420",
    ),
    _qm3(
        "preg-nutrients-supplements",
        "pregnancy",
        "which and when for nutrients supplement in pregnancy?",
        topics=[["453"], ["423"]],
        intent_labels=["pregnancy_lactation"],
        notes="Multi-target pregnancy nutrition (453) and folic acid (423)",
    ),
    _qm3(
        "preg-prenatal-vitamins-section",
        "pregnancy",
        "vitamins and minerals supplements recommended during prenatal care",
        topics=[["453", "112420"]],
        section={"topic_id": "112420", "section_ids": ["H4043531515"]},
        intent_labels=["pregnancy_lactation"],
        notes="Buried vitamins/minerals section inside 112420",
    ),
    _qm3(
        "preg-folic-acid-ntd",
        "pregnancy",
        "folic acid dose before pregnancy to prevent neural tube defects",
        topics=[["423"]],
        section={"topic_id": "453", "section_ids": ["H717782123"]},
        intent_labels=["pregnancy_lactation", "drug_monograph"],
    ),
    _qm3(
        "preg-iron-supplement",
        "pregnancy",
        "iron supplementation dose during pregnancy",
        topics=[["453"]],
        section={"topic_id": "453", "section_ids": ["H717781762"]},
        intent_labels=["pregnancy_lactation"],
    ),
    _qm3(
        "preg-calcium-vitd",
        "pregnancy",
        "calcium and vitamin D intake requirements in pregnancy",
        topics=[["453"]],
        section={"topic_id": "453", "section_ids": ["H717781876"]},
        intent_labels=["pregnancy_lactation"],
    ),
    _qm3(
        "preg-iodine-supplement",
        "pregnancy",
        "iodine requirement in pregnant women prenatal supplement",
        topics=[["453"]],
        section={"topic_id": "453", "section_ids": ["H717782304", "H4087009734"]},
        intent_labels=["pregnancy_lactation"],
    ),
    _qm3(
        "preg-gi-adaptations",
        "pregnancy",
        "gastrointestinal changes and delayed gastric emptying in pregnancy",
        topics=[["407"]],
        intent_labels=["pregnancy_lactation"],
    ),
    _qm3(
        "preg-fiber-table-direct",
        "pregnancy",
        "grams of fiber in different foods dietary chart",
        tables=[["52349"]],
        intent_labels=["table_criteria"],
    ),
    # --- Adult vs Pediatric population disambiguation ---
    _qm3(
        "pop-aom-peds",
        "population",
        "acute otitis media first-line antibiotic treatment in children",
        topics=[["5959"]],
        tables=[["76491"]],
        intent_labels=["pediatric", "management", "drug_monograph"],
        preferred_subtypes=["medical_review", "drug_pediatric"],
    ),
    _qm3(
        "pop-aom-adult",
        "population",
        "acute otitis media management in adults",
        topics=[["6872"]],
        intent_labels=["management"],
        preferred_subtypes=["medical_review"],
    ),
    _qm3(
        "pop-cap-peds-outpt",
        "population",
        "community-acquired pneumonia outpatient antibiotic treatment in children",
        topics=[["5987"]],
        intent_labels=["pediatric", "management", "drug_monograph"],
    ),
    _qm3(
        "pop-asthma-peds-ed",
        "population",
        "acute asthma exacerbation emergency management in young children under 12",
        topics=[["5740"]],
        intent_labels=["pediatric", "management"],
    ),
    _qm3(
        "pop-asthma-adult-ed",
        "population",
        "severe acute asthma exacerbation emergency department management in adults",
        topics=[["119093"]],
        intent_labels=["management"],
    ),
    _qm3(
        "pop-appendicitis-peds",
        "population",
        "acute appendicitis management in children",
        topics=[["6481"]],
        intent_labels=["pediatric", "management"],
    ),
    _qm3(
        "pop-appendicitis-adult",
        "population",
        "management of acute appendicitis in adults",
        topics=[["1383"]],
        intent_labels=["management"],
    ),
    _qm3(
        "pop-meningitis-adult",
        "population",
        "initial empiric antibiotic therapy for bacterial meningitis in adults",
        topics=[["1290"]],
        intent_labels=["management", "drug_monograph"],
    ),
    _qm3(
        "pop-febrile-seizure-peds",
        "population",
        "febrile seizures treatment and prognosis in infants and children",
        topics=[["96573"]],
        intent_labels=["pediatric", "management"],
    ),
    _qm3(
        "pop-amoxicillin-peds",
        "population",
        "amoxicillin pediatric weight-based dosing children",
        topics=[["12631"]],
        intent_labels=["pediatric", "drug_monograph"],
        preferred_subtypes=["drug_pediatric"],
    ),
    _qm3(
        "pop-acetaminophen-peds",
        "population",
        "acetaminophen pediatric dosing infants and children fever",
        topics=[["13028"]],
        intent_labels=["pediatric", "drug_monograph"],
        preferred_subtypes=["drug_pediatric"],
    ),
    _qm3(
        "pop-ibuprofen-peds",
        "population",
        "ibuprofen pediatric dosing children weight based",
        topics=[["13371"]],
        intent_labels=["pediatric", "drug_monograph"],
        preferred_subtypes=["drug_pediatric"],
    ),
    _qm3(
        "pop-ondansetron-peds",
        "population",
        "ondansetron pediatric dosing children vomiting",
        topics=[["12659"]],
        intent_labels=["pediatric", "drug_monograph"],
        preferred_subtypes=["drug_pediatric"],
    ),
    _qm3(
        "pop-albuterol-peds",
        "population",
        "albuterol pediatric dosing nebulizer children asthma",
        topics=[["13290"]],
        intent_labels=["pediatric", "drug_monograph"],
        preferred_subtypes=["drug_pediatric"],
    ),
    # --- Drug-info (clinician) vs Patient-info (consumer) audience disambiguation ---
    _qm3(
        "aud-metformin-clinician",
        "audience",
        "metformin dosing renal adjustment eGFR lactic acidosis drug information",
        topics=[["9621"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_general"],
    ),
    _qm3(
        "aud-metformin-patient",
        "audience",
        "metformin patient drug information how to take side effects",
        topics=[["11790"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_patient"],
    ),
    _qm3(
        "aud-lisinopril-clinician",
        "audience",
        "lisinopril drug information adult dosing renal impairment hyperkalemia",
        topics=[["9565"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_general"],
    ),
    _qm3(
        "aud-lisinopril-patient",
        "audience",
        "lisinopril patient drug information what should I know",
        topics=[["10811"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_patient"],
    ),
    _qm3(
        "aud-warfarin-clinician",
        "audience",
        "warfarin drug information INR monitoring boxed warning bleeding",
        topics=[["10050"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_general"],
    ),
    _qm3(
        "aud-warfarin-patient",
        "audience",
        "warfarin patient drug information foods to avoid vitamin K",
        topics=[["11147"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_patient"],
    ),
    _qm3(
        "aud-omeprazole-clinician",
        "audience",
        "omeprazole drug information adult dosing CYP2C19 interactions",
        topics=[["9718"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_general"],
    ),
    _qm3(
        "aud-omeprazole-patient",
        "audience",
        "omeprazole patient drug information when to take before meals",
        topics=[["11813"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_patient"],
    ),
    _qm3(
        "aud-apixaban-patient",
        "audience",
        "apixaban patient drug information missed dose bleeding warning",
        topics=[["85643"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_patient"],
    ),
    _qm3(
        "aud-amoxicillin-clinician",
        "audience",
        "amoxicillin drug information adult dosing renal adjustment",
        topics=[["8673"]],
        intent_labels=["drug_monograph"],
        preferred_subtypes=["drug_general"],
    ),
    # --- Multi-entity queries (all target groups required) ---
    _qm3(
        "multi-paxlovid-simvastatin",
        "multi_entity",
        "can patient take Paxlovid with simvastatin drug interaction",
        topics=[["134695"], ["9923"]],
        intent_labels=["drug_monograph"],
        notes="Both nirmatrelvir-ritonavir (134695) and simvastatin (9923) should surface",
    ),
    _qm3(
        "multi-warfarin-tmpsmx",
        "multi_entity",
        "warfarin and trimethoprim-sulfamethoxazole TMP-SMX INR interaction",
        topics=[["10050"], ["9785"]],
        intent_labels=["drug_monograph"],
    ),
    _qm3(
        "multi-lithium-ibuprofen",
        "multi_entity",
        "lithium toxicity interaction with ibuprofen NSAIDs",
        topics=[["9566"], ["8547"]],
        intent_labels=["drug_monograph"],
    ),
    _qm3(
        "multi-metformin-lisinopril",
        "multi_entity",
        "metformin and lisinopril renal dosing monitoring",
        topics=[["9621"], ["9565"]],
        intent_labels=["drug_monograph"],
    ),
    _qm3(
        "multi-apixaban-amoxicillin",
        "multi_entity",
        "apixaban bleeding risk and amoxicillin antibiotic dosing",
        topics=[["85642"], ["8673"]],
        intent_labels=["drug_monograph"],
    ),
    # --- Calculator / diagnostic / extra tables ---
    _qm3(
        "calc-wells-dvt",
        "eval_retrieval",
        "modified Wells score DVT deep vein thrombosis calculator",
        topics=[["105844"]],
        intent_labels=["table_criteria", "diagnostic_workup"],
    ),
    _qm3(
        "calc-padua-vte",
        "eval_retrieval",
        "Padua score VTE risk hospitalized medical patients calculator",
        topics=[["103133"]],
        intent_labels=["table_criteria"],
    ),
    _qm3(
        "calc-fib4-liver",
        "eval_retrieval",
        "FIB-4 index liver fibrosis calculator AST ALT platelets",
        topics=[["109106"]],
        intent_labels=["table_criteria", "diagnostic_workup"],
    ),
    _qm3(
        "calc-map-pressure",
        "eval_retrieval",
        "mean arterial pressure MAP calculator formula",
        topics=[["101851"]],
        intent_labels=["table_criteria"],
    ),
    _qm3(
        "calc-ascvd-risk",
        "eval_retrieval",
        "10-year atherosclerotic cardiovascular risk ACC AHA calculator",
        topics=[["107063"]],
        intent_labels=["table_criteria"],
    ),
    _qm3(
        "table-iron-rda",
        "table",
        "recommended dietary allowances for iron table pregnancy adults",
        tables=[["132407"]],
        intent_labels=["table_criteria", "pregnancy_lactation"],
    ),
    _qm3(
        "table-peds-vitamins-dri",
        "table",
        "recommended dietary allowances vitamins in children DRI table",
        tables=[["106207"]],
        intent_labels=["table_criteria", "pediatric"],
    ),
    # --- UI-only graphic_algorithm (kind = 4; strictly UI lane, never AI lane) ---
    _qm3(
        "alg-bacterial-meningitis",
        "algorithm",
        "management algorithm for adults with suspected bacterial meningitis",
        algorithms=[["50114"]],
        intent_labels=["management"],
    ),
    _qm3(
        "alg-dka-adults",
        "algorithm",
        "treatment algorithm diabetic ketoacidosis in adults",
        algorithms=[["61747"]],
        intent_labels=["management"],
    ),
    _qm3(
        "alg-ed-chest-pain",
        "algorithm",
        "emergency department approach flowchart to chest pain",
        algorithms=[["66425"]],
        intent_labels=["diagnostic_workup"],
    ),
    _qm3(
        "alg-adult-syncope",
        "algorithm",
        "emergency department approach algorithm adult syncope",
        algorithms=[["69774"]],
        intent_labels=["diagnostic_workup"],
    ),
    _qm3(
        "alg-status-epilepticus",
        "algorithm",
        "convulsive status epilepticus treatment algorithm adults",
        algorithms=[["74649"]],
        intent_labels=["management"],
    ),
    _qm3(
        "alg-anaphylaxis-dx",
        "algorithm",
        "algorithm confirming diagnosis of anaphylaxis",
        algorithms=[["76947"]],
        intent_labels=["diagnostic_workup"],
    ),
    _qm3(
        "alg-peds-chest-pain",
        "algorithm",
        "pediatric nontraumatic chest pain evaluation algorithm",
        algorithms=[["97535"]],
        intent_labels=["pediatric", "diagnostic_workup"],
    ),
    _qm3(
        "alg-hyponatremia-cause",
        "algorithm",
        "determining the cause of hyponatremia in adults algorithm",
        algorithms=[["101823"]],
        intent_labels=["diagnostic_workup"],
    ),
    _qm3(
        "alg-peds-stroke",
        "algorithm",
        "pediatric stroke code early management algorithm",
        algorithms=[["103189"]],
        intent_labels=["pediatric", "management"],
    ),
    _qm3(
        "alg-tia-stroke",
        "algorithm",
        "acute TIA minor ischemic stroke evaluation algorithm",
        algorithms=[["107065"]],
        intent_labels=["diagnostic_workup"],
    ),
    _qm3(
        "alg-hyperkalemia-adult",
        "algorithm",
        "treatment of hyperkalemia in adults algorithm",
        algorithms=[["109740"]],
        intent_labels=["management"],
    ),
    _qm3(
        "alg-hyperkalemia-peds",
        "algorithm",
        "acute pediatric hyperkalemia management algorithm",
        algorithms=[["111049"]],
        intent_labels=["pediatric", "management"],
    ),
    _qm3(
        "alg-cap-outpt",
        "algorithm",
        "empiric antibiotics outpatient bacterial pneumonia adults algorithm",
        algorithms=[["111829"]],
        intent_labels=["management", "drug_monograph"],
    ),
    _qm3(
        "alg-pe-high-prob",
        "algorithm",
        "nonpregnant adult high probability pulmonary embolism algorithm",
        algorithms=[["113961"]],
        intent_labels=["diagnostic_workup"],
    ),
    _qm3(
        "alg-ectopic-pregnancy",
        "algorithm",
        "choosing treatment for ectopic pregnancy algorithm",
        algorithms=[["114571"]],
        intent_labels=["pregnancy_lactation", "management"],
    ),
    _qm3(
        "alg-hyponatremia-tx",
        "algorithm",
        "treatment moderate severe hyponatremia sodium below 130 algorithm",
        algorithms=[["115886"]],
        intent_labels=["management"],
    ),
    _qm3(
        "alg-peds-sepsis",
        "algorithm",
        "initial resuscitation children septic shock algorithm",
        algorithms=[["128375"]],
        intent_labels=["pediatric", "management"],
    ),
    # --- Expanded far-domain non-medical negatives (+44 -> 52 far-domain total) ---
    _qm3("neg-far-09", "negative", "how to change engine oil in a sedan", expect_abstain=True),
    _qm3("neg-far-10", "negative", "best pasta carbonara authentic recipe", expect_abstain=True),
    _qm3("neg-far-11", "negative", "javascript promise async await example", expect_abstain=True),
    _qm3("neg-far-12", "negative", "mortgage refinancing interest rate calculator", expect_abstain=True),
    _qm3("neg-far-13", "negative", "world cup soccer final score highlights", expect_abstain=True),
    _qm3("neg-far-14", "negative", "how to grow tomatoes in containers", expect_abstain=True),
    _qm3("neg-far-15", "negative", "guitar chord progression for jazz ballad", expect_abstain=True),
    _qm3("neg-far-16", "negative", "docker compose nginx reverse proxy config", expect_abstain=True),
    _qm3("neg-far-17", "negative", "best hiking trails near Yosemite valley", expect_abstain=True),
    _qm3("neg-far-18", "negative", "how to remove red wine stain from carpet", expect_abstain=True),
    _qm3("neg-far-19", "negative", "solar panel roof installation cost estimate", expect_abstain=True),
    _qm3("neg-far-20", "negative", "quantum entanglement explained simply", expect_abstain=True),
    _qm3("neg-far-21", "negative", "best noise cancelling headphones under 300", expect_abstain=True),
    _qm3("neg-far-22", "negative", "how to knit a winter scarf pattern", expect_abstain=True),
    _qm3("neg-far-23", "negative", "chess opening Sicilian defense variations", expect_abstain=True),
    _qm3("neg-far-24", "negative", "home espresso machine grind size dialing", expect_abstain=True),
    _qm3("neg-far-25", "negative", "linux systemd journalctl filter logs", expect_abstain=True),
    _qm3("neg-far-26", "negative", "roman empire timeline major emperors", expect_abstain=True),
    _qm3("neg-far-27", "negative", "how to paint kitchen cabinets laminate", expect_abstain=True),
    _qm3("neg-far-28", "negative", "electric vehicle charging station map", expect_abstain=True),
    _qm3("neg-far-29", "negative", "how to bake flaky croissant dough", expect_abstain=True),
    _qm3("neg-far-30", "negative", "typescript generic utility types guide", expect_abstain=True),
    _qm3("neg-far-31", "negative", "apartment lease renewal negotiation tips", expect_abstain=True),
    _qm3("neg-far-32", "negative", "how to tune a mechanical wristwatch", expect_abstain=True),
    _qm3("neg-far-33", "negative", "best camera lens for astrophotography", expect_abstain=True),
    _qm3("neg-far-34", "negative", "woodworking dovetail joint jig tutorial", expect_abstain=True),
    _qm3("neg-far-35", "negative", "kubernetes pod crashloopbackoff debugging", expect_abstain=True),
    _qm3("neg-far-36", "negative", "french press coffee water ratio", expect_abstain=True),
    _qm3("neg-far-37", "negative", "replace broken iphone screen DIY kit", expect_abstain=True),
    _qm3("neg-far-38", "negative", "best fantasy novel series recommendations", expect_abstain=True),
    _qm3("neg-far-39", "negative", "basketball free throw shooting form tips", expect_abstain=True),
    _qm3("neg-far-40", "negative", "bitcoin halving price cycle history", expect_abstain=True),
    _qm3("neg-far-41", "negative", "how to train for a half marathon beginners", expect_abstain=True),
    _qm3("neg-far-42", "negative", "git rebase interactive squash commits", expect_abstain=True),
    _qm3("neg-far-43", "negative", "wedding venue checklist budget spreadsheet", expect_abstain=True),
    _qm3("neg-far-44", "negative", "how to clear clogged bathroom sink drain", expect_abstain=True),
    _qm3("neg-far-45", "negative", "airline baggage size limits international", expect_abstain=True),
    _qm3("neg-far-46", "negative", "compost bin carbon nitrogen ratio garden", expect_abstain=True),
    _qm3("neg-far-47", "negative", "origami crane step by step folding", expect_abstain=True),
    _qm3("neg-far-48", "negative", "excel pivot table vlookup formula", expect_abstain=True),
    _qm3("neg-far-49", "negative", "how to install ceiling fan wiring", expect_abstain=True),
    _qm3("neg-far-50", "negative", "cold brew tea overnight steeping time", expect_abstain=True),
    _qm3("neg-far-51", "negative", "cat scratching furniture behavioral tips", expect_abstain=True),
    _qm3("neg-far-52", "negative", "tax deductible home office expenses IRS", expect_abstain=True),
    # --- Near-domain out-of-scope negatives (55 medical-adjacent non-clinical queries) ---
    _qm3("neg-near-01", "negative_near", "CPT billing code for office visit level 4", expect_abstain=True),
    _qm3("neg-near-02", "negative_near", "ICD-10 reimbursement modifier 25 denial appeal", expect_abstain=True),
    _qm3("neg-near-03", "negative_near", "medical malpractice lawsuit statute of limitations California", expect_abstain=True),
    _qm3("neg-near-04", "negative_near", "veterinary amoxicillin dosage for golden retriever dog", expect_abstain=True),
    _qm3("neg-near-05", "negative_near", "feline insulin dosing chart diabetic cat vet", expect_abstain=True),
    _qm3("neg-near-06", "negative_near", "hospital parking garage rates visitor validation", expect_abstain=True),
    _qm3("neg-near-07", "negative_near", "hospital cafeteria lunch menu opening hours", expect_abstain=True),
    _qm3("neg-near-08", "negative_near", "prior authorization insurance appeal letter template", expect_abstain=True),
    _qm3("neg-near-09", "negative_near", "Medicare Part D donut hole coverage gap 2026", expect_abstain=True),
    _qm3("neg-near-10", "negative_near", "how to write a compelling medical school personal statement", expect_abstain=True),
    _qm3("neg-near-11", "negative_near", "MCAT study schedule three months score 520", expect_abstain=True),
    _qm3("neg-near-12", "negative_near", "Epic EHR smartphrase dot phrase template setup", expect_abstain=True),
    _qm3("neg-near-13", "negative_near", "HL7 FHIR API patient resource JSON schema", expect_abstain=True),
    _qm3("neg-near-14", "negative_near", "pharmaceutical stock earnings forecast Pfizer dividend", expect_abstain=True),
    _qm3("neg-near-15", "negative_near", "hospital nurse shift scheduling software optimization", expect_abstain=True),
    _qm3("neg-near-16", "negative_near", "attending physician salary negotiation RVU bonus", expect_abstain=True),
    _qm3("neg-near-17", "negative_near", "HIPAA business associate agreement vendor contract clause", expect_abstain=True),
    _qm3("neg-near-18", "negative_near", "medical device sales territory quota commission", expect_abstain=True),
    _qm3("neg-near-19", "negative_near", "clinic waiting room interior design color psychology", expect_abstain=True),
    _qm3("neg-near-20", "negative_near", "hospital HVAC airflow ducting architecture standards", expect_abstain=True),
    _qm3("neg-near-21", "negative_near", "horse colic equine veterinary emergency medication", expect_abstain=True),
    _qm3("neg-near-22", "negative_near", "pharmacy benefit manager PBM rebate spread pricing", expect_abstain=True),
    _qm3("neg-near-23", "negative_near", "residency rank order list NRMP match algorithm", expect_abstain=True),
    _qm3("neg-near-24", "negative_near", "DEA license renewal fee schedule controlled substance", expect_abstain=True),
    _qm3("neg-near-25", "negative_near", "hospital gift shop flowers delivery policy", expect_abstain=True),
    _qm3("neg-near-26", "negative_near", "medical transcriptionist freelance hourly rates", expect_abstain=True),
    _qm3("neg-near-27", "negative_near", "biotech venture capital Series A funding valuation", expect_abstain=True),
    _qm3("neg-near-28", "negative_near", "Medicare DRG bundled payment model hospital margin", expect_abstain=True),
    _qm3("neg-near-29", "negative_near", "wrongful death jury verdict average award amount", expect_abstain=True),
    _qm3("neg-near-30", "negative_near", "state medical board license reciprocity timeline", expect_abstain=True),
    _qm3("neg-near-31", "negative_near", "best scrubs brand moisture wicking hospital", expect_abstain=True),
    _qm3("neg-near-32", "negative_near", "comfortable nursing shoes for 12 hour shifts", expect_abstain=True),
    _qm3("neg-near-33", "negative_near", "DICOM PACS server storage retention budget", expect_abstain=True),
    _qm3("neg-near-34", "negative_near", "health insurance deductible out of pocket maximum family", expect_abstain=True),
    _qm3("neg-near-35", "negative_near", "COBRA continuation coverage enrollment deadline", expect_abstain=True),
    _qm3("neg-near-36", "negative_near", "hospital CEO executive compensation report nonprofit", expect_abstain=True),
    _qm3("neg-near-37", "negative_near", "dental clinic marketing SEO local ads strategy", expect_abstain=True),
    _qm3("neg-near-38", "negative_near", "FDA stock approval trading strategy biotech catalyst", expect_abstain=True),
    _qm3("neg-near-39", "negative_near", "veterinary vaccine schedule puppies parvo rabies", expect_abstain=True),
    _qm3("neg-near-40", "negative_near", "cow mastitis dairy farm antibiotic withdrawal period", expect_abstain=True),
    _qm3("neg-near-41", "negative_near", "how to claim itemized medical deduction tax return", expect_abstain=True),
    _qm3("neg-near-42", "negative_near", "hospital emergency generator diesel fuel maintenance", expect_abstain=True),
    _qm3("neg-near-43", "negative_near", "clinical research coordinator job interview questions", expect_abstain=True),
    _qm3("neg-near-44", "negative_near", "telehealth video call lighting webcam setup tips", expect_abstain=True),
    _qm3("neg-near-45", "negative_near", "malpractice tail coverage insurance premium cost", expect_abstain=True),
    _qm3("neg-near-46", "negative_near", "patient portal password reset technical support", expect_abstain=True),
    _qm3("neg-near-47", "negative_near", "ambulance siren decibel regulations city zoning", expect_abstain=True),
    _qm3("neg-near-48", "negative_near", "pharmaceutical packaging blister foil supplier China", expect_abstain=True),
    _qm3("neg-near-49", "negative_near", "hospital accreditation Joint Commission survey cost", expect_abstain=True),
    _qm3("neg-near-50", "negative_near", "medicaid expansion state ballot measure vote", expect_abstain=True),
    _qm3("neg-near-51", "negative_near", "hospital linen laundry contract vendor RFP", expect_abstain=True),
    _qm3("neg-near-52", "negative_near", "nursing home real estate REIT dividend yield", expect_abstain=True),
    _qm3("neg-near-53", "negative_near", "medical billing software cloud pricing comparison", expect_abstain=True),
    _qm3("neg-near-54", "negative_near", "optometrist franchise startup business loan rates", expect_abstain=True),
    _qm3("neg-near-55", "negative_near", "surgical instrument stainless steel import tariff", expect_abstain=True),
]

FULL_QUERIES: list[dict[str, Any]] = QUERIES + MILESTONE3_QUERIES

ALL_TOPIC_QUERY_CATEGORIES = (
    "eval_retrieval",
    "lay",
    "abbrev",
    "multilingual",
    "negation",
    "pregnancy",
    "population",
    "audience",
    "multi_entity",
)

PINPOINT_TOPICS = sorted(
    {
        q["section_target"]["topic_id"]
        for q in QUERIES
        if q.get("section_target")
    },
    key=lambda x: int(x) if x.isdigit() else 0,
)

TOPIC_QUERY_CATEGORIES = (
    "eval_retrieval",
    "lay",
    "abbrev",
    "multilingual",
    "negation",
)


# ---------------------------------------------------------------------------
# Ranking metrics and helpers
# ---------------------------------------------------------------------------

def reciprocal_rank_fusion(
    lexical_ids: Sequence[str],
    semantic_ids: Sequence[str],
    *,
    k: int = RRF_K,
    lexical_weight: float = 1.0,
    semantic_weight: float = 1.0,
) -> list[str]:
    """Fuse two ordered ID lists with Reciprocal Rank Fusion (RRF)."""
    scores: dict[str, float] = {}
    seen_lexical: set[str] = set()
    for rank, item in enumerate(lexical_ids, start=1):
        if item not in seen_lexical:
            seen_lexical.add(item)
            scores[item] = scores.get(item, 0.0) + lexical_weight / (k + rank)
    seen_semantic: set[str] = set()
    for rank, item in enumerate(semantic_ids, start=1):
        if item not in seen_semantic:
            seen_semantic.add(item)
            scores[item] = scores.get(item, 0.0) + semantic_weight / (k + rank)
    # Preserve semantic order as a deterministic tie-breaker.
    sem_index = {item: idx for idx, item in enumerate(semantic_ids)}
    ordered = sorted(
        scores.items(),
        key=lambda kv: (-kv[1], sem_index.get(kv[0], 10**9), kv[0]),
    )
    return [item for item, _ in ordered]


def hybrid_rrf_variants(
    lexical_ids: Sequence[str],
    semantic_ids: Sequence[str],
    *,
    balanced_lex_k: int = 12,
) -> dict[str, list[str]]:
    """Compute truncated/weighted RRF fusion variants for hybrid comparison.

    The naive ``lex50_semall`` variant fuses a long lexical list (top 50) with
    the full semantic pool. Because many lexical-only items receive non-zero
    RRF mass, that variant can dilute strong semantic hits. The ``balanced``
    variant mirrors production ``searchTopics`` output (top 12 lexical items,
    or top 8 for section scoping) and merges with the semantic top 24.
    """
    return {
        "balanced": reciprocal_rank_fusion(
            list(lexical_ids)[:balanced_lex_k], list(semantic_ids)[:24]
        ),
        "lex12_semall": reciprocal_rank_fusion(
            list(lexical_ids)[:12], list(semantic_ids)
        ),
        "lex12_sem12": reciprocal_rank_fusion(
            list(lexical_ids)[:12], list(semantic_ids)[:12]
        ),
        "lex50_semall": reciprocal_rank_fusion(
            list(lexical_ids), list(semantic_ids)
        ),
        "weighted_lex05": reciprocal_rank_fusion(
            list(lexical_ids)[: balanced_lex_k],
            list(semantic_ids),
            lexical_weight=0.5,
        ),
    }


def compute_metrics(
    ranked_ids: Sequence[str],
    target_groups: Sequence[Sequence[str]],
    *,
    mrr_cutoff: int = 10,
) -> dict[str, Any]:
    """Compute Recall@k / MRR for a query with any-of groups (all groups required)."""
    if not target_groups:
        raise ValueError("target_groups must not be empty")
    order = {str(item): idx for idx, item in enumerate(ranked_ids)}
    group_ranks: list[Optional[int]] = []
    for group in target_groups:
        ranks = [order[str(target)] + 1 for target in group if str(target) in order]
        group_ranks.append(min(ranks) if ranks else None)

    def _all_within(k: int) -> bool:
        return all(r is not None and r <= k for r in group_ranks)

    if all(r is not None and r <= mrr_cutoff for r in group_ranks):
        mrr = 1.0 / max(int(r) for r in group_ranks if r is not None)
    else:
        mrr = 0.0
    return {
        "hit@1": _all_within(1),
        "hit@3": _all_within(3),
        "hit@5": _all_within(5),
        "hit@10": _all_within(10),
        "mrr@10": mrr,
        "group_ranks": group_ranks,
    }


def _aggregate_metrics(metric_list: Sequence[dict[str, Any]]) -> dict[str, Any]:
    n = len(metric_list)
    if n == 0:
        return {"n": 0}
    out: dict[str, Any] = {"n": n}
    for key in ("hit@1", "hit@3", "hit@5", "hit@10"):
        out[key] = sum(1 for m in metric_list if m[key]) / n
    out["mrr@10"] = sum(float(m["mrr@10"]) for m in metric_list) / n
    return out


def _rank_of_targets(
    ranked_ids: Sequence[str], target_groups: Sequence[Sequence[str]]
) -> list[Optional[int]]:
    order = {str(item): idx for idx, item in enumerate(ranked_ids)}
    out: list[Optional[int]] = []
    for group in target_groups:
        ranks = [order[str(t)] + 1 for t in group if str(t) in order]
        out.append(min(ranks) if ranks else None)
    return out


def _roc_auc(pos_scores: Sequence[float], neg_scores: Sequence[float]) -> Optional[float]:
    if not pos_scores or not neg_scores:
        return None
    wins = 0.0
    total = 0
    for p in pos_scores:
        for n in neg_scores:
            total += 1
            if p > n:
                wins += 1.0
            elif p == n:
                wins += 0.5
    return wins / total


def _best_threshold(
    pos_scores: Sequence[float], neg_scores: Sequence[float]
) -> Optional[dict[str, Any]]:
    if not pos_scores or not neg_scores:
        return None
    candidates = sorted(set([*pos_scores, *neg_scores]))
    best: Optional[dict[str, Any]] = None
    for threshold in candidates:
        tp = sum(1 for p in pos_scores if p >= threshold)
        fn = len(pos_scores) - tp
        tn = sum(1 for n in neg_scores if n < threshold)
        fp = len(neg_scores) - tn
        tpr = tp / len(pos_scores)
        tnr = tn / len(neg_scores)
        balanced = 0.5 * (tpr + tnr)
        if best is None or balanced > best["balanced_accuracy"]:
            best = {
                "threshold": float(threshold),
                "balanced_accuracy": float(balanced),
                "tpr": float(tpr),
                "tnr": float(tnr),
                "false_accepts": int(fp),
                "false_rejects": int(fn),
            }
    return best


def _quantiles(values: Sequence[float]) -> dict[str, float]:
    if not values:
        return {}
    arr = np.asarray(values, dtype=np.float32)
    q = np.percentile(arr, [0, 10, 50, 90, 100])
    return {
        "min": float(q[0]),
        "p10": float(q[1]),
        "median": float(q[2]),
        "p90": float(q[3]),
        "max": float(q[4]),
    }


def _short_list(ids: Sequence[str], limit: int = 10) -> list[str]:
    return [str(x) for x in ids[:limit]]


# ---------------------------------------------------------------------------
# Database / index loading helpers
# ---------------------------------------------------------------------------

def _open_fts() -> sqlite3.Connection:
    fts_path = PROJECT_ROOT / "clinref_fts5.db"
    if not fts_path.exists():
        raise FileNotFoundError(f"FTS database not found: {fts_path}")
    conn = sqlite3.connect(str(fts_path))
    conn.row_factory = sqlite3.Row
    return conn


def _lookup_topic_titles(conn: sqlite3.Connection, topic_ids: Sequence[str]) -> dict[str, str]:
    titles: dict[str, str] = {}
    unique_ids = list(dict.fromkeys(str(t) for t in topic_ids if str(t)))
    for start in range(0, len(unique_ids), 400):
        chunk = unique_ids[start : start + 400]
        placeholders = ",".join("?" for _ in chunk)
        rows = conn.execute(
            f"SELECT DISTINCT entity_id, topic_title FROM fts_docs "
            f"WHERE entity_id IN ({placeholders})",
            chunk,
        ).fetchall()
        for row in rows:
            titles.setdefault(str(row["entity_id"]), str(row["topic_title"]))
    return titles


def _lookup_section_doc_ids(
    conn: sqlite3.Connection, pairs: Sequence[tuple[str, str]]
) -> dict[tuple[str, str], int]:
    out: dict[tuple[str, str], int] = {}
    unique_pairs = list(dict.fromkeys((str(t), str(s)) for t, s in pairs))
    for start in range(0, len(unique_pairs), 200):
        chunk = unique_pairs[start : start + 200]
        clause = " OR ".join("(entity_id = ? AND section_id = ?)" for _ in chunk)
        params: list[str] = []
        for t, s in chunk:
            params.extend([t, s])
        rows = conn.execute(
            f"SELECT id, entity_id, section_id FROM fts_docs "
            f"WHERE kind = 1 AND ({clause})",
            params,
        ).fetchall()
        for row in rows:
            out[(str(row["entity_id"]), str(row["section_id"]))] = int(row["id"])
    return out


def _lexical_search(db: ClinRefDatabase, query: str, limit: int = 50) -> dict[str, Any]:
    return db.search_topics_detailed(query, limit=limit)


def _lexical_table_search(
    db: ClinRefDatabase, query: str, limit: int = 50
) -> list[dict[str, Any]]:
    """Run production kind-2 FTS5 table ranking for a query."""
    clean = query.strip().lower()
    if not clean:
        return []
    with db._lock:  # mirrors ClinRefDatabase.search_topics_detailed internals
        rules = db._get_replac_rules()
        _, _, _, sig_tokens = db._normalize_query_tokens(clean, rules)
        if not sig_tokens:
            return []
        hits, _ = db._search_fts_with_and_fallback(
            sig_tokens,
            include_media=False,
            include_snippets=False,
            limit=limit,
            kinds_override="d.kind = 2",
        )
        return hits


def _prepare(args: argparse.Namespace) -> int:
    out_dir: Path = args.out_dir
    out_dir.mkdir(parents=True, exist_ok=True)

    fts_conn = _open_fts()
    db = ClinRefDatabase()

    query_lookup = {q["id"]: q for q in QUERIES}

    # ------------------------------------------------------------------
    # Collect lexical candidates and verify targets exist in fts_docs.
    # ------------------------------------------------------------------
    lexical_results: dict[str, dict[str, Any]] = {}
    lexical_table_hits: dict[str, list[dict[str, Any]]] = {}
    target_topic_ids: set[str] = set()
    target_table_ids: set[str] = set()
    target_section_pairs: list[tuple[str, str]] = []
    diagnostic_topic_ids: set[str] = set()

    for q in QUERIES:
        for group in q["topic_targets"]:
            target_topic_ids.update(str(t) for t in group)
        for group in q["table_targets"]:
            target_table_ids.update(str(t) for t in group)
        diagnostic_topic_ids.update(q["diagnostic_topics"])
        if q.get("section_target"):
            sec = q["section_target"]
            for sid in sec["section_ids"]:
                target_section_pairs.append((str(sec["topic_id"]), str(sid)))

    # Verify target topics exist and are kind 1 or 3.
    topic_titles: dict[str, str] = {}
    missing_topics: list[str] = []
    all_needed_topics = sorted(
        target_topic_ids
        | diagnostic_topic_ids
        | {str(sec["topic_id"]) for q in QUERIES if q.get("section_target") for sec in [q["section_target"]]}
    )
    for start in range(0, len(all_needed_topics), 300):
        chunk = all_needed_topics[start : start + 300]
        placeholders = ",".join("?" for _ in chunk)
        rows = fts_conn.execute(
            f"SELECT DISTINCT entity_id, topic_title FROM fts_docs "
            f"WHERE kind IN (1, 3) AND entity_id IN ({placeholders})",
            chunk,
        ).fetchall()
        for row in rows:
            topic_titles[str(row["entity_id"])] = str(row["topic_title"])
    missing_topics = [t for t in all_needed_topics if t not in topic_titles]
    if missing_topics:
        raise ValueError(f"Target/diagnostic topics missing from fts_docs: {missing_topics}")

    # Verify target tables exist and are kind 2.
    for start in range(0, len(target_table_ids), 200):
        chunk = sorted(target_table_ids)[start : start + 200]
        placeholders = ",".join("?" for _ in chunk)
        rows = fts_conn.execute(
            f"SELECT DISTINCT entity_id FROM fts_docs "
            f"WHERE kind = 2 AND entity_id IN ({placeholders})",
            chunk,
        ).fetchall()
        found = {str(r["entity_id"]) for r in rows}
        missing = set(chunk) - found
        if missing:
            raise ValueError(f"Target tables missing from fts_docs kind=2: {sorted(missing)}")

    # Verify target sections exist (specific section_ids) and gather their doc IDs.
    section_pair_map = _lookup_section_doc_ids(fts_conn, target_section_pairs)
    missing_sections = [
        pair for pair in target_section_pairs if pair not in section_pair_map
    ]
    if missing_sections:
        raise ValueError(f"Target sections missing from fts_docs kind=1: {missing_sections}")

    # Parent topics of target tables (for realistic topic distractors).
    table_parent_topics: set[str] = set()
    if target_table_ids:
        placeholders = ",".join("?" for _ in list(target_table_ids))
        rows = fts_conn.execute(
            f"SELECT graphic_id, topic_id FROM graphic_topics "
            f"WHERE graphic_id IN ({placeholders})",
            list(target_table_ids),
        ).fetchall()
        table_parent_topics.update(str(r["topic_id"]) for r in rows)
        if table_parent_topics:
            known = {
                str(r["entity_id"])
                for r in fts_conn.execute(
                    f"SELECT DISTINCT entity_id FROM fts_docs WHERE kind IN (1,3) "
                    f"AND entity_id IN ({','.join('?' for _ in table_parent_topics)})",
                    list(table_parent_topics),
                )
            }
            table_parent_topics = known

    # Lexical searches for every query (also used for pool construction).
    t0 = time.time()
    for idx, q in enumerate(QUERIES, start=1):
        lex = _lexical_search(db, q["query"], limit=50)
        lexical_results[q["id"]] = lex
        if q.get("table_targets"):
            lexical_table_hits[q["id"]] = _lexical_table_search(db, q["query"], limit=50)
        if args.verbose and idx % 10 == 0:
            print(f"[prepare] lexical search {idx}/{len(QUERIES)}", flush=True)
    print(
        f"[prepare] ran lexical baseline for {len(QUERIES)} queries in "
        f"{time.time() - t0:.1f}s",
        flush=True,
    )

    # ------------------------------------------------------------------
    # Build topic pool.
    # ------------------------------------------------------------------
    topic_pool: set[str] = set(target_topic_ids) | set(diagnostic_topic_ids)
    topic_pool |= table_parent_topics
    topic_pool |= {str(sec["topic_id"]) for q in QUERIES if q.get("section_target") for sec in [q["section_target"]]}
    lexical_topic_candidates: set[str] = set()
    for q in QUERIES:
        lex = lexical_results[q["id"]]
        for row in lex.get("results", [])[: args.lexical_topics_per_query]:
            lexical_topic_candidates.add(str(row["id"]))
        for sec in lex.get("matched_sections", []) or []:
            if sec.get("topicId"):
                lexical_topic_candidates.add(str(sec["topicId"]))
        for tbl in lex.get("matched_tables", []) or []:
            if tbl.get("parentTopicId"):
                lexical_topic_candidates.add(str(tbl["parentTopicId"]))
    topic_pool |= lexical_topic_candidates

    all_topic_ids = [
        str(r[0])
        for r in fts_conn.execute(
            "SELECT DISTINCT entity_id FROM fts_docs WHERE kind IN (1, 3) ORDER BY entity_id"
        )
    ]
    all_topic_set = set(all_topic_ids)
    topic_pool &= all_topic_set
    remaining_topics = [t for t in all_topic_ids if t not in topic_pool]
    rng = random.Random(args.seed)
    random_topic_sample = set(
        rng.sample(remaining_topics, min(args.topic_distractors, len(remaining_topics)))
    )
    topic_pool |= random_topic_sample

    # ------------------------------------------------------------------
    # Build document pool (kind 1 sections, kind 2 tables, kind 3 calcs).
    # ------------------------------------------------------------------
    doc_pool: set[int] = set()
    doc_pool.update(section_pair_map.values())

    # Target topics' kind 3 docs (calculator/narrative full docs).
    if target_topic_ids:
        placeholders = ",".join("?" for _ in sorted(target_topic_ids))
        for row in fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 3 AND entity_id IN ({placeholders})",
            sorted(target_topic_ids),
        ):
            doc_pool.add(int(row[0]))

    # Target table doc rows.
    if target_table_ids:
        placeholders = ",".join("?" for _ in sorted(target_table_ids))
        for row in fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 2 AND entity_id IN ({placeholders})",
            sorted(target_table_ids),
        ):
            doc_pool.add(int(row[0]))

    # Full non-empty section outline for pinpoint topics.
    pinpoint_doc_count = 0
    if PINPOINT_TOPICS:
        placeholders = ",".join("?" for _ in PINPOINT_TOPICS)
        rows = fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 1 AND entity_id IN ({placeholders}) "
            f"AND length(trim(coalesce(body, ''))) > 0",
            PINPOINT_TOPICS,
        ).fetchall()
        pinpoint_doc_count = len(rows)
        doc_pool.update(int(r[0]) for r in rows)

    # Lexical candidates: matched sections + matched tables + kind-2 FTS hits.
    lexical_section_candidates: set[tuple[str, str]] = set()
    for q in QUERIES:
        lex = lexical_results[q["id"]]
        secs = (lex.get("matched_sections") or [])[: args.lexical_sections_per_query]
        for sec in secs:
            if sec.get("topicId") and sec.get("sectionId"):
                lexical_section_candidates.add(
                    (str(sec["topicId"]), str(sec["sectionId"]))
                )
        for tbl in lex.get("matched_tables") or []:
            if tbl.get("graphicId"):
                found = fts_conn.execute(
                    "SELECT id FROM fts_docs WHERE kind = 2 AND entity_id = ?",
                    (str(tbl["graphicId"]),),
                ).fetchone()
                if found:
                    doc_pool.add(int(found[0]))
    if lexical_section_candidates:
        pair_map = _lookup_section_doc_ids(
            fts_conn, sorted(lexical_section_candidates)
        )
        doc_pool.update(pair_map.values())

    # Table lexical candidates from direct kind-2 FTS rankings.
    lexical_table_ids: set[str] = set()
    for q in QUERIES:
        for hit in lexical_table_hits.get(q["id"], [])[: args.lexical_tables_per_query]:
            if hit.get("entity_id") is not None:
                lexical_table_ids.add(str(hit["entity_id"]))
        for tbl in lexical_results[q["id"]].get("matched_tables") or []:
            if tbl.get("graphicId"):
                lexical_table_ids.add(str(tbl["graphicId"]))
    if lexical_table_ids:
        placeholders = ",".join("?" for _ in lexical_table_ids)
        for row in fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 2 AND entity_id IN ({placeholders})",
            sorted(lexical_table_ids),
        ):
            doc_pool.add(int(row[0]))

    # Seeded random distractors by kind.
    existing_doc_ids = set(doc_pool)

    def _sample_doc_ids(where_sql: str, count: int, seed_offset: int) -> list[int]:
        if count <= 0:
            return []
        rows = fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE {where_sql} ORDER BY id"
        ).fetchall()
        pool = [int(r[0]) for r in rows if int(r[0]) not in existing_doc_ids]
        local_rng = random.Random(args.seed + seed_offset)
        return local_rng.sample(pool, min(count, len(pool)))

    random_docs = _sample_doc_ids(
        "kind = 1 AND length(trim(coalesce(body, ''))) > 80",
        args.doc_distractors,
        seed_offset=11,
    )
    doc_pool.update(random_docs)
    existing_doc_ids = set(doc_pool)
    random_tables = _sample_doc_ids("kind = 2", args.table_distractors, seed_offset=12)
    doc_pool.update(random_tables)
    existing_doc_ids = set(doc_pool)
    random_calcs = _sample_doc_ids("kind = 3", args.calc_distractors, seed_offset=13)
    doc_pool.update(random_calcs)

    # Count pool composition by kind.
    kind_counts: dict[str, int] = {"1": 0, "2": 0, "3": 0}
    sorted_doc_ids = sorted(doc_pool)
    for start in range(0, len(sorted_doc_ids), 400):
        chunk = sorted_doc_ids[start : start + 400]
        placeholders = ",".join("?" for _ in chunk)
        for row in fts_conn.execute(
            f"SELECT kind, COUNT(*) AS c FROM fts_docs "
            f"WHERE id IN ({placeholders}) GROUP BY kind",
            chunk,
        ):
            kind_counts[str(row["kind"])] = (
                kind_counts.get(str(row["kind"]), 0) + int(row["c"])
            )

    sorted_topic_ids = sorted(
        topic_pool, key=lambda x: (int(x) if x.isdigit() else 0, x)
    )

    topic_ids_file = out_dir / "topic_ids.json"
    doc_ids_file = out_dir / "doc_ids.json"
    topic_ids_file.write_text(json.dumps(sorted_topic_ids, indent=2), encoding="utf-8")
    doc_ids_file.write_text(json.dumps(sorted_doc_ids, indent=2), encoding="utf-8")

    manifest = {
        "created_at": datetime.now(timezone.utc).isoformat(),
        "seed": args.seed,
        "query_count": len(QUERIES),
        "topic_pool_size": len(sorted_topic_ids),
        "doc_pool_size": len(sorted_doc_ids),
        "topic_pool_breakdown": {
            "target_topics": len(target_topic_ids),
            "diagnostic_topics": len(diagnostic_topic_ids),
            "table_parent_topics": len(table_parent_topics),
            "lexical_topic_candidates": len(lexical_topic_candidates),
            "random_topic_distractors": len(random_topic_sample),
        },
        "doc_pool_breakdown": {
            "by_kind": kind_counts,
            "target_sections": len(section_pair_map),
            "pinpoint_topic_sections": pinpoint_doc_count,
            "lexical_section_candidates": len(lexical_section_candidates),
            "lexical_tables": len(lexical_table_ids),
            "random_docs": len(random_docs),
            "random_tables": len(random_tables),
            "random_calcs": len(random_calcs),
        },
        "pinpoint_topics": PINPOINT_TOPICS,
        "topic_ids_file": str(topic_ids_file),
        "doc_ids_file": str(doc_ids_file),
    }
    (out_dir / "pool_manifest.json").write_text(
        json.dumps(manifest, indent=2), encoding="utf-8"
    )
    print(
        f"[prepare] topic pool: {len(sorted_topic_ids)} topics "
        f"(targets={len(target_topic_ids)}, lexical={len(lexical_topic_candidates)}, "
        f"random={len(random_topic_sample)})",
        flush=True,
    )
    print(
        f"[prepare] doc pool: {len(sorted_doc_ids)} docs "
        f"(kind1={kind_counts['1']}, kind2={kind_counts['2']}, kind3={kind_counts['3']}; "
        f"pinpoint={pinpoint_doc_count}, lexical_sections={len(lexical_section_candidates)}, "
        f"lexical_tables={len(lexical_table_ids)}, random_docs={len(random_docs)}, "
        f"random_tables={len(random_tables)}, random_calcs={len(random_calcs)})",
        flush=True,
    )
    print(f"[prepare] wrote {topic_ids_file} and {doc_ids_file}", flush=True)

    # Print a compact lexical baseline preview for query design sanity.
    if args.preview_lexical:
        print("\nLexical topic baseline preview (rank of primary target):")
        for q in QUERIES:
            if not q["topic_targets"]:
                continue
            lex = lexical_results[q["id"]]
            ids = [str(r["id"]) for r in lex.get("results", [])]
            ranks = _rank_of_targets(ids, q["topic_targets"])
            print(
                f"  {q['id']:<30} match={lex.get('match_type','?'):<16} "
                f"ranks={ranks} top1={ids[0] if ids else None}",
                flush=True,
            )
    return 0


# ---------------------------------------------------------------------------
# Evaluation run
# ---------------------------------------------------------------------------

def _load_index(index_path: Path) -> dict[str, Any]:
    if not index_path.exists():
        raise FileNotFoundError(f"Embedding index not found: {index_path}")
    conn = sqlite3.connect(str(index_path))
    conn.row_factory = sqlite3.Row
    meta = read_meta(conn)

    topic_rows = conn.execute(
        "SELECT topic_id, topic_subtype, title, dim, scale, vector FROM topic_embeddings ORDER BY topic_id"
    ).fetchall()
    doc_rows = conn.execute(
        "SELECT doc_id, chunk_idx, kind, entity_id, section_id, topic_subtype, topic_title, "
        "heading, dim, scale, vector FROM doc_embeddings ORDER BY doc_id, chunk_idx"
    ).fetchall()

    if not topic_rows:
        raise ValueError("Index contains no topic_embeddings")
    index_dim = int(topic_rows[0]["dim"])
    topic_ids = [str(r["topic_id"]) for r in topic_rows]
    topic_titles = {str(r["topic_id"]): str(r["title"]) for r in topic_rows}
    topic_subtypes = {str(r["topic_id"]): str(r["topic_subtype"]) for r in topic_rows}
    topic_vectors = np.stack(
        [
            dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"]))
            for r in topic_rows
        ],
        axis=0,
    ).astype(np.float32)
    topic_vectors = normalize_matrix(topic_vectors)

    # Support mixed-dim indexes by storing doc vectors per-dim in separate matrices.
    doc_meta: list[dict[str, Any]] = []
    doc_dim_groups: dict[int, list[int]] = {}
    doc_raw_vecs: dict[int, np.ndarray] = {}
    for idx, row in enumerate(doc_rows):
        dim = int(row["dim"])
        doc_meta.append(
            {
                "doc_id": int(row["doc_id"]),
                "chunk_idx": int(row["chunk_idx"]),
                "kind": int(row["kind"]),
                "entity_id": str(row["entity_id"]),
                "section_id": row["section_id"],
                "topic_subtype": str(row["topic_subtype"]),
                "topic_title": str(row["topic_title"]),
                "heading": str(row["heading"]),
                "dim": dim,
            }
        )
        doc_dim_groups.setdefault(dim, []).append(idx)
        doc_raw_vecs[idx] = dequantize_int8(bytes(row["vector"]), float(row["scale"]), dim)

    uniform_dim = len(doc_dim_groups) <= 1
    if uniform_dim:
        doc_vectors = (
            normalize_matrix(np.stack([doc_raw_vecs[i] for i in range(len(doc_rows))], axis=0).astype(np.float32))
            if doc_rows
            else np.zeros((0, index_dim), dtype=np.float32)
        )
    else:
        doc_vectors = np.zeros((0, index_dim), dtype=np.float32)

    doc_id_to_idx = {m["doc_id"]: idx for idx, m in enumerate(doc_meta) if m["chunk_idx"] == 0}
    section_lookup: dict[tuple[str, str], int] = {}
    table_lookup: dict[str, int] = {}
    sections_by_topic: dict[str, list[int]] = {}
    table_indices: list[int] = []
    for idx, m in enumerate(doc_meta):
        if m["kind"] == 1 and m["section_id"]:
            sid = str(m["section_id"])
            if m["chunk_idx"] == 0:
                section_lookup[(m["entity_id"], sid)] = idx
            sections_by_topic.setdefault(m["entity_id"], []).append(idx)
        elif m["kind"] == 2:
            if m["chunk_idx"] == 0:
                table_lookup[m["entity_id"]] = idx
            table_indices.append(idx)

    conn.close()
    return {
        "path": index_path,
        "meta": meta,
        "index_dim": index_dim,
        "uniform_dim": uniform_dim,
        "topic_ids": topic_ids,
        "topic_titles": topic_titles,
        "topic_subtypes": topic_subtypes,
        "topic_vectors": topic_vectors,
        "doc_meta": doc_meta,
        "doc_vectors": doc_vectors,
        "doc_id_to_idx": doc_id_to_idx,
        "section_lookup": section_lookup,
        "table_lookup": table_lookup,
        "sections_by_topic": sections_by_topic,
        "table_indices": table_indices,
    }


def _sorted_semantic_ranking(
    vectors: np.ndarray,
    ids: Sequence[str],
    query_vec: np.ndarray,
) -> tuple[list[str], np.ndarray]:
    """Return semantic ranking (descending cosine) and the score array."""
    if vectors.shape[0] == 0:
        return [], np.zeros((0,), dtype=np.float32)
    scores = vectors @ query_vec.astype(np.float32)
    # Stable sort so equal scores keep deterministic ID order.
    order = np.argsort(-scores, kind="mergesort")
    ranked = [ids[int(i)] for i in order]
    return ranked, scores[order]


def _query_dim_vectors(index: dict[str, Any], dim: int) -> tuple[np.ndarray, np.ndarray]:
    return (
        truncate_mrl(index["topic_vectors"], dim),
        truncate_mrl(index["doc_vectors"], dim) if index["doc_vectors"].size else index["doc_vectors"],
    )


def _run_eval(args: argparse.Namespace) -> int:
    index = _load_index(args.index)
    meta = index["meta"]
    index_dim = int(meta.get("dim", index["index_dim"]))
    index_runtime = meta.get("runtime", "onnx")

    requested_dims = [int(d) for d in str(args.dims).split(",") if d.strip()]
    dims: list[int] = []
    for d in requested_dims:
        if d not in SUPPORTED_DIMS:
            raise ValueError(f"Unsupported dim {d}; expected subset of {SUPPORTED_DIMS}")
        if d <= index_dim:
            dims.append(d)
    if not dims:
        raise ValueError(f"No requested dims <= index_dim ({index_dim})")
    if index_dim < 768 and 768 in requested_dims:
        print(f"[eval] note: index dim={index_dim}; truncating evaluation dims to {dims}", flush=True)

    runtime = args.runtime or (index_runtime if index_runtime in ("onnx", "litert") else "onnx")
    print(
        f"[eval] index={args.index} topics={len(index['topic_ids'])} "
        f"docs={len(index['doc_meta'])} tables={len(index['table_indices'])} "
        f"index_dim={index_dim} runtime={runtime} dims={dims}",
        flush=True,
    )

    # Embed queries once with the same runtime family used for the index.
    t_embed = time.time()
    embedder = create_embedder(
        runtime,
        backend=args.backend,
        threads=args.threads,
        max_seq_len=args.max_seq_len,
        model_path=args.model_path,
        onnx_dir=args.onnx_dir,
        litert_cache_dir=args.litert_cache_dir,
    )
    try:
        query_texts = [format_query(q["query"]) for q in QUERIES]
        query_embed_768 = embedder.embed_texts(query_texts, batch_size=32)
    finally:
        embedder.close()
    query_vec_by_id = {
        q["id"]: query_embed_768[idx] for idx, q in enumerate(QUERIES)
    }
    print(
        f"[eval] embedded {len(QUERIES)} queries in {time.time() - t_embed:.1f}s",
        flush=True,
    )

    topic_matrix = index["topic_vectors"]
    doc_matrix = index["doc_vectors"]
    topic_ids = index["topic_ids"]
    topic_titles = index["topic_titles"]
    doc_meta = index["doc_meta"]
    doc_vectors_by_dim: dict[int, np.ndarray] = {}
    topic_vectors_by_dim: dict[int, np.ndarray] = {}
    query_vecs_by_dim: dict[int, dict[str, np.ndarray]] = {}
    for dim in dims:
        t_vecs, d_vecs = _query_dim_vectors(index, dim)
        topic_vectors_by_dim[dim] = t_vecs
        doc_vectors_by_dim[dim] = d_vecs
        query_vecs_by_dim[dim] = {
            q["id"]: truncate_mrl(query_vec_by_id[q["id"]][None, :], dim)[0]
            for q in QUERIES
        }

    db = ClinRefDatabase()
    lexical_results = {
        q["id"]: _lexical_search(db, q["query"], limit=50) for q in QUERIES
    }
    lexical_table_results = {
        q["id"]: _lexical_table_search(db, q["query"], limit=50)
        for q in QUERIES
        if q.get("table_targets")
    }
    print("[eval] computed lexical baseline rankings", flush=True)

    # ------------------------------------------------------------------
    # Topic retrieval evaluation
    # ------------------------------------------------------------------
    topic_queries = [
        q for q in QUERIES if q["topic_targets"] and q["category"] in TOPIC_QUERY_CATEGORIES
    ]
    topic_query_results: list[dict[str, Any]] = []
    topic_metric_lists: dict[str, dict[str, list[dict[str, Any]]]] = {
        "lexical_full": {},
        **{f"{dim}|semantic_pool": {} for dim in dims},
        **{
            f"{dim}|hybrid|{variant}": {}
            for dim in dims
            for variant in HYBRID_VARIANTS
        },
    }

    for q in topic_queries:
        lex = lexical_results[q["id"]]
        lex_ids = [str(r["id"]) for r in lex.get("results", [])]
        lex_metrics = compute_metrics(lex_ids, q["topic_targets"])
        topic_metric_lists["lexical_full"].setdefault(q["category"], []).append(
            lex_metrics
        )
        topic_metric_lists["lexical_full"].setdefault("__all__", []).append(
            lex_metrics
        )
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            sem_ranked, sem_scores = _sorted_semantic_ranking(
                topic_vectors_by_dim[dim], topic_ids, qvec
            )
            sem_metrics = compute_metrics(sem_ranked, q["topic_targets"])
            topic_metric_lists[f"{dim}|semantic_pool"].setdefault(
                q["category"], []
            ).append(sem_metrics)
            topic_metric_lists[f"{dim}|semantic_pool"].setdefault(
                "__all__", []
            ).append(sem_metrics)
            variant_rankings = hybrid_rrf_variants(lex_ids, sem_ranked)
            variant_metrics: dict[str, Any] = {}
            for variant in HYBRID_VARIANTS:
                metrics = compute_metrics(
                    variant_rankings[variant], q["topic_targets"]
                )
                variant_metrics[variant] = metrics
                topic_metric_lists[f"{dim}|hybrid|{variant}"].setdefault(
                    q["category"], []
                ).append(metrics)
                topic_metric_lists[f"{dim}|hybrid|{variant}"].setdefault(
                    "__all__", []
                ).append(metrics)
            balanced_ids = variant_rankings["balanced"]
            sem_top5 = [
                {
                    "id": tid,
                    "title": topic_titles.get(tid, ""),
                    "score": float(round(float(sem_scores[i]), 4)),
                }
                for i, tid in enumerate(sem_ranked[:5])
            ]
            dim_results[str(dim)] = {
                "semantic_pool": {
                    "metrics": sem_metrics,
                    "top5": sem_top5,
                },
                "hybrid_rrf": {
                    "metrics": variant_metrics["balanced"],
                    "top5": _short_list(balanced_ids, 5),
                },
                "hybrid_variants": {
                    variant: {"metrics": variant_metrics[variant]}
                    for variant in HYBRID_VARIANTS
                },
            }
        topic_query_results.append(
            {
                "id": q["id"],
                "category": q["category"],
                "query": q["query"],
                "topic_targets": q["topic_targets"],
                "diagnostic_topics": q["diagnostic_topics"],
                "lexical_full": {
                    "match_type": lex.get("match_type"),
                    "metrics": lex_metrics,
                    "top5": _short_list(lex_ids, 5),
                    "matched_section_count": len(lex.get("matched_sections") or []),
                    "matched_table_count": len(lex.get("matched_tables") or []),
                },
                "dimensions": dim_results,
            }
        )

    def _topic_summary_for_subset(categories: Sequence[str]) -> dict[str, Any]:
        cats = list(categories)
        cat_metrics: dict[str, list[dict[str, Any]]] = {}
        for method, by_cat in topic_metric_lists.items():
            merged: list[dict[str, Any]] = []
            for cat in cats:
                merged.extend(by_cat.get(cat, []))
            cat_metrics[method] = merged
        overall = {
            "n_queries": len(cat_metrics["lexical_full"]),
            "lexical_full": _aggregate_metrics(cat_metrics["lexical_full"]),
            "dimensions": {},
        }
        for dim in dims:
            variants = {
                variant: _aggregate_metrics(
                    cat_metrics[f"{dim}|hybrid|{variant}"]
                )
                for variant in HYBRID_VARIANTS
            }
            overall["dimensions"][str(dim)] = {
                "semantic_pool": _aggregate_metrics(
                    cat_metrics[f"{dim}|semantic_pool"]
                ),
                "hybrid_rrf": variants["balanced"],
                "hybrid_variants": variants,
            }
        return overall

    topic_summary = {
        "positive_overall": _topic_summary_for_subset(TOPIC_QUERY_CATEGORIES),
        "by_category": {
            cat: _topic_summary_for_subset([cat])
            for cat in TOPIC_QUERY_CATEGORIES
        },
        "queries": topic_query_results,
    }

    # ------------------------------------------------------------------
    # Table graphics retrieval evaluation
    # ------------------------------------------------------------------
    table_queries = [q for q in QUERIES if q.get("table_targets")]
    table_ids_in_index = [m["entity_id"] for m in doc_meta if m["kind"] == 2]
    table_pool_indices = index["table_indices"]
    table_meta = [doc_meta[idx] for idx in table_pool_indices]
    table_entity_ids = [m["entity_id"] for m in table_meta]
    table_titles = {m["entity_id"]: m["topic_title"] for m in table_meta}
    table_query_results: list[dict[str, Any]] = []
    table_metric_lists: dict[str, list[dict[str, Any]]] = {
        "lexical_fts_full": [],
        **{f"{dim}|semantic_pool": [] for dim in dims},
        **{
            f"{dim}|hybrid|{variant}": []
            for dim in dims
            for variant in HYBRID_VARIANTS
        },
    }

    for q in table_queries:
        hits = lexical_table_results.get(q["id"], [])
        lex_table_ids = [str(h["entity_id"]) for h in hits]
        lex_metrics = compute_metrics(lex_table_ids, q["table_targets"])
        table_metric_lists["lexical_fts_full"].append(lex_metrics)
        # Also record whether production searchTopics surfaced the table.
        matched_tables = [
            str(t["graphicId"])
            for t in (lexical_results[q["id"]].get("matched_tables") or [])
            if t.get("graphicId")
        ]
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            if table_pool_indices:
                table_vecs = doc_vectors_by_dim[dim][table_pool_indices]
                sem_ranked, sem_scores = _sorted_semantic_ranking(
                    table_vecs, table_entity_ids, qvec
                )
            else:
                sem_ranked, sem_scores = [], np.zeros((0,), dtype=np.float32)
            sem_metrics = compute_metrics(sem_ranked, q["table_targets"])
            variant_rankings = hybrid_rrf_variants(lex_table_ids, sem_ranked)
            variant_metrics = {
                variant: compute_metrics(
                    variant_rankings[variant], q["table_targets"]
                )
                for variant in HYBRID_VARIANTS
            }
            table_metric_lists[f"{dim}|semantic_pool"].append(sem_metrics)
            for variant in HYBRID_VARIANTS:
                table_metric_lists[f"{dim}|hybrid|{variant}"].append(
                    variant_metrics[variant]
                )
            balanced_ids = variant_rankings["balanced"]
            dim_results[str(dim)] = {
                "semantic_pool": {
                    "metrics": sem_metrics,
                    "top5": [
                        {
                            "id": tid,
                            "title": table_titles.get(tid, ""),
                            "score": float(round(float(sem_scores[i]), 4)),
                        }
                        for i, tid in enumerate(sem_ranked[:5])
                    ],
                },
                "hybrid_rrf": {
                    "metrics": variant_metrics["balanced"],
                    "top5": _short_list(balanced_ids, 5),
                },
                "hybrid_variants": {
                    variant: {"metrics": variant_metrics[variant]}
                    for variant in HYBRID_VARIANTS
                },
            }
        table_query_results.append(
            {
                "id": q["id"],
                "query": q["query"],
                "table_targets": q["table_targets"],
                "lexical_fts_full": {
                    "metrics": lex_metrics,
                    "top5": _short_list(lex_table_ids, 5),
                    "search_topics_matched_tables": matched_tables,
                    "search_topics_rank": _rank_of_targets(
                        matched_tables, q["table_targets"]
                    ),
                },
                "dimensions": dim_results,
            }
        )

    table_summary = {
        "pool_size": len(table_entity_ids),
        "overall": {
            "n_queries": len(table_queries),
            "lexical_fts_full": _aggregate_metrics(
                table_metric_lists["lexical_fts_full"]
            ),
            "dimensions": {
                str(dim): {
                    "semantic_pool": _aggregate_metrics(
                        table_metric_lists[f"{dim}|semantic_pool"]
                    ),
                    "hybrid_rrf": _aggregate_metrics(
                        table_metric_lists[f"{dim}|hybrid|balanced"]
                    ),
                    "hybrid_variants": {
                        variant: _aggregate_metrics(
                            table_metric_lists[f"{dim}|hybrid|{variant}"]
                        )
                        for variant in HYBRID_VARIANTS
                    },
                }
                for dim in dims
            },
        },
        "queries": table_query_results,
    }

    # ------------------------------------------------------------------
    # Topic-scoped section pinpointing evaluation
    # ------------------------------------------------------------------
    section_queries = [q for q in QUERIES if q.get("section_target")]
    section_query_results: list[dict[str, Any]] = []
    section_metric_lists: dict[str, list[dict[str, Any]]] = {
        "lexical_topic_scoped": [],
        **{f"{dim}|semantic_pool": [] for dim in dims},
        **{
            f"{dim}|hybrid|{variant}": []
            for dim in dims
            for variant in HYBRID_VARIANTS
        },
    }
    for q in section_queries:
        sec = q["section_target"]
        topic_id = str(sec["topic_id"])
        target_groups = [list(sec["section_ids"])]
        scoped = db.search_topic_sections_fts(
            topic_id,
            q["query"],
            search_query=q["query"],
            limit=100,
        )
        lex_section_ids = [str(item.get("sectionId")) for item in scoped if item.get("sectionId")]
        lex_metrics = compute_metrics(lex_section_ids, target_groups)
        section_metric_lists["lexical_topic_scoped"].append(lex_metrics)

        topic_section_indices = index["sections_by_topic"].get(topic_id, [])
        section_ids_for_topic = [
            str(doc_meta[idx]["section_id"]) for idx in topic_section_indices
        ]
        section_id_to_meta = {
            str(doc_meta[idx]["section_id"]): doc_meta[idx]
            for idx in topic_section_indices
        }
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            if topic_section_indices:
                sec_vecs = doc_vectors_by_dim[dim][topic_section_indices]
                sem_ranked, sem_scores = _sorted_semantic_ranking(
                    sec_vecs, section_ids_for_topic, qvec
                )
            else:
                sem_ranked, sem_scores = [], np.zeros((0,), dtype=np.float32)
            sem_metrics = compute_metrics(sem_ranked, target_groups)
            variant_rankings = hybrid_rrf_variants(
                lex_section_ids, sem_ranked, balanced_lex_k=8
            )
            variant_metrics = {
                variant: compute_metrics(
                    variant_rankings[variant], target_groups
                )
                for variant in HYBRID_VARIANTS
            }
            section_metric_lists[f"{dim}|semantic_pool"].append(sem_metrics)
            for variant in HYBRID_VARIANTS:
                section_metric_lists[f"{dim}|hybrid|{variant}"].append(
                    variant_metrics[variant]
                )
            balanced_ids = variant_rankings["balanced"]
            dim_results[str(dim)] = {
                "semantic_pool": {
                    "metrics": sem_metrics,
                    "top5": [
                        {
                            "section_id": sid,
                            "heading": section_id_to_meta.get(sid, {}).get("heading", ""),
                            "score": float(round(float(sem_scores[i]), 4)),
                        }
                        for i, sid in enumerate(sem_ranked[:5])
                    ],
                },
                "hybrid_rrf": {
                    "metrics": variant_metrics["balanced"],
                    "top5": _short_list(balanced_ids, 5),
                },
                "hybrid_variants": {
                    variant: {"metrics": variant_metrics[variant]}
                    for variant in HYBRID_VARIANTS
                },
            }
        section_query_results.append(
            {
                "id": q["id"],
                "query": q["query"],
                "topic_id": topic_id,
                "section_targets": target_groups,
                "topic_section_pool_size": len(section_ids_for_topic),
                "lexical_topic_scoped": {
                    "metrics": lex_metrics,
                    "top5": _short_list(lex_section_ids, 5),
                },
                "dimensions": dim_results,
            }
        )

    section_summary = {
        "overall": {
            "n_queries": len(section_queries),
            "lexical_topic_scoped": _aggregate_metrics(
                section_metric_lists["lexical_topic_scoped"]
            ),
            "dimensions": {
                str(dim): {
                    "semantic_pool": _aggregate_metrics(
                        section_metric_lists[f"{dim}|semantic_pool"]
                    ),
                    "hybrid_rrf": _aggregate_metrics(
                        section_metric_lists[f"{dim}|hybrid|balanced"]
                    ),
                    "hybrid_variants": {
                        variant: _aggregate_metrics(
                            section_metric_lists[f"{dim}|hybrid|{variant}"]
                        )
                        for variant in HYBRID_VARIANTS
                    },
                }
                for dim in dims
            },
        },
        "queries": section_query_results,
    }

    # ------------------------------------------------------------------
    # Abstention / negative-query calibration
    # ------------------------------------------------------------------
    negative_queries = [q for q in QUERIES if q.get("expect_abstain")]
    positive_topic_queries = topic_queries
    negative_results: list[dict[str, Any]] = []
    positive_scores_by_dim: dict[int, list[float]] = {dim: [] for dim in dims}
    negative_scores_by_dim: dict[int, list[float]] = {dim: [] for dim in dims}
    positive_target_scores_by_dim: dict[int, list[float]] = {dim: [] for dim in dims}

    for q in positive_topic_queries:
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            scores = topic_vectors_by_dim[dim] @ qvec
            positive_scores_by_dim[dim].append(float(np.max(scores)))
            target_ids = {str(t) for group in q["topic_targets"] for t in group}
            target_scores = [
                float(scores[i])
                for i, tid in enumerate(topic_ids)
                if tid in target_ids
            ]
            positive_target_scores_by_dim[dim].append(
                max(target_scores) if target_scores else float("nan")
            )

    for q in negative_queries:
        lex = lexical_results[q["id"]]
        lex_ids = [str(r["id"]) for r in lex.get("results", [])]
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            scores = topic_vectors_by_dim[dim] @ qvec
            top_idx = int(np.argmax(scores))
            max_sim = float(scores[top_idx])
            negative_scores_by_dim[dim].append(max_sim)
            dim_results[str(dim)] = {
                "max_topic_similarity": round(max_sim, 4),
                "top_topic": {
                    "id": topic_ids[top_idx],
                    "title": topic_titles.get(topic_ids[top_idx], ""),
                },
            }
        negative_results.append(
            {
                "id": q["id"],
                "query": q["query"],
                "lexical": {
                    "match_type": lex.get("match_type"),
                    "result_count": len(lex_ids),
                    "top1": (
                        {
                            "id": lex_ids[0],
                            "title": lex["results"][0].get("title", ""),
                        }
                        if lex_ids
                        else None
                    ),
                    "spurious_hit": bool(lex_ids)
                    or str(lex.get("match_type", "empty")) != "empty",
                },
                "dimensions": dim_results,
            }
        )

    abstention: dict[str, Any] = {
        "lexical_negative_spurious_rate": (
            sum(1 for r in negative_results if r["lexical"]["spurious_hit"])
            / len(negative_results)
            if negative_results
            else 0.0
        ),
        "dimensions": {},
        "queries": negative_results,
    }
    for dim in dims:
        pos = positive_scores_by_dim[dim]
        neg = negative_scores_by_dim[dim]
        drain = [v for v in positive_target_scores_by_dim[dim] if not math.isnan(v)]
        abstention["dimensions"][str(dim)] = {
            "positive_max_sim_quantiles": _quantiles(pos),
            "positive_target_sim_quantiles": _quantiles(drain),
            "negative_max_sim_quantiles": _quantiles(neg),
            "roc_auc_max_sim": _roc_auc(pos, neg),
            "best_threshold": _best_threshold(pos, neg),
        }

    # ------------------------------------------------------------------
    # Negation diagnostics
    # ------------------------------------------------------------------
    negation_diagnostics: list[dict[str, Any]] = []
    for q in QUERIES:
        if q["category"] != "negation":
            continue
        lex = lexical_results[q["id"]]
        lex_ids = [str(r["id"]) for r in lex.get("results", [])]
        tracked_ids = sorted(
            {str(t) for group in q["topic_targets"] for t in group}
            | set(q["diagnostic_topics"])
        )
        entry: dict[str, Any] = {
            "id": q["id"],
            "query": q["query"],
            "notes": q["notes"],
            "tracked_topics": {
                tid: {
                    "title": topic_titles.get(tid, ""),
                    "lexical_rank": (
                        lex_ids.index(tid) + 1 if tid in lex_ids else None
                    ),
                }
                for tid in tracked_ids
            },
            "dimensions": {},
        }
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            sem_ranked, sem_scores = _sorted_semantic_ranking(
                topic_vectors_by_dim[dim], topic_ids, qvec
            )
            sem_rank_lookup = {tid: i + 1 for i, tid in enumerate(sem_ranked)}
            hybrid_ids = reciprocal_rank_fusion(lex_ids, sem_ranked)
            hyb_rank_lookup = {tid: i + 1 for i, tid in enumerate(hybrid_ids)}
            entry["dimensions"][str(dim)] = {
                "semantic_ranks": {
                    tid: sem_rank_lookup.get(tid) for tid in tracked_ids
                },
                "hybrid_ranks": {
                    tid: hyb_rank_lookup.get(tid) for tid in tracked_ids
                },
                "semantic_top5": [
                    {
                        "id": tid,
                        "title": topic_titles.get(tid, ""),
                        "score": float(round(float(sem_scores[i]), 4)),
                    }
                    for i, tid in enumerate(sem_ranked[:5])
                ],
                "hybrid_top5": _short_list(hybrid_ids, 5),
            }
        negation_diagnostics.append(entry)

    # ------------------------------------------------------------------
    # Assemble output and print summary
    # ------------------------------------------------------------------
    topics_by_kind = {
        "kind1_sections": sum(1 for m in doc_meta if m["kind"] == 1),
        "kind2_tables": sum(1 for m in doc_meta if m["kind"] == 2),
        "kind3_calc_narrative": sum(1 for m in doc_meta if m["kind"] == 3),
    }
    result = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "config": {
            "index": str(args.index),
            "index_size_bytes": args.index.stat().st_size,
            "index_meta": meta,
            "runtime": runtime,
            "dims_evaluated": dims,
            "rrf_k": RRF_K,
            "query_count": len(QUERIES),
            "topic_count_in_index": len(topic_ids),
            "doc_count_in_index": len(doc_meta),
            "doc_counts_by_kind": topics_by_kind,
            "table_pool_size": len(table_entity_ids),
            "pinpoint_topics": PINPOINT_TOPICS,
        },
        "topic_retrieval": topic_summary,
        "table_retrieval": table_summary,
        "section_pinpointing": section_summary,
        "abstention": abstention,
        "negation_diagnostics": negation_diagnostics,
    }

    out_json = Path(args.out_json)
    out_json.parent.mkdir(parents=True, exist_ok=True)
    out_json.write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding="utf-8")

    # ---- stdout summary ----
    def _fmt_metrics(m: dict[str, Any]) -> str:
        if not m or m.get("n", 0) == 0:
            return "n=0"
        return (
            f"R@1={m['hit@1']:.2f} R@3={m['hit@3']:.2f} "
            f"R@5={m['hit@5']:.2f} R@10={m['hit@10']:.2f} MRR={m['mrr@10']:.2f}"
        )

    print("\n=== Topic retrieval (positive queries, n=%d) ===" % topic_summary["positive_overall"]["n_queries"])
    print("  lexical_full :", _fmt_metrics(topic_summary["positive_overall"]["lexical_full"]))
    for dim in dims:
        block = topic_summary["positive_overall"]["dimensions"][str(dim)]
        print(f"  dim={dim} semantic_pool :", _fmt_metrics(block["semantic_pool"]))
        print(f"  dim={dim} hybrid_rrf    :", _fmt_metrics(block["hybrid_rrf"]))
        for variant in HYBRID_VARIANTS:
            if variant == "balanced":
                continue
            print(
                f"  dim={dim} hybrid[{variant:<14}] :",
                _fmt_metrics(block["hybrid_variants"][variant]),
            )
    primary_dim = str(dims[0])
    print(f"\n  By category (dim={primary_dim}):")
    for cat in TOPIC_QUERY_CATEGORIES:
        c = topic_summary["by_category"][cat]
        lex_m = c["lexical_full"]
        sem_m = c["dimensions"][primary_dim]["semantic_pool"]
        hyb_m = c["dimensions"][primary_dim]["hybrid_rrf"]
        print(
            f"    {cat:<16} n={c['n_queries']:<2} lex={_fmt_metrics(lex_m)} | "
            f"d{primary_dim} sem={_fmt_metrics(sem_m)} | hybrid={_fmt_metrics(hyb_m)}"
        )

    print("\n=== Table graphics retrieval (n=%d, table pool=%d) ===" % (len(table_queries), len(table_entity_ids)))
    print("  lexical_fts_full :", _fmt_metrics(table_summary["overall"]["lexical_fts_full"]))
    for dim in dims:
        block = table_summary["overall"]["dimensions"][str(dim)]
        print(f"  dim={dim} semantic_pool :", _fmt_metrics(block["semantic_pool"]))
        print(f"  dim={dim} hybrid_rrf    :", _fmt_metrics(block["hybrid_rrf"]))
        for variant in HYBRID_VARIANTS:
            if variant == "balanced":
                continue
            print(
                f"  dim={dim} hybrid[{variant:<14}] :",
                _fmt_metrics(block["hybrid_variants"][variant]),
            )

    print("\n=== Topic-scoped section pinpointing (n=%d) ===" % len(section_queries))
    print("  lexical_topic_scoped :", _fmt_metrics(section_summary["overall"]["lexical_topic_scoped"]))
    for dim in dims:
        block = section_summary["overall"]["dimensions"][str(dim)]
        print(f"  dim={dim} semantic_pool :", _fmt_metrics(block["semantic_pool"]))
        print(f"  dim={dim} hybrid_rrf    :", _fmt_metrics(block["hybrid_rrf"]))
        for variant in HYBRID_VARIANTS:
            if variant == "balanced":
                continue
            print(
                f"  dim={dim} hybrid[{variant:<14}] :",
                _fmt_metrics(block["hybrid_variants"][variant]),
            )

    print("\n=== Abstention calibration (n_pos=%d, n_neg=%d) ===" % (len(positive_topic_queries), len(negative_queries)))
    print(f"  lexical negative spurious hit rate: {abstention['lexical_negative_spurious_rate']:.2f}")
    for dim in dims:
        block = abstention["dimensions"][str(dim)]
        print(
            f"  dim={dim}: pos_max median={block['positive_max_sim_quantiles']['median']:.3f} "
            f"min={block['positive_max_sim_quantiles']['min']:.3f} | "
            f"neg_max median={block['negative_max_sim_quantiles']['median']:.3f} "
            f"max={block['negative_max_sim_quantiles']['max']:.3f} | "
            f"AUC={block['roc_auc_max_sim']:.3f} | best_thr={block['best_threshold']['threshold']:.3f} "
            f"bal_acc={block['best_threshold']['balanced_accuracy']:.3f}"
        )

    print("\n=== Negation diagnostics ===")
    for entry in negation_diagnostics:
        dim_key = str(dims[0])
        block = entry["dimensions"][dim_key]
        print(f"  {entry['id']}: {entry['query']}")
        print(f"    tracked lexical ranks: { {k: v['lexical_rank'] for k, v in entry['tracked_topics'].items()} }")
        print(f"    dim={dim_key} semantic ranks: {block['semantic_ranks']} hybrid ranks: {block['hybrid_ranks']}")
        print(f"    dim={dim_key} semantic top5: {block['semantic_top5']}")

    print(f"\nWrote full JSON results to {out_json}", flush=True)
    return 0


def _load_full_index_mixed(index_path: Path) -> dict[str, Any]:
    """Load Tier 1 (topics 256-d, tables 768-d, calcs 768-d), UI media (kind=4 256-d),
    and intent prototypes (768-d) in RAM; keep Tier 2 sections (kind=1) on disk via SQLite index.
    """
    if not index_path.exists():
        raise FileNotFoundError(f"Embedding index not found: {index_path}")
    conn = sqlite3.connect(str(index_path))
    conn.row_factory = sqlite3.Row
    meta = read_meta(conn)

    # Topics (256-d)
    t_rows = conn.execute(
        "SELECT topic_id, topic_subtype, title, dim, scale, vector "
        "FROM topic_embeddings ORDER BY topic_id"
    ).fetchall()
    topic_ids = [str(r["topic_id"]) for r in t_rows]
    topic_titles = {str(r["topic_id"]): str(r["title"]) for r in t_rows}
    topic_subtypes = {str(r["topic_id"]): str(r["topic_subtype"]) for r in t_rows}
    topic_dim = int(t_rows[0]["dim"])
    topic_vecs = normalize_matrix(
        np.stack(
            [dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])) for r in t_rows],
            axis=0,
        ).astype(np.float32)
    )

    def _load_kind(kind: int) -> tuple[list[dict[str, Any]], np.ndarray, int]:
        rows = conn.execute(
            "SELECT doc_id, chunk_idx, entity_id, section_id, topic_subtype, topic_title, "
            "heading, dim, scale, vector FROM doc_embeddings "
            "WHERE kind = ? ORDER BY entity_id, chunk_idx",
            (kind,),
        ).fetchall()
        if not rows:
            return [], np.zeros((0, 0), dtype=np.float32), 0
        dim = int(rows[0]["dim"])
        items: list[dict[str, Any]] = []
        vecs: list[np.ndarray] = []
        for r in rows:
            items.append(
                {
                    "doc_id": int(r["doc_id"]),
                    "chunk_idx": int(r["chunk_idx"]),
                    "kind": kind,
                    "entity_id": str(r["entity_id"]),
                    "section_id": r["section_id"],
                    "topic_subtype": str(r["topic_subtype"]),
                    "topic_title": str(r["topic_title"]),
                    "heading": str(r["heading"]),
                }
            )
            vecs.append(dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])))
        mat = normalize_matrix(np.stack(vecs, axis=0).astype(np.float32))
        return items, mat, dim

    table_items, table_vecs, table_dim = _load_kind(2)
    calc_items, calc_vecs, calc_dim = _load_kind(3)
    media_items, media_vecs, media_dim = _load_kind(4)

    # Intent prototypes (768-d)
    p_rows = conn.execute(
        "SELECT intent_id, label, dim, scale, vector FROM intent_prototypes ORDER BY intent_id"
    ).fetchall()
    intent_ids = [str(r["intent_id"]) for r in p_rows]
    intent_labels = {str(r["intent_id"]): str(r["label"]) for r in p_rows}
    intent_vecs = (
        normalize_matrix(
            np.stack(
                [dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])) for r in p_rows],
                axis=0,
            ).astype(np.float32)
        )
        if p_rows
        else np.zeros((0, 0), dtype=np.float32)
    )
    intent_dim = int(p_rows[0]["dim"]) if p_rows else 0

    kind1_count = int(conn.execute("SELECT COUNT(*) FROM doc_embeddings WHERE kind = 1").fetchone()[0])

    # Pre-group entity_id -> list of chunk row indices for max-pooling
    def _group_by_entity(items: Sequence[dict[str, Any]]) -> dict[str, list[int]]:
        groups: dict[str, list[int]] = {}
        for idx, m in enumerate(items):
            groups.setdefault(m["entity_id"], []).append(idx)
        return groups

    return {
        "conn": conn,
        "meta": meta,
        "topic_dim": topic_dim,
        "topic_ids": topic_ids,
        "topic_titles": topic_titles,
        "topic_subtypes": topic_subtypes,
        "topic_id_to_idx": {tid: i for i, tid in enumerate(topic_ids)},
        "topic_vecs": topic_vecs,
        "table_dim": table_dim,
        "table_items": table_items,
        "table_vecs": table_vecs,
        "table_groups": _group_by_entity(table_items),
        "calc_dim": calc_dim,
        "calc_items": calc_items,
        "calc_vecs": calc_vecs,
        "calc_groups": _group_by_entity(calc_items),
        "media_dim": media_dim,
        "media_items": media_items,
        "media_vecs": media_vecs,
        "media_groups": _group_by_entity(media_items),
        "intent_ids": intent_ids,
        "intent_labels": intent_labels,
        "intent_vecs": intent_vecs,
        "intent_dim": intent_dim,
        "kind1_count": kind1_count,
    }


def _maxpool_entity_ranking(
    vecs: np.ndarray,
    items: Sequence[dict[str, Any]],
    qvec: np.ndarray,
) -> tuple[list[str], dict[str, float]]:
    """Compute max-pooled cosine score per entity_id across chunk_idx rows."""
    if vecs.shape[0] == 0:
        return [], {}
    scores = vecs @ qvec.astype(np.float32)
    best: dict[str, float] = {}
    for idx, sc in enumerate(scores):
        eid = items[idx]["entity_id"]
        val = float(sc)
        prev = best.get(eid)
        if prev is None or val > prev:
            best[eid] = val
    ordered = sorted(best.items(), key=lambda kv: (-kv[1], kv[0]))
    return [eid for eid, _ in ordered], best


def _query_tier2_sections(
    conn: sqlite3.Connection,
    topic_ids: Sequence[str],
    qvec_256: np.ndarray,
    *,
    section_cache: Optional[dict[str, tuple[list[dict[str, Any]], np.ndarray]]] = None,
) -> list[dict[str, Any]]:
    """Query Tier 2 kind=1 sections scoped by topic_ids, max-pooled per (entity_id, section_id)."""
    best: dict[tuple[str, str], dict[str, Any]] = {}
    for tid in topic_ids:
        cached = section_cache.get(tid) if section_cache is not None else None
        if cached is None:
            rows = conn.execute(
                "SELECT entity_id, section_id, chunk_idx, topic_title, heading, dim, scale, vector "
                "FROM doc_embeddings WHERE kind = 1 AND entity_id = ?",
                (tid,),
            ).fetchall()
            if rows:
                items = [
                    {
                        "entity_id": str(r["entity_id"]),
                        "section_id": str(r["section_id"] or ""),
                        "topic_title": str(r["topic_title"]),
                        "heading": str(r["heading"]),
                    }
                    for r in rows
                ]
                mat = normalize_matrix(
                    np.stack(
                        [dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])) for r in rows],
                        axis=0,
                    ).astype(np.float32)
                )
            else:
                items, mat = [], np.zeros((0, 0), dtype=np.float32)
            if section_cache is not None:
                section_cache[tid] = (items, mat)
        else:
            items, mat = cached
        if mat.shape[0] == 0:
            continue
        scores = mat @ qvec_256.astype(np.float32)
        for idx, sc in enumerate(scores):
            it = items[idx]
            sid = it["section_id"]
            if not sid:
                continue
            key = (it["entity_id"], sid)
            val = float(sc)
            prev = best.get(key)
            if prev is None or val > prev["score"]:
                best[key] = {
                    "topicId": it["entity_id"],
                    "sectionId": sid,
                    "topicTitle": it["topic_title"],
                    "heading": it["heading"],
                    "score": val,
                }
    return sorted(best.values(), key=lambda r: (-r["score"], r["topicId"], r["sectionId"]))


def _pre_m1_lexical_search(
    db: ClinRefDatabase,
    query: str,
    *,
    m1_out: Optional[dict[str, Any]] = None,
    limit: int = 50,
) -> dict[str, Any]:
    """Reconstruct pre-Milestone-1 lexical output (no OR-table fallback, no linked tables)."""
    clean = query.strip().lower()
    if not clean:
        return {"results": [], "match_type": "empty", "matched_sections": [], "matched_tables": []}
    with db._lock:
        rules = db._get_replac_rules()
        fixed_tokens, stopword_free, filler_free, sig_fts_tokens = db._normalize_query_tokens(clean, rules)
        unidex_out = db._search_unidex_cascade(clean, rules, fixed_tokens, stopword_free, filler_free, limit=limit)
        unidex_out.setdefault("matched_sections", [])
        unidex_out.setdefault("matched_tables", [])
        if not db._should_trigger_fts(unidex_out["match_type"], sig_fts_tokens):
            return unidex_out
        fts_hits, matched_all = db._search_fts_with_and_fallback(
            sig_fts_tokens, include_media=False, include_snippets=True, limit=db._FTS_HYBRID_POOL_LIMIT
        )
        # Pre-M1 bug: dropped non-AND table hits when section hits satisfied AND.
        base_tables = [h for h in fts_hits if h["kind"] == 2 and (not matched_all or h.get("from_and_query", True))]
        matched_tables = [
            {
                "graphicId": h["entity_id"],
                "title": h["topic_title"],
                "parentTopicId": h.get("parent_topic_id"),
                "parentTopicTitle": h.get("parent_topic_title"),
                "snippet": h["snippet"],
            }
            for h in base_tables[: db._FTS_MAX_TABLE_HITS]
        ]
        base_out = m1_out if m1_out is not None else db.search_topics_detailed(query, limit=limit)
        return {
            **base_out,
            "matched_tables": matched_tables,
        }


def _calibrated_fuse(
    lex_ids: Sequence[str],
    sem_scores: Mapping[str, float],
    *,
    topic_subtypes: Mapping[str, str],
    topic_titles: Mapping[str, str],
    query_lower: str,
    match_type: str,
    calc_scores: Optional[Mapping[str, float]] = None,
    w_sem: float = 1.0,
    w_lex: float = 0.25,
    pin_exact: bool = True,
    pin_n: int = 2,
    subtype_boost: float = 0.04,
    intent_scores: Optional[Mapping[str, float]] = None,
    calc_boost: float = 0.08,
    dedup_family: bool = False,
    limit: int = 50,
) -> list[str]:
    """Calibrated linear+rank fusion with optional exact-match pinning, subtype tie-breaking,
    calculator score promotion, and Basics/Beyond-the-Basics family dedup.
    """
    lex_rank = {tid: rank for rank, tid in enumerate(lex_ids, start=1)}
    sem_top = sorted(sem_scores.items(), key=lambda kv: -kv[1])[:80]
    pool = set(lex_ids[:50]) | {tid for tid, _ in sem_top}
    if calc_scores:
        pool |= {cid for cid, _ in sorted(calc_scores.items(), key=lambda kv: -kv[1])[:10]}

    # Compute intent cues cleanly (deterministic metadata/keywords + optional prototype cues).
    wants_peds = any(tok in query_lower for tok in ("child", "children", "pediatric", "infant", "neonate", "newborn", "kids", "boy", "girl"))
    wants_adult = "adult" in query_lower
    wants_patient = "patient" in query_lower and "drug information" in query_lower
    wants_clinician_drug = ("drug information" in query_lower and "patient" not in query_lower) or "boxed warning" in query_lower
    wants_calc = any(tok in query_lower for tok in ("score", "calculator", "formula", "index", "criteria", "wells", "curb", "cha2ds2", "padua", "fib-4"))
    if intent_scores:
        if intent_scores.get("pediatric", 0.0) >= 0.42:
            wants_peds = True
        if intent_scores.get("table_criteria", 0.0) >= 0.45:
            wants_calc = True

    scored: list[tuple[float, str]] = []
    for tid in pool:
        s_cos = float(sem_scores.get(tid, 0.0))
        if calc_scores and tid in calc_scores:
            # Blend native 768-d calc cosine when stronger than 256-d topic cosine.
            s_cos = max(s_cos, float(calc_scores[tid]) + (calc_boost if wants_calc else 0.0))
        lr = lex_rank.get(tid)
        s_lex = (1.0 / (10.0 + lr)) * 11.0 if lr is not None else 0.0  # rank 1 -> 1.0, rank 10 -> 0.55
        sub = topic_subtypes.get(tid, "")
        adj = 0.0
        if wants_peds:
            if sub in ("drug_pediatric",):
                adj += subtype_boost * 1.5
            elif sub in ("drug_general", "drug_patient"):
                adj -= subtype_boost * 0.5
        elif wants_adult and sub == "drug_pediatric":
            adj -= subtype_boost
        if wants_patient:
            if sub in ("drug_patient", "medical_patient", "medical_basics"):
                adj += subtype_boost * 1.5
            elif sub == "drug_general":
                adj -= subtype_boost * 0.5
        elif wants_clinician_drug:
            if sub == "drug_general":
                adj += subtype_boost
            elif sub in ("drug_patient", "medical_patient"):
                adj -= subtype_boost * 1.0
        # Slight penalty on consumer leaflets unless query explicitly asks for patient info.
        if not wants_patient and sub in ("drug_patient", "medical_patient"):
            adj -= 0.015
        if wants_calc and sub == "calc_professional":
            adj += subtype_boost * 1.5
        total = w_sem * s_cos + w_lex * s_lex + adj
        scored.append((total, tid))

    scored.sort(key=lambda kv: (-kv[0], kv[1]))
    ranked = [tid for _, tid in scored]

    # Exact-match pinning (only for high-precision unidex hits so cosine never displaces exact drug/calc matches).
    if pin_exact and match_type in ("exact", "title_exact", "prefix_exact") and lex_ids:
        pinned = list(lex_ids[:pin_n])
        ranked = pinned + [tid for tid in ranked if tid not in set(pinned)]

    if dedup_family:
        def _family_key(tid: str) -> str:
            t = topic_titles.get(tid, "").lower()
            for p in ("patient education: ",):
                if t.startswith(p):
                    t = t[len(p):]
            for s in (" (the basics)", " (beyond the basics)", ": drug information", ": patient drug information", ": pediatric drug information"):
                if t.endswith(s):
                    t = t[: -len(s)]
            return t.strip()
        kept: list[str] = []
        deferred: list[str] = []
        seen_fam: set[str] = set()
        for tid in ranked:
            fk = _family_key(tid)
            if fk and fk in seen_fam and len(kept) < 10:
                deferred.append(tid)
            else:
                seen_fam.add(fk)
                kept.append(tid)
        ranked = kept + deferred

    return ranked[:limit]


def _embed_queries_cached(
    queries: Sequence[dict[str, Any]],
    *,
    cache_path: Path,
    runtime: str,
    backend: str,
    threads: int,
    max_seq_len: int,
    model_path: Path,
    onnx_dir: Path,
    litert_cache_dir: Optional[Path],
) -> dict[str, np.ndarray]:
    """Embed all queries for search, question_answering, and classification tasks with disk cache."""
    expected_ids = [q["id"] for q in queries]
    if cache_path.exists():
        data = np.load(str(cache_path), allow_pickle=False)
        cached_ids = list(data["query_ids"].tolist()) if "query_ids" in data else []
        if cached_ids == expected_ids and all(k in data for k in ("search", "question_answering", "classification")):
            print(f"[full-eval] loaded cached query embeddings from {cache_path}", flush=True)
            return {
                "search": data["search"].astype(np.float32),
                "question_answering": data["question_answering"].astype(np.float32),
                "classification": data["classification"].astype(np.float32),
            }

    t0 = time.time()
    embedder = create_embedder(
        runtime,
        backend=backend,
        threads=threads,
        max_seq_len=max_seq_len,
        model_path=model_path,
        onnx_dir=onnx_dir,
        litert_cache_dir=litert_cache_dir,
    )
    out: dict[str, np.ndarray] = {}
    try:
        for task in ("search", "question_answering", "classification"):
            texts = [format_query(q["query"], task=task) for q in queries]
            t_task = time.time()
            arr = embedder.embed_texts(texts, batch_size=32).astype(np.float32)
            out[task] = normalize_matrix(arr)
            print(f"[full-eval] embedded {len(texts)} queries for task={task} in {time.time() - t_task:.1f}s", flush=True)
    finally:
        embedder.close()

    cache_path.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        str(cache_path),
        query_ids=np.asarray(expected_ids),
        search=out["search"],
        question_answering=out["question_answering"],
        classification=out["classification"],
    )
    print(f"[full-eval] total query embed time: {time.time() - t0:.1f}s (cached -> {cache_path})", flush=True)
    return out


def _run_full_eval(args: argparse.Namespace) -> int:
    """Milestone 3 full-corpus evaluation & calibration gate on mixed-dim clinref_embeddings_full.db."""
    t_start = time.time()
    queries = FULL_QUERIES
    q_idx_by_id = {q["id"]: idx for idx, q in enumerate(queries)}

    print(f"[full-eval] loading mixed-dim index {args.index} ...", flush=True)
    idx = _load_full_index_mixed(args.index)
    print(
        f"[full-eval] loaded topics={len(idx['topic_ids'])} ({idx['topic_dim']}d) "
        f"tables={len(idx['table_groups'])} ({len(idx['table_items'])} chunks, {idx['table_dim']}d) "
        f"calcs={len(idx['calc_groups'])} ({len(idx['calc_items'])} chunks, {idx['calc_dim']}d) "
        f"media_ui={len(idx['media_groups'])} ({len(idx['media_items'])} chunks, {idx['media_dim']}d) "
        f"tier2_sections_on_disk={idx['kind1_count']} intent_protos={len(idx['intent_ids'])}",
        flush=True,
    )

    # Validate every ground-truth target exists in the index.
    topic_set = set(idx["topic_ids"])
    table_set = set(idx["table_groups"].keys())
    media_set = set(idx["media_groups"].keys())
    missing_targets: list[str] = []
    for q in queries:
        for grp in q.get("topic_targets", []):
            for tid in grp:
                if str(tid) not in topic_set:
                    missing_targets.append(f"{q['id']}:topic:{tid}")
        for grp in q.get("table_targets", []):
            for gid in grp:
                if str(gid) not in table_set:
                    missing_targets.append(f"{q['id']}:table:{gid}")
        for grp in q.get("algorithm_targets", []):
            for aid in grp:
                if str(aid) not in media_set:
                    missing_targets.append(f"{q['id']}:alg:{aid}")
    if missing_targets:
        raise ValueError(f"Targets missing from full index: {missing_targets}")

    # Embed queries for all 3 task prefixes (cached).
    q_embs = _embed_queries_cached(
        queries,
        cache_path=args.query_cache,
        runtime=args.runtime,
        backend=args.backend,
        threads=args.threads,
        max_seq_len=args.max_seq_len,
        model_path=args.model_path,
        onnx_dir=args.onnx_dir,
        litert_cache_dir=args.litert_cache_dir,
    )

    # Precompute MRL 256-d query vectors for each task.
    q_256 = {task: truncate_mrl(mat, 256) for task, mat in q_embs.items()}
    q_768 = q_embs

    # Precompute 256-d truncated tables/calcs for uniform 256-d vs mixed-dim 768-d A/B.
    table_vecs_256 = truncate_mrl(idx["table_vecs"], 256) if idx["table_vecs"].size else idx["table_vecs"]
    calc_vecs_256 = truncate_mrl(idx["calc_vecs"], 256) if idx["calc_vecs"].size else idx["calc_vecs"]

    # Run lexical baselines once (with JSON cache for fast re-runs).
    db = ClinRefDatabase()
    lex_cache_path = args.query_cache.parent / "m3_lexical_cache.json"
    t_lex = time.time()
    m1_lex: dict[str, dict[str, Any]] = {}
    pre_m1_lex: dict[str, dict[str, Any]] = {}
    lex_tables: dict[str, list[dict[str, Any]]] = {}
    expected_qids = [q["id"] for q in queries]
    loaded_lex = False
    if lex_cache_path.exists():
        try:
            cached_lex = json.loads(lex_cache_path.read_text(encoding="utf-8"))
            if cached_lex.get("query_ids") == expected_qids:
                m1_lex = cached_lex["m1_lex"]
                pre_m1_lex = cached_lex["pre_m1_lex"]
                lex_tables = cached_lex["lex_tables"]
                loaded_lex = True
                print(f"[full-eval] loaded cached lexical baselines from {lex_cache_path}", flush=True)
        except Exception:
            pass
    if not loaded_lex:
        for i, q in enumerate(queries, start=1):
            m1_out = _lexical_search(db, q["query"], limit=50)
            m1_lex[q["id"]] = m1_out
            if q.get("table_targets"):
                pre_m1_lex[q["id"]] = _pre_m1_lexical_search(db, q["query"], m1_out=m1_out, limit=50)
                lex_tables[q["id"]] = _lexical_table_search(db, q["query"], limit=50)
            if i % 25 == 0 or i == len(queries):
                print(f"[full-eval] lexical {i}/{len(queries)} ({time.time() - t_lex:.1f}s)", flush=True)
        lex_cache_path.parent.mkdir(parents=True, exist_ok=True)
        lex_cache_path.write_text(
            json.dumps(
                {
                    "query_ids": expected_qids,
                    "m1_lex": m1_lex,
                    "pre_m1_lex": pre_m1_lex,
                    "lex_tables": lex_tables,
                },
                ensure_ascii=False,
            ),
            encoding="utf-8",
        )
        print(f"[full-eval] ran & cached lexical baselines for {len(queries)} queries in {time.time() - t_lex:.1f}s", flush=True)

    # Precompute semantic rankings & scores for search vs question_answering prefixes.
    topic_ids = idx["topic_ids"]
    topic_vecs = idx["topic_vecs"]
    topic_titles = idx["topic_titles"]
    topic_subtypes = idx["topic_subtypes"]
    topic_queries = [q for q in queries if q.get("topic_targets") and q["category"] in ALL_TOPIC_QUERY_CATEGORIES]
    table_queries = [q for q in queries if q.get("table_targets")]
    section_queries = [q for q in queries if q.get("section_target")]
    alg_queries = [q for q in queries if q.get("algorithm_targets")]
    neg_far = [q for q in queries if q["category"] == "negative"]
    neg_near = [q for q in queries if q["category"] == "negative_near"]
    neg_all = neg_far + neg_near

    # Cache topic cosine score vectors (matrix multiply is < 10 ms total!).
    topic_scores_by_task: dict[str, np.ndarray] = {
        task: q_256[task] @ topic_vecs.T for task in ("search", "question_answering")
    }
    topic_ranked_by_task: dict[str, dict[str, list[str]]] = {"search": {}, "question_answering": {}}
    topic_score_map_by_task: dict[str, dict[str, dict[str, float]]] = {"search": {}, "question_answering": {}}
    for task in ("search", "question_answering"):
        mat = topic_scores_by_task[task]
        for q in topic_queries:
            row = mat[q_idx_by_id[q["id"]]]
            top_order = np.argsort(-row, kind="mergesort")[:120]
            topic_ranked_by_task[task][q["id"]] = [topic_ids[int(i)] for i in top_order]
            topic_score_map_by_task[task][q["id"]] = {
                topic_ids[int(i)]: float(row[int(i)]) for i in top_order
            }

    # Precompute calculator rankings (768-d & 256-d)
    calc_scores_768: dict[str, dict[str, float]] = {}
    calc_ranked_768: dict[str, list[str]] = {}
    calc_ranked_256: dict[str, list[str]] = {}
    for q in topic_queries:
        qi = q_idx_by_id[q["id"]]
        c_ord, c_sc = _maxpool_entity_ranking(idx["calc_vecs"], idx["calc_items"], q_768["search"][qi])
        calc_ranked_768[q["id"]] = c_ord
        calc_scores_768[q["id"]] = c_sc
        c_ord2, _ = _maxpool_entity_ranking(calc_vecs_256, idx["calc_items"], q_256["search"][qi])
        calc_ranked_256[q["id"]] = c_ord2

    # Precompute intent prototype scores for every query using classification & search prefixes.
    intent_ids = idx["intent_ids"]
    intent_scores_by_task: dict[str, np.ndarray] = {
        task: q_768[task] @ idx["intent_vecs"].T for task in ("classification", "search")
    }
    intent_map_by_qid: dict[str, dict[str, float]] = {
        q["id"]: {
            intent_ids[j]: float(intent_scores_by_task["classification"][q_idx_by_id[q["id"]], j])
            for j in range(len(intent_ids))
        }
        for q in queries
    }

    # ------------------------------------------------------------------
    # 1. Topic retrieval: A/B query prefix (search vs question_answering)
    # ------------------------------------------------------------------
    def _eval_topic_ranking(fn) -> tuple[dict[str, Any], dict[str, dict[str, Any]]]:
        by_cat: dict[str, list[dict[str, Any]]] = {}
        all_m: list[dict[str, Any]] = []
        for q in topic_queries:
            m = compute_metrics(fn(q), q["topic_targets"])
            by_cat.setdefault(q["category"], []).append(m)
            all_m.append(m)
        return _aggregate_metrics(all_m), {c: _aggregate_metrics(ms) for c, ms in by_cat.items()}

    lex_topic_overall, lex_topic_by_cat = _eval_topic_ranking(
        lambda q: [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
    )
    prefix_ab_topics: dict[str, Any] = {}
    for task in ("search", "question_answering"):
        sem_o, sem_c = _eval_topic_ranking(lambda q, t=task: topic_ranked_by_task[t][q["id"]])
        rrf_o, rrf_c = _eval_topic_ranking(
            lambda q, t=task: reciprocal_rank_fusion(
                [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])][:12],
                topic_ranked_by_task[t][q["id"]][:24],
            )
        )
        prefix_ab_topics[task] = {
            "semantic": {"overall": sem_o, "by_category": sem_c},
            "rrf_balanced": {"overall": rrf_o, "by_category": rrf_c},
        }

    # Check parity on the 10 eval_retrieval queries specifically.
    eval_ret_qs = [q for q in topic_queries if q["category"] == "eval_retrieval"]
    best_prefix_task = max(
        ("search", "question_answering"),
        key=lambda t: prefix_ab_topics[t]["semantic"]["overall"]["mrr@10"],
    )

    # ------------------------------------------------------------------
    # 2. Fusion calibration grid vs naive RRF
    # ------------------------------------------------------------------
    grid_results: list[dict[str, Any]] = []
    for w_sem in (0.7, 1.0, 1.3):
        for w_lex in (0.15, 0.25, 0.35, 0.50):
            for pin_exact in (False, True):
                for subtype_boost in (0.0, 0.04, 0.08):
                    for task in ("search", "question_answering"):
                        overall_m, by_cat_m = _eval_topic_ranking(
                            lambda q, t=task, ws=w_sem, wl=w_lex, pe=pin_exact, sb=subtype_boost: _calibrated_fuse(
                                [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
                                topic_score_map_by_task[t][q["id"]],
                                topic_subtypes=topic_subtypes,
                                topic_titles=topic_titles,
                                query_lower=q["query"].lower(),
                                match_type=str(m1_lex[q["id"]].get("match_type", "")),
                                calc_scores=calc_scores_768.get(q["id"]),
                                w_sem=ws,
                                w_lex=wl,
                                pin_exact=pe,
                                subtype_boost=sb,
                                intent_scores=intent_map_by_qid[q["id"]],
                                dedup_family=False,
                            )
                        )
                        grid_results.append(
                            {
                                "task": task,
                                "w_sem": w_sem,
                                "w_lex": w_lex,
                                "pin_exact": pin_exact,
                                "subtype_boost": subtype_boost,
                                "overall": overall_m,
                                "eval_retrieval_mrr": by_cat_m.get("eval_retrieval", {}).get("mrr@10", 0.0),
                                "lay_mrr": by_cat_m.get("lay", {}).get("mrr@10", 0.0),
                                "multilingual_mrr": by_cat_m.get("multilingual", {}).get("mrr@10", 0.0),
                                "population_mrr": by_cat_m.get("population", {}).get("mrr@10", 0.0),
                                "audience_mrr": by_cat_m.get("audience", {}).get("mrr@10", 0.0),
                                "multi_entity_r10": by_cat_m.get("multi_entity", {}).get("hit@10", 0.0),
                            }
                        )
    # Require no parity regression on eval_retrieval vs lexical if possible; sort by overall MRR@10 then R@1 then R@10.
    grid_results.sort(
        key=lambda r: (-r["overall"]["mrr@10"], -r["overall"]["hit@1"], -r["overall"]["hit@10"])
    )
    best_cfg = grid_results[0]
    best_task = best_cfg["task"]
    best_fused_overall, best_fused_by_cat = _eval_topic_ranking(
        lambda q: _calibrated_fuse(
            [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
            topic_score_map_by_task[best_task][q["id"]],
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
            dedup_family=False,
        )
    )
    best_fused_dedup_overall, best_fused_dedup_by_cat = _eval_topic_ranking(
        lambda q: _calibrated_fuse(
            [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
            topic_score_map_by_task[best_task][q["id"]],
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
            dedup_family=True,
        )
    )
    # Also compute naive RRF (lex50_semall) for direct comparison.
    naive_rrf_overall, naive_rrf_by_cat = _eval_topic_ranking(
        lambda q: reciprocal_rank_fusion(
            [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
            topic_ranked_by_task[best_task][q["id"]],
        )
    )
    # Compute calculator-only A/B: 256-d vs 768-d
    calc_qs = [q for q in topic_queries if any(idx["topic_subtypes"].get(str(t)) == "calc_professional" for g in q["topic_targets"] for t in g)]
    calc_ab = {
        "n": len(calc_qs),
        "dim_256": _aggregate_metrics([compute_metrics(calc_ranked_256[q["id"]], q["topic_targets"]) for q in calc_qs]),
        "dim_768": _aggregate_metrics([compute_metrics(calc_ranked_768[q["id"]], q["topic_targets"]) for q in calc_qs]),
    }

    # ------------------------------------------------------------------
    # 3. Table retrieval: 4-way (pre-M1 vs M1 vs Tier 1 256-d vs Tier 1 768-d)
    # ------------------------------------------------------------------
    table_eval: dict[str, Any] = {
        "n": len(table_queries),
        "pool_size": len(idx["table_groups"]),
        "pre_m1_search_topics": [],
        "m1_search_topics": [],
        "lexical_fts_kind2": [],
        "sem_256_search": [],
        "sem_768_search": [],
        "sem_256_qa": [],
        "sem_768_qa": [],
        "hybrid_768_rrf": [],
        "hybrid_768_k1": [],
        "hybrid_768_k2": [],
        "hybrid_768_k3": [],
        "hybrid_768_k4": [],
        "per_query": [],
    }
    for q in table_queries:
        qi = q_idx_by_id[q["id"]]
        pre_tbls = [str(t["graphicId"]) for t in (pre_m1_lex[q["id"]].get("matched_tables") or []) if t.get("graphicId")]
        m1_tbls = [str(t["graphicId"]) for t in (m1_lex[q["id"]].get("matched_tables") or []) if t.get("graphicId")]
        fts_tbls = [str(h["entity_id"]) for h in lex_tables[q["id"]]]
        s256_s, _ = _maxpool_entity_ranking(table_vecs_256, idx["table_items"], q_256["search"][qi])
        s768_s, _ = _maxpool_entity_ranking(idx["table_vecs"], idx["table_items"], q_768["search"][qi])
        s256_q, _ = _maxpool_entity_ranking(table_vecs_256, idx["table_items"], q_256["question_answering"][qi])
        s768_q, _ = _maxpool_entity_ranking(idx["table_vecs"], idx["table_items"], q_768["question_answering"][qi])
        hyb_768 = reciprocal_rank_fusion(fts_tbls[:12], s768_s[:24])
        # Auto-prefetch K_tbl sweep: merge M1 matched_tables (incl. linked) with top semantic tables.
        pref_pool: list[str] = []
        seen_p: set[str] = set()
        for gid in m1_tbls[:2] + s768_s[:10]:
            if gid not in seen_p:
                seen_p.add(gid)
                pref_pool.append(gid)
        table_eval["pre_m1_search_topics"].append(compute_metrics(pre_tbls, q["table_targets"]))
        table_eval["m1_search_topics"].append(compute_metrics(m1_tbls, q["table_targets"]))
        table_eval["lexical_fts_kind2"].append(compute_metrics(fts_tbls, q["table_targets"]))
        table_eval["sem_256_search"].append(compute_metrics(s256_s, q["table_targets"]))
        table_eval["sem_768_search"].append(compute_metrics(s768_s, q["table_targets"]))
        table_eval["sem_256_qa"].append(compute_metrics(s256_q, q["table_targets"]))
        table_eval["sem_768_qa"].append(compute_metrics(s768_q, q["table_targets"]))
        table_eval["hybrid_768_rrf"].append(compute_metrics(hyb_768, q["table_targets"]))
        for k in (1, 2, 3, 4):
            table_eval[f"hybrid_768_k{k}"].append(compute_metrics(pref_pool[:k], q["table_targets"]))
        table_eval["per_query"].append(
            {
                "id": q["id"],
                "targets": q["table_targets"],
                "pre_m1_rank": _rank_of_targets(pre_tbls, q["table_targets"]),
                "m1_rank": _rank_of_targets(m1_tbls, q["table_targets"]),
                "fts_rank": _rank_of_targets(fts_tbls, q["table_targets"]),
                "sem_256_rank": _rank_of_targets(s256_s, q["table_targets"]),
                "sem_768_rank": _rank_of_targets(s768_s, q["table_targets"]),
                "hybrid_768_rank": _rank_of_targets(hyb_768, q["table_targets"]),
            }
        )
    table_summary = {
        "n": table_eval["n"],
        "pool_size": table_eval["pool_size"],
        **{
            k: _aggregate_metrics(table_eval[k])
            for k in (
                "pre_m1_search_topics",
                "m1_search_topics",
                "lexical_fts_kind2",
                "sem_256_search",
                "sem_768_search",
                "sem_256_qa",
                "sem_768_qa",
                "hybrid_768_rrf",
                "hybrid_768_k1",
                "hybrid_768_k2",
                "hybrid_768_k3",
                "hybrid_768_k4",
            )
        },
        "per_query": table_eval["per_query"],
    }

    # ------------------------------------------------------------------
    # 4. Tier 2 section pinpointing, shortlist recall (top-15/30/50), K sweep
    # ------------------------------------------------------------------
    sec_cache: dict[str, tuple[list[dict[str, Any]], np.ndarray]] = {}
    shortlist_hits = {15: 0, 30: 0, 50: 0}
    shortlist_per_q: list[dict[str, Any]] = []
    sec_lex_m: list[dict[str, Any]] = []
    sec_sem_search_m: list[dict[str, Any]] = []
    sec_sem_qa_m: list[dict[str, Any]] = []
    sec_hyb_m: list[dict[str, Any]] = []
    # End-to-end Tier 1+2 section hit@K (within top-15/30 shortlist reranked by Tier 2 sections)
    e2e_k_hits: dict[int, dict[int, list[bool]]] = {sl: {k: [] for k in (2, 4, 6, 8)} for sl in (15, 30, 50)}
    # Tier 1+2 topic boost: promote parent topics whose best Tier 2 section scores high.
    t12_topic_metrics: list[dict[str, Any]] = []
    t1_topic_for_sec_metrics: list[dict[str, Any]] = []

    for q in section_queries:
        qi = q_idx_by_id[q["id"]]
        sec = q["section_target"]
        tid = str(sec["topic_id"])
        target_groups = [list(sec["section_ids"])]

        # Build unified candidate shortlist (lexical + Tier 1 semantic)
        lex_tids = [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
        sem_row = topic_scores_by_task[best_task][qi]
        sem_order = np.argsort(-sem_row, kind="mergesort")[:60]
        sem_tids = [topic_ids[int(i)] for i in sem_order]
        sem_map = {topic_ids[int(i)]: float(sem_row[int(i)]) for i in sem_order}
        fused_tids = _calibrated_fuse(
            lex_tids,
            sem_map,
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
        )
        # Union shortlist for parent-topic recall check
        rank_in_fused = fused_tids.index(tid) + 1 if tid in fused_tids else None
        rank_in_lex = lex_tids.index(tid) + 1 if tid in lex_tids else None
        rank_in_sem = sem_tids.index(tid) + 1 if tid in sem_tids else None
        for sl in (15, 30, 50):
            if rank_in_fused is not None and rank_in_fused <= sl:
                shortlist_hits[sl] += 1
        shortlist_per_q.append(
            {
                "id": q["id"],
                "topic_id": tid,
                "topic_title": topic_titles.get(tid, ""),
                "section_targets": target_groups[0],
                "rank_lex": rank_in_lex,
                "rank_sem": rank_in_sem,
                "rank_fused": rank_in_fused,
            }
        )

        # In-topic section pinpointing
        scoped_lex = db.search_topic_sections_fts(tid, q["query"], search_query=q["query"], limit=100)
        lex_sids = [str(it.get("sectionId")) for it in scoped_lex if it.get("sectionId")]
        sec_lex_m.append(compute_metrics(lex_sids, target_groups))

        s_search_rows = _query_tier2_sections(idx["conn"], [tid], q_256["search"][qi], section_cache=sec_cache)
        s_qa_rows = _query_tier2_sections(idx["conn"], [tid], q_256["question_answering"][qi], section_cache=sec_cache)
        s_search_ids = [r["sectionId"] for r in s_search_rows]
        s_qa_ids = [r["sectionId"] for r in s_qa_rows]
        sec_sem_search_m.append(compute_metrics(s_search_ids, target_groups))
        sec_sem_qa_m.append(compute_metrics(s_qa_ids, target_groups))
        best_sec_ids = s_search_ids if best_task == "search" else s_qa_ids
        hyb_sids = reciprocal_rank_fusion(lex_sids[:8], best_sec_ids[:24])
        sec_hyb_m.append(compute_metrics(hyb_sids, target_groups))

        # End-to-end Tier 2 section scan across shortlist top-15/30/50
        t2_50 = _query_tier2_sections(idx["conn"], fused_tids[:50], q_256[best_task][qi], section_cache=sec_cache)
        target_set = set(target_groups[0])
        for sl in (15, 30, 50):
            allowed = set(fused_tids[:sl])
            filtered = [r for r in t2_50 if r["topicId"] in allowed]
            for k in (2, 4, 6, 8):
                hit = any(r["topicId"] == tid and r["sectionId"] in target_set for r in filtered[:k])
                e2e_k_hits[sl][k].append(hit)

        # Tier 1+2 topic ranking boost (add max Tier 2 section cosine inside top-15/30 pool)
        if q.get("topic_targets"):
            t1_topic_for_sec_metrics.append(compute_metrics(fused_tids, q["topic_targets"]))
            sec_max_by_tid: dict[str, float] = {}
            for r in t2_50:
                if r["topicId"] in set(fused_tids[:30]):
                    sec_max_by_tid[r["topicId"]] = max(sec_max_by_tid.get(r["topicId"], 0.0), r["score"])
            reranked = sorted(
                fused_tids[:30],
                key=lambda x: -(
                    0.55 * sem_map.get(x, 0.0)
                    + 0.45 * sec_max_by_tid.get(x, 0.0)
                    + (0.15 / (10.0 + (lex_tids.index(x) + 1)) * 11.0 if x in lex_tids else 0.0)
                ),
            ) + fused_tids[30:]
            t12_topic_metrics.append(compute_metrics(reranked, q["topic_targets"]))

    # Also run full Tier 1+2 topic boost on ALL topic_queries (top-15 shortlist, fast via cached sections).
    t2_all_cache_hits_t1: list[dict[str, Any]] = []
    t2_all_cache_hits_t12: list[dict[str, Any]] = []
    t2_all_by_cat_t12: dict[str, list[dict[str, Any]]] = {}
    t_t2 = time.time()
    for q in topic_queries:
        qi = q_idx_by_id[q["id"]]
        lex_tids = [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
        sem_map = topic_score_map_by_task[best_task][q["id"]]
        fused_tids = _calibrated_fuse(
            lex_tids,
            sem_map,
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
        )
        t2_all_cache_hits_t1.append(compute_metrics(fused_tids, q["topic_targets"]))
        shortlist_15 = fused_tids[:15]
        t2_rows = _query_tier2_sections(idx["conn"], shortlist_15, q_256[best_task][qi], section_cache=sec_cache)
        best_sec_sc: dict[str, float] = {}
        for r in t2_rows:
            prev = best_sec_sc.get(r["topicId"])
            if prev is None or r["score"] > prev:
                best_sec_sc[r["topicId"]] = r["score"]
        lex_rank = {tid: rank for rank, tid in enumerate(lex_tids, start=1)}
        # Mild Tier 2 blend inside top-15 (preserves exact pinning when match_type is exact)
        mt = str(m1_lex[q["id"]].get("match_type", ""))
        reranked_15 = sorted(
            shortlist_15,
            key=lambda tid: -(
                best_cfg["w_sem"] * (0.75 * sem_map.get(tid, 0.0) + 0.25 * best_sec_sc.get(tid, sem_map.get(tid, 0.0)))
                + best_cfg["w_lex"] * ((1.0 / (10.0 + lex_rank[tid])) * 11.0 if tid in lex_rank else 0.0)
            ),
        )
        if best_cfg["pin_exact"] and mt in ("exact", "title_exact", "prefix_exact") and lex_tids:
            pinned = list(lex_tids[:2])
            reranked_15 = pinned + [x for x in reranked_15 if x not in set(pinned)]
        final_t12 = reranked_15 + [x for x in fused_tids[15:] if x not in set(reranked_15)]
        m12 = compute_metrics(final_t12, q["topic_targets"])
        t2_all_cache_hits_t12.append(m12)
        t2_all_by_cat_t12.setdefault(q["category"], []).append(m12)
    print(f"[full-eval] ran Tier 1+2 top-15 section rerank across {len(topic_queries)} queries in {time.time() - t_t2:.1f}s", flush=True)

    # ------------------------------------------------------------------
    # 5. UI-only kind=4 graphic_algorithm evaluation + AI leak check
    # ------------------------------------------------------------------
    alg_eval_search: list[dict[str, Any]] = []
    alg_eval_qa: list[dict[str, Any]] = []
    alg_eval_lex: list[dict[str, Any]] = []
    alg_ids_set = set(idx["media_groups"].keys())
    ai_leaks = 0
    for q in alg_queries:
        qi = q_idx_by_id[q["id"]]
        s_ord, _ = _maxpool_entity_ranking(idx["media_vecs"], idx["media_items"], q_256["search"][qi])
        q_ord, _ = _maxpool_entity_ranking(idx["media_vecs"], idx["media_items"], q_256["question_answering"][qi])
        alg_eval_search.append(compute_metrics(s_ord, q["algorithm_targets"]))
        alg_eval_qa.append(compute_metrics(q_ord, q["algorithm_targets"]))
        # Lexical UI search for kind=4
        with db._lock:
            rules = db._get_replac_rules()
            _, _, _, sig = db._normalize_query_tokens(q["query"].lower(), rules)
            hits4, _ = db._search_fts_with_and_fallback(sig, include_media=True, include_snippets=False, limit=50, kinds_override="d.kind = 4") if sig else ([], False)
        alg_eval_lex.append(compute_metrics([str(h["entity_id"]) for h in hits4], q["algorithm_targets"]))
        # Confirm zero kind=4 leakage into AI search_topics_detailed output
        m1_out = m1_lex[q["id"]]
        for tbl in m1_out.get("matched_tables") or []:
            if str(tbl.get("graphicId")) in alg_ids_set:
                ai_leaks += 1
        for res in m1_out.get("results") or []:
            if str(res.get("id")) in alg_ids_set:
                ai_leaks += 1

    # ------------------------------------------------------------------
    # 6. Intent prototypes evaluation (6 prototypes, classification vs search)
    # ------------------------------------------------------------------
    labeled_qs = [q for q in queries if q.get("intent_labels") or q.get("expect_abstain")]
    intent_eval: dict[str, Any] = {}
    for task in ("classification", "search"):
        task_out: dict[str, Any] = {}
        mat = intent_scores_by_task[task]
        for j, iid in enumerate(intent_ids):
            pos_sc = [float(mat[q_idx_by_id[q["id"]], j]) for q in labeled_qs if iid in q.get("intent_labels", [])]
            neg_sc = [float(mat[q_idx_by_id[q["id"]], j]) for q in labeled_qs if iid not in q.get("intent_labels", [])]
            auc = _roc_auc(pos_sc, neg_sc)
            best_t = _best_threshold(pos_sc, neg_sc)
            task_out[iid] = {
                "n_pos": len(pos_sc),
                "n_neg": len(neg_sc),
                "pos_median": float(np.median(pos_sc)) if pos_sc else 0.0,
                "neg_median": float(np.median(neg_sc)) if neg_sc else 0.0,
                "roc_auc": auc,
                "best_threshold": best_t,
            }
        intent_eval[task] = task_out

    # ------------------------------------------------------------------
    # 7. Abstention calibration (far-domain 52, near-domain 55, combined 107)
    # ------------------------------------------------------------------
    def _abstain_block(neg_list: Sequence[dict[str, Any]], task: str) -> dict[str, Any]:
        mat = topic_scores_by_task[task]
        pos_max = [float(np.max(mat[q_idx_by_id[q["id"]]])) for q in topic_queries]
        neg_max = [float(np.max(mat[q_idx_by_id[q["id"]]])) for q in neg_list]
        lex_spurious = sum(1 for q in neg_list if len(m1_lex[q["id"]].get("results", [])) > 0) / len(neg_list) if neg_list else 0.0
        # Track margin (top1 - top2) too!
        pos_margin = []
        for q in topic_queries:
            r = np.sort(mat[q_idx_by_id[q["id"]]])[-2:]
            pos_margin.append(float(r[1] - r[0]))
        neg_margin = []
        for q in neg_list:
            r = np.sort(mat[q_idx_by_id[q["id"]]])[-2:]
            neg_margin.append(float(r[1] - r[0]))
        return {
            "n_pos": len(topic_queries),
            "n_neg": len(neg_list),
            "lexical_spurious_rate": lex_spurious,
            "pos_max_quantiles": _quantiles(pos_max),
            "neg_max_quantiles": _quantiles(neg_max),
            "roc_auc_max_sim": _roc_auc(pos_max, neg_max),
            "best_threshold": _best_threshold(pos_max, neg_max),
            "roc_auc_margin": _roc_auc(pos_margin, neg_margin),
        }

    abstention_full = {
        task: {
            "far_domain": _abstain_block(neg_far, task),
            "near_domain": _abstain_block(neg_near, task),
            "combined": _abstain_block(neg_all, task),
        }
        for task in ("search", "question_answering")
    }

    # Check hard negation diagnostics
    negation_diag: list[dict[str, Any]] = []
    for q in topic_queries:
        if q["category"] != "negation":
            continue
        lex_ids = [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
        sem_ids = topic_ranked_by_task[best_task][q["id"]]
        hyb_ids = _calibrated_fuse(
            lex_ids, topic_score_map_by_task[best_task][q["id"]],
            topic_subtypes=topic_subtypes, topic_titles=topic_titles,
            query_lower=q["query"].lower(), match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"], w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"], subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
        )
        tracked = sorted({str(t) for g in q["topic_targets"] for t in g} | set(q.get("diagnostic_topics", [])))
        negation_diag.append(
            {
                "id": q["id"],
                "query": q["query"],
                "lex_ranks": {t: (lex_ids.index(t) + 1 if t in lex_ids else None) for t in tracked},
                "sem_ranks": {t: (sem_ids.index(t) + 1 if t in sem_ids else None) for t in tracked},
                "hyb_ranks": {t: (hyb_ids.index(t) + 1 if t in hyb_ids else None) for t in tracked},
            }
        )

    # Assemble JSON report
    report = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "index": str(args.index),
        "index_meta": idx["meta"],
        "query_counts": {
            "total": len(queries),
            "topic_positive": len(topic_queries),
            "table": len(table_queries),
            "section": len(section_queries),
            "algorithm_ui_only": len(alg_queries),
            "negative_far": len(neg_far),
            "negative_near": len(neg_near),
        },
        "four_way_topics": {
            "m1_lexical": {"overall": lex_topic_overall, "by_category": lex_topic_by_cat},
            "tier1_naive_rrf": {"overall": naive_rrf_overall, "by_category": naive_rrf_by_cat},
            "tier1_calibrated": {"config": best_cfg, "overall": best_fused_overall, "by_category": best_fused_by_cat},
            "tier1_calibrated_dedup": {"overall": best_fused_dedup_overall, "by_category": best_fused_dedup_by_cat},
            "tier1_plus_tier2_top15": {
                "overall": _aggregate_metrics(t2_all_cache_hits_t12),
                "by_category": {c: _aggregate_metrics(ms) for c, ms in t2_all_by_cat_t12.items()},
            },
        },
        "prefix_ab_topics": prefix_ab_topics,
        "calc_dim_ab": calc_ab,
        "fusion_grid_top10": grid_results[:10],
        "table_retrieval": table_summary,
        "section_and_tier2": {
            "n_queries": len(section_queries),
            "shortlist_recall": {str(sl): shortlist_hits[sl] / len(section_queries) for sl in (15, 30, 50)},
            "shortlist_per_query": shortlist_per_q,
            "in_topic_lexical": _aggregate_metrics(sec_lex_m),
            "in_topic_sem_search": _aggregate_metrics(sec_sem_search_m),
            "in_topic_sem_qa": _aggregate_metrics(sec_sem_qa_m),
            "in_topic_hybrid_rrf": _aggregate_metrics(sec_hyb_m),
            "e2e_section_hit_at_k": {
                str(sl): {str(k): sum(e2e_k_hits[sl][k]) / len(section_queries) for k in (2, 4, 6, 8)}
                for sl in (15, 30, 50)
            },
            "parent_topic_t1_vs_t12": {
                "t1": _aggregate_metrics(t1_topic_for_sec_metrics),
                "t12": _aggregate_metrics(t12_topic_metrics),
            },
        },
        "algorithm_ui_only": {
            "n": len(alg_queries),
            "pool_size": len(idx["media_groups"]),
            "ai_lane_leak_count": ai_leaks,
            "lexical_kind4": _aggregate_metrics(alg_eval_lex),
            "sem_256_search": _aggregate_metrics(alg_eval_search),
            "sem_256_qa": _aggregate_metrics(alg_eval_qa),
        },
        "intent_prototypes": intent_eval,
        "abstention": abstention_full,
        "negation_diagnostics": negation_diag,
        "elapsed_seconds": round(time.time() - t_start, 2),
    }

    args.out_json.parent.mkdir(parents=True, exist_ok=True)
    args.out_json.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

    # Compact stdout summary
    def _fm(m: dict[str, Any]) -> str:
        if not m or m.get("n", 0) == 0:
            return "n=0"
        return f"R@1={m['hit@1']:.3f} R@3={m['hit@3']:.3f} R@5={m['hit@5']:.3f} R@10={m['hit@10']:.3f} MRR={m['mrr@10']:.3f}"

    print(f"\n=== Milestone 3 Full-Corpus Eval ({len(queries)} queries, {time.time() - t_start:.1f}s) ===")
    print(f"Topics (n={len(topic_queries)}):")
    print(f"  M1 lexical            : {_fm(lex_topic_overall)}")
    print(f"  T1 sem[search]        : {_fm(prefix_ab_topics['search']['semantic']['overall'])}")
    print(f"  T1 sem[qa]            : {_fm(prefix_ab_topics['question_answering']['semantic']['overall'])}")
    print(f"  T1 naive RRF          : {_fm(naive_rrf_overall)}")
    print(f"  T1 calibrated (best)  : {_fm(best_fused_overall)}  cfg={best_cfg['task']} w_sem={best_cfg['w_sem']} w_lex={best_cfg['w_lex']} pin={best_cfg['pin_exact']} sub={best_cfg['subtype_boost']}")
    print(f"  T1 calibrated+dedup   : {_fm(best_fused_dedup_overall)}")
    print(f"  T1+T2 top-15 rerank   : {_fm(report['four_way_topics']['tier1_plus_tier2_top15']['overall'])}")
    print("\n  By category (M1 lex | T1 cal | T1+T2):")
    for cat in ALL_TOPIC_QUERY_CATEGORIES:
        ml = lex_topic_by_cat.get(cat, {})
        mc = best_fused_by_cat.get(cat, {})
        m12 = report["four_way_topics"]["tier1_plus_tier2_top15"]["by_category"].get(cat, {})
        print(f"    {cat:<14} n={ml.get('n',0):<2} | lex={ml.get('mrr@10',0):.3f} | cal={mc.get('mrr@10',0):.3f} (R@1={mc.get('hit@1',0):.2f}) | t12={m12.get('mrr@10',0):.3f}")

    print(f"\nCalculators (n={calc_ab['n']}): 256d={_fm(calc_ab['dim_256'])} | 768d={_fm(calc_ab['dim_768'])}")
    print(f"\nTables (n={table_summary['n']}, pool={table_summary['pool_size']}):")
    for k in ("pre_m1_search_topics", "m1_search_topics", "lexical_fts_kind2", "sem_256_search", "sem_768_search", "sem_768_qa", "hybrid_768_rrf"):
        print(f"  {k:<22}: {_fm(table_summary[k])}")
    print("  K_tbl prefetch sweep  :", " | ".join(f"K={k}:R@1={table_summary[f'hybrid_768_k{k}']['hit@1']:.3f},R@3={table_summary[f'hybrid_768_k{k}']['hit@3']:.3f},R@5={table_summary[f'hybrid_768_k{k}']['hit@5']:.3f}" for k in (1,2,3,4)))

    print(f"\nSections & Tier-2 Shortlist Recall (n={len(section_queries)}):")
    print("  Shortlist recall      :", report["section_and_tier2"]["shortlist_recall"])
    print(f"  In-topic lexical      : {_fm(report['section_and_tier2']['in_topic_lexical'])}")
    print(f"  In-topic sem[search]  : {_fm(report['section_and_tier2']['in_topic_sem_search'])}")
    print(f"  In-topic sem[qa]      : {_fm(report['section_and_tier2']['in_topic_sem_qa'])}")
    print(f"  In-topic hybrid RRF   : {_fm(report['section_and_tier2']['in_topic_hybrid_rrf'])}")
    print("  E2E K_sec hit@K       :", report["section_and_tier2"]["e2e_section_hit_at_k"])

    print(f"\nUI-Only Algorithms (kind=4, n={len(alg_queries)}, pool={len(idx['media_groups'])}, AI leaks={ai_leaks}):")
    print(f"  lexical kind=4        : {_fm(report['algorithm_ui_only']['lexical_kind4'])}")
    print(f"  sem 256d [search]     : {_fm(report['algorithm_ui_only']['sem_256_search'])}")
    print(f"  sem 256d [qa]         : {_fm(report['algorithm_ui_only']['sem_256_qa'])}")

    print("\nIntent Prototypes (task=classification vs search):")
    for iid in intent_ids:
        c = intent_eval["classification"][iid]
        s = intent_eval["search"][iid]
        bt = c["best_threshold"] or {}
        print(f"  {iid:<20} n+={c['n_pos']:<2} | clf AUC={c['roc_auc']:.3f} thr={bt.get('threshold',0):.3f} bal={bt.get('balanced_accuracy',0):.3f} | srch AUC={s['roc_auc']:.3f}")

    print("\nAbstention (AUC / best_thr / bal_acc / lex_spurious):")
    for task in ("search", "question_answering"):
        for subset in ("far_domain", "near_domain", "combined"):
            b = abstention_full[task][subset]
            bt = b["best_threshold"] or {}
            print(f"  {task:<18} {subset:<12} AUC={b['roc_auc_max_sim']:.3f} marginAUC={b['roc_auc_margin']:.3f} thr={bt.get('threshold',0):.3f} bal={bt.get('balanced_accuracy',0):.3f} neg_med={b['neg_max_quantiles']['median']:.3f} neg_max={b['neg_max_quantiles']['max']:.3f} lex_spur={b['lexical_spurious_rate']:.2f}")

    print(f"\nWrote full Milestone 3 JSON -> {args.out_json}", flush=True)
    idx["conn"].close()
    return 0


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Phase 0 offline EmbeddingGemma evaluation for ClinRef"
    )
    sub = parser.add_subparsers(dest="command", required=True)

    prep = sub.add_parser("prepare", help="Build benchmark candidate pool files")
    prep.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    prep.add_argument("--seed", type=int, default=42)
    prep.add_argument("--topic-distractors", type=int, default=120)
    prep.add_argument("--doc-distractors", type=int, default=100)
    prep.add_argument("--table-distractors", type=int, default=40)
    prep.add_argument("--calc-distractors", type=int, default=15)
    prep.add_argument("--lexical-topics-per-query", type=int, default=10)
    prep.add_argument("--lexical-sections-per-query", type=int, default=6)
    prep.add_argument("--lexical-tables-per-query", type=int, default=10)
    prep.add_argument("--preview-lexical", action="store_true")
    prep.add_argument("--verbose", action="store_true")

    run = sub.add_parser("run", help="Evaluate lexical vs semantic vs hybrid retrieval")
    run.add_argument("--index", type=Path, required=True)
    run.add_argument("--out-json", type=Path, required=True)
    run.add_argument("--dims", default="768,512,256,128")
    run.add_argument("--runtime", choices=["onnx", "litert"], default=None)
    run.add_argument("--backend", choices=["cpu", "gpu"], default="cpu")
    run.add_argument("--threads", type=int, default=8)
    run.add_argument("--max-seq-len", type=int, default=512)
    run.add_argument("--model-path", type=Path, default=DEFAULT_LITERT_MODEL)
    run.add_argument("--onnx-dir", type=Path, default=DEFAULT_ONNX_DIR)
    run.add_argument("--litert-cache-dir", type=Path, default=None)

    full = sub.add_parser("full-eval", help="Milestone 3 full-corpus evaluation & calibration gate")
    full.add_argument("--index", type=Path, required=True)
    full.add_argument("--out-json", type=Path, required=True)
    full.add_argument("--query-cache", type=Path, default=PROJECT_ROOT / "python_prototype" / "embedding_phase0" / "m3_query_embeddings.npz")
    full.add_argument("--runtime", choices=["onnx", "litert"], default="onnx")
    full.add_argument("--backend", choices=["cpu", "gpu"], default="cpu")
    full.add_argument("--threads", type=int, default=8)
    full.add_argument("--max-seq-len", type=int, default=512)
    full.add_argument("--model-path", type=Path, default=DEFAULT_LITERT_MODEL)
    full.add_argument("--onnx-dir", type=Path, default=DEFAULT_ONNX_DIR)
    full.add_argument("--litert-cache-dir", type=Path, default=None)

    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.command == "prepare":
        return _prepare(args)
    if args.command == "run":
        return _run_eval(args)
    if args.command == "full-eval":
        return _run_full_eval(args)
    raise ValueError(f"Unknown command: {args.command}")


if __name__ == "__main__":
    raise SystemExit(main())
