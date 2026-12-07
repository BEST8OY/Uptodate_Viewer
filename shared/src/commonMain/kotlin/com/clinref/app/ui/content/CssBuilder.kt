package com.clinref.app.ui.content

class CssBuilder(private val colors: ThemeColors) {

    private fun hexToRgba(hex: String, alpha: Float): String {
        val clean = hex.removePrefix("#")
        val (r, g, b) = when (clean.length) {
            3 -> listOf(
                clean[0].toString().repeat(2).toIntOrNull(16) ?: 0,
                clean[1].toString().repeat(2).toIntOrNull(16) ?: 0,
                clean[2].toString().repeat(2).toIntOrNull(16) ?: 0,
            )
            6 -> listOf(
                clean.substring(0, 2).toIntOrNull(16) ?: 0,
                clean.substring(2, 4).toIntOrNull(16) ?: 0,
                clean.substring(4, 6).toIntOrNull(16) ?: 0,
            )
            8 -> listOf(
                clean.substring(2, 4).toIntOrNull(16) ?: 0,
                clean.substring(4, 6).toIntOrNull(16) ?: 0,
                clean.substring(6, 8).toIntOrNull(16) ?: 0,
            )
            else -> return "rgba(0, 0, 0, $alpha)"
        }
        return "rgba($r, $g, $b, $alpha)"
    }

    fun buildDocumentCss(): String {
        val sections = listOf(
            rootVariables(),
            resetAndBase(),
            layoutContainers(),
            headings(),
            links(),
            contributors(),
            bulletLists(),
            tables(),
            references(),
            drugMonograph(),
            patientEducation(),
            calculator(),
            responsive(),
            printStyles(),
        )
        return "<style>\n${sections.joinToString("\n")}\n</style>"
    }

    fun buildGraphicPopupCss(bottomInsetDp: Int = 0): String {
        val safeBottomInset = bottomInsetDp.coerceAtLeast(0)
        val sections = listOf(
            rootVariables(),
            graphicReset(),
            graphicLayout(safeBottomInset),
            graphicTableSpecifics(),
            sharedInlineOverrides(),
            sharedTableStyles(),
            graphicNavigation(),
            graphicResponsive(safeBottomInset),
            printStyles(),
        )
        return sections.joinToString("\n")
    }

    // ── Theme tokens as CSS custom properties ────────────────────────

    private fun rootVariables(): String = """
/* Theme Tokens */
:root {
    color-scheme: ${if (colors.isDark) "dark" else "light"};
    --bg: ${colors.bg};
    --surface: ${colors.surface};
    --surface-container-low: ${colors.surfaceContainerLow};
    --text: ${colors.text};
    --text-secondary: ${colors.textSecondary};
    --text-tertiary: ${colors.textTertiary};
    --border: ${colors.border};
    --border-emphasis: ${colors.borderEmphasis};
    --primary: ${colors.primary};
    --on-primary: ${colors.onPrimary};
    --heading: ${colors.heading};
    --drug: ${colors.drug};
    --danger: ${colors.danger};
    --caution: ${colors.caution};
    --on-caution: #000000;
    --grade: ${colors.grade};
    --selection: ${colors.selection};
    --clinical-green: ${if (colors.isDark) "#34d399" else "#059669"};
    --primary-container: ${colors.primaryContainer};
    --on-primary-container: ${colors.onPrimaryContainer};
    --tertiary-container: ${colors.tertiaryContainer};
    --on-tertiary-container: ${colors.onTertiaryContainer};
}
""".trimIndent()

    // ── Shared partials (used by both document & graphic entry points) ──

    private fun selectionStyles(): String = """
::selection { background: var(--selection); color: var(--on-primary); }
::-moz-selection { background: var(--selection); color: var(--on-primary); }
*::selection { background: var(--selection); color: var(--on-primary); }
*::-moz-selection { background: var(--selection); color: var(--on-primary); }
""".trimIndent()

    private fun sharedBaseDefaults(fontSize: String): String = """
body {
    margin: 0;
    padding: 0;
    overflow-x: clip;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif;
    font-size: $fontSize;
    line-height: 1.6;
    color: var(--text);
    background: var(--bg);
    -webkit-font-smoothing: antialiased;
    text-rendering: optimizeLegibility;
    -webkit-user-select: text;
    user-select: text;
}

${selectionStyles()}

a {
    color: var(--primary);
    text-decoration: none;
    transition: color 0.15s;
    word-break: break-word;
    overflow-wrap: anywhere;
}
a:hover { text-decoration: underline; }
.nounderline, .nounderline:hover { text-decoration: none; }

img { max-width: 100%; height: auto !important; }
.figure img, .cntnt img {
    display: block;
    margin: 0 auto;
    background: #ffffff;
    padding: 6px;
    border-radius: 6px;
}

/* Long references and raw URLs */
.breakAll {
    word-break: break-all;
    overflow-wrap: anywhere;
}
""".trimIndent()

    /**
     * Neutralizes legacy inline HTML colors and backgrounds that lose contrast in dark mode.
     * Emitted before [sharedTableStyles] so semantic `.subtitle*` and `.highlight_*` rules win.
     * Intentionally leaves `<span>` backgrounds untouched so legend color swatches stay intact.
     */
    private fun sharedInlineOverrides(): String = buildString {
        appendLine("/* Inline Style Contrast Guards */")
        appendLine("""[style*="color: green" i], [style*="color:green" i] { color: var(--clinical-green) !important; }""")
        if (colors.isDark) {
            appendLine(
                """
[style*="color: black" i], [style*="color:black" i], [style*="color: #000" i], [style*="color:#000" i] {
    color: var(--text) !important;
}
td[bgcolor], th[bgcolor], tr[bgcolor] td, tr[bgcolor] th,
td[style*="background-color" i], th[style*="background-color" i],
tr[style*="background-color" i], tr[style*="background-color" i] td, tr[style*="background-color" i] th {
    background-color: var(--surface) !important;
    color: var(--text) !important;
}
""".trimIndent()
            )
        }
    }.trimEnd()

