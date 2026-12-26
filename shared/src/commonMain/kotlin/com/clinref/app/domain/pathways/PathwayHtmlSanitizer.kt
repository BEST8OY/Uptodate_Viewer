package com.clinref.app.domain.pathways

/**
 * Pure Kotlin sanitizer and structured AST parser for the audited HTML subset in
 * `utdpathways.db` (zero JS, zero WebView, zero external network dependencies).
 *
 * Audited tags supported: `<p>`, `<h3>`, `<h4>`, `<ul>`, `<ol>`, `<li>` (`data-indent`),
 * `<details>`, `<summary>`, `<div>`, `<table>`, `<tbody>`, `<tr>`, `<td>`, `<blockquote>`,
 * `<br>`, `<strong>`, `<em>`, `<i>`, `<u>`, `<sub>`, `<sup>`, `<mark>`, `<font>`,
 * `<a>`, `<span>` (`tf-resource-id`, `tf-info-popup`, `tf-content-reference`,
 * `data-type="mention"`, `data-special-character`).
 *
 * Dangerous tags (`<script>`, `<style>`, `<iframe>`, `<object>`, `<embed>`, `<svg>`) and
 * all `on*` event attributes / `javascript:` / `vbscript:` / `data:` URLs are stripped.
 */
object PathwayHtmlSanitizer {

    sealed interface Block {
        data class Paragraph(val inlines: List<Inline>, val indent: Int = 0) : Block
        data class Heading(val level: Int, val inlines: List<Inline>) : Block
        data class ListBlock(val ordered: Boolean, val items: List<ListItem>) : Block
        data class DetailsBlock(
            val summary: List<Inline>,
            val children: List<Block>,
            val defaultOpen: Boolean = false
        ) : Block
        data class TableBlock(val rows: List<TableRow>) : Block
        data class BlockQuote(val children: List<Block>) : Block
    }

    data class ListItem(
        val children: List<Block>,
        val indent: Int = 0
    )

    data class TableRow(val cells: List<TableCell>)

    data class TableCell(
        val children: List<Block>,
        val colSpan: Int = 1,
        val rowSpan: Int = 1
    )

    data class TextStyle(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val superscript: Boolean = false,
        val subscript: Boolean = false,
        val highlight: Boolean = false
    )

    sealed interface Inline {
        data class Text(val text: String, val style: TextStyle = TextStyle()) : Inline
        data class Link(
            val inlines: List<Inline>,
            val reference: PathwayLinkReference,
            val style: TextStyle = TextStyle()
        ) : Inline
        data class Mention(val variableName: String, val style: TextStyle = TextStyle()) : Inline
        data object LineBreak : Inline
    }

