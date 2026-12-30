package com.clinref.app.ui.chat.components

import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection

/**
 * Pure Kotlin Multiplatform BiDi/RTL detection utilities.
 *
 * Why explicit [TextDirection.Rtl] instead of Compose's [TextDirection.Content] / [TextDirection.ContentOrRtl]?
 * Per AndroidX (`ParagraphStyle.kt`, `TextStyle.kt`, `ParagraphIntrinsics.android.kt`) and AOSP
 * (`TextDirectionHeuristics.FirstStrong`), `ContentOrRtl` resolves using ONLY the FIRST strong
 * directional character (outside U+2066..U+2069 isolates). In bilingual clinical prose such as
 * `**Apixaban** باید مصرف شود.` or `AChR-Ab منفی بود` or `28 mg در روز`, the first strong char is
 * Latin (`A` / `m`), so `FirstStrong` chooses LTR and reverses the sentence. Setting explicit
 * [TextDirection.Rtl] for predominantly-RTL blocks keeps Latin drug names intact inside an RTL
 * paragraph while `TextAlign.Start` (`ALIGN_NORMAL` in AOSP `Layout.java`) right-aligns them.
 */
internal const val DEFAULT_RTL_RATIO_NUMERATOR = 1
internal const val DEFAULT_RTL_RATIO_DENOMINATOR = 4 // >= 25% strong RTL characters

// Lower threshold for a child block inside an already-RTL document so drug-heavy bullets like
// "**Polyethylene glycol (PEG 3350)**: خط اول" still stay RTL while pure-English quotes (0% RTL)
// stay LTR.
internal const val RTL_CHILD_RATIO_NUMERATOR = 3
internal const val RTL_CHILD_RATIO_DENOMINATOR = 20 // >= 15% strong RTL characters

/**
 * Detects the dominant strong script direction of [text] (or slice `[startIndex, endIndex)`).
 *
 * Returns `null` when no strong directional characters are present (digits, punctuation, symbols,
 * whitespace, ZWNJ/ZWJ, emojis), so callers can fall back to the ambient [LayoutDirection].
 */
internal fun detectStrongTextDirection(
    text: CharSequence,
    startIndex: Int = 0,
    endIndex: Int = text.length,
    skipMarkdownNoise: Boolean = false,
    rtlNumerator: Int = DEFAULT_RTL_RATIO_NUMERATOR,
    rtlDenominator: Int = DEFAULT_RTL_RATIO_DENOMINATOR
): LayoutDirection? {
    val start = startIndex.coerceIn(0, text.length)
    val end = endIndex.coerceIn(start, text.length)
    if (start >= end) return null

    var rtlCount = 0
    var ltrCount = 0

    var i = start
    var atLineStart = true
    var activeFenceChar = '\u0000'
    var activeFenceLen = 0

    while (i < end) {
        val c = text[i]

        if (skipMarkdownNoise) {
            if (atLineStart) {
                var ws = i
                var spaces = 0
                while (ws < end && text[ws] == ' ' && spaces < 4) {
                    ws++
                    spaces++
                }
                if (spaces <= 3 && ws < end && (text[ws] == '`' || text[ws] == '~')) {
                    val fenceChar = text[ws]
                    var runEnd = ws
                    while (runEnd < end && text[runEnd] == fenceChar) runEnd++
                    val runLen = runEnd - ws
                    if (runLen >= 3) {
                        if (activeFenceChar == '\u0000') {
                            activeFenceChar = fenceChar
                            activeFenceLen = runLen
                        } else if (fenceChar == activeFenceChar && runLen >= activeFenceLen) {
                            activeFenceChar = '\u0000'
                            activeFenceLen = 0
                        }
                        i = skipToNextLine(text, runEnd, end)
                        atLineStart = true
                        continue
                    }
                }
                if (activeFenceChar != '\u0000') {
                    i = skipToNextLine(text, i, end)
                    atLineStart = true
                    continue
                }
                atLineStart = false
            }

            if (c == '\n') {
                atLineStart = true
                i++
                continue
            }

            // Skip inline code spans only when a matching closing backtick run exists before a blank line.
            if (c == '`') {
                var runEnd = i
                while (runEnd < end && text[runEnd] == '`') runEnd++
                val tickLen = runEnd - i
                val closeEnd = findInlineCodeClose(text, runEnd, end, tickLen)
                if (closeEnd >= 0) {
                    i = closeEnd
                    continue
                }
                i = runEnd
                continue
            }

            // Skip Markdown link URL target: `](https://...)`
            if (c == ']' && i + 1 < end && text[i + 1] == '(') {
                val closeParen = findLinkTargetClose(text, i + 2, end)
                if (closeParen >= 0) {
                    i = closeParen + 1
                    continue
                }
            }

            // Skip bare http:// / https:// URLs.
            if ((c == 'h' || c == 'H') && isHttpUrlStart(text, i, end)) {
                i = skipUrl(text, i, end)
                continue
            }
        }

        val cp = codePointAt(text, i, end)
        val charCount = if (cp > 0xFFFF) 2 else 1
        when (strongDirectionOfCodePoint(cp)) {
            DIR_RTL -> rtlCount++
            DIR_LTR -> ltrCount++
        }
        i += charCount
    }

    val total = rtlCount + ltrCount
    if (total == 0) return null

    return if (rtlCount.toLong() * rtlDenominator >= total.toLong() * rtlNumerator) {
        LayoutDirection.Rtl
    } else {
        LayoutDirection.Ltr
    }
}

