"""Offline quantity and number normalization for CDS evaluation benchmarks.

Grounded in Milestone 6 & AGENTS.md quantitative grounding evaluation rules.
"""

from __future__ import annotations

import re

NUM_PATTERN = r"\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:[.,]\d+)?"
_COMPOUND_UNIT_PATTERN = (
    r"(?:[μµ]g|ug|mcg|mg|g|mEq|mmol|mOsm|mU|IU|units?|mL|liters?|L|ng|pg)"
    r"(?:\s*/\s*(?:kg|m2|m²|dL|L|mL|minutes?|min|hours?|hrs?|hr|h|days?|d|1\.73\s*m[2²]))+"
    r"(?:\s*/\s*(?:minutes?|min|hours?|hrs?|hr|h|days?|d|1\.73\s*m[2²]))?"
)
_STANDALONE_UNIT_PATTERN = (
    r"[μµ]g|ug|mcg|mg|mEq|mmol|mOsm|mU|mL|m2|m²|IU|ng|pg|kg|dL|mmHg|cmH2O|g|L|%|percent|units?|"
    r"years?|months?|weeks?|wks?|days?|hours?|hrs?|minutes?|q\d+h?|"
    r"d[ií]as?|semanas?|horas?|minutos?"
)
_CLINICAL_UNIT_PATTERN = f"(?:{_COMPOUND_UNIT_PATTERN}|{_STANDALONE_UNIT_PATTERN})"
CLINICAL_QUANTITY_REGEX = re.compile(
    r"(?<![\w.,])(" + NUM_PATTERN + r")(?:\s*(?:-|–|—|to)\s*(" + NUM_PATTERN + r"))?\s*"
    r"(" + _CLINICAL_UNIT_PATTERN + r")(?![\w/])",
    re.IGNORECASE,
)
_TABLE_DELIM_REGEX = re.compile(r"^\|?\s*:?-{2,}:?(?:\s*\|\s*:?-{2,}:?)*\s*\|?\s*$")
_TABLE_HEADER_PAREN_UNIT_REGEX = re.compile(
    r"\(\s*(" + _CLINICAL_UNIT_PATTERN + r")\s*\)",
    re.IGNORECASE,
)
_TABLE_HEADER_TRAILING_COMPOUND_UNIT_REGEX = re.compile(
    r"(?:^|\s)(" + _COMPOUND_UNIT_PATTERN + r")\s*$",
    re.IGNORECASE,
)
_TABLE_BARE_RANGE_REGEX = re.compile(
    r"^\s*(" + NUM_PATTERN + r")(?:\s*(?:-|–|—|to)\s*(" + NUM_PATTERN + r"))?\s*[¶Δ*†‡§]*\s*$",
    re.IGNORECASE,
)
THOUSAND_COMMA_REGEX = re.compile(r"^\d{1,3}(?:,\d{3})+(?:\.\d+)?$")

_UNIT_ALIASES = {
    "percent": "%",
    "unit": "units",
    "day": "days",
    "dia": "days",
    "día": "days",
    "dias": "days",
    "días": "days",
    "hour": "hours",
    "hora": "hours",
    "horas": "hours",
    "week": "weeks",
    "semana": "weeks",
    "semanas": "weeks",
    "wk": "weeks",
    "wks": "weeks",
    "year": "years",
    "month": "months",
    "minute": "minutes",
    "minuto": "minutes",
    "minutos": "minutes",
    "hr": "hours",
    "hrs": "hours",
}

_VARIANT_UNIT_ALIASES = {
    "µg": "mcg",
    "μg": "mcg",
    "ug": "mcg",
    "m²": "m2",
    "liter": "l",
    "liters": "l",
}

_DENOMINATOR_UNIT_ALIASES = {
    "minute": "min",
    "minutes": "min",
    "h": "hr",
    "hour": "hr",
    "hours": "hr",
    "hrs": "hr",
    "d": "day",
    "days": "day",
}