    private fun sharedTableStyles(): String = """
/* Shared Table & Typography Styles */
.subtitle1 {
    background: var(--primary) !important;
    color: var(--on-primary) !important;
    font-weight: 600;
    text-align: center !important;
    padding: 10px 12px;
}

.subtitle1_single, .subtitle1_left {
    background: var(--primary) !important;
    color: var(--on-primary) !important;
    font-weight: 600;
    text-align: left;
    padding: 10px 12px;
}

.subtitle1_left_white, .subtitle1_single_white {
    background: var(--bg) !important;
    color: var(--primary) !important;
    font-weight: 600;
    border-bottom: 2px solid var(--primary) !important;
}

.subtitle2, .subtitle2_left {
    background: var(--surface) !important;
    color: var(--heading);
    font-weight: 600;
    padding: 8px 12px;
}

.subtitle2 { text-align: center !important; }
.subtitle2_left { text-align: left; }
.subtitle2_left_white { background: var(--surface) !important; color: var(--heading); font-weight: 600; padding: 8px 12px; text-align: left; }

.subtitle2_single {
    background: var(--surface) !important;
    color: var(--heading) !important;
    font-weight: 600;
    text-align: left;
    padding: 8px 12px;
}

.subtitle3, .subtitle3_left, .subtitle3_left_align, .subtitle3_single,
.subtitle3_left_white, .subtitle3_left_align_white {
    background: var(--surface) !important;
    color: var(--heading) !important;
    font-weight: 600;
    font-size: 0.85rem;
    padding: 6px 10px;
    border-top: 1px solid var(--border-emphasis);
    border-bottom: 1px solid var(--border-emphasis);
}
.subtitle3_left, .subtitle3_left_align, .subtitle3_single,
.subtitle3_left_white, .subtitle3_left_align_white { text-align: left; }
.subtitle3 { text-align: center; }

.centered, td.centered, th.centered { text-align: center !important; }
.align_right, td.align_right, th.align_right { text-align: right !important; }
.align_middle, td.align_middle { vertical-align: middle !important; }
.align_top, td.align_top { vertical-align: top !important; }
.align_bottom, td.align_bottom { vertical-align: bottom !important; }

.indent1 { padding-left: 24px !important; font-weight: 500; }
.indent2 { padding-left: 40px !important; color: var(--text-secondary); }
.indent3 { padding-left: 56px !important; }
.indent4 { padding-left: 72px !important; }
.indent5 { padding-left: 88px !important; }

.divider_bottom { border-bottom: 2px solid var(--border-emphasis) !important; }
.divider_top { border-top: 2px solid var(--border-emphasis) !important; }
.border_bottom_thick, tr.border_bottom_thick td, td.border_bottom_thick { border-bottom: 2px solid var(--border-emphasis) !important; }
.border_top_thick, tr.border_top_thick td, td.border_top_thick { border-top: 2px solid var(--border-emphasis) !important; }
.border_right_thick, td.border_right_thick { border-right: 2px solid var(--border-emphasis) !important; }
.border_left_thick, td.border_left_thick { border-left: 2px solid var(--border-emphasis) !important; }
.border_bottom_white, tr.border_bottom_white td, td.border_bottom_white { border-bottom: 1px solid var(--border) !important; }
.border_right_white, tr.border_right_white td, td.border_right_white { border-right: 1px solid var(--border) !important; }

/* Table Container (side-by-side sub-tables) */
table.container {
    border: none !important;
    width: 100% !important;
    margin: 0 !important;
}
td.container {
    border: none !important;
    padding: 0 8px !important;
    vertical-align: top !important;
}

/* Row & Cell Highlights */
.highlight_blue_text, tr.highlight_blue_text td, td.highlight_blue_text {
    background: var(--primary-container) !important;
    color: var(--on-primary-container) !important;
}
.highlight_lght_orange_text, tr.highlight_lght_orange_text td, td.highlight_lght_orange_text {
    background: var(--tertiary-container) !important;
    color: var(--on-tertiary-container) !important;
}

.highlight_lght_gray_text, tr.highlight_lght_gray_text td, td.highlight_lght_gray_text,
.highlight_sub2_gray_text, tr.highlight_sub2_gray_text td, td.highlight_sub2_gray_text,
.highlight_sub3_gray_text, tr.highlight_sub3_gray_text td, td.highlight_sub3_gray_text,
.highlight_sub4_gray_text, tr.highlight_sub4_gray_text td, td.highlight_sub4_gray_text,
.highlight_sub5_gray_text, tr.highlight_sub5_gray_text td, td.highlight_sub5_gray_text {
    background: var(--surface) !important;
}
.highlight_gray_text, tr.highlight_gray_text td, td.highlight_gray_text {
    background: var(--border) !important;
}

.highlight_red_text, tr.highlight_red_text td, td.highlight_red_text,
.highlight_lght_red_text, tr.highlight_lght_red_text td, td.highlight_lght_red_text {
    background: ${hexToRgba(colors.danger, 0.15f)} !important;
    color: var(--danger) !important;
}
.highlight_yellow_text, tr.highlight_yellow_text td, td.highlight_yellow_text,
.highlight_orange_text, tr.highlight_orange_text td, td.highlight_orange_text {
    background: ${hexToRgba(colors.caution, 0.15f)} !important;
    color: var(--text) !important;
}
.highlight_darkorange_text, tr.highlight_darkorange_text td, td.highlight_darkorange_text {
    background: ${hexToRgba(colors.caution, 0.24f)} !important;
    color: var(--text) !important;
}
.highlight_green_text, tr.highlight_green_text td, td.highlight_green_text,
.highlight_lght_green_text, tr.highlight_lght_green_text td, td.highlight_lght_green_text {
    background: ${hexToRgba(colors.primary, 0.12f)} !important;
    color: var(--text) !important;
}

.sublist1_start, .sublist1 {
    padding-left: 24px !important;
    font-weight: 500;
    border-top: none !important;
}
.sublist1_start { border-top: 1px solid var(--border) !important; }

.sublist2, .sublist2_start {
    padding-left: 40px !important;
    font-weight: 400;
    color: var(--text-secondary);
}
.sublist2_start { border-top: 1px solid var(--border) !important; }
.sublist3 { padding-left: 56px !important; color: var(--text-tertiary); }

.sublist_other_start, .sublist_other, .sublist_other_centered {
    border-top: none !important;
    color: var(--text-secondary);
    font-size: 0.9em;
}
.sublist_other_start {
    border-top: 1px solid var(--border) !important;
    color: var(--text);
    font-size: 1em;
}
.sublist_other_centered { text-align: center !important; }

.nowrap_whitespace, [class*="nowrap_whitespace"], [class*="nowrap-whitespace"] { white-space: nowrap; }
.extra_spacing, .extra_spacing_top { margin-top: 12px; }

/* Text accents & icons */
.heading { color: var(--heading); }
.red, span.red, p.red { color: var(--danger) !important; font-weight: 600; }
.blue, span.blue, p.blue { color: var(--primary) !important; }
.green, span.green, p.green { color: var(--clinical-green) !important; font-weight: 600; }
.orange, span.orange, p.orange { color: var(--caution) !important; font-weight: 600; }
.arrow, span.arrow { display: inline-block; font-weight: bold; color: var(--primary); }
.lozenge, span.lozenge { display: inline-block; vertical-align: middle; font-size: 0.9em; }

.large_checkmark {
    font-size: 1.25rem;
    font-weight: 700;
    color: var(--primary);
    display: inline-block;
    line-height: 1;
    vertical-align: middle;
}
.small_checkmark {
    font-size: 0.95rem;
    font-weight: 700;
    color: var(--primary);
    display: inline-block;
    line-height: 1;
    vertical-align: middle;
}

.primarybox_left {
    background: var(--primary-container) !important;
    color: var(--on-primary-container) !important;
    border-left: 4px solid var(--primary) !important;
    font-weight: 500;
}
.primarybox_center {
    display: inline-block;
    width: 14px;
    height: 14px;
    border: 1.5px solid var(--border-emphasis);
    border-radius: 2px;
    vertical-align: middle;
    margin-right: 4px;
    background: var(--bg);
}
.primarybox_key {
    display: inline-block;
    width: 16px;
    height: 16px;
    border: 1px solid var(--border);
    border-radius: 3px;
    vertical-align: middle;
}
""".trimIndent()