/**
 * Resolves document-level layout direction for Markdown content, ignoring fenced code blocks,
 * inline code spans, and link URLs so technical/URL tokens do not bias prose direction.
 */
internal fun detectMarkdownDirection(content: CharSequence): LayoutDirection? =
    detectStrongTextDirection(
        text = content,
        skipMarkdownNoise = true
    )

/**
 * Resolves paragraph/heading [TextDirection] for a Markdown block node.
 *
 * Inside an RTL document, uses a lower RTL ratio ([RTL_CHILD_RATIO_NUMERATOR]/[RTL_CHILD_RATIO_DENOMINATOR])
 * so Latin-heavy drug bullets stay RTL while pure-English quoted paragraphs (0% RTL) remain LTR.
 */
internal fun resolveMarkdownBlockTextDirection(
    content: CharSequence,
    startIndex: Int,
    endIndex: Int,
    parentIsRtl: Boolean
): TextDirection {
    val detected = if (parentIsRtl) {
        detectStrongTextDirection(
            text = content,
            startIndex = startIndex,
            endIndex = endIndex,
            skipMarkdownNoise = true,
            rtlNumerator = RTL_CHILD_RATIO_NUMERATOR,
            rtlDenominator = RTL_CHILD_RATIO_DENOMINATOR
        )
    } else {
        detectStrongTextDirection(
            text = content,
            startIndex = startIndex,
            endIndex = endIndex,
            skipMarkdownNoise = true
        )
    }
    return detected.toComposeTextDirection()
}

/**
 * Maps a detected [LayoutDirection] to Compose [TextDirection].
 * `null` (no strong directional characters) falls back to [TextDirection.Content] so Compose
 * follows the ambient [LayoutDirection].
 */
internal fun LayoutDirection?.toComposeTextDirection(): TextDirection = when (this) {
    LayoutDirection.Rtl -> TextDirection.Rtl
    LayoutDirection.Ltr -> TextDirection.Ltr
    null -> TextDirection.Content
}

private const val DIR_NEUTRAL = 0
private const val DIR_LTR = 1
private const val DIR_RTL = 2

private fun codePointAt(text: CharSequence, index: Int, end: Int): Int {
    val hi = text[index]
    if (hi.isHighSurrogate() && index + 1 < end) {
        val lo = text[index + 1]
        if (lo.isLowSurrogate()) {
            return 0x10000 + ((hi.code - 0xD800) shl 10) + (lo.code - 0xDC00)
        }
    }
    return hi.code
}

/**
 * Classifies strong RTL/LTR letter code points.
 *
 * Excludes digits (ASCII, Arabic-Indic `U+0660..U+0669`, Extended Arabic-Indic/Persian
 * `U+06F0..U+06F9`), combining marks/diacritics, punctuation (`،`, `؛`, `؟`, etc.), ZWNJ (`U+200C`),
 * ZWJ (`U+200D`), math/clinical symbols, and emojis.
 */