def canonical_number(raw: str) -> str:
    """Normalizes thousand-separated numbers while preserving decimal commas."""
    trimmed = raw.strip()
    if "," in trimmed and "." in trimmed:
        dot_normalized = trimmed.replace(",", "")
    elif THOUSAND_COMMA_REGEX.match(trimmed):
        dot_normalized = trimmed.replace(",", "")
    elif "," in trimmed:
        dot_normalized = trimmed.replace(",", ".")
    else:
        dot_normalized = trimmed
    if "." not in dot_normalized:
        return dot_normalized
    trimmed_num = dot_normalized.rstrip("0").rstrip(".")
    return trimmed_num or "0"


def canonical_unit(raw: str) -> str:
    parts = re.sub(r"\s*/\s*", "/", raw.strip().lower()).split("/")
    normalized: list[str] = []
    for idx, part in enumerate(parts):
        cleaned = part.replace("m²", "m2").replace(" ", "")
        item = _VARIANT_UNIT_ALIASES.get(cleaned, cleaned)
        if idx > 0:
            item = _DENOMINATOR_UNIT_ALIASES.get(item, item)
        normalized.append(item)
    mapped = "/".join(normalized)
    return _UNIT_ALIASES.get(mapped, mapped)


def _split_md_row(line: str) -> list[str]:
    stripped = line.strip()
    if stripped.startswith("|"):
        stripped = stripped[1:]
    if stripped.endswith("|"):
        stripped = stripped[:-1]
    return [cell.strip() for cell in stripped.split("|")]


def extract_quantities(text: str) -> dict[str, str]:
    """Canonical '<number> <unit>' value -> the form first encountered in the text."""
    if not text:
        return {}
    # Strip inline markdown emphasis so bolded units like `5.1 mg/kg/**day**` parse cleanly.
    cleaned = text.replace("**", "").replace("*", "").replace("`", "")
    out: dict[str, str] = {}
    for match in CLINICAL_QUANTITY_REGEX.finditer(cleaned):
        unit = canonical_unit(match.group(3))
        display = match.group(0).strip()
        out.setdefault(f"{canonical_number(match.group(1))} {unit}", display)
        upper = match.group(2)
        if upper:
            out.setdefault(f"{canonical_number(upper)} {unit}", display)
    return out


def extract_evidence_quantities(text: str) -> dict[str, str]:
    """Like extract_quantities, plus propagates single column-header units in Markdown pipe tables."""
    out = extract_quantities(text)
    if not text or "|" not in text:
        return out
    lines = text.splitlines()
    i = 0
    while i + 1 < len(lines):
        if "|" in lines[i] and _TABLE_DELIM_REGEX.match(lines[i + 1]):
            header_cells = _split_md_row(lines[i])
            col_units: dict[int, str] = {}
            for col_idx, cell in enumerate(header_cells):
                cleaned_hdr = cell.replace("**", "").replace("*", "").replace("`", "")
                found = {canonical_unit(m.group(1)) for m in _TABLE_HEADER_PAREN_UNIT_REGEX.finditer(cleaned_hdr)}
                if not found:
                    trailing = _TABLE_HEADER_TRAILING_COMPOUND_UNIT_REGEX.search(cleaned_hdr)
                    if trailing:
                        found = {canonical_unit(trailing.group(1))}
                if len(found) == 1:
                    col_units[col_idx] = next(iter(found))
            j = i + 2
            while j < len(lines) and "|" in lines[j] and lines[j].strip():
                row_cells = _split_md_row(lines[j])
                for col_idx, unit in col_units.items():
                    if col_idx >= len(row_cells):
                        continue
                    cell_text = row_cells[col_idx].replace("**", "").replace("*", "").replace("`", "")
                    m = _TABLE_BARE_RANGE_REGEX.match(cell_text)
                    if not m:
                        continue
                    display = f"{m.group(0).strip()} ({unit})"
                    out.setdefault(f"{canonical_number(m.group(1))} {unit}", display)
                    upper = m.group(2)
                    if upper:
                        out.setdefault(f"{canonical_number(upper)} {unit}", display)
                j += 1
            i = j
        else:
            i += 1
    return out
