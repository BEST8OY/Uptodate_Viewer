package com.clinref.app.ui.content

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.clinref.app.domain.ReadingPosition

/**
 * Returns JavaScript snippet to scroll to a target section by ID or anchor name.
 */
fun scrollToSectionJs(sectionId: String): String {
    val escaped = sectionId.replace("'", "\\'")
    return """
        (function() {
            var cleanId = '$escaped';
            if (!cleanId || cleanId.toUpperCase() === 'FULL') return;
            function tryScroll(attempts) {
                var el = document.getElementById(cleanId) ||
                         document.querySelector('[id="' + cleanId + '"]') ||
                         document.querySelector('a[name="' + cleanId + '"]');
                if (el) {
                    if (window.__clinrefExpandFor) window.__clinrefExpandFor(el);
                    el.scrollIntoView({behavior: 'smooth', block: 'start'});
                } else if (attempts > 0) {
                    setTimeout(function() { tryScroll(attempts - 1); }, 100);
                }
            }
            tryScroll(10);
        })();
    """.trimIndent()
}

/**
 * Platform-independent controller for clinical article HTML presentation.
 * Coordinates section jumping, in-page search, reading-position reporting and action interception.
 */
class ArticleWebViewController {

    var onAction: ((String) -> Unit)? = null
    var onFindResult: ((count: Int, activeMatchOrdinal: Int) -> Unit)? = null
    var onFindMatchPositions: ((positions: List<Float>) -> Unit)? = null

    /** Reports the reader's position (already debounced by the renderer) for the shown document. */
    var onPositionChanged: ((ReadingPosition) -> Unit)? = null

    /** Reports user-initiated vertical scroll updates for floating chrome visibility. */
    var onScrollDelta: ((ArticleScrollDelta) -> Unit)? = null

    /** Reports live viewport geometry (including programmatic scrolls and layout resizes). */
    var onViewportMetricsChanged: ((ArticleViewportMetrics) -> Unit)? = null

    /**
     * Supplies where a renderer should start when it (re)loads a document. Falls back to
     * [ArticleDocument.start] when unset.
     */
    var startResolver: ((ArticleDocument) -> StartTarget)? = null

    private var platformScrollToSection: ((String) -> Unit)? = null
    private var platformScrollToFraction: ((Float) -> Unit)? = null
    private var platformFindAll: ((String) -> Unit)? = null
    private var platformClearFindMatches: (() -> Unit)? = null
    private var platformFindNext: ((Boolean) -> Unit)? = null
    private var platformFlushPosition: (() -> Unit)? = null

    fun bindPlatform(
        scrollToSection: (String) -> Unit,
        findAll: (String) -> Unit,
        clearFindMatches: () -> Unit,
        findNext: (Boolean) -> Unit,
        flushPosition: () -> Unit = {},
        scrollToFraction: (Float) -> Unit = {}
    ) {
        this.platformScrollToSection = scrollToSection
        this.platformScrollToFraction = scrollToFraction
        this.platformFindAll = findAll
        this.platformClearFindMatches = clearFindMatches
        this.platformFindNext = findNext
        this.platformFlushPosition = flushPosition
    }

    fun unbindPlatform() {
        this.platformScrollToSection = null
        this.platformScrollToFraction = null
        this.platformFindAll = null
        this.platformClearFindMatches = null
        this.platformFindNext = null
        this.platformFlushPosition = null
    }

    fun findAll(query: String) {
        platformFindAll?.invoke(query)
    }

    fun clearFindMatches() {
        platformClearFindMatches?.invoke()
    }

    fun findNext(forward: Boolean) {
        platformFindNext?.invoke(forward)
    }

    fun scrollToSection(sectionId: String) {
        platformScrollToSection?.invoke(sectionId)
    }

    fun scrollToFraction(fraction: Float) {
        platformScrollToFraction?.invoke(fraction.coerceIn(0f, 1f))
    }

    /** Forces the renderer to report its current position now (e.g. before the app is stopped). */
    fun flushPosition() {
        platformFlushPosition?.invoke()
    }

    /** Start target to apply when a renderer loads [document]; prefers the reader's live position. */
    fun resolveStart(document: ArticleDocument): StartTarget =
        startResolver?.invoke(document) ?: document.start
}

@Composable
fun rememberArticleWebViewController(): ArticleWebViewController =
    remember { ArticleWebViewController() }

/**
 * Cross-platform HTML article renderer.
 *
 * Renders [document] and loads only when [ArticleDocument.revision] changes, starting at
 * [ArticleDocument.start]. Reading-position changes are reported through
 * [ArticleWebViewController.onPositionChanged].
 *
 * On Android, uses hardware-accelerated Chrome WebView with nested scrolling and JS bridge.
 * On Desktop JVM, uses SwingPanel + JEditorPane with HTML3.2/4 rendering and action routing.
 */
@Composable
expect fun HtmlContentWebView(
    document: ArticleDocument?,
    controller: ArticleWebViewController,
    modifier: Modifier = Modifier
)