    // ── Reset & Base ─────────────────────────────────────────────────

    fun resetAndBase(): String = """
/* Reset & Base */
*, *::before, *::after { box-sizing: border-box; }
html {
    font-size: 100%;
    scroll-behavior: smooth;
    -webkit-user-select: text;
    user-select: text;
}

${sharedBaseDefaults(fontSize = "1rem")}

ul, ol { padding-left: 24px; margin: 10px 0; }
li { margin: 4px 0; }

strong, b { font-weight: 600; }
i, em { font-style: italic; }
sup { font-size: 0.7em; vertical-align: super; }
sub { font-size: 0.7em; vertical-align: sub; }

a:focus-visible, button:focus-visible, input:focus-visible, select:focus-visible {
    outline: 2px solid var(--primary);
    outline-offset: 2px;
}

.visuallyHidden, #formulinkBodyPlaceholder {
    position: absolute !important;
    width: 1px !important;
    height: 1px !important;
    padding: 0 !important;
    margin: -1px !important;
    overflow: hidden !important;
    clip: rect(0, 0, 0, 0) !important;
    clip-path: inset(50%) !important;
    white-space: nowrap !important;
    border: 0 !important;
}
.view { display: none; }
""".trimIndent()

    // ── Layout ───────────────────────────────────────────────────────

    fun layoutContainers(): String = """
/* Layout Containers */
.utdArticleSection, #topicContent, #topicContentCalculator {
    width: 100%;
    max-width: 860px;
    margin: 0 auto;
    padding: 24px 20px 120px;
    overflow-x: auto;
    overflow-wrap: break-word;
    -webkit-user-select: text;
    user-select: text;
}
#topicWhatsNewContainer { margin: 16px 0; min-height: 4px; }

/* What's New & Practice Changing Update Callout Cards */
.utdCallout {
    margin: 20px 0;
    padding: 16px 20px;
    border-radius: 12px;
    border: 1px solid var(--border);
    background: var(--surface);
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.04);
}

.utdCallout.utdPCU {
    border-left: 6px solid var(--caution);
}

.utdCallout.utdWhatsNew {
    border-left: 6px solid var(--primary);
}

.calloutBadge {
    display: inline-block;
    font-size: 0.72rem;
    font-weight: 700;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    padding: 3px 8px;
    border-radius: 6px;
    margin-bottom: 12px;
}

.utdPCU .calloutBadge {
    background: var(--tertiary-container);
    color: var(--on-tertiary-container);
}

.utdWhatsNew .calloutBadge {
    background: var(--primary-container);
    color: var(--on-primary-container);
}

.utdCallout .headingAnchor {
    margin: 6px 0;
}

.utdCallout span.h1 {
    font-size: 0.8rem;
    font-weight: 600;
    text-transform: uppercase;
    color: var(--text-secondary);
    display: block;
    margin-bottom: 4px;
}

.utdCallout span.h2 {
    font-size: 1.15rem;
    font-weight: 700;
    line-height: 1.35;
    color: var(--heading);
    display: block;
}

.utdCallout .collapseContent {
    margin-top: 10px;
    font-size: 0.95rem;
    line-height: 1.6;
    color: var(--text);
}

.utdCallout .collapseContent p {
    margin: 8px 0;
}
#topicText { margin-top: 12px; }
#topicText p { margin: 14px 0; text-align: left; }
#topicText p, #topicText li, .utdCallout .collapseContent, #disclaimer, #disclaimerContent {
    word-break: break-word;
    overflow-wrap: anywhere;
}
""".trimIndent()

    // ── Headings ─────────────────────────────────────────────────────

    fun headings(): String = """
/* Headings */
[id] { scroll-margin-top: 24px; }
h1 {
    font-size: 1.5rem;
    font-weight: 700;
    line-height: 1.3;
    color: var(--primary);
    border-bottom: 3px solid var(--primary);
    padding-bottom: 8px;
    margin: 32px 0 16px;
    letter-spacing: -0.01em;
}

h1.topic-title {
    font-size: 1.75rem;
    margin-top: 0;
    margin-bottom: 20px;
}

h2.h2 {
    font-size: 1.25rem;
    font-weight: 600;
    line-height: 1.4;
    color: var(--heading);
    padding: 8px 14px;
    margin: 28px 0 14px;
    border-left: 4px solid var(--primary);
    background: var(--surface);
    border-radius: 0 6px 6px 0;
}

h3.h3 {
    font-size: 1.1rem;
    font-weight: 600;
    line-height: 1.4;
    color: var(--heading);
    margin: 24px 0 10px;
}

h4.h4 {
    font-size: 1rem;
    font-weight: 600;
    line-height: 1.4;
    color: var(--text-secondary);
    margin: 20px 0 8px;
}

h5.h5 {
    font-size: 0.9rem;
    font-weight: 600;
    line-height: 1.4;
    color: var(--text-secondary);
    margin: 16px 0 6px;
}

h6.h6 {
    font-size: 0.85rem;
    font-weight: 600;
    line-height: 1.4;
    color: var(--text-tertiary);
    margin: 14px 0 6px;
}

.headingEndMark { color: var(--text-tertiary); }
""".trimIndent()

