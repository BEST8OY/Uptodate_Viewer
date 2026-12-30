"""HTML-to-Markdown conversion for ClinRef topic content.

Mirrors the Kotlin MedicalDatabaseTools.htmlToMarkdown() and
extractSectionHtml() patterns using BeautifulSoup + html2text.
"""

import re
from typing import Optional

from bs4 import BeautifulSoup, Tag
import html2text

_ADJACENT_BOLD_RE = re.compile(r"</(?:strong|b)>\s*<(?:strong|b)\b[^>]*>", re.IGNORECASE)


def _merge_adjacent_bold_tags(html: str) -> str:
    """Merge adjacent `</b><b>` / `</strong><strong>` tags (common Lexidrug artifact)."""
    if not html or ("</b" not in html.lower() and "</strong" not in html.lower()):
        return html

    def _repl(match: re.Match[str]) -> str:
        raw = match.group(0)
        ws = raw[raw.find(">") + 1 : raw.rfind("<")]
        if not ws:
            return ""
        prev_ch = html[match.start() - 1] if match.start() > 0 else ""
        next_ch = html[match.end()] if match.end() < len(html) else ""
        if prev_ch.isspace() or next_ch.isspace():
            return ""
        if prev_ch in "([/" or (prev_ch == "." and next_ch.isdigit()) or next_ch in ":,;.)]%":
            return ""
        return " "

    return _ADJACENT_BOLD_RE.sub(_repl, html)


def extract_outline_sections(outline_html: str) -> list[dict]:
    """Parse outlineHtml to extract section IDs and titles.

    Handles two formats:
    1. appAction({"section":"H123"}) — JSON section ID in JavaScript href
    2. section=SEC123 — simple URL parameter

    Returns [{id, title}] for each section link.
    Strips leading dashes from sub-section titles (e.g., "-Antiplatelet" -> "Antiplatelet").
    """
    soup = BeautifulSoup(outline_html, "html.parser")
    for el in soup.find_all(class_="legacyTopicViewHyphen"):
        el.decompose()
    raw_entries: list[tuple[str, str, int, bool]] = []
    for a_tag in soup.find_all("a", href=True):
        href = a_tag["href"]
        title = a_tag.get_text(strip=True)
        if not title:
            continue

        section_id = None

        # Format 1: appAction({"section":"H123"}) — JSON in JS href
        # BeautifulSoup decodes &quot; to " automatically
        json_section_match = re.search(r'"section"\s*:\s*"([^"]+)"', href)
        if json_section_match:
            section_id = json_section_match.group(1)
        else:
            # Format 2: section=SEC123 — simple parameter
            simple_match = re.search(r"section=([a-zA-Z0-9_-]+)", href)
            if simple_match:
                section_id = simple_match.group(1)

        if not section_id:
            continue
        clean_title = re.sub(r"\s+", " ", re.sub(r"^[-–—]+\s*", "", title).replace("\xa0", " ").replace("&nbsp;", " ")).strip()
        if not clean_title:
            continue
        li_parent = a_tag.find_parent("li")
        li_classes = " ".join(li_parent.get("class") or []) if li_parent else ""
        is_sr = "sr-button" in li_classes.lower()
        ul_parents = len(a_tag.find_parents("ul"))
        level = max(1, ul_parents)
        raw_entries.append((section_id, clean_title, level, is_sr))

    # A section rendered both in-flow and as an sr-button shortcut keeps the in-flow entry.
    # Assign parentId only after deduplicating and prune deeper keys whenever a shallower section starts.
    non_sr_ids = {sid for sid, _, _, sr in raw_entries if not sr}
    sections: list[dict] = []
    seen_ids: set[str] = set()
    parents: dict[int, str] = {}
    for section_id, title, level, is_sr in raw_entries:
        if is_sr and section_id in non_sr_ids:
            continue
        if section_id in seen_ids:
            continue
        seen_ids.add(section_id)
        parent_id = parents.get(level - 1) if level > 1 else None
        for k in [k for k in parents if k >= level]:
            del parents[k]
        parents[level] = section_id
        sections.append({"id": section_id, "title": title, "level": level, "parentId": parent_id})

    return sections


def extract_related_topics(outline_html: str) -> list[dict]:
    """Parse outlineHtml to extract related topic links.

    Returns [{id, title}] for links that are NOT section or graphic links.
    Skips hrefs containing "section" or "type":"graphic" (matches Kotlin logic).
    """
    soup = BeautifulSoup(outline_html, "html.parser")
    for el in soup.find_all(class_="legacyTopicViewHyphen"):
        el.decompose()
    topics = []
    seen_ids = set()
    for a_tag in soup.find_all("a", href=True):
        href = a_tag["href"]
        title = a_tag.get_text(strip=True)
        if not title:
            continue
        # Skip section links
        if '"section"' in href:
            continue
        # Skip graphic links (type:"graphic" in href)
        if re.search(r'"type"\s*:\s*"graphic"', href, re.IGNORECASE):
            continue
        # Extract ID from JSON payload
        id_match = re.search(r'"id"\s*:\s*"(\d+)"', href)
        if id_match:
            tid = id_match.group(1)
            if tid not in seen_ids:
                seen_ids.add(tid)
                topics.append({"id": tid, "title": title})
    return topics