private fun strongDirectionOfCodePoint(cp: Int): Int = when {
    // Strong RTL letter blocks (Hebrew, Arabic/Persian/Urdu, Syriac, Thaana, NKo, Arabic Ext,
    // Presentation Forms, and supplementary RTL scripts aligned with AOSP TextDirectionHeuristics).
    cp in 0x05D0..0x05EA ||
        cp in 0x05EF..0x05F4 ||
        cp in 0x0620..0x064A ||
        cp in 0x066E..0x066F ||
        cp in 0x0671..0x06D5 ||
        cp in 0x06E5..0x06E6 ||
        cp in 0x06EE..0x06EF ||
        cp in 0x06FA..0x06FF ||
        cp in 0x0700..0x074F ||
        cp in 0x0750..0x077F ||
        cp in 0x0780..0x07B1 ||
        cp in 0x07C0..0x07EA ||
        cp in 0x0800..0x08FF ||
        cp in 0xFB1D..0xFB4F ||
        cp in 0xFB50..0xFD3D ||
        cp in 0xFD50..0xFDFF ||
        cp in 0xFE70..0xFEFC ||
        cp in 0x10800..0x10FFF ||
        cp in 0x1E800..0x1EFFF -> DIR_RTL

    // Strong LTR letter blocks (ASCII Latin, Latin-1/Extended/IPA, Greek, Cyrillic, Armenian,
    // Georgian, Indic/Thai/Lao, Hangul, Hiragana/Katakana, CJK).
    cp in 'A'.code..'Z'.code ||
        cp in 'a'.code..'z'.code ||
        cp in 0x00C0..0x00D6 ||
        cp in 0x00D8..0x00F6 ||
        cp in 0x00F8..0x02AF ||
        cp in 0x0370..0x052F ||
        cp in 0x0531..0x0588 ||
        cp in 0x0900..0x0DFF ||
        cp in 0x0E01..0x0EFF ||
        cp in 0x10A0..0x10FF ||
        cp in 0x1100..0x11FF ||
        cp in 0x3040..0x30FF ||
        cp in 0x3400..0x4DBF ||
        cp in 0x4E00..0x9FFF ||
        cp in 0xAC00..0xD7AF -> DIR_LTR

    else -> DIR_NEUTRAL
}

private fun skipToNextLine(text: CharSequence, from: Int, end: Int): Int {
    var i = from
    while (i < end && text[i] != '\n') i++
    return if (i < end) i + 1 else end
}

private fun findInlineCodeClose(text: CharSequence, from: Int, end: Int, tickLen: Int): Int {
    var i = from
    var prevWasNewline = false
    while (i < end) {
        val c = text[i]
        if (c == '\n') {
            if (prevWasNewline) return -1
            prevWasNewline = true
            i++
            continue
        }
        if (c != ' ' && c != '\t' && c != '\r') prevWasNewline = false
        if (c == '`') {
            var runEnd = i
            while (runEnd < end && text[runEnd] == '`') runEnd++
            if (runEnd - i == tickLen) return runEnd
            i = runEnd
            continue
        }
        i++
    }
    return -1
}

private fun findLinkTargetClose(text: CharSequence, from: Int, end: Int): Int {
    var i = from
    var depth = 1
    while (i < end) {
        when (text[i]) {
            '\n' -> return -1
            '(' -> depth++
            ')' -> {
                depth--
                if (depth == 0) return i
            }
        }
        i++
    }
    return -1
}

private fun isHttpUrlStart(text: CharSequence, index: Int, end: Int): Boolean {
    if (index + 7 > end) return false
    val matchesHttp = text.regionMatches(index, "http://", 0, 7, ignoreCase = true)
    if (matchesHttp) return true
    return index + 8 <= end && text.regionMatches(index, "https://", 0, 8, ignoreCase = true)
}

private fun skipUrl(text: CharSequence, from: Int, end: Int): Int {
    var i = from
    while (i < end) {
        val c = text[i]
        if (c.isWhitespace() || c == ')' || c == ']' || c == '>' || c == '"' || c == '\'') break
        i++
    }
    return i
}