    // ── Links ────────────────────────────────────────────────────────

    fun links(): String = """
/* Link Variants */
.medical, .medical_review, .abstract_t, .external, .contributor { color: var(--primary); }
.abstract_t { font-weight: 500; }

.drug, .drug_general, .drug_patient, .drug_pediatric {
    color: var(--drug);
    font-weight: 600;
}

.grade {
    display: inline-block;
    padding: 2px 8px;
    border-radius: 4px;
    background: var(--grade);
    color: var(--on-primary);
    font-size: 0.75rem;
    font-weight: 700;
    text-decoration: none;
    vertical-align: middle;
}
.grade:hover { opacity: 0.9; text-decoration: none; }

.graphic, .graphic_table, .graphic_figure {
    display: inline-flex;
    align-items: center;
    padding: 3px 10px;
    margin: 0 3px;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 4px;
    color: var(--primary);
    font-size: 0.8rem;
    font-weight: 600;
    text-decoration: none;
    transition: background 0.15s, color 0.15s, border-color 0.15s;
}

.graphic:hover, .graphic_table:hover, .graphic_figure:hover {
    background: var(--primary);
    color: var(--on-primary);
    border-color: var(--primary);
    text-decoration: none;
}
""".trimIndent()

    // ── Contributors ─────────────────────────────────────────────────

    fun contributors(): String = """
/* Contributors Block */
#topicContributors, #topicDisclosures {
    margin: 16px 0;
    padding: 16px 20px;
    background: var(--surface);
    border-radius: 8px;
    border: 1px solid var(--border);
}

#topicContributors dl { margin: 0; }

#topicContributors dt {
    display: block;
    font-size: 0.7rem;
    font-weight: 700;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--text-tertiary);
    margin-top: 12px;
}

#topicContributors dt:first-child { margin-top: 0; }

#topicContributors dd {
    display: inline;
    margin: 0;
    font-size: 0.9rem;
    color: var(--text);
}

#topicContributors a { color: var(--primary); font-weight: 500; }

.disclosureLink, #reviewProcess, #literatureReviewDate {
    display: block;
    margin: 10px 0;
    padding: 12px 16px;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 6px;
    font-size: 0.875rem;
    color: var(--text-secondary);
}

.policy { color: var(--primary); font-weight: 600; }
.emphasis { font-weight: 600; color: var(--text); }

.meta-links-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 0;
    margin: 16px 0;
    font-size: 0.9rem;
    font-weight: 600;
}

.meta-links-row a { color: var(--primary); padding: 6px 0; }
.meta-links-row a:hover { text-decoration: underline; }

.meta-separator {
    display: inline-block;
    width: 1px;
    height: 14px;
    background: var(--border);
    margin: 0 14px;
}

.contributor-group-title {
    font-size: 0.7rem;
    font-weight: 700;
    text-transform: uppercase;
    letter-spacing: 0.08em;
    color: var(--text-tertiary);
    margin: 16px 0 8px;
}

.contributor-group-title:first-child { margin-top: 0; }
.contributor-list { list-style: none; padding: 0; margin: 0; }
.contributor-list li { margin-bottom: 12px; }
.contributor-list li:last-child { margin-bottom: 0; }

.contributor-name {
    font-weight: 600;
    color: var(--heading);
    font-size: 0.9rem;
}

.contributor-associations, .contributor-disclosure {
    font-size: 0.85rem;
    color: var(--text-secondary);
    margin-top: 2px;
    line-height: 1.5;
}
""".trimIndent()

    // ── Bullet Lists ─────────────────────────────────────────────────

    fun bulletLists(): String = """
/* Bullet Lists */
.bulletIndent1, .bulletIndent2, .bulletIndent3 {
    position: relative;
    margin: 6px 0;
}

.bulletIndent1 { padding-left: 28px; }
.bulletIndent2 { padding-left: 52px; }
.bulletIndent3 { padding-left: 76px; }

.glyph {
    position: absolute;
    left: 8px;
    color: var(--primary);
    font-weight: 700;
    font-size: 0.9em;
}

.bulletIndent2 .glyph { left: 32px; color: var(--text-secondary); }
.bulletIndent3 .glyph { left: 56px; color: var(--text-tertiary); }
.utd-adt-pathwys { font-size: 0.9rem; }
""".trimIndent()

    // ── Tables ───────────────────────────────────────────────────────

    fun tables(): String = """
/* Tables */
table {
    width: 100%;
    border-collapse: collapse;
    margin: 20px 0;
    font-size: 0.9rem;
    border: 1px solid var(--border);
}

th, td {
    padding: 12px 14px;
    text-align: left;
    border: 1px solid var(--border);
    vertical-align: top;
}

th {
    background: var(--surface);
    color: var(--heading);
    font-weight: 600;
}

.graphic table, .figure table {
    margin: 16px 0;
    font-size: 0.875rem;
}

.graphic td, .figure td {
    padding: 10px 12px;
    line-height: 1.5;
}

${sharedInlineOverrides()}

${sharedTableStyles()}

.graphic tbody tr:nth-child(even) td:not([class*="subtitle"]) {
    background: var(--surface);
}
""".trimIndent()

    // ── References ───────────────────────────────────────────────────

    fun references(): String = """
/* References */
#references {
    margin-top: 48px;
    padding-top: 24px;
    border-top: 2px solid var(--border);
}

#references h1 {
    font-size: 0.7rem;
    font-weight: 700;
    text-transform: uppercase;
    letter-spacing: 0.1em;
    color: var(--text-tertiary);
    margin: 0 0 16px;
}

#reference {
    list-style: none;
    padding: 0;
    margin: 0;
    counter-reset: ref;
}

#reference li {
    counter-increment: ref;
    position: relative;
    padding-left: 32px;
    margin-bottom: 10px;
    color: var(--text-secondary);
    font-size: 0.85rem;
    line-height: 1.5;
    scroll-margin-top: 80px;
    word-break: break-word;
    overflow-wrap: anywhere;
}

#reference li::before {
    content: counter(ref) ".";
    position: absolute;
    left: 0;
    width: 24px;
    text-align: right;
    color: var(--text-tertiary);
    font-weight: 500;
}

.reference {
    word-break: break-word;
    overflow-wrap: anywhere;
}

#topicVersionRevision {
    margin-top: 40px;
    padding-top: 16px;
    text-align: center;
    font-size: 0.78rem;
    color: var(--text-tertiary);
    border-top: 1px solid var(--border);
}
""".trimIndent()

