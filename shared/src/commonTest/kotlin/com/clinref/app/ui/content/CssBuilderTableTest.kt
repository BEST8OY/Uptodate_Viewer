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
        assertTrue(css.contains(".subtitle2_single {"), "Document CSS should include subtitle2_single")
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
        assertTrue(css.contains(".subtitle2_single {"), "Graphic CSS should include subtitle2_single")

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
            ".subtitle3_left_white,", ".sublist_other_centered {", ".heading {"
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
