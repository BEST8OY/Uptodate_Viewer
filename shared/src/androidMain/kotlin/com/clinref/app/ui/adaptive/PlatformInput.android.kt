package com.clinref.app.ui.adaptive

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.runtime.Composable

actual fun isDesktopPlatform(): Boolean = false

@Composable
actual fun platformImeAnimationTarget(): WindowInsets = WindowInsets.imeAnimationTarget