    // ── Drug Monograph ───────────────────────────────────────────────

    fun drugMonograph(): String = """
/* Drug Monograph Styles */
.lexiSectionElem {
    margin: 20px 0;
    padding-bottom: 16px;
    border-bottom: 1px solid var(--border);
}

.lexiElementsLeft {
    font-size: 0.9rem;
    color: var(--text-secondary);
}

#drugTitle {
    font-size: 1.5rem;
    font-weight: 700;
    color: var(--drug);
    margin-bottom: 12px;
}

#contributorsSectionWeb {
    font-size: 0.8rem;
    color: var(--text-secondary);
    margin-bottom: 8px;
}

#lexiTitleImg { display: none; }

.drugCopyWithLogoWeb {
    font-size: 0.78rem;
    color: var(--text-tertiary);
    margin-top: 4px;
}

.lexiAdditionalInfoAndAbbr {
    font-size: 0.85rem;
    color: var(--text-secondary);
    line-height: 1.6;
    padding: 14px 18px;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 6px;
    margin-top: 12px;
}

.drugH1 {
    display: block;
    font-size: 1rem;
    font-weight: 700;
    color: var(--drug);
    margin: 28px 0 12px;
    padding: 10px 0 10px 14px;
    border-left: 4px solid var(--drug);
    background: var(--surface);
    border-radius: 0 6px 6px 0;
}

.drugH1Div { margin: 0 0 14px; }
.drugH1Div p, .drugH1Div li { word-break: break-word; overflow-wrap: anywhere; }
.drugH1Div ul { margin: 10px 0 0 20px; padding: 0; }
.drugH1Div li { margin: 6px 0; line-height: 1.6; }

.block { margin: 16px 0; }
.block p { margin: 10px 0; }

.collapsible-indication, .collapsible {
    border: 1px solid var(--border);
    border-radius: 6px;
    overflow: hidden;
    margin: 14px 0;
}

.collapsible-indication-title, .collapsible-title {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 12px 16px;
    background: var(--surface);
    font-weight: 600;
    color: var(--heading);
    cursor: pointer;
    transition: background 0.15s;
    user-select: none;
}

.collapsible-indication-title::after,
.collapsible-title::after {
    content: "\25B6";
    font-size: 0.6em;
    color: var(--text-tertiary);
    margin-left: auto;
    transition: transform 0.2s;
}

.collapsible-indication.open .collapsible-indication-title::after,
.collapsible.open .collapsible-title::after {
    transform: rotate(90deg);
}

.collapsible-indication-title:hover { background: var(--bg); }
.collapsible-indication-wrap, .collapsible-wrap {
    padding: 14px 18px;
    line-height: 1.6;
    -webkit-user-select: text;
    user-select: text;
}

.ref-callout-list { display: inline; white-space: nowrap; }

.ref-callout-list-link {
    display: inline;
    padding: 1px 6px;
    font-size: 0.75rem;
    font-weight: 600;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 3px;
    color: var(--primary);
    text-decoration: none;
    transition: background 0.15s, color 0.15s, border-color 0.15s;
    white-space: nowrap;
}

.ref-callout-list-link:hover {
    background: var(--primary);
    color: var(--on-primary);
    border-color: var(--primary);
    text-decoration: none;
}

.drugBrandNames { font-size: 0.9rem; }
.drugBrandNames ul { list-style: none; padding: 0; margin: 8px 0; }
.drugBrandNames li { padding: 8px 0; border-bottom: 1px solid var(--border); }
.drugBrandNames li:last-child { border-bottom: none; }
.drugBrandNames .countryCode { font-weight: 600; color: var(--text-secondary); }
.drugBrandNames .country { font-weight: 600; color: var(--heading); }
.drugBrandNames .drugName { color: var(--text); }

.block.coi .drugH1 {
    color: var(--danger);
    border-left-color: var(--danger);
}

.block.coi .drugH1::before {
    content: "COI";
    display: inline-block;
    font-size: 0.65rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    background: var(--danger);
    color: var(--on-primary);
    padding: 1px 6px;
    border-radius: 3px;
    margin-right: 8px;
    vertical-align: middle;
}

.block.war .drugH1 {
    color: var(--caution);
    border-left-color: var(--caution);
}

.block.war .drugH1::before {
    content: "WARNING";
    display: inline-block;
    font-size: 0.65rem;
    font-weight: 700;
    letter-spacing: 0.05em;
    background: var(--caution);
    color: var(--on-caution, #000000) !important;
    padding: 1px 6px;
    border-radius: 3px;
    margin-right: 8px;
    vertical-align: middle;
}
""".trimIndent()

    // ── Patient Education ────────────────────────────────────────────

    fun patientEducation(): String = """
/* Patient Education */
#disclaimerLink {
    margin: 12px 0 8px;
    font-weight: 600;
    font-size: 0.9rem;
}

#disclaimer, #disclaimerContent {
    margin-top: 24px;
    padding: 18px 20px;
    border: 1px solid var(--border);
    border-radius: 8px;
    background: var(--surface);
    font-size: 0.85rem;
    line-height: 1.6;
    color: var(--text-secondary);
}

#topicRetrievedDate {
    margin-top: 16px;
    font-size: 0.85rem;
    color: var(--text-secondary);
}
""".trimIndent()

    // ── Calculator ───────────────────────────────────────────────────