def extract_graphics_from_outline(outline_html: str) -> list[dict]:
    """Parse outlineHtml to extract graphic metadata.

    Matches Kotlin's parseGraphicsFromOutline: looks for type=graphic in
    appAction hrefs, then extracts id and subtype from JSON-like payload.
    Handles both &quot; (HTML-encoded) and " (decoded) quote styles.

    Returns [{id, type, title, is_table}].
    """
    soup = BeautifulSoup(outline_html, "html.parser")
    for el in soup.find_all(class_="legacyTopicViewHyphen"):
        el.decompose()
    graphics = []
    seen_ids = set()
    for a_tag in soup.find_all("a", href=True):
        href = a_tag["href"]
        title = a_tag.get_text(strip=True)
        if not title:
            continue

        # Check if this is a graphic link (type:"graphic" in href)
        type_match = re.search(r'"type"\s*:\s*"graphic"', href, re.IGNORECASE)
        if not type_match:
            continue

        # Extract graphic ID (matches Kotlin's GRAPHIC_ID_REGEX)
        id_match = re.search(r'(?:id|graphicId)"?\s*:\s*"?([a-zA-Z0-9_-]+)"?', href, re.IGNORECASE)
        gid = id_match.group(1) if id_match else ""

        if gid and gid not in seen_ids:
            seen_ids.add(gid)
            # Extract subtype (matches Kotlin's GRAPHIC_SUBTYPE_REGEX)
            subtype_match = re.search(r'"subtype"\s*:\s*"([^"]+)"', href, re.IGNORECASE)
            subtype = subtype_match.group(1) if subtype_match else ""
            is_table = subtype == "graphic_table"
            clean_title = re.sub(r"^[-–—]+\s*", "", title)
            graphics.append({"id": gid, "type": subtype or "unknown", "title": clean_title, "is_table": is_table})

    return graphics


def _collect_before_boundary(elem, boundary_ids: set[str]) -> list[str]:
    """Collect serialized leading HTML inside `elem`, stopping cleanly before nested boundaries."""
    parts: list[str] = []
    for child in getattr(elem, "children", []):
        if isinstance(child, Tag):
            cid = child.get("id")
            if cid and cid in boundary_ids:
                break
            if child.find(id=lambda x: x in boundary_ids) is not None:
                parts.extend(_collect_before_boundary(child, boundary_ids))
                break
        parts.append(str(child))
    return parts


def extract_section_html(
    body_html: str,
    outline_html: str,
    section_id: str,
    *,
    lead_in_only: bool = False,
    outline_secs: Optional[list[dict]] = None,
    body_soup: Optional[BeautifulSoup] = None,
) -> Optional[str]:
    """Extract HTML for a specific section from bodyHtml using outline boundaries.

    Mirrors the Kotlin extractSectionHtml() logic:
    1. Find the section's start tag by id attribute
    2. Find the next section boundary from the outline sequence matching equal or higher level
       (or any subsequent section when `lead_in_only=True`)
    3. Slice the HTML between those boundaries
    """
    soup = body_soup if body_soup is not None else BeautifulSoup(body_html, "html.parser")

    # Find the start element by id
    start_elem = soup.find(id=section_id)
    if not start_elem:
        return None

    # Get ordered sections from outline with levels
    if outline_secs is None:
        outline_secs = extract_outline_sections(outline_html)
    section_ids = [s["id"] for s in outline_secs]

    try:
        current_idx = section_ids.index(section_id)
        current_level = outline_secs[current_idx].get("level", 1)
    except ValueError:
        # Section ID not in outline — try to get content until next heading
        parts = []
        for sib in start_elem.find_next_siblings():
            if sib.name and re.match(r"h[1-6]", sib.name):
                break
            parts.append(str(sib))
        return "\n".join(parts) if parts else str(start_elem)

    # Find boundary IDs
    next_boundary_ids = set()
    for s in outline_secs[current_idx + 1:]:
        if lead_in_only or s.get("level", 1) <= current_level:
            if s.get("id"):
                next_boundary_ids.add(s["id"])
            if not lead_in_only:
                break

    # Check if first child boundary is nested inside start_elem (container wrappers)
    if next_boundary_ids:
        nested_boundary = start_elem.find(id=lambda x: x in next_boundary_ids)
        if nested_boundary is not None:
            return "\n".join(_collect_before_boundary(start_elem, next_boundary_ids))

    # Collect HTML from start to next boundary
    parts = [str(start_elem)]
    for sib in start_elem.find_next_siblings():
        sib_id = sib.get("id")
        if sib_id and sib_id in next_boundary_ids:
            break
        if next_boundary_ids and sib.find(id=lambda x: x in next_boundary_ids) is not None:
            break
        # Stop at references section
        if sib_id == "references":
            break
        parts.append(str(sib))

    return "\n".join(parts)


