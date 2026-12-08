package com.clinref.app.ui.adaptive

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable

expect fun isDesktopPlatform(): Boolean

/**
 * Target soft-keyboard [WindowInsets] once any in-flight show/hide animation settles.
 * Android delegates to `WindowInsets.imeAnimationTarget`; Desktop falls back to `WindowInsets.ime`.
 */
@Composable
expect fun platformImeAnimationTarget(): WindowInsets