    fun calculator(): String = """
/* Calculator Styles */
#topicContentCalculator { padding-top: 24px; }
#mc3k { font-family: inherit; color: var(--text); overflow-x: auto; }

.ac { text-align: center; }
.al { text-align: left; }
.ar, .ar42 { text-align: right; }
.arm { text-align: right; vertical-align: middle; }
.alm { text-align: left; vertical-align: middle; }
.alnw, .alnw5, .alnwm { text-align: left; white-space: nowrap; }
.arnw { text-align: right; white-space: nowrap; }
.acnw { text-align: center; white-space: nowrap; }

.medCalcTitleBox {
    width: 100%;
    border: none !important;
    margin: 0 !important;
}
.medCalcTitleBox td { border: none !important; padding: 0 !important; }

.medCalcFontTitleBox {
    display: block;
    font-size: 1.4rem;
    font-weight: 700;
    color: var(--primary);
    padding: 16px 0;
}

.medCalcFontIO { font-size: 1rem; font-weight: 700; color: var(--primary); }
.medCalcFontCCTabBold, .medCalcFontOneBold, .medCalcFontOneBoldClick { font-size: 0.95rem; font-weight: 600; color: var(--heading); }
.medCalcFontZeroBold { font-size: 0.85rem; font-weight: 600; color: var(--heading); }
.medCalcFontOne, .medCalcFontCCTab { font-size: 0.9rem; color: var(--text); }
.medCalcFontOneClick, .medCalcFontOneBoldClick { cursor: pointer; padding: 4px 6px; border-radius: 4px; display: inline-block; }
.resultBold { font-weight: 700 !important; color: var(--primary) !important; }
.aared { color: var(--danger); font-weight: 600; }
.parentNote { font-weight: 600; }
.childNoteList { margin: 4px 0 4px 16px; }
.childNote { font-size: 0.85rem; color: var(--text-secondary); }
.td20 { width: 20%; }
.td40percent { width: 40%; }

.medCalcFontSelect {
    padding: 8px 12px;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--surface);
    color: var(--text);
    width: 100%;
    max-width: 100%;
    min-width: 0;
    min-height: 40px;
    font-size: 0.9rem;
}
@media (min-width: 480px) {
    .medCalcFontSelect { width: auto; min-width: 200px; }
}

.medCalcFontResultParam { font-weight: 600; color: var(--heading); }

.medCalcResultBox {
    background: var(--surface);
    border: 2px solid var(--primary);
    border-radius: 8px;
    padding: 8px;
}

.medCalcFormuliBox {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 6px;
    padding: 12px 16px;
    overflow-x: auto;
}

.medCalcFormuliBoxWhite, .medCalcFormulaBoxWhite {
    background: var(--bg);
    border: 1px solid var(--border);
    border-radius: 6px;
    padding: 12px 16px;
    width: 100%;
}

.medCalcFontFormuli {
    font-family: "SF Mono", Monaco, Inconsolata, "Fira Mono", monospace;
    font-size: 0.85rem;
    color: var(--text);
    white-space: nowrap;
}

.medCalcFontRef { font-size: 0.85rem; color: var(--text-secondary); word-break: break-word; overflow-wrap: anywhere; }

.medCalcFontTwo {
    font-size: 0.85rem;
    color: var(--text-secondary);
    line-height: 1.6;
}

.medCalcFontTwo .header { font-weight: 700; color: var(--heading); margin-bottom: 8px; }
.medCalcFontTwo .copy { font-size: 0.8rem; margin-top: 12px; }
.medCalcDisclaimerLink { color: var(--primary); }

#mc3k table { width: 100%; border-collapse: collapse; font-size: 0.9rem; }
#mc3k td, #mc3k th { padding: 10px 12px; }
#mc3k td[bgcolor], #mc3k tr[bgcolor] td { background-color: var(--surface) !important; }
#mc3k table[border] { border: 1px solid var(--border); }
#mc3k table[border] td, #mc3k table[border] th { border: 1px solid var(--border); }

.tableb1p4c { width: 100%; border-collapse: collapse; margin: 12px 0; font-size: 0.9rem; }
.tableb1p4c td, .tableb1p4c th { padding: 8px 10px; border: 1px solid var(--border); }

#calc_main { overflow-x: auto; }
#calc_main table { width: 100%; border-collapse: collapse; font-size: 0.9rem; }
#calc_main td, #calc_main th { padding: 10px 12px; border: 1px solid var(--border); }
#calc_main th { background: var(--surface); color: var(--heading); font-weight: 600; }
#calc_main tr[style*="background-color"] { background-color: transparent !important; }
#calc_main tr[style*="background-color"]:nth-child(even) { background-color: var(--surface) !important; }

#calc_tables_above_notes { margin-top: 20px; }
#pretextrefs { margin-top: 16px; min-height: 8px; }
#calc_notes ul { margin: 12px 0 12px 24px; }
#calc_notes li { margin: 8px 0; word-break: break-word; overflow-wrap: anywhere; }
#calc_refs ol { margin: 12px 0 12px 24px; }
#calc_refs li { margin: 8px 0; word-break: break-word; overflow-wrap: anywhere; }

#printDisclaimer, #disclaimerCalculator {
    margin-top: 24px;
    padding: 18px 20px;
    border: 1px solid var(--border);
    border-radius: 8px;
    background: var(--surface);
    font-size: 0.85rem;
    line-height: 1.6;
}

#calc_main input[type="number"],
#calc_main input[type="text"] {
    padding: 8px 12px;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--bg);
    color: var(--text);
    font-size: 1rem;
    max-width: 100%;
    min-height: 40px;
    transition: border-color 0.15s;
}

#calc_main input[type="radio"],
#calc_main input[type="checkbox"] {
    accent-color: var(--primary);
    width: 18px;
    height: 18px;
    vertical-align: middle;
    cursor: pointer;
}

#calc_main input[type="number"]:focus,
#calc_main input[type="text"]:focus {
    outline: none;
    border-color: var(--primary);
    box-shadow: 0 0 0 2px ${hexToRgba(colors.primary, 0.2f)};
}

#calc_main input[readonly] {
    background: var(--surface);
    border: 1px dashed var(--border);
    font-weight: 600;
    color: var(--text-secondary);
    cursor: default;
}

#calc_buttons {
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 10px;
    margin: 16px 0;
}

#calc_buttons .ac {
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 10px;
    width: 100%;
}

#calc_buttons input[type="submit"],
#calc_buttons input[type="button"],
#calc_buttons input[type="reset"] {
    padding: 10px 24px;
    min-height: 40px;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--surface);
    color: var(--text);
    font-size: 0.9rem;
    font-weight: 600;
    cursor: pointer;
    transition: background 0.15s, color 0.15s, border-color 0.15s;
}

#calc_buttons input[type="submit"]:hover,
#calc_buttons input[type="button"]:hover {
    background: var(--primary);
    color: var(--on-primary);
    border-color: var(--primary);
}

#calc_buttons input[type="reset"] {
    color: var(--danger);
    border-color: var(--danger);
}

#calc_buttons input[type="reset"]:hover {
    background: var(--danger);
    color: var(--on-primary);
    border-color: var(--danger);
}
""".trimIndent()