def clean_markdown_content(markdown: str) -> str:
    """Clean DOM noise, footnote citations, and boilerplate from markdown text."""
    if not markdown:
        return ""
    # Strip footnote references like [1], [1,2], [1-3]
    markdown = re.sub(r"\[\d+(?:\s*[-,\u2013\u2014]\s*\d+)*\]", "", markdown)
    # Strip repetitive inline disclaimers or copyright notices
    markdown = re.sub(r"(?i)official topic refund/disclaimer.*$", "", markdown)
    # Normalize excessive blank lines
    markdown = re.sub(r"\n{3,}", "\n\n", markdown)
    return markdown.strip()


def html_to_markdown(html: str, title_lookup: Optional[dict] = None) -> str:
    """Convert HTML section content to clean Markdown.

    Handles: headings, tables, lists, bold/italic.
    Replaces link wrappers with raw anchor text for clean LLM evidence text.
    """
    if not html:
        return ""

    soup = BeautifulSoup(html, "html.parser")

    # Remove inline script, style, iframe, and calculator lookup/SDI zip-code tables
    for element in soup(["script", "style", "iframe", "noscript"]):
        element.decompose()
    for element in list(soup.find_all(["td", "div", "p"])):
        el_id = str(element.get("id") or "")
        el_cls = " ".join(element.get("class") or [])
        if re.fullmatch(r"sdi\d+", el_id, re.I) or "sditable" in el_cls.lower():
            element.decompose()

    # Convert UpToDate heading spans to native heading tags using natural levels
    # (h1 -> #, h2 -> ##, ..., h6 -> ######), matching Kotlin MedicalDatabaseTools.htmlToMarkdown().
    for end_mark in soup.find_all("span", class_="headingEndMark"):
        end_mark.replace_with(" ")
    for span in list(soup.find_all("span")):
        classes = span.get("class") or []
        if isinstance(classes, str):
            classes = classes.split()
        level = 0
        for cls in classes:
            m = re.fullmatch(r"h([1-6])", str(cls or ""))
            if m:
                level = int(m.group(1))
                break
        if level == 0:
            continue
        heading_tag = soup.new_tag(f"h{level}")
        for child in list(span.contents):
            heading_tag.append(child.extract())
        span.replace_with(heading_tag)

    # Convert link elements to plain text (strip link wrappers, preserve clean anchor text for LLM usage)
    for a_tag in soup.find_all("a"):
        text = a_tag.get_text(strip=True)
        if not text and title_lookup and a_tag.get("href"):
            href = a_tag["href"]
            tid_match = re.search(r'"id"\s*:\s*"(\d+)"', href) or re.search(r'"topicId"\s*:\s*"(\d+)"', href)
            if tid_match:
                text = title_lookup.get(tid_match.group(1), "")
        a_tag.replace_with(text)

    # Convert to markdown
    h = html2text.HTML2Text()
    h.body_width = 0  # Don't wrap lines
    h.unicode_snob = True
    h.protect_links = True
    h.mark_code = False

    # Merge adjacent bold tags before markdown conversion so Lexidrug seams don't split decimals/units.
    cleaned_html = _merge_adjacent_bold_tags(str(soup))
    markdown = h.handle(cleaned_html)
    return clean_markdown_content(markdown)


def _render_markdown_table(table) -> str:
    rows = []
    for tr in table.find_all("tr"):
        cells = [td.get_text(" ", strip=True).replace("|", "\\|") for td in tr.find_all(["td", "th"])]
        if cells:
            rows.append(cells)
    if not rows:
        return ""
    num_cols = max(len(r) for r in rows)
    lines = []
    for i, row in enumerate(rows):
        padded = row + [""] * (num_cols - len(row))
        lines.append("| " + " | ".join(padded) + " |")
        if i == 0:
            lines.append("| " + " | ".join(["---"] * num_cols) + " |")
    return "\n".join(lines)


def table_to_markdown(html: str) -> str:
    """Convert an HTML graphic/table snippet into Markdown, preserving legends and footnotes."""
    if not html:
        return ""
    soup = BeautifulSoup(html, "html.parser")
    tables = soup.find_all("table")
    if not tables:
        return html_to_markdown(html)

    # Preserve outer legends/footnotes alongside formatted GFM Markdown tables.
    placeholders: dict[str, str] = {}
    for idx, table in enumerate(list(tables)):
        if table.find_parent("table") is not None:
            continue
        rendered = _render_markdown_table(table)
        token = f"CLINREF_TABLE_PLACEHOLDER_{idx}"
        placeholders[token] = rendered
        p_tag = soup.new_tag("p")
        p_tag.string = token
        table.replace_with(p_tag)

    text = html_to_markdown(str(soup))
    for token, rendered in placeholders.items():
        text = text.replace(token, f"\n\n{rendered}\n\n" if rendered else "")
    return clean_markdown_content(text)
