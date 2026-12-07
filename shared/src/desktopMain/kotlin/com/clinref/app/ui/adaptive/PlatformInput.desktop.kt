package com.clinref.app.ui.adaptive

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable

actual fun isDesktopPlatform(): Boolean = true

@Composable
actual fun platformImeAnimationTarget(): WindowInsets = WindowInsets.ime