    // ── Graphic Viewer (standalone popup) ────────────────────────────

    private fun graphicReset(): String = """
/* Graphic Viewer Reset */
*, *::before, *::after { box-sizing: border-box; margin: 0; padding: 0; }

${sharedBaseDefaults(fontSize = "15px")}
body { background: var(--surface-container-low); }
""".trimIndent()

    private fun graphicLayout(bottomInsetDp: Int): String = """
/* Graphic Viewer Layout */
.graphic_view {
    padding: 24px 24px ${24 + bottomInsetDp}px;
    display: flex;
    flex-direction: column;
    align-items: stretch;
    -webkit-user-select: text;
    user-select: text;
}
.figure { margin: 0; text-align: center; width: 100% !important; }

.cntnt img, .graphic_view img {
    max-width: 100% !important;
    height: auto !important;
}

.cntnt div[style*="width"], .figure div[style*="width"] {
    max-width: 100% !important;
}

.ttl {
    font-size: 1.125rem;
    font-weight: 600;
    color: var(--heading);
    margin-bottom: 16px;
    padding-bottom: 12px;
    border-bottom: 2px solid var(--primary);
    text-align: center;
    width: 100%;
}

.cntnt {
    margin-bottom: 16px;
    width: 100%;
    max-width: 100%;
    overflow-x: auto;
    -webkit-user-select: text;
    user-select: text;
}

.cntnt img {
    border: 1px solid var(--border);
}
""".trimIndent()

    private fun graphicTableSpecifics(): String = """
/* Graphic Table Specifics */
.cntnt table {
    width: auto;
    max-width: 100%;
    border-collapse: collapse;
    font-size: 0.875rem;
    border: 1px solid var(--border);
    margin: 0 auto;
}

.cntnt td, .cntnt th {
    padding: 10px 12px;
    border: 1px solid var(--border);
    vertical-align: top;
    line-height: 1.5;
    text-align: left;
}

.cntnt td ul, .cntnt td ol, .cntnt td li {
    text-align: left;
}

.cntnt td ul, .cntnt td ol {
    margin: 4px 0;
    padding-left: 20px;
    list-style-position: outside;
}
.cntnt td li { margin: 4px 0; padding: 0 0 0 4px; line-height: 1.5; }

.cntnt td ul, .cntnt td ul.decimal_heading { list-style-type: disc; }
.cntnt td ul ul, .cntnt td ul.list_second_level { list-style-type: circle; }
.cntnt td ul ul ul, .cntnt td ul.list_third_level { list-style-type: square; }

.cntnt td ol { list-style-type: decimal; }
.cntnt td ol.numbers_to_nine, .cntnt td ol.decimal_heading { list-style-type: decimal; }
.cntnt td ol.list_upper_alpha { list-style-type: upper-alpha; }
.cntnt td ol.list_lower_alpha { list-style-type: lower-alpha; }
.cntnt td ol.list_upper_roman { list-style-type: upper-roman; }
.cntnt td ol.list_lower_roman { list-style-type: lower-roman; }

.cntnt td ul.none, .cntnt td ol.none, .cntnt td ol.numbers_no_heading, .cntnt td li.none {
    list-style-type: none !important;
    padding-left: 0 !important;
}

.cntnt td li > ul, .cntnt td li > ol { margin: 2px 0; }

.cntnt td p { margin: 0; line-height: 1.5; }
.cntnt td p.extra_spacing_top { margin-top: 16px; }
.cntnt td p + ul, .cntnt td p + ol { margin-top: 4px; }

.cntnt td strong { font-weight: 600; color: var(--heading); }
.cntnt td em { font-style: italic; color: var(--text-secondary); }
""".trimIndent()

    private fun graphicNavigation(): String = """
/* Graphic Viewer Navigation */
.graphic_lgnd {
    font-size: 0.875rem;
    color: var(--text);
    margin-top: 12px;
    padding: 12px;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 4px;
    line-height: 1.6;
}

.graphic_footnotes {
    font-size: 0.8125rem;
    color: var(--text-secondary);
    margin-top: 14px;
    padding-top: 10px;
    border-top: 1px solid var(--border);
    line-height: 1.5;
}

.graphic_reference {
    font-size: 0.8rem;
    color: var(--text-tertiary);
    margin-top: 10px;
    line-height: 1.5;
}
.graphic_reference ol { margin: 8px 0 0 20px; padding: 0; }
.graphic_reference li { margin: 4px 0; }

.graphic_lgnd, .graphic_footnotes, .graphic_reference, .contractual {
    word-break: break-word;
    overflow-wrap: anywhere;
}

.contractual {
    font-size: 0.78rem;
    color: var(--text-tertiary);
    margin-top: 8px;
    line-height: 1.5;
}

#graphicVersion {
    font-size: 0.75rem;
    color: var(--text-tertiary);
    margin-top: 16px;
    padding-top: 10px;
    border-top: 1px solid var(--border);
}
""".trimIndent()

    // ── Responsive ───────────────────────────────────────────────────

    private fun sharedCompactIndents(): String = """
    .indent1 { padding-left: 16px !important; }
    .indent2 { padding-left: 28px !important; }
    .indent3 { padding-left: 40px !important; }
    .indent4 { padding-left: 52px !important; }
    .indent5 { padding-left: 64px !important; }
    """.trimIndent()

