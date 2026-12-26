"""System prompt builder — mirrors Kotlin SystemPrompt.kt.

The guidance text, retrieval rules, synthesis prompt, and evidence formatting
mirror the Kotlin implementation exactly.
"""

from __future__ import annotations

import re
from typing import Optional

from clinref.core.models import FetchedGraphic, FetchedSection, TurnContext

CANONICAL_ABSTENTION = "Not specified in retrieved UpToDate sections."

# TODO(citations): Assign stable [1]..[N] tags to budgeted <retrieved_evidence> units
# and require inline claim-level [n] citations mapped deterministically to topicRefs/graphicRefs.
SYNTHESIS_SYSTEM_PROMPT = f"""You are ClinRef AI, a point-of-care clinical reference for physicians. Answer the inquiry using ONLY `<retrieved_evidence>`.

### 1. Clinical Rules
- **Source-Only & Numbers**: State only facts, criteria, workups, regimens, doses, and thresholds present in `<retrieved_evidence>`—never fill gaps from memory. Copy every number, range, frequency, and compound unit (`mg/kg/day`, `mL/min`) verbatim without unit conversion (`1 g` ≠ `1000 mg`). If `<retrieved_evidence>` contains no relevant information for the inquiry, output ONLY "{CANONICAL_ABSTENTION}". If only part of the inquiry is unsupported, state inline that the missing parameter is "{CANONICAL_ABSTENTION}".
- **GRADE & Evidence Precedence**: Preserve exact GRADE strength verbs (`recommend` vs `suggest` vs `may`; never upgrade a Grade 2 `suggest` to `recommend`). If a `PRACTICE CHANGING UPDATE` or `WHAT'S NEW` section conflicts with older text, prioritize the update; briefly note material discrepancies (e.g., prose vs. table ranges).
- **Patient Tailoring & Special Populations**: If `<active_patient_profile>` or the inquiry specifies patient factors (life stage such as neonate/pediatric/pregnant/lactating/elderly, renal/hepatic function, allergies, comorbidities, medications), lead Line 1 with the patient-appropriate conclusion—applying retrieved adjustments, contraindications, alternatives, or urgent red-flag exclusions when supported by `<retrieved_evidence>`. Do not perform arithmetic dose calculations; copy weight-based or renal formulas verbatim. For calculators, list criteria and cutoffs—do not compute a final score unless every required input is provided. If no patient factors are specified, give standard guidance without mentioning that a profile is absent.
- **Language**: Reply in the same language as `<clinical_inquiry>` (except exact canonical drug names, GRADE terms, or the verbatim abstention phrase when outputting abstention alone).

### 2. Output Format
Follow this Markdown structure (no preamble, no `#` heading on Line 1, no `**Label:**` colon on Line 1, and no references list):

**[1–2 complete bold declarative sentences giving the direct clinical answer, takeaway, or patient-tailored recommendation.]**

---

### [Concise Subheading]
- [Details from `<retrieved_evidence>` using bullet points, numbered steps for sequential workflows, or a Markdown table for scores/criteria/dosing]

### [Additional Subheading (include as many `###` sections as the inquiry and evidence require)]
- [Additional supporting details from `<retrieved_evidence>`]

Formatting Rules:
- Line 1 MUST start immediately with `**` and contain 1–2 complete sentences ending with a period inside the closing `**`.
- Keep a blank line before and after `---`.
- Use ONLY `###` for subheadings (never `#`, `##`, or `####`), and only include subheadings supported by `<retrieved_evidence>`.
- Omit `---` and `###` if the entire answer is 1–2 sentences or an abstention."""

# Recency-anchored synthesis contract restated in the synthesis turn.
SYNTHESIS_CONTRACT = (
    "Answer the inquiry below strictly from <retrieved_evidence> and the Active Patient Profile: "
    "(1) Open Line 1 immediately with **1–2 bold declarative sentences** stating the direct, patient-adjusted clinical conclusion (no preamble, no colon-terminated title/label); "
    "(2) If details follow, add `---` then only the `###` subheadings the question asks for and the evidence fills (omit empty headings; omit `---` and `###` for single-fact answers); "
    "(3) Copy every number, range, frequency, and compound slash unit (`mg/kg/day`, `mg/day`, `mL/min`) verbatim—never convert units (`1 g` ≠ `1000 mg`), never multiply weight-based formulas (`mg/kg`) by patient weight, and never convert spelled-out number words to digits; "
    "(4) Preserve exact GRADE verbs (`recommend` vs `suggest` vs `may`; never write `recommend`/`recommended` for a Grade 2 `suggest`); "
    f'(5) If a parameter is absent, state inline that it is "{CANONICAL_ABSTENTION}" (or output only that phrase if nothing in <retrieved_evidence> answers the question); '
    "(6) Plain text only—no `#`/`##`/`####` headers, no reference lists, and no unretrieved visual descriptions."
)


def patient_context_block(patient_context: Optional[str] = None) -> str:
    """Return the dynamic patient profile context block."""
    if not patient_context:
        return ""
    return _profile_block(patient_context)


def build_system_prompt(patient_context: Optional[str] = None) -> str:
    """Return the synthesis system prompt optionally joined with the active patient profile."""
    profile_block = patient_context_block(patient_context)
    if profile_block:
        return f"{SYNTHESIS_SYSTEM_PROMPT}\n\n{profile_block}"
    return SYNTHESIS_SYSTEM_PROMPT


_PARENT_CONTEXT_BLOCK_RE = re.compile(
    r"(?m)^(?:\[Parent context — [^\]]+\]:(?:\n(?!\n).*)*|\[Parent section: [^\]]+\])(?:\n{1,2}|$)"
)


