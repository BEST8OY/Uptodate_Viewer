package com.clinref.app.ui.chat.components

import androidx.compose.ui.unit.dp
import com.clinref.app.ui.adaptive.AdaptiveTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue("Phone idle width ($phoneIdle) must stay usable", phoneIdle >= 272.dp)

        // Expanded tablet / desktop (1200dp, 24dp margin -> capped at MaxReadableContentWidth 840dp)
        val desktopIdle = computeChatInputTargetWidth(paneWidthDp = 1200.dp, horizontalMarginDp = 24.dp, isExpanded = false)
        val desktopExpanded = computeChatInputTargetWidth(paneWidthDp = 1200.dp, horizontalMarginDp = 24.dp, isExpanded = true)
        assertEquals(AdaptiveTokens.MaxReadableContentWidth, desktopExpanded)
        assertEquals(340.dp, desktopIdle)
    }

    @Test
    fun `shouldExpandChatInput shrinks immediately on ime hide target and recovers on canceled back`() {
        // Idle
        assertFalse(
            shouldExpandChatInput(
                isFocused = false,
                isImeTargetVisible = false,
                wasSoftImeActive = false,
                isTextNotBlank = false,
                isEditing = false
            )
        )

        // Frame 0 tap: focused before IME opens (also covers Desktop / hardware keyboard)
        assertTrue(
            shouldExpandChatInput(
                isFocused = true,
                isImeTargetVisible = false,
                wasSoftImeActive = false,
                isTextNotBlank = false,
                isEditing = false
            )
        )

        // Soft IME active
        assertTrue(
            shouldExpandChatInput(
                isFocused = true,
                isImeTargetVisible = true,
                wasSoftImeActive = true,
                isTextNotBlank = false,
                isEditing = false
            )
        )

        // Hide committed / predictive back started -> target drops to 0 while focus still held -> shrinks immediately
        assertFalse(
            shouldExpandChatInput(
                isFocused = true,
                isImeTargetVisible = false,
                wasSoftImeActive = true,
                isTextNotBlank = false,
                isEditing = false
            )
        )

        // Predictive back canceled mid-gesture -> target restores to true -> re-expands immediately
        assertTrue(
            shouldExpandChatInput(
                isFocused = true,
                isImeTargetVisible = true,
                wasSoftImeActive = true,
                isTextNotBlank = false,
                isEditing = false
            )
        )

        // Non-blank draft or edit mode keeps bar expanded even when IME target hides
        assertTrue(
            shouldExpandChatInput(
                isFocused = true,
                isImeTargetVisible = false,
                wasSoftImeActive = true,
                isTextNotBlank = true,
                isEditing = false
            )
        )
        assertTrue(
            shouldExpandChatInput(
                isFocused = false,
                isImeTargetVisible = false,
                wasSoftImeActive = false,
                isTextNotBlank = false,
                isEditing = true
            )
        )
    }
}