    private fun responsive(): String = """
/* Responsive */
@media (max-width: 480px) {
    .utdArticleSection, #topicContent, #topicContentCalculator {
        padding: 16px 12px 120px;
    }

    h1 { font-size: 1.35rem; }
    h1.topic-title { font-size: 1.5rem; }
    h2.h2 { font-size: 1.15rem; }
    h3.h3 { font-size: 1.02rem; }
    h4.h4 { font-size: 0.92rem; }

    table { font-size: 0.82rem; }
    th, td { padding: 8px 10px; }
    .graphic table, .figure table, .cntnt table { font-size: 0.8rem; }
    .graphic td, .figure td, .cntnt td { padding: 7px 9px; }

    .bulletIndent1 { padding-left: 20px; }
    .bulletIndent2 { padding-left: 36px; }
    .bulletIndent3 { padding-left: 52px; }
    .bulletIndent2 .glyph { left: 16px; }
    .bulletIndent3 .glyph { left: 32px; }
    #reference li { padding-left: 26px; }
${sharedCompactIndents()}

    .utdCallout { padding: 12px 14px; }
    #topicContributors, #topicDisclosures, #disclaimer, #disclaimerContent { padding: 12px 14px; }
    .meta-links-row { font-size: 0.85rem; }

    .grade { font-size: 0.7rem; padding: 1px 6px; }
    .graphic, .graphic_table, .graphic_figure { font-size: 0.75rem; padding: 2px 8px; }

    /* Calculator Compact Layout */
    .medCalcFontTitleBox { font-size: 1.15rem; padding: 10px 0; line-height: 1.35; }
    .medCalcFontIO { font-size: 0.95rem; }
    .medCalcFontFormuli { white-space: pre-wrap; word-break: break-word; overflow-wrap: anywhere; font-size: 0.8rem; }
    .medCalcFormuliBox, .medCalcFormuliBoxWhite, .medCalcFormulaBoxWhite { padding: 10px 12px; }

    #mc3k td, #mc3k th, .tableb1p4c td, .tableb1p4c th { padding: 7px 8px; }
    .tableb1p4c { font-size: 0.8rem; }
    .tableb1p4c .arnw, .tableb1p4c .alnw, .tableb1p4c .acnw { white-space: normal; }

    /* Stack 2- and 3-column calculator form rows while keeping multi-column Likert grids tabular */
    #calc_main table.medCalcFormuliBoxWhite tr:not(:has(> td:nth-child(4))),
    #calc_main table.medCalcFormulaBoxWhite tr:not(:has(> td:nth-child(4))),
    #calc_main table.medCalcFormuliBox tr:not(:has(> td:nth-child(4))) {
        display: flex;
        flex-wrap: wrap;
        align-items: center;
        gap: 6px 8px;
        padding: 10px 0;
        border-bottom: 1px solid var(--border);
    }
    #calc_main table.medCalcFormuliBoxWhite tr:not(:has(> td:nth-child(4))):last-child,
    #calc_main table.medCalcFormulaBoxWhite tr:not(:has(> td:nth-child(4))):last-child,
    #calc_main table.medCalcFormuliBox tr:not(:has(> td:nth-child(4))):last-child {
        border-bottom: none;
    }
    #calc_main table.medCalcFormuliBoxWhite tr:not(:has(> td:nth-child(4))) > td,
    #calc_main table.medCalcFormulaBoxWhite tr:not(:has(> td:nth-child(4))) > td,
    #calc_main table.medCalcFormuliBox tr:not(:has(> td:nth-child(4))) > td {
        border: none !important;
        padding: 0 !important;
        width: auto;
        text-align: left !important;
        white-space: normal !important;
    }
    #calc_main table.medCalcFormuliBoxWhite tr:not(:has(> td:nth-child(4))) > td:first-child,
    #calc_main table.medCalcFormulaBoxWhite tr:not(:has(> td:nth-child(4))) > td:first-child,
    #calc_main table.medCalcFormuliBox tr:not(:has(> td:nth-child(4))) > td:first-child,
    #calc_main table.medCalcFormuliBoxWhite tr:not(:has(> td:nth-child(4))) > td[colspan="2"],
    #calc_main table.medCalcFormulaBoxWhite tr:not(:has(> td:nth-child(4))) > td[colspan="2"],
    #calc_main table.medCalcFormuliBox tr:not(:has(> td:nth-child(4))) > td[colspan="2"] {
        flex: 1 0 100%;
    }
    #calc_main input[type="number"],
    #calc_main input[type="text"] {
        width: auto !important;
        min-width: 96px;
        max-width: 100%;
        font-size: 0.95rem;
    }
    #calc_main .medCalcFontSelect {
        width: auto !important;
        min-width: 96px;
        max-width: 100% !important;
    }

    #calc_notes ul, #calc_refs ol { margin: 8px 0 8px 18px; padding-left: 8px; }
    #calc_buttons input[type="submit"],
    #calc_buttons input[type="button"],
    #calc_buttons input[type="reset"] {
        width: 100%;
        max-width: 280px;
        padding: 10px 16px;
    }
    #printDisclaimer, #disclaimerCalculator { padding: 14px; font-size: 0.8rem; }
}

@media (min-width: 481px) and (max-width: 599px) {
    .utdArticleSection, #topicContent, #topicContentCalculator {
        padding: 24px 20px 120px;
    }
}

@media (min-width: 600px) {
    .utdArticleSection, #topicContent, #topicContentCalculator {
        padding: 32px 40px 120px;
    }
}
""".trimIndent()

    private fun graphicResponsive(bottomInsetDp: Int): String = """
/* Graphic Responsive */
@media (max-width: 480px) {
    .graphic_view { padding: 16px 16px ${16 + bottomInsetDp}px; }
    .cntnt table { font-size: 0.8rem; }
    .cntnt td, .cntnt th { padding: 7px 9px; }
${sharedCompactIndents()}
}
""".trimIndent()

    // ── Print ────────────────────────────────────────────────────────

    private fun printStyles(): String = """
/* Print */
@media print {
    :root {
        --bg: #ffffff !important;
        --surface: #f8f9fa !important;
        --text: #1a1a1a !important;
        --heading: #111111 !important;
        --border: #e0e0e0 !important;
        --primary: #005fb0 !important;
    }

    body { background: white !important; color: black !important; }

    .collapsible-indication-title, .collapsible-title { cursor: default; }
    .collapsible-indication-title::after, .collapsible-title::after { display: none; }

    #calc_buttons { display: none; }

    a[href^="http://"]::after, a[href^="https://"]::after {
        content: " (" attr(href) ")";
        font-size: 0.75em;
        color: #666;
    }
    a[href^="#"]::after { content: ""; }

    .grade { background: #eee; color: black; }
    .graphic, .graphic_table, .graphic_figure { border-color: #ccc; color: black; }

    .block.coi .drugH1, .block.war .drugH1 { break-inside: avoid; }

    .visuallyHidden {
        position: absolute !important;
        width: 1px !important;
        height: 1px !important;
        clip: rect(0,0,0,0) !important;
        clip-path: inset(50%) !important;
    }
}
""".trimIndent()
}
