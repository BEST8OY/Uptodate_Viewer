package com.clinref.app.ui.chat.components

import androidx.compose.ui.unit.dp
import com.clinref.app.ui.adaptive.AdaptiveTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputBarTest {

    @Test
    fun `idle width is compacter than expanded width across phone and wide panes`() {
        // Compact phone (360dp, 16dp horizontal margin -> 328dp available)
        val phoneIdle = computeChatInputTargetWidth(paneWidthDp = 360.dp, horizontalMarginDp = 16.dp, isExpanded = false)
        val phoneExpanded = computeChatInputTargetWidth(paneWidthDp = 360.dp, horizontalMarginDp = 16.dp, isExpanded = true)
        assertEquals(328.dp, phoneExpanded)
        assertTrue("Phone idle width ($phoneIdle) must be narrower than expanded ($phoneExpanded)", phoneIdle < phoneExpanded)
        assertTrue("Phone idle width ($phoneIdle) must stay usable", phoneIdle >= 248.dp)

        // Expanded tablet / desktop (1200dp, 24dp margin -> capped at MaxReadableContentWidth 840dp)
        val desktopIdle = computeChatInputTargetWidth(paneWidthDp = 1200.dp, horizontalMarginDp = 24.dp, isExpanded = false)
        val desktopExpanded = computeChatInputTargetWidth(paneWidthDp = 1200.dp, horizontalMarginDp = 24.dp, isExpanded = true)
        assertEquals(AdaptiveTokens.MaxReadableContentWidth, desktopExpanded)
        assertEquals(340.dp, desktopIdle)
    }
}
