package com.clinref.app.ui.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CssBuilderTableTest {

    @Test
    fun documentCss_includesSharedTableClasses() {
        val css = CssBuilder(ThemeColors.light()).buildDocumentCss()

        // Alignment
        assertTrue(css.contains(".centered,"), "Document CSS should include centered class")
        assertTrue(css.contains(".align_middle,"), "Document CSS should include align_middle class")

        // Highlighting / Zebra striping
        assertTrue(css.contains(".highlight_lght_gray_text,"), "Document CSS should include highlight_lght_gray_text")
        assertTrue(css.contains(".highlight_gray_text,"), "Document CSS should include highlight_gray_text")

        // Subtitles tier 2 & 3
        assertTrue(css.contains(".subtitle2_single, .subtitle2_single_white {"), "Document CSS should include subtitle2_single")
        assertTrue(css.contains(".subtitle3_left_align,"), "Document CSS should include subtitle3_left_align")
        assertTrue(css.contains(".subtitle1_single_white {"), "Document CSS should include subtitle1_single_white")

        // Hierarchy indents
        assertTrue(css.contains(".indent3 {"), "Document CSS should include indent3")
        assertTrue(css.contains(".sublist2,"), "Document CSS should include sublist2")

        // Alerts & Accents
        assertTrue(css.contains(".red,"), "Document CSS should include red alert class")
        assertTrue(css.contains(".arrow,"), "Document CSS should include arrow class")
        assertTrue(css.contains(".primarybox_left {"), "Document CSS should include primarybox_left")
        assertTrue(css.contains(".primarybox_center {"), "Document CSS should include primarybox_center")
        assertTrue(css.contains(".primarybox_key {"), "Document CSS should include primarybox_key")
        assertTrue(css.contains(".large_checkmark {"), "Document CSS should include large_checkmark")
        assertTrue(css.contains("table.container {"), "Document CSS should include table.container")
        assertTrue(css.contains(".border_left_thick,"), "Document CSS should include border_left_thick")
        assertTrue(css.contains(".border_bottom_white,"), "Document CSS should include border_bottom_white")
    }

    @Test
    fun graphicPopupCss_includesTableRulesAndListFormats() {
        val css = CssBuilder(ThemeColors.dark()).buildGraphicPopupCss()

        // Alignment
        assertTrue(css.contains(".centered,"), "Graphic CSS should include centered class")
        assertTrue(css.contains(".align_top,"), "Graphic CSS should include align_top class")
        assertTrue(css.contains(".cntnt td, .cntnt th {"), "Graphic CSS should include cell left alignment")

        // Highlights
        assertTrue(css.contains(".highlight_lght_gray_text,"), "Graphic CSS should include highlight_lght_gray_text")
        assertTrue(css.contains(".highlight_sub3_gray_text,"), "Graphic CSS should include highlight_sub3_gray_text")
        assertTrue(css.contains(".highlight_red_text,"), "Graphic CSS should include highlight_red_text")
        assertTrue(css.contains(".highlight_yellow_text,"), "Graphic CSS should include highlight_yellow_text")
        assertTrue(css.contains(".highlight_green_text,"), "Graphic CSS should include highlight_green_text")

        // Subtitles
        assertTrue(css.contains(".subtitle3_left_align,"), "Graphic CSS should include subtitle3_left_align")
        assertTrue(css.contains(".subtitle2_single, .subtitle2_single_white {"), "Graphic CSS should include subtitle2_single")

        // List formats in table cells
        assertTrue(css.contains("ol.numbers_to_nine,"), "Graphic CSS should include numbers_to_nine list format")
        assertTrue(css.contains("ol.list_upper_alpha {"), "Graphic CSS should include list_upper_alpha format")
        assertTrue(css.contains("ol.list_lower_alpha {"), "Graphic CSS should include list_lower_alpha format")
        assertTrue(css.contains("ol.list_upper_roman {"), "Graphic CSS should include list_upper_roman format")
        assertTrue(css.contains("ul.decimal_heading {"), "Graphic CSS should include ul.decimal_heading bullet format")
        assertTrue(css.contains("ul.list_second_level {"), "Graphic CSS should include list_second_level circle format")
        assertTrue(css.contains("li.none {"), "Graphic CSS should include li.none unstyled format")

        // Red alert
        assertTrue(css.contains(".red,"), "Graphic CSS should include red alert")

        // Sheet surface alignment
        assertTrue(css.contains("--surface-container-low:"), "Graphic CSS should declare --surface-container-low")
        assertTrue(css.contains("body { background: var(--surface-container-low); }"), "Graphic popup body should assimilate to sheet surfaceContainerLow")
    }

    @Test
    fun css_includesDarkModeContrastAndResponsiveFixes() {
        val lightCss = CssBuilder(ThemeColors.light()).buildDocumentCss()
        val darkCss = CssBuilder(ThemeColors.dark()).buildDocumentCss()

        assertTrue(lightCss.contains("color-scheme: light;"), "Light CSS should set color-scheme: light")
        assertTrue(darkCss.contains("color-scheme: dark;"), "Dark CSS should set color-scheme: dark")
        assertTrue(darkCss.contains("--clinical-green:"), "CSS should declare --clinical-green")
        assertTrue(darkCss.contains("--on-caution: #000000;"), "CSS should declare --on-caution")
        assertTrue(darkCss.contains("[id] { scroll-margin-top: 24px; }"), "CSS should include scroll margin for anchors")
        assertTrue(darkCss.contains("ul, ol { padding-left: 24px;"), "CSS should preserve list indentation")
        assertTrue(darkCss.contains("img { max-width: 100%;"), "CSS should constrain images to 100% max width")
        assertTrue(darkCss.contains("min-width: 481px) and (max-width: 599px)"), "CSS should use non-overlapping 481-599px media query")
        assertTrue(darkCss.contains("a[href^=\"http://\"]::after"), "Print CSS should only append URL for external links")
    }

    @Test
    fun graphicPopupCss_appliesBottomInsetToGraphicViewPadding() {
        val css = CssBuilder(ThemeColors.light()).buildGraphicPopupCss(bottomInsetDp = 48)

        assertTrue(css.contains("padding: 24px 24px 72px;"), "Graphic layout should include bottom inset")
        assertTrue(css.contains("padding: 16px 16px 64px;"), "Compact graphic responsive rule should include bottom inset")
    }

    @Test
    fun css_wrapsLongUrlsAndPreventsHorizontalViewportExpansion() {
        val docCss = CssBuilder(ThemeColors.light()).buildDocumentCss()
        val graphicCss = CssBuilder(ThemeColors.dark()).buildGraphicPopupCss()

        assertTrue(docCss.contains("overflow-x: clip;"), "Document body should clip root horizontal overflow")
        assertTrue(docCss.contains("overflow-wrap: anywhere;"), "Document CSS should wrap long unbroken URLs")
        assertTrue(docCss.contains(".reference {"), "Document CSS should wrap drug monograph .reference blocks")
        assertTrue(docCss.contains("#reference li {"), "Document CSS should wrap #reference list items")
        assertTrue(docCss.contains("#topicText p {"), "Document CSS should wrap paragraph text/URLs")
        assertTrue(docCss.contains(".drugH1Div p, .drugH1Div li {"), "Document CSS should wrap drug monograph blocks")

        assertTrue(graphicCss.contains("overflow-x: clip;"), "Graphic body should clip root horizontal overflow")
        assertTrue(graphicCss.contains("overflow-wrap: anywhere;"), "Graphic CSS should wrap long unbroken URLs")
        assertTrue(graphicCss.contains(".graphic_lgnd, .graphic_footnotes, .graphic_reference, .contractual {"), "Graphic CSS should wrap legend/footnote/reference/contractual URLs")
        assertTrue(graphicCss.contains(".breakAll {"), "Graphic CSS should include .breakAll rule")
    }

    @Test
    fun calculatorCss_supportsCompactScreensAndDatabaseClasses() {
        val css = CssBuilder(ThemeColors.light()).buildDocumentCss()

        // Database alignment & utility classes
        assertTrue(css.contains(".ar, .ar42 {"), "Calculator CSS should define .ar and .ar42")
        assertTrue(css.contains(".alnw, .alnw5, .alnwm {"), "Calculator CSS should define .alnw5 and .alnw")
        assertTrue(css.contains(".tableb1p4c {"), "Calculator CSS should style .tableb1p4c interpretation tables")
        assertTrue(css.contains(".medCalcFontOneClick,"), "Calculator CSS should style clickable radio labels")

        // Compact (< 480px) rules
        assertTrue(css.contains("tr:not(:has(> td:nth-child(4)))"), "Compact CSS should stack 2/3-col form rows without breaking 8-col Likert grids")
        assertTrue(css.contains(".medCalcFontFormuli { white-space: pre-wrap;"), "Compact CSS should wrap calculator equations")
        assertTrue(css.contains("#calc_main .medCalcFontSelect {"), "Compact CSS should override inline select widths inside #calc_main")
        assertTrue(css.contains("#mc3k td, #mc3k th, .tableb1p4c td, .tableb1p4c th {"), "Compact CSS should tighten calculator table cell padding")
    }

    @Test
    fun css_coversDatabaseClassesAndDarkModeInlineContrast() {
        val lightDoc = CssBuilder(ThemeColors.light()).buildDocumentCss()
        val darkDoc = CssBuilder(ThemeColors.dark()).buildDocumentCss()
        val darkGraphic = CssBuilder(ThemeColors.dark()).buildGraphicPopupCss()

        // Newly covered database classes
        for (selector in listOf(
            ".nounderline,", ".headingEndMark {", ".drugCopyWithLogoWeb {",
            ".drugBrandNames .countryCode {", ".border_right_white,",
            ".align_right,", ".orange,", ".highlight_darkorange_text,",
            ".subtitle3_left_white,", ".sublist_other_centered, .sublist_other_start_centered {", ".heading {"
        )) {
            assertTrue(lightDoc.contains(selector), "Document CSS should cover $selector")
        }
        assertTrue(darkGraphic.contains(".contractual {"), "Graphic CSS should style .contractual")
        assertTrue(darkGraphic.contains(".border_right_white,"), "Graphic CSS should style .border_right_white")

        // Dark-mode inline style guards (must NOT appear in light mode, except universal green link contrast)
        assertFalse(lightDoc.contains("""[style*="color: black" i]"""), "Light CSS should not override black inline text")
        assertTrue(darkDoc.contains("""[style*="color: black" i]"""), "Dark CSS should override black inline text")
        assertTrue(darkGraphic.contains("""td[style*="background-color" i]"""), "Dark graphic CSS should override inline td backgrounds")
        assertFalse(darkGraphic.contains("""span[style*="background-color" i]"""), "Dark graphic CSS must preserve span legend swatches")
    }

    @Test
    fun drugMonographCss_stylesClinicalRiskTiersWithAccessibleTokens() {
        val lightDoc = CssBuilder(ThemeColors.light()).buildDocumentCss()
        val darkDoc = CssBuilder(ThemeColors.dark()).buildDocumentCss()

        // Accessible derived tokens (avoids dark onPrimary-on-danger and light caution-on-surface contrast issues)
        assertTrue(lightDoc.contains("--caution-text: #9a4006;"), "Light caution text should be darkened for AA contrast")
        assertTrue(darkDoc.contains("--danger-text: #fda4af;"), "Dark danger text should use high-contrast rose")
        assertTrue(darkDoc.contains("--on-danger: #1a0009;"), "Dark COI/boxed badge text should not use --on-primary")
        assertTrue(lightDoc.contains("--on-danger: #ffffff;"), "Light COI/boxed badge text should be white")
        assertTrue(lightDoc.contains("--grade-text: #6d28d9;"), "Light grade text should be declared")
        assertTrue(darkDoc.contains("--grade-text: #c4b5fd;"), "Dark grade text should be declared")

        // Tier 0: Framed critical alerts
        assertTrue(lightDoc.contains(".block.black-box-warn,"), "Should frame US Boxed Warning")
        assertTrue(lightDoc.contains(".ord-stmt.war-os {"), "Should frame patient Warning blocks")
        assertTrue(lightDoc.contains(".block.coi .drugH1 {"), "Should style Contraindications")

        // Tier 1: Warnings & safety precautions
        for (selector in listOf(
            ".block.war .drugH1,",
            ".block.add-pediatric-warn-info .drugH1,",
            ".block.spa .drugH1,",
            ".block.mst .drugH1,",
            ".block.hazard .drugH1,",
            ".block.ves .drugH1,",
            ".ord-stmt.yyh-os .drugH1 {",
            ".block.arsc .drugH1,",
            ".ord-stmt.coi-os .drugH1 {",
            ".block.hazard .drugH1::before {",
            ".collapsible-date {"
        )) {
            assertTrue(lightDoc.contains(selector), "Document CSS should style $selector")
        }
        // Vesicant/Extravasation includes irritant/non-vesicant entries, so must not emit a hardcoded VESICANT badge
        assertFalse(lightDoc.contains(".block.ves .drugH1::before"), "Should not stamp VESICANT badge on irritant entries")

        // Tier 2: Regulatory & off-label
        for (selector in listOf(".block.accres .drugH1,", ".block.csi .drugH1,", ".block.off-label .drugH1 {")) {
            assertTrue(lightDoc.contains(selector), "Document CSS should style $selector")
        }

        // Tier 4: Muted metadata without accidentally muting Pharmacologic Category (.thclist/.htclist)
        for (selector in listOf(
            ".block.fee .drugH1,",
            ".block.geq .drugH1,",
            ".block.meg .drugH1,",
            ".ord-stmt.dis-os .drugH1,",
            ".list.ubnlist .drugH1,",
            ".list.canbnlist .drugH1,",
            ".list.fbnlist .drugH1,",
            ".list.synlist .drugH1 {"
        )) {
            assertTrue(lightDoc.contains(selector), "Document CSS should mute $selector")
        }
        assertFalse(lightDoc.contains(".drugBrandNames .drugH1"), "Must not mute Pharmacologic Category via shared .drugBrandNames")
    }

    @Test
    fun drugMonographCss_separatesStaticCardsFromJsGatedAccordions() {
        val css = CssBuilder(ThemeColors.light()).buildDocumentCss()

        // Static cards must not show fake chevrons or pointer/non-selectable headers
        assertTrue(css.contains(".collapsible, .collapsible-renal-dosing {"), "Should style static cards including renal dosing")
        assertTrue(css.contains(".collapsible-title, .collapsible-renal-dosing-title {"), "Should style static card titles")
        assertFalse(css.contains(".collapsible-title::after"), "Static .collapsible cards must not render dead chevrons")
        assertFalse(css.contains(".collapsible.open"), "Static .collapsible cards must not reference unused .open class")

        // Interactive accordions are JS-gated so Desktop (no JS) and print stay visible with no dead chrome
        assertTrue(css.contains(".clinref-js .collapsible-indication-title {"), "Interactive cursor/selection must be JS-gated")
        assertTrue(css.contains(".clinref-js .brand-names-accordion:not(.open) .collapsible-indication-wrap-frame"), "Brand names must collapse immediately under JS")
        assertTrue(css.contains(".accordion-count {"), "Should style country count label")
        assertTrue(css.contains(".ibn-search { display: none; }"), "Should hide empty brand-name search placeholder")
        assertTrue(css.contains(".collapsible-indication-wrap-frame { display: block !important; }"), "Print CSS must keep accordions expanded")
    }

    @Test
    fun graphicPopupCss_alignsProseLeftRestoresMetaListsAndCoversDbAlignmentClasses() {
        val css = CssBuilder(ThemeColors.light()).buildGraphicPopupCss()

        // .figure must not center-align legends, footnotes, references, contractual, or version text
        assertTrue(css.contains(".figure { margin: 0; text-align: left;"), ".figure should default to left text alignment")
        assertTrue(css.contains(".ttl {"), "Should style graphic title")
        assertFalse(css.substringAfter(".ttl {").substringBefore("}").contains("text-align: center"), "Graphic title should align left with meta blocks")
        assertTrue(css.contains(".graphic_lgnd ul, .graphic_lgnd ol,"), "Should restore list padding/margin zeroed by graphicReset")
        assertTrue(css.contains(".graphic_lgnd p + p, .graphic_footnotes p + p,"), "Should restore vertical spacing between paragraphs in meta blocks")
        assertTrue(css.contains(".cntnt td[align=\"right\"], .cntnt th[align=\"right\"]"), "Should preserve HTML align=right attributes")
        assertTrue(css.contains("font-variant-numeric: tabular-nums;"), "Numeric aligned cells should use tabular-nums")

        for (selector in listOf(
            ".subtitle1_white {",
            ".subtitle2_white {",
            ".subtitle2_left_white, .subtitle2_left_left {",
            ".subtitle2_single, .subtitle2_single_white {",
            ".subtitle3_white { text-align: center; }",
            ".subtitle4, .subtitle4_left, .subtitle4_single {",
            ".sublist_other_start, .sublist_other, .sublist_other_centered, .sublist_other_start_centered {",
            ".extra_spacing_bottom { margin-bottom: 12px; }",
            ".indent1, .sublist1, .sublist1_start { padding-left: 16px !important; }"
        )) {
            assertTrue(css.contains(selector), "Graphic CSS should include $selector")
        }
    }

    @Test
    fun graphicPopupCss_fixesHeaderStrongContrastTypographyInlineGuardsAndDbHighlights() {
        val light = CssBuilder(ThemeColors.light()).buildGraphicPopupCss()
        val dark = CssBuilder(ThemeColors.dark()).buildGraphicPopupCss()

        // Strong/em inside colored headers and highlights must inherit foreground color
        assertTrue(light.contains(".cntnt td strong { font-weight: 600; color: inherit; }"))
        assertTrue(light.contains(".cntnt td em { font-style: italic; color: inherit; }"))

        // Typography guards missing from popup CSS
        assertTrue(light.contains("sup, sub { font-size: 0.7em; line-height: 0;"))
        assertTrue(light.contains("hr { border: none; border-top: 1px solid var(--border);"))
        assertTrue(light.contains("-webkit-overflow-scrolling: touch;"))

        // Dark-mode inline & legacy <font> guards (must stay dark-only for black/red/navy/orange)
        assertFalse(light.contains("""font[color="black" i]"""))
        assertTrue(dark.contains("""font[color="black" i]"""))
        assertTrue(dark.contains("""[style*="color: darkred" i]"""))
        assertTrue(dark.contains("""[style*="color: #1f497d" i]"""))
        assertTrue(dark.contains("""span[style*="background-color: black" i]"""))

        // Additional DB highlight, hierarchy, and table classes
        for (selector in listOf(
            ".highlight_blueHL_text,",
            ".highlight_darkblue_text,",
            ".highlight_purple_text,",
            ".highlight_darkpurple_text,",
            ".highlight_lght_green_tint_text,",
            ".highlight_seagreen_text,",
            ".highlight_peach_text,",
            "span.highlight {",
            "table.zebra_stripes tbody tr:nth-child(even) td {",
            ".topBorder_single,",
            "td.space {",
            ".sublist3_start {",
            ".sublist4_start {",
            ".sublist5_start {",
            ".small {",
            ".white, .heading.white { color: inherit !important; }",
            "span.primarybox_left {"
        )) {
            assertTrue(light.contains(selector), "Graphic CSS should include $selector")
        }
    }

    @Test
    fun medicalTopicCss_fixesGradeContrastCalloutsFormulasCalculatorsAndTypography() {
        val light = CssBuilder(ThemeColors.light()).buildDocumentCss()
        val dark = CssBuilder(ThemeColors.dark()).buildDocumentCss()

        // GRADE pill uses dedicated high-contrast --on-grade (fixes dark #0d47a1 on #a78bfa)
        assertTrue(light.contains("--on-grade: #ffffff;"), "Light --on-grade should be white")
        assertTrue(dark.contains("--on-grade: #120a24;"), "Dark --on-grade should be deep violet-black")
        assertTrue(dark.substringAfter(".grade {").substringBefore("}").contains("color: var(--on-grade);"))

        // PCU callout badge harmonizes with amber left bar
        val pcuBadge = light.substringAfter(".utdPCU .calloutBadge {").substringBefore("}")
        assertTrue(pcuBadge.contains("--caution-bg") && pcuBadge.contains("--caution-text"))

        // Inline equations, calculator chips, pathway notes, empty paragraphs, and sup/sub line-height
        assertTrue(light.contains(".formulaContainer {"), "Should style medical topic equations")
        assertTrue(light.contains(".formula {"), "Should style equation text")
        assertTrue(light.contains(".calc, .calc_professional {"), "Should style inline calculator chips")
        assertTrue(light.contains(".utd-adt-cnt, .utd-adt-pathwys {"), "Should style pathway cross-references")
        assertTrue(light.contains("#topicText p:empty { display: none; }"), "Should collapse empty paragraph artifacts")
        assertTrue(light.contains("sup, sub { font-size: 0.7em; line-height: 0;"), "Should prevent sup/sub from stretching line height")
    }

    @Test
    fun headingsCss_maintainsReadableHierarchyAboveBodyCopyAndCleanReferencesRule() {
        val css = CssBuilder(ThemeColors.light()).buildDocumentCss()

        // Section h1 uses positive tracking for ALL-CAPS and lighter 2px rule; topic-title uses high-contrast --heading
        val h1Block = css.substringAfter("\nh1 {").substringBefore("}")
        assertTrue(h1Block.contains("border-bottom: 2px solid var(--primary);"))
        assertTrue(h1Block.contains("letter-spacing: 0.04em;"))
        assertTrue(h1Block.contains("text-wrap: balance;"))

        val titleBlock = css.substringAfter("h1.topic-title {").substringBefore("}")
        assertTrue(titleBlock.contains("color: var(--heading);"))
        assertTrue(titleBlock.contains("border-bottom-width: 3px;"))
        assertTrue(titleBlock.contains("font-size: 1.75rem;"))

        // H2 stays calm without a heavy gray slab or competing primary bar
        val h2Block = css.substringAfter("h2.h2 {").substringBefore("}")
        assertTrue(h2Block.contains("background: transparent;"))
        assertTrue(h2Block.contains("border-left: 3px solid var(--border-emphasis);"))

        // H3 keeps a clear step above H4 on mobile; H4 stays full heading color and never shrinks below 1rem
        assertTrue(css.contains("h3.h3 { font-size: 1.05rem; }"))
        val h4Block = css.substringAfter("h4.h4 {").substringBefore("}")
        assertTrue(h4Block.contains("color: var(--heading);"))
        assertTrue(css.contains("h4.h4 { font-size: 1rem; }"))

        // H5 uses uppercase eyebrow styling and H6 uses italic secondary styling (never weak tertiary)
        assertTrue(css.substringAfter("h5.h5 {").substringBefore("}").contains("text-transform: uppercase;"))
        assertTrue(css.substringAfter("h6.h6 {").substringBefore("}").contains("font-style: italic;"))

        // Consecutive heading tightening, hyphenation suppression, print pagination, and single subtle border on #references h1
        assertTrue(css.contains("h1, h2, h3, h4, h5, h6 { hyphens: none; }"))
        assertTrue(css.contains("h1, h2, h3, h4, h5, h6, .drugH1, .ttl { break-inside: avoid; break-after: avoid; }"))
        assertTrue(css.contains("h1 + h2.h2 { margin-top: 14px; }"))
        val refH1 = css.substringAfter("#references h1 {").substringBefore("}")
        assertTrue(refH1.contains("border-bottom: 1px solid var(--border);"))
    }

    @Test
    fun graphicHeadingsCss_polishesTitleVerticallyCentersSubtitle1AndSeparatesTiers() {
        val css = CssBuilder(ThemeColors.light()).buildGraphicPopupCss()

        val ttlBlock = css.substringAfter(".ttl {").substringBefore("}")
        assertTrue(ttlBlock.contains("font-size: 1.2rem;"))
        assertTrue(ttlBlock.contains("font-weight: 700;"))
        assertTrue(ttlBlock.contains("hyphens: none;"))
        assertTrue(ttlBlock.contains("text-wrap: balance;"))

        // Higher specificity ensures .subtitle1 rowspan headers stay centered over .cntnt td { vertical-align: top }
        assertTrue(css.contains(".cntnt td[class*=\"subtitle1\"], .cntnt th[class*=\"subtitle1\"] { vertical-align: middle; }"))

        // Tier separation: subtitle2 keeps surface fill, subtitle3 becomes transparent with top emphasis hairline
        val sub2 = css.substringAfter(".subtitle2, .subtitle2_left {").substringBefore("}")
        assertTrue(sub2.contains("background: var(--surface) !important;"))
        assertTrue(sub2.contains("font-weight: 600;"))
        assertTrue(sub2.contains("font-size: 0.85rem;"))
        assertTrue(css.substringAfter(".figure img, .cntnt img {").substringBefore("}").contains("color: #1a1a1a;"))
        val sub3 = css.substringAfter(".subtitle3_single_white {").substringBefore("}")
        assertTrue(sub3.contains("background: transparent !important;"))
        assertTrue(sub3.contains("border-top: 1px solid var(--border-emphasis);"))
    }

    @Test
    fun css_hasBalancedBracesAndDefinedCustomProperties() {
        for (css in listOf(
            CssBuilder(ThemeColors.light()).buildDocumentCss(),
            CssBuilder(ThemeColors.dark()).buildDocumentCss(),
            CssBuilder(ThemeColors.light()).buildGraphicPopupCss(),
            CssBuilder(ThemeColors.dark()).buildGraphicPopupCss(bottomInsetDp = 32)
        )) {
            assertEquals(css.count { it == '{' }, css.count { it == '}' }, "Braces must be balanced")

            val declaredVars = Regex("""(--[a-z0-9-]+)\s*:""").findAll(css).map { it.groupValues[1] }.toSet()
            val referencedVars = Regex("""var\(\s*(--[a-z0-9-]+)""").findAll(css).map { it.groupValues[1] }.toSet()
            val missingVars = referencedVars - declaredVars
            assertTrue(missingVars.isEmpty(), "All referenced CSS variables must be declared, missing: $missingVars")
        }
    }
}