    private val droppedTagsWithBody = setOf("script", "style", "iframe", "object", "embed", "svg", "noscript")
    private val droppedCloseRegexes = droppedTagsWithBody.associateWith {
        Regex("""</\s*$it\s*>""", RegexOption.IGNORE_CASE)
    }
    private val voidTags = setOf("br", "hr", "img", "col", "meta", "link", "input", "source", "wbr")
    private val controlOrWhitespaceRegex = Regex("""[\u0000-\u0020\u007F]+|&#(?:0*(?:[0-9]|[12][0-9]|3[01]|127)|x0*(?:[0-9a-f]|1[0-9a-f]|7f));?""", RegexOption.IGNORE_CASE)
    private val unsafeSchemeRegex = Regex("""^(?:javascript|vbscript|data):""", RegexOption.IGNORE_CASE)
    private val attrRegex = Regex("""([a-zA-Z0-9_:-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""")
    private val whitespaceCollapse = Regex("""[ \t\r\n]+""")
    private val structuralBlockTagRegex = Regex("""<\s*(?:ul|ol|li|table|blockquote|details)\b""", RegexOption.IGNORE_CASE)
    private val paragraphJoinRegex = Regex("""</\s*p\s*>\s*<\s*p(?:\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    private val singleParagraphRegex = Regex("""^\s*<p(?:\s[^>]*)?>(.*)</p>\s*$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val brTagRegex = Regex("""<\s*br\s*/?\s*>""", RegexOption.IGNORE_CASE)

    /**
     * Unwraps a single outer `<p>...</p>` wrapper when there are no other block tags inside,
     * preventing nested `<p>` tags when `TextValue` variables are embedded inside outer paragraphs
     * (e.g. `120884` MME summary's `The MME for $(summary_statement).`).
     */
    fun unwrapSingleParagraph(rawHtml: String): String {
        if (rawHtml.isBlank() || structuralBlockTagRegex.containsMatchIn(rawHtml)) return rawHtml
        val match = singleParagraphRegex.matchEntire(rawHtml) ?: return rawHtml
        val inner = match.groupValues[1]
        return if (inner.contains("<p", ignoreCase = true) || inner.contains("</p", ignoreCase = true)) {
            rawHtml
        } else {
            inner.trim()
        }
    }

    /**
     * Flattens flowchart box line wraps (`</p><p>` and `<br>`) into single spaces for step headings,
     * questions, and branch buttons while preserving inline formatting and leaving lists/tables intact.
     */
    fun collapseFlowchartBreaks(rawHtml: String): String {
        if (rawHtml.isBlank() || structuralBlockTagRegex.containsMatchIn(rawHtml)) return rawHtml
        return rawHtml
            .replace(paragraphJoinRegex, " ")
            .replace(brTagRegex, " ")
            .trim()
    }

    fun parseBlocks(rawHtml: String): List<Block> {
        if (rawHtml.isBlank()) return emptyList()
        val root = parseDom(rawHtml)
        return convertBlockChildren(root.children)
    }

    fun stripToPlainText(rawHtml: String): String {
        if (rawHtml.isBlank()) return ""
        val blocks = parseBlocks(rawHtml)
        val sb = StringBuilder()
        blocks.forEachIndexed { idx, block ->
            if (idx > 0 && sb.isNotEmpty() && sb.last() != '\n') sb.append(' ')
            appendBlockPlainText(block, sb)
        }
        return sb.toString().replace(whitespaceCollapse, " ").trim()
    }

    private fun appendBlockPlainText(block: Block, sb: StringBuilder) {
        when (block) {
            is Block.Paragraph -> appendInlinesPlainText(block.inlines, sb)
            is Block.Heading -> appendInlinesPlainText(block.inlines, sb)
            is Block.ListBlock -> block.items.forEachIndexed { i, item ->
                if (i > 0) sb.append("; ")
                item.children.forEach { appendBlockPlainText(it, sb) }
            }
            is Block.DetailsBlock -> {
                appendInlinesPlainText(block.summary, sb)
                if (block.children.isNotEmpty()) sb.append(' ')
                block.children.forEach { appendBlockPlainText(it, sb) }
            }
            is Block.TableBlock -> block.rows.forEach { row ->
                row.cells.forEachIndexed { i, cell ->
                    if (i > 0) sb.append(" | ")
                    cell.children.forEach { appendBlockPlainText(it, sb) }
                }
                sb.append(' ')
            }
            is Block.BlockQuote -> block.children.forEach { appendBlockPlainText(it, sb) }
        }
    }

    private fun appendInlinesPlainText(inlines: List<Inline>, sb: StringBuilder) {
        inlines.forEach { inline ->
            when (inline) {
                is Inline.Text -> sb.append(inline.text)
                is Inline.Link -> appendInlinesPlainText(inline.inlines, sb)
                is Inline.Mention -> sb.append("\$(").append(inline.variableName).append(')')
                Inline.LineBreak -> sb.append(' ')
            }
        }
    }

    // ------------------------------------------------------------------
    // Lightweight tolerant HTML DOM parser
    // ------------------------------------------------------------------

    private sealed interface DomNode {
        data class TextNode(val text: String) : DomNode
        class Element(
            val tag: String,
            val attrs: Map<String, String>,
            val children: MutableList<DomNode> = mutableListOf()
        ) : DomNode
    }

    private fun parseDom(html: String): DomNode.Element {
        val root = DomNode.Element("#root", emptyMap())
        val stack = ArrayDeque<DomNode.Element>()
        stack.addLast(root)

        var i = 0
        val n = html.length
        val textBuf = StringBuilder()

        fun flushText() {
            if (textBuf.isNotEmpty()) {
                val decoded = decodeHtmlEntities(textBuf.toString()).replace('\u00A0', ' ')
                stack.last().children.add(DomNode.TextNode(decoded))
                textBuf.setLength(0)
            }
        }

        while (i < n) {
            val lt = html.indexOf('<', i)
            if (lt == -1) {
                textBuf.append(html, i, n)
                break
            }
            if (lt > i) {
                textBuf.append(html, i, lt)
            }
            // HTML comment
            if (html.startsWith("<!--", lt)) {
                val endComment = html.indexOf("-->", lt + 4)
                i = if (endComment == -1) n else endComment + 3
                continue
            }
            val gt = findTagEnd(html, lt + 1)
            if (gt == -1) {
                textBuf.append(html, lt, n)
                break
            }
            val rawTag = html.substring(lt + 1, gt).trim()
            if (rawTag.isEmpty() || rawTag.startsWith("!") || rawTag.startsWith("?")) {
                i = gt + 1
                continue
            }

            flushText()
            if (rawTag.startsWith("/")) {
                val closeBody = rawTag.substring(1).trim()
                val wsIdx = closeBody.indexOfFirst { it.isWhitespace() }
                val closeName = (if (wsIdx == -1) closeBody else closeBody.substring(0, wsIdx)).lowercase()
                val matchIdx = stack.indexOfLast { it.tag == closeName }
                if (matchIdx > 0) {
                    while (stack.size > matchIdx) stack.removeLast()
                }
                i = gt + 1
            } else {
                val selfClosing = rawTag.endsWith("/")
                val tagContent = if (selfClosing) rawTag.dropLast(1).trim() else rawTag
                val firstSpace = tagContent.indexOfFirst { it.isWhitespace() }
                val tagName = (if (firstSpace == -1) tagContent else tagContent.substring(0, firstSpace)).lowercase()
                val attrString = if (firstSpace == -1) "" else tagContent.substring(firstSpace + 1)
                val attrs = parseAttributes(attrString)

                if (tagName in droppedTagsWithBody) {
                    if (!selfClosing) {
                        val closeMarker = droppedCloseRegexes[tagName]
                        val found = closeMarker?.find(html, gt + 1)
                        i = if (found != null) found.range.last + 1 else n
                    } else {
                        i = gt + 1
                    }
                    continue
                }

                // Auto-close implicit peers (<p> inside <p>, <li> inside <li>)
                if (tagName == "p" && stack.last().tag == "p") stack.removeLast()
                if (tagName == "li" && stack.last().tag == "li") stack.removeLast()

                val element = DomNode.Element(tagName, attrs)
                stack.last().children.add(element)
                if (!selfClosing && tagName !in voidTags) {
                    stack.addLast(element)
                }
                i = gt + 1
            }
        }
        flushText()
        return root
    }

    private fun findTagEnd(html: String, start: Int): Int {
        var i = start
        var quote: Char? = null
        while (i < html.length) {
            val c = html[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else {
                when (c) {
                    '"', '\'' -> quote = c
                    '>' -> return i
                }
            }
            i++
        }
        return -1
    }

    private fun parseAttributes(attrString: String): Map<String, String> {
        if (attrString.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (m in attrRegex.findAll(attrString)) {
            val name = m.groupValues[1].lowercase()
            // Drop all inline event handlers (onclick, onerror, onload, etc.)
            if (name.startsWith("on")) continue
            val value = m.groupValues[2].ifEmpty {
                m.groupValues[3].ifEmpty { m.groupValues[4] }
            }
            map[name] = decodeHtmlEntities(value)
        }
        return map
    }

    // ------------------------------------------------------------------
    // DOM -> Sanitized typed Block AST
    // ------------------------------------------------------------------

    private val blockTags = setOf("p", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "details", "table", "blockquote", "div")

    private fun convertBlockChildren(nodes: List<DomNode>): List<Block> {
        val result = mutableListOf<Block>()
        val pendingInlines = mutableListOf<DomNode>()

        fun flushInlines() {
            if (pendingInlines.isEmpty()) return
            val inlines = convertInlines(pendingInlines, TextStyle(), activeRef = null)
            pendingInlines.clear()
            val trimmed = trimInlines(inlines)
            if (trimmed.isNotEmpty()) {
                result.add(Block.Paragraph(trimmed))
            }
        }

        for (node in nodes) {
            when (node) {
                is DomNode.TextNode -> pendingInlines.add(node)
                is DomNode.Element -> {
                    if (node.tag in blockTags) {
                        flushInlines()
                        convertBlockElement(node)?.let { blocks -> result.addAll(blocks) }
                    } else {
                        pendingInlines.add(node)
                    }
                }
            }
        }
        flushInlines()
        return result
    }

    private fun convertBlockElement(el: DomNode.Element): List<Block>? {
        return when (el.tag) {
            "p" -> {
                val inlines = trimInlines(convertInlines(el.children, TextStyle(), activeRef = null))
                if (inlines.isEmpty()) null else listOf(Block.Paragraph(inlines, indent = el.attrs["data-indent"]?.toIntOrNull() ?: 0))
            }
            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                val level = el.tag[1].digitToInt()
                val inlines = trimInlines(convertInlines(el.children, TextStyle(bold = true), activeRef = null))
                if (inlines.isEmpty()) null else listOf(Block.Heading(level, inlines))
            }
            "ul", "ol" -> {
                val items = el.children.filterIsInstance<DomNode.Element>()
                    .filter { it.tag == "li" }
                    .mapNotNull { li ->
                        val children = convertBlockChildren(li.children)
                        if (children.isEmpty()) null
                        else ListItem(children = children, indent = li.attrs["data-indent"]?.toIntOrNull() ?: 0)
                    }
                if (items.isEmpty()) null else listOf(Block.ListBlock(ordered = el.tag == "ol", items = items))
            }
            "details" -> {
                val summaryEl = el.children.filterIsInstance<DomNode.Element>().firstOrNull { it.tag == "summary" }
                val summaryInlines = if (summaryEl != null) {
                    trimInlines(convertInlines(summaryEl.children, TextStyle(bold = true), activeRef = null))
                } else {
                    listOf(Inline.Text("Details", TextStyle(bold = true)))
                }
                val bodyNodes = el.children.filter { it !== summaryEl }
                val bodyBlocks = convertBlockChildren(bodyNodes)
                val defaultOpen = el.attrs.containsKey("open") ||
                    el.attrs["data-default-collapse"]?.equals("false", ignoreCase = true) == true
                listOf(Block.DetailsBlock(summary = summaryInlines, children = bodyBlocks, defaultOpen = defaultOpen))
            }
            "table" -> {
                val rowEls = collectTableRows(el)
                val rows = rowEls.mapNotNull { tr ->
                    val cells = tr.children.filterIsInstance<DomNode.Element>()
                        .filter { it.tag == "td" || it.tag == "th" }
                        .map { cell ->
                            TableCell(
                                children = convertBlockChildren(cell.children),
                                colSpan = cell.attrs["colspan"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                                rowSpan = cell.attrs["rowspan"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                            )
                        }
                    if (cells.isEmpty()) null else TableRow(cells)
                }
                if (rows.isEmpty()) null else listOf(Block.TableBlock(rows))
            }
            "blockquote" -> {
                val children = convertBlockChildren(el.children)
                if (children.isEmpty()) null else listOf(Block.BlockQuote(children))
            }
            "div" -> {
                convertBlockChildren(el.children).takeIf { it.isNotEmpty() }
            }
            else -> convertBlockChildren(el.children).takeIf { it.isNotEmpty() }
        }
    }

    private fun collectTableRows(el: DomNode.Element): List<DomNode.Element> {
        val rows = mutableListOf<DomNode.Element>()
        for (child in el.children) {
            if (child !is DomNode.Element) continue
            when (child.tag) {
                "tr" -> rows.add(child)
                "thead", "tbody", "tfoot" -> rows.addAll(collectTableRows(child))
            }
        }
        return rows
    }

    private fun convertInlines(
        nodes: List<DomNode>,
        style: TextStyle,
        activeRef: PathwayLinkReference?
    ): List<Inline> {
        val out = mutableListOf<Inline>()
        for (node in nodes) {
            when (node) {
                is DomNode.TextNode -> {
                    val normalized = node.text.replace(whitespaceCollapse, " ")
                    if (normalized.isNotEmpty()) {
                        out.add(Inline.Text(normalized, style))
                    }
                }
                is DomNode.Element -> {
                    when (node.tag) {
                        "br" -> out.add(Inline.LineBreak)
                        "strong", "b" -> out.addAll(convertInlines(node.children, style.copy(bold = true), activeRef))
                        "em", "i" -> out.addAll(convertInlines(node.children, style.copy(italic = true), activeRef))
                        "u" -> out.addAll(convertInlines(node.children, style.copy(underline = true), activeRef))
                        "sup" -> out.addAll(convertInlines(node.children, style.copy(superscript = true), activeRef))
                        "sub" -> out.addAll(convertInlines(node.children, style.copy(subscript = true), activeRef))
                        "mark" -> out.addAll(convertInlines(node.children, style.copy(highlight = true), activeRef))
                        "span" -> {
                            val cls = node.attrs["class"].orEmpty()
                            val dataType = node.attrs["data-type"].orEmpty()
                            val specialChar = node.attrs["data-special-character"]
                            val resourceId = node.attrs["tf-resource-id"]?.trim()?.takeIf { it.isNotEmpty() }
                            val isPopup = cls.contains("tf-info-popup")
                            when {
                                cls.contains("wk-tooltip") || cls.contains("tf-disabled-tooltip") || cls.contains("tf-content-tooltip") -> {
                                    // Drop legacy Angular floating tooltip markup
                                }
                                dataType == "mention" -> {
                                    val varName = node.attrs["data-id"]?.trim()
                                        ?: node.attrs["data-label"]?.trim()
                                        ?: ""
                                    if (varName.isNotEmpty()) {
                                        out.add(Inline.Mention(varName, style))
                                    } else {
                                        out.addAll(convertInlines(node.children, style, activeRef))
                                    }
                                }
                                !specialChar.isNullOrEmpty() -> {
                                    out.add(Inline.Text(specialChar, style))
                                }
                                resourceId != null || isPopup -> {
                                    val innerRef = PathwayLinkReference(
                                        href = findFirstHref(node).orEmpty(),
                                        resourceId = resourceId,
                                        isPopup = isPopup
                                    )
                                    val innerInlines = convertInlines(node.children, style, activeRef = innerRef)
                                    val label = plainLabel(innerInlines)
                                    if (innerInlines.isNotEmpty()) {
                                        if (hasNestedLink(innerInlines)) {
                                            out.addAll(innerInlines)
                                        } else {
                                            out.add(
                                                Inline.Link(
                                                    inlines = innerInlines,
                                                    reference = innerRef.copy(label = label),
                                                    style = style
                                                )
                                            )
                                        }
                                    }
                                }
                                else -> out.addAll(convertInlines(node.children, style, activeRef))
                            }
                        }
                        "a" -> {
                            val rawHref = node.attrs["href"].orEmpty().trim()
                            val safeHref = if (isUnsafeScheme(rawHref)) "" else rawHref
                            val ref = PathwayLinkReference(
                                href = safeHref,
                                resourceId = activeRef?.resourceId,
                                isPopup = activeRef?.isPopup == true || safeHref.startsWith("utdpathway://infoPopup", ignoreCase = true)
                            )
                            val inner = convertInlines(node.children, style, activeRef = ref)
                            val label = plainLabel(inner)
                            if (hasNestedLink(inner)) {
                                out.addAll(inner)
                            } else if (safeHref.isEmpty() && ref.resourceId == null && !ref.isPopup) {
                                out.addAll(inner)
                            } else if (inner.isNotEmpty()) {
                                out.add(Inline.Link(inlines = inner, reference = ref.copy(label = label), style = style))
                            }
                        }
                        else -> out.addAll(convertInlines(node.children, style, activeRef))
                    }
                }
            }
        }
        return out
    }

    private fun findFirstHref(el: DomNode.Element): String? {
        for (child in el.children) {
            if (child is DomNode.Element) {
                if (child.tag == "a") {
                    val h = child.attrs["href"].orEmpty().trim()
                    if (h.isNotEmpty() && !isUnsafeScheme(h)) return h
                }
                findFirstHref(child)?.let { return it }
            }
        }
        return null
    }

    private fun isUnsafeScheme(href: String): Boolean {
        val compact = href.replace(controlOrWhitespaceRegex, "")
        return unsafeSchemeRegex.containsMatchIn(compact)
    }

    private fun hasNestedLink(inlines: List<Inline>): Boolean = inlines.any { it is Inline.Link }

    private fun plainLabel(inlines: List<Inline>): String {
        val sb = StringBuilder()
        appendInlinesPlainText(inlines, sb)
        return sb.toString().replace(whitespaceCollapse, " ").trim()
    }

    private fun trimInlines(inlines: List<Inline>): List<Inline> {
        if (inlines.isEmpty()) return emptyList()
        val list = inlines.toMutableList()
        while (list.isNotEmpty()) {
            val first = list.first()
            if (first is Inline.Text) {
                val trimmed = first.text.trimStart()
                if (trimmed.isEmpty()) list.removeAt(0)
                else {
                    list[0] = first.copy(text = trimmed)
                    break
                }
            } else if (first === Inline.LineBreak) {
                list.removeAt(0)
            } else break
        }
        while (list.isNotEmpty()) {
            val last = list.last()
            if (last is Inline.Text) {
                val trimmed = last.text.trimEnd()
                if (trimmed.isEmpty()) list.removeAt(list.lastIndex)
                else {
                    list[list.lastIndex] = last.copy(text = trimmed)
                    break
                }
            } else if (last === Inline.LineBreak) {
                list.removeAt(list.lastIndex)
            } else break
        }
        return list
    }
}