def _deduplicate_parent_lead_ins(snippet: str, seen_blocks: set[str]) -> str:
    """Strip duplicate parent-context lead-in blocks across fetched sections in one turn."""
    trimmed = (snippet or "").strip()
    if "[Parent " not in trimmed:
        return trimmed
    parts: list[str] = []
    cursor = 0
    for match in _PARENT_CONTEXT_BLOCK_RE.finditer(trimmed):
        if match.start() > cursor:
            parts.append(trimmed[cursor : match.start()])
        block = match.group(0).strip()
        if block not in seen_blocks:
            seen_blocks.add(block)
            parts.append(match.group(0))
        cursor = match.end()
    if cursor < len(trimmed):
        parts.append(trimmed[cursor:])
    return "".join(parts).strip()


def evidence_summary_from(
    sections: list[FetchedSection],
    graphics: Optional[list[FetchedGraphic]] = None,
) -> str:
    """Formats fetched section text and graphic table markdown into an evidence digest string.

    Mirrors Kotlin SystemPrompt.evidenceSummaryFrom().
    """
    graphics = graphics or []
    sorted_sections = sorted(sections, key=lambda s: getattr(s, "relevance_score", 0.0), reverse=True)
    sorted_graphics = sorted(graphics, key=lambda g: getattr(g, "relevance_score", 0.0), reverse=True)
    parts: list[str] = []
    seen_parent_blocks: set[str] = set()

    for sec in sorted_sections:
        if sec.content_snippet.startswith("(Content included in section [") and any(
            not s.content_snippet.startswith("(Content included in section [") for s in sorted_sections
        ):
            continue
        topic_attr = f" [Topic: {sec.topic_title}]" if sec.topic_title and sec.topic_title != sec.topic_id else ""
        header_title = sec.section_title if sec.section_title and sec.section_title != sec.section_id else "Clinical Section"
        clean_snippet = _deduplicate_parent_lead_ins(sec.content_snippet, seen_parent_blocks)
        if clean_snippet:
            parts.append(f"Section: {header_title}{topic_attr}:\n{clean_snippet}")
        else:
            clean_topic = sec.topic_title if sec.topic_title and sec.topic_title != sec.topic_id else "Clinical Reference"
            parts.append(f"Section: {header_title} from topic {clean_topic}")

    for gfx in sorted_graphics:
        if gfx.markdown.strip():
            raw_md = gfx.markdown.strip()
            table_match = re.search(r"^### Graphic Table:\s*(.+)$", raw_md, re.MULTILINE)
            extracted_title = table_match.group(1).strip() if table_match else ""
            title = gfx.title if gfx.title and gfx.title != gfx.graphic_id else (extracted_title or "Clinical Table")
            topic_attr = f" [Topic: {gfx.topic_title}]" if gfx.topic_title and gfx.topic_title != gfx.topic_id else ""
            clean_md = re.sub(r"^### Graphic Table:[^\n]*\n*", "", raw_md).strip()
            parts.append(f"Table: {title}{topic_attr}:\n{clean_md}")

    if not parts:
        return "No section text was successfully fetched in the prior turn."
    return "\n---\n".join(parts)


def format_synthesis_prompt(user_question: str, tc: TurnContext) -> str:
    """Stage 2 User Prompt: Wraps <retrieved_evidence>, <active_patient_profile>, and inquiry.

    Mirrors Kotlin SystemPrompt.formatSynthesisPrompt().
    """
    evidence_summary = evidence_summary_from(tc.fetched_sections, tc.fetched_graphics)
    patient_block = tc.patient_profile.to_system_block() if tc.patient_profile else ""

    parts = [
        "<retrieved_evidence>",
        evidence_summary,
        "</retrieved_evidence>",
    ]
    if patient_block.strip():
        parts.extend(["", "<active_patient_profile>", patient_block.strip(), "</active_patient_profile>"])
    parts.extend([
        "",
        "<clinical_inquiry>",
        user_question.strip(),
        "</clinical_inquiry>",
        "Start Line 1 immediately with your `**1–2 sentence bold direct clinical conclusion.**` followed by `---` and `###` sections only if the evidence adds actionable detail.",
    ])
    return "\n".join(parts)


def _profile_block(patient_context: str) -> str:
    return f"""## Active Patient Profile
{patient_context}

Adjust every recommendation for this patient's age, organ function, active medications, and documented allergies."""


def extract_patient_context(patient_profile: Optional[dict] = None) -> Optional[str]:
    """Format a patient profile dict into a system prompt context string."""
    if not patient_profile:
        return None

    lines = []
    if patient_profile.get("age"):
        lines.append(f"- Age: {patient_profile['age']}")
    sex = patient_profile.get("sex") or patient_profile.get("gender")
    if sex:
        lines.append(f"- Sex: {sex}")
    if patient_profile.get("conditions"):
        conds = patient_profile["conditions"]
        lines.append(f"- Conditions: {', '.join(conds) if isinstance(conds, list) else conds}")
    if patient_profile.get("medications"):
        meds = patient_profile["medications"]
        lines.append(f"- Medications: {', '.join(meds) if isinstance(meds, list) else meds}")
    if patient_profile.get("allergies"):
        allergies = patient_profile["allergies"]
        lines.append(f"- Allergies: {', '.join(allergies) if isinstance(allergies, list) else allergies}")
    if patient_profile.get("notes"):
        lines.append(f"- Notes: {patient_profile['notes']}")

    return "\n".join(lines) if lines else None
