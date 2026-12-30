package com.clinref.app.ui.chat.components

import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BidiTextUtilsTest {

    @Test
    fun pureEnglishReturnsLtr() {
        assertEquals(
            LayoutDirection.Ltr,
            detectStrongTextDirection("Apixaban 5 mg PO twice daily for nonvalvular atrial fibrillation.")
        )
    }

    @Test
    fun purePersianArabicHebrewReturnRtl() {
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("درمان خط اول یبوست در بارداری فیبر محلول مانند پسیلیوم است.")
        )
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("يجب تعديل جرعة أبيكسابان في القصور الكلوي.")
        )
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("הטיפול הראשוני בעצירות בהריון הוא סיבים תזונתיים.")
        )
    }

    @Test
    fun persianStartingWithEnglishDrugNameOrUnitReturnsRtl() {
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("**Apixaban** باید مصرف شود.")
        )
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("AChR-Ab منفی بود.")
        )
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("28 mg در روز")
        )
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("Apixaban 5 mg BID، Rivaroxaban 20 mg روزانه، Dabigatran 150 mg دو بار در روز")
        )
    }

    @Test
    fun neutralAndNumericOnlyTextReturnsNull() {
        assertNull(detectStrongTextDirection(""))
        assertNull(detectStrongTextDirection("   "))
        assertNull(detectStrongTextDirection("123 / 456 (2.5–5.0) — • % ≥ ≤"))
        assertNull(detectStrongTextDirection("\u200C\u200D۰۱۲۳۴۵۶۷۸۹")) // ZWNJ, ZWJ, Persian digits
        assertNull(detectStrongTextDirection("، ؛ ؟")) // Arabic punctuation
        assertEquals(TextDirection.Content, (null as LayoutDirection?).toComposeTextDirection())
    }

    @Test
    fun englishSentenceWithSinglePersianWordRemainsLtr() {
        assertEquals(
            LayoutDirection.Ltr,
            detectStrongTextDirection("Translate 'سردرد' to medical English.")
        )
        assertEquals(
            LayoutDirection.Ltr,
            detectMarkdownDirection(
                "The patient reported 'درد شکم' (abdominal pain) lasting 3 days with nausea and fever."
            )
        )
    }

    @Test
    fun markdownNoiseDoesNotBiasPersianDirection() {
        val doc = """
            ### درمان
            - جزئیات در [منبع](https://www.uptodate.com/contents/management-of-constipation-in-pregnancy-very-long-slug)
            - فرمول `CrCl = ((140 - age) * weight) / (72 * serum_creatinine)`

            ```kotlin
            val apixabanDoseMg = calculateAdjustedDose(age = 78, weightKg = 58.0, scr = 1.6)
            println("Dose: ${'$'}apixabanDoseMg mg BID")
            ```
        """.trimIndent()
        assertEquals(LayoutDirection.Rtl, detectMarkdownDirection(doc))
    }

    @Test
    fun unclosedOrUnmatchedBacktickDoesNotSwallowRemainingText() {
        assertEquals(
            LayoutDirection.Rtl,
            detectMarkdownDirection("یک ` علامت بدون بسته شدن در متن فارسی")
        )
    }

    @Test
    fun childBlockInsideRtlDocKeepsDrugHeavyBulletRtlAndEnglishQuoteLtr() {
        val drugHeavyPersianBullet = "**Polyethylene glycol (PEG 3350)**: خط اول"
        assertEquals(
            TextDirection.Rtl,
            resolveMarkdownBlockTextDirection(
                content = drugHeavyPersianBullet,
                startIndex = 0,
                endIndex = drugHeavyPersianBullet.length,
                parentIsRtl = true
            )
        )

        val englishQuote = "Note: In patients with atrial fibrillation, apixaban 5 mg BID is recommended."
        assertEquals(
            TextDirection.Ltr,
            resolveMarkdownBlockTextDirection(
                content = englishQuote,
                startIndex = 0,
                endIndex = englishQuote.length,
                parentIsRtl = true
            )
        )
    }

    @Test
    fun sliceBoundsAreClampedSafely() {
        assertNull(detectStrongTextDirection("سلام", startIndex = -5, endIndex = 0))
        assertEquals(
            LayoutDirection.Rtl,
            detectStrongTextDirection("abc سلام", startIndex = 4, endIndex = 999)
        )
    }

    @Test
    fun supplementaryRtlCodePointsAreCounted() {
        // Adlam letter (U+1E900 = surrogate pair D83A DD00)
        val adlam = "\uD83A\uDD00\uD83A\uDD01\uD83A\uDD02"
        assertEquals(LayoutDirection.Rtl, detectStrongTextDirection(adlam))
    }

    @Test
    fun thresholdBoundaryMatchesTwentyFivePercentExactly() {
        // 1 RTL char + 3 LTR chars = 25% -> RTL
        assertEquals(LayoutDirection.Rtl, detectStrongTextDirection("سabc"))
        // 1 RTL char + 4 LTR chars = 20% -> LTR
        assertEquals(LayoutDirection.Ltr, detectStrongTextDirection("سabcd"))
        // Short English translation prompt quoting a two-word Persian phrase (7 RTL / 32 total = 21.9%) -> LTR
        assertEquals(
            LayoutDirection.Ltr,
            detectStrongTextDirection("Translate 'درد شکم' to medical English.")
        )
    }
}
