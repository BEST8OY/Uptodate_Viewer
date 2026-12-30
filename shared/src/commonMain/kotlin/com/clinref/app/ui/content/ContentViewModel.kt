package com.clinref.app.ui.content

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.clinref.app.domain.ReadingPosition
import com.clinref.app.domain.embeddings.SemanticRetrievalService
import com.clinref.app.repository.ContentRepository
import com.clinref.app.repository.FavoriteRepository
import com.clinref.app.repository.HistoryRepository
import com.clinref.app.repository.PathwayRepository
import com.clinref.app.repository.ReadingPositionRepository
import com.clinref.app.util.HtmlNormalizer
import com.clinref.app.util.UrlUtils
import com.clinref.shared.platform.PlatformLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ContentViewModel(
    private val contentRepository: ContentRepository,
    private val favoriteRepository: FavoriteRepository,
    private val historyRepository: HistoryRepository,
    private val readingPositionRepository: ReadingPositionRepository,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pathwayRepository: PathwayRepository? = null,
    private val semanticRetrievalService: SemanticRetrievalService? = null
) : ViewModel() {

    companion object {
        private const val KEY_CURRENT_TOPIC_ID = "current_topic_id"
        private const val KEY_NAVIGATION_HISTORY = "navigation_history"
        private const val KEY_HISTORY_INDEX = "history_index"
        private val GRADE_ID_REGEX = Regex("""grades?(\d+)\.html""")
    }

    private var _themeColors: ThemeColors? = null
    private var _rawHtml: String? = null
    private var _rawRev: String = ""
    private var currentLoadJob: Job? = null
    private var pendingActionJob: Job? = null
    private var opened = false
    private var revisionCounter = 0L

    /** Latest position reported by the renderer for the currently displayed document. */
    private var latestPosition: ReadingPosition? = null

    private val _currentTopicId = MutableStateFlow<String?>(savedStateHandle.get<String>(KEY_CURRENT_TOPIC_ID))
    val currentTopicId: StateFlow<String?> = _currentTopicId

    /** Single source of truth for what the article renderer shows and where it starts. */
    private val _document = MutableStateFlow<ArticleDocument?>(null)
    val document: StateFlow<ArticleDocument?> = _document

    private val _isFavorite = MutableStateFlow(false)
    val isFavorite: StateFlow<Boolean> = _isFavorite

    private val _showOutline = MutableStateFlow(false)
    val showOutline: StateFlow<Boolean> = _showOutline

    private val _outlineSections = MutableStateFlow<List<OutlineSection>>(emptyList())
    val outlineSections: StateFlow<List<OutlineSection>> = _outlineSections

    private val _onNavigateToGraphic = MutableStateFlow<String?>(null)
    val onNavigateToGraphic: StateFlow<String?> = _onNavigateToGraphic

    private val _onNavigateToPathway = MutableStateFlow<String?>(null)
    val onNavigateToPathway: StateFlow<String?> = _onNavigateToPathway.asStateFlow()

    private val _pathwayNotice = MutableStateFlow<String?>(null)
    val pathwayNotice: StateFlow<String?> = _pathwayNotice.asStateFlow()

    private val _onOpenExternalUrl = MutableStateFlow<String?>(null)
    val onOpenExternalUrl: StateFlow<String?> = _onOpenExternalUrl.asStateFlow()

    private val _topicReferences = MutableStateFlow<Map<Int, ReferenceItem>>(emptyMap())

    private val _activeSheet = MutableStateFlow<ContentSheet?>(null)
    val activeSheet: StateFlow<ContentSheet?> = _activeSheet.asStateFlow()

    /**
     * One-shot, imperative "scroll to this section now" commands (outline taps, same-topic links).
     * Distinct from [ArticleDocument.start], which only describes where a fresh load begins.
     */
    private val _sectionJumps = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val sectionJumps: SharedFlow<String> = _sectionJumps.asSharedFlow()

    private val _activeSectionId = MutableStateFlow<String?>(null)
    val activeSectionId: StateFlow<String?> = _activeSectionId

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    /** True when offline Tier-2 semantic section-jump is available for the active runtime. */
    val isSemanticSectionJumpAvailable: Boolean
        get() = semanticRetrievalService?.isTier2Ready == true

    /**
     * Offline semantic section-jump inside the currently open article (zero LLM calls).
     * Emits the best matching `sectionId` to [sectionJumps] and returns its heading.
     */
    suspend fun findAndJumpToMatchingSection(phrase: String): String? {
        val topicId = _currentTopicId.value ?: return null
        val service = semanticRetrievalService ?: return null
        if (!service.isTier2Ready || phrase.isBlank()) return null
        return withContext(ioDispatcher) {
            val qVec = service.embedSearchVector768(phrase) ?: return@withContext null
            val best = service.rankSectionsInTopic(topicId, qVec, limit = 1).firstOrNull()
                ?: return@withContext null
            val sectionId = best.sectionId ?: return@withContext null
            _activeSectionId.value = sectionId
            _sectionJumps.tryEmit(sectionId)
            best.heading.ifBlank { sectionId }
        }
    }

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _canGoBack = MutableStateFlow(false)
    val canGoBack: StateFlow<Boolean> = _canGoBack

    private val _canGoForward = MutableStateFlow(false)
    val canGoForward: StateFlow<Boolean> = _canGoForward

    private val _articleTitle = MutableStateFlow("")
    val articleTitle: StateFlow<String> = _articleTitle

    private val _navigationHistory = MutableStateFlow<List<String>>(
        savedStateHandle.get<List<String>>(KEY_NAVIGATION_HISTORY) ?: emptyList()
    )

    private val _historyIndex = MutableStateFlow(
        savedStateHandle.get<Int>(KEY_HISTORY_INDEX) ?: -1
    )

    private val actions = mutableMapOf<String, String>()

    init {
        val restoredTopicId = _currentTopicId.value
        if (restoredTopicId != null) {
            loadTopic(restoredTopicId, addToHistory = false)
        }
    }

    fun setThemeColors(colors: ThemeColors) {
        val effectivePrevious = _themeColors ?: ThemeColors.light()
        _themeColors = colors
        if (effectivePrevious != colors) regenerateHtml()
    }

    /**
     * Re-themes the *current* document in place: same topic, same content revision, and the reader's
     * live position as the start target, so a light/dark switch never jumps back to the top.
     */
    private fun regenerateHtml() {
        val doc = _document.value ?: return
        emitDocument(doc.topicId, resolveStart(doc))
    }

    private fun emitDocument(topicId: String, start: StartTarget) {
        val html = _rawHtml ?: return
        _document.value = ArticleDocument(
            topicId = topicId,
            html = buildHtml(html),
            contentRev = _rawRev,
            revision = ++revisionCounter,
            start = start
        )
    }

    /**
     * Where a renderer should start for [document]: the reader's live position when it belongs to
     * this exact content, otherwise the document's own [ArticleDocument.start]. Lets a recreated
     * view (tab switch, rotation) resume where the reader actually is.
     */
    fun resolveStart(document: ArticleDocument): StartTarget =
        latestPosition
            ?.takeIf { it.contentRev == document.contentRev }
            ?.let { StartTarget.Resume(it) }
            ?: document.start

    private fun buildHtml(html: String): String {
        val css = getCss()
        return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            $css
        </head>
        <body>${html.removeSurrounding("\"")}</body>
        </html>
        """.trimIndent()
    }

    /**
     * Idempotent entry point for a route instance. The route is only an *initial hint*: once the
     * ViewModel has a topic (restored, or in-article navigation moved it elsewhere) re-entering the
     * screen (tab switch, return from another screen) must not reload or reset anything.
     */
    fun open(topicId: String, sectionId: String? = null) {
        if (opened) return
        opened = true
        if (_currentTopicId.value != null) return
        resetNavigationHistory()
        loadTopic(topicId, sectionId = sectionId)
    }

    /** Called by the renderer whenever the reader's position changes (debounced by the renderer). */
    fun onPositionChanged(position: ReadingPosition) {
        val doc = _document.value ?: return
        // A late report from a previously displayed document must not be attributed to this one.
        if (position.contentRev != doc.contentRev) return
        latestPosition = position
        readingPositionRepository.save(doc.topicId, position)
        position.sectionId?.let { _activeSectionId.value = it }
    }

    fun scrollToSection(sectionId: String) {
        val clean = normalizeSection(sectionId) ?: return
        _sectionJumps.tryEmit(clean)
    }

    /** `"FULL"` is the internal whole-article sentinel and never a real DOM anchor. */
    private fun normalizeSection(sectionId: String?): String? =
        sectionId?.trim()?.takeIf { it.isNotBlank() && !it.equals("FULL", ignoreCase = true) }

    private suspend fun initialStart(topicId: String, sectionId: String?): StartTarget {
        normalizeSection(sectionId)?.let { return StartTarget.Section(it) }
        val saved = try {
            readingPositionRepository.get(topicId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return saved?.let { StartTarget.Resume(it) } ?: StartTarget.Top
    }

    fun loadTopic(topicId: String, addToHistory: Boolean = true, sectionId: String? = null) {
        currentLoadJob?.cancel()
        currentLoadJob = viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            _currentTopicId.value = topicId
            savedStateHandle[KEY_CURRENT_TOPIC_ID] = topicId

            val content = try {
                withContext(ioDispatcher) {
                    contentRepository.getTopicContent(topicId)
                }
            } catch (e: Exception) {
                _error.value = e.message ?: "Failed to load content"
                _isLoading.value = false
                return@launch
            }

            if (content == null) {
                _error.value = "Content not found"
                _articleTitle.value = ""
                _isLoading.value = false
                return@launch
            }

            val title = withContext(ioDispatcher) { contentRepository.getTopicTitle(topicId) } ?: topicId
            _articleTitle.value = title

            var html = content.bodyHtml
            html = HtmlNormalizer.normalizeHeaders(html)
            html = HtmlNormalizer.injectMetaLinks(html, content.contributors)
            val (htmlWithRefs, refsMap) = HtmlNormalizer.normalizeReferences(html)
            html = htmlWithRefs
            _topicReferences.value = refsMap

            actions.clear()
            html = Regex("""href\s*=\s*(["'])javascript:appAction\((.*?)\);?\1""", RegexOption.DOT_MATCHES_ALL)
                .replace(html) { match ->
                    val jsonStr = match.groupValues[2]
                    val actionId = "action_${actions.size}"
                    actions[actionId] = jsonStr
                    """href="appaction://$actionId""""
                }

            val start = initialStart(topicId, sectionId)
            _rawHtml = html
            _rawRev = html.hashCode().toUInt().toString(16)
            latestPosition = null
            emitDocument(topicId, start)

            if (content.outlineHtml.isNotBlank()) {
                val sections = withContext(Dispatchers.Default) {
                    HtmlNormalizer.parseOutline(content.outlineHtml)
                }
                _outlineSections.value = sections
            } else {
                _outlineSections.value = emptyList()
            }

            if (addToHistory) {
                historyRepository.addOrPromote(topicId, title)
                val history = _navigationHistory.value
                val idx = _historyIndex.value
                val trimmed = if (idx >= 0) history.take(idx + 1) else emptyList()
                val newHistory = trimmed + topicId
                _navigationHistory.value = newHistory
                savedStateHandle[KEY_NAVIGATION_HISTORY] = newHistory
                val newIndex = newHistory.size - 1
                _historyIndex.value = newIndex
                savedStateHandle[KEY_HISTORY_INDEX] = newIndex
            }

            _isFavorite.value = favoriteRepository.isFavorite(topicId)
            _isLoading.value = false
            updateNavigationState()
        }
    }

    fun handleAction(actionId: String) {
        val rawJsonStr = actions[actionId] ?: return
        try {
            val jsonStr = HtmlNormalizer.unescapeHtmlEntities(rawJsonStr)
            executeActionJson(jsonStr)
        } catch (e: Exception) {
            PlatformLogger.w("ContentViewModel", "Failed to parse action JSON: $rawJsonStr (${e.message})")
        }
    }

    fun handleOutlineAction(json: String) {
        try {
            val jsonStr = HtmlNormalizer.unescapeHtmlEntities(json)
            executeActionJson(jsonStr)
        } catch (e: Exception) {
            PlatformLogger.w("ContentViewModel", "Failed to parse outline action JSON: $json (${e.message})")
        }
    }

    fun dismissSheet() {
        _activeSheet.value = null
    }

    fun jumpToReference(number: Int) {
        dismissSheet()
        scrollToSection("ref_$number")
    }

    private fun executeActionJson(jsonStr: String) {
        val data = runCatching { Json.parseToJsonElement(jsonStr).jsonObject }.getOrNull() ?: return
        val meta = data["meta"]?.jsonObject
        val items = data["data"]?.jsonArray
        val firstItem = items?.firstOrNull()?.jsonObject

        val rawAssetType = meta?.get("assetType")?.jsonPrimitive?.content
            ?: firstItem?.get("type")?.jsonPrimitive?.content
            ?: data["type"]?.jsonPrimitive?.content
        val assetType = rawAssetType?.lowercase()
        val itemType = firstItem?.get("type")?.jsonPrimitive?.content?.lowercase()
        val itemSubtype = firstItem?.get("subtype")?.jsonPrimitive?.content?.lowercase()

        val section = meta?.get("section")?.jsonPrimitive?.content
            ?: firstItem?.get("section")?.jsonPrimitive?.content
            ?: meta?.get("v")?.jsonPrimitive?.content
            ?: firstItem?.get("v")?.jsonPrimitive?.content
            ?: data["section"]?.jsonPrimitive?.content

        when {
            assetType == "abstract" -> {
                handleAbstractAction(items)
            }
            assetType == "graphic" -> {
                val graphicId = firstItem?.get("id")?.jsonPrimitive?.content
                    ?: meta?.get("id")?.jsonPrimitive?.content
                    ?: data["id"]?.jsonPrimitive?.content
                if (graphicId != null) {
                    _onNavigateToGraphic.value = graphicId
                }
            }
            assetType == "pathway" || itemSubtype == "narrative_icg" -> {
                val pathwayId = firstItem?.get("id")?.jsonPrimitive?.content
                    ?: meta?.get("id")?.jsonPrimitive?.content
                    ?: meta?.get("topicId")?.jsonPrimitive?.content
                    ?: data["id"]?.jsonPrimitive?.content
                if (pathwayId != null) {
                    resolvePathwayLink(pathwayId, section = section, fallbackToTopic = false)
                }
            }
            assetType == "external" -> {
                val rawUrl = firstItem?.get("url")?.jsonPrimitive?.content
                    ?: meta?.get("url")?.jsonPrimitive?.content
                    ?: data["url"]?.jsonPrimitive?.content
                if (rawUrl != null) {
                    _onOpenExternalUrl.value = UrlUtils.cleanExternalUrl(rawUrl)
                }
            }
            assetType == "resource" -> {
                handleResourceAction(meta, items)
            }
            assetType == "topic" || assetType == null -> {
                val targetTopicId = firstItem?.get("id")?.jsonPrimitive?.content
                    ?: meta?.get("topicId")?.jsonPrimitive?.content
                    ?: meta?.get("id")?.jsonPrimitive?.content
                    ?: data["id"]?.jsonPrimitive?.content

                if (targetTopicId != null && itemType == "narrative" && pathwayRepository != null) {
                    resolvePathwayLink(targetTopicId, section = section, fallbackToTopic = true)
                } else if (targetTopicId != null && targetTopicId != _currentTopicId.value) {
                    loadTopic(targetTopicId, sectionId = section)
                } else if (section != null) {
                    scrollToSection(section)
                }
            }
        }
    }

    private fun resolvePathwayLink(targetId: String, section: String?, fallbackToTopic: Boolean) {
        pendingActionJob?.cancel()
        val repo = pathwayRepository
        if (repo == null) {
            if (!fallbackToTopic) {
                _onNavigateToPathway.value = targetId
            }
            return
        }
        pendingActionJob = viewModelScope.launch {
            try {
                if (!repo.isAvailable()) {
                    if (fallbackToTopic) openTopicOrSection(targetId, section)
                    else _pathwayNotice.value = "Pathways database (utdpathways.db) is not installed."
                    return@launch
                }
                val available = repo.getAvailablePathwayIds()
                if (targetId in available) {
                    _onNavigateToPathway.value = targetId
                } else if (fallbackToTopic) {
                    openTopicOrSection(targetId, section)
                } else {
                    _pathwayNotice.value = "Pathway $targetId is not available in utdpathways.db."
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (fallbackToTopic) openTopicOrSection(targetId, section)
                else _pathwayNotice.value = "Pathway $targetId could not be opened."
            }
        }
    }

    private fun openTopicOrSection(targetId: String, section: String?) {
        if (targetId != _currentTopicId.value) {
            loadTopic(targetId, sectionId = section)
        } else if (section != null) {
            scrollToSection(section)
        }
    }

    private fun handleAbstractAction(items: JsonArray?) {
        val currentRefs = _topicReferences.value
        val numbers = items?.mapNotNull {
            it.jsonObject["number"]?.jsonPrimitive?.content?.toIntOrNull()
        } ?: emptyList()
        val ids = items?.mapNotNull {
            it.jsonObject["id"]?.jsonPrimitive?.content
        } ?: emptyList()

        val matched = mutableListOf<ReferenceItem>()
        for (num in numbers) {
            val ref = currentRefs[num]
            if (ref != null) {
                matched.add(ref)
            } else {
                matched.add(ReferenceItem(number = num, abstractId = null, citation = "Reference $num", title = "Reference $num"))
            }
        }

        if (matched.isEmpty()) {
            for (id in ids) {
                val ref = currentRefs.values.firstOrNull { it.abstractId == id }
                if (ref != null) {
                    matched.add(ref)
                } else {
                    val num = id.toIntOrNull() ?: 0
                    matched.add(
                        ReferenceItem(
                            number = num,
                            abstractId = id,
                            citation = "Reference ${if (num > 0) num else id}",
                            title = "Reference ${if (num > 0) num else id}"
                        )
                    )
                }
            }
        }

        if (matched.isEmpty()) {
            matched.add(
                ReferenceItem(
                    number = 0,
                    abstractId = null,
                    citation = "Reference citation not available in this article.",
                    title = "Reference"
                )
            )
        }

        _activeSheet.value = ContentSheet.References(ReferenceSheetData(references = matched))
    }

    private fun handleResourceAction(meta: JsonObject?, items: JsonArray?) {
        val gradeId = meta?.get("gradeId")?.jsonPrimitive?.content
            ?: items?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content?.let { id ->
                GRADE_ID_REGEX.find(id)?.groupValues?.getOrNull(1)
            }

        val type = items?.firstOrNull()?.jsonObject?.get("type")?.jsonPrimitive?.content

        if (gradeId != null || type == "grade") {
            _activeSheet.value = ContentSheet.Grade(GradeSheetData.fromGradeId(gradeId))
        }
    }

    fun clearOpenExternalUrl() {
        _onOpenExternalUrl.value = null
    }

    fun toggleOutline() {
        _showOutline.value = !_showOutline.value
    }

    fun dismissOutline() {
        _showOutline.value = false
    }

    fun toggleFavorite() {
        val topicId = _currentTopicId.value ?: return
        viewModelScope.launch {
            if (_isFavorite.value) {
                favoriteRepository.remove(topicId)
            } else {
                val title = _articleTitle.value.ifEmpty { topicId }
                favoriteRepository.add(topicId, title)
            }
            _isFavorite.value = !_isFavorite.value
        }
    }

    fun clearNavigationToGraphic() {
        _onNavigateToGraphic.value = null
    }

    fun clearNavigationToPathway() {
        _onNavigateToPathway.value = null
    }

    fun clearPathwayNotice() {
        _pathwayNotice.value = null
    }

    fun setActiveSection(sectionId: String?) {
        _activeSectionId.value = sectionId
    }

    fun resetNavigationHistory() {
        _navigationHistory.value = emptyList()
        savedStateHandle[KEY_NAVIGATION_HISTORY] = emptyList<String>()
        _historyIndex.value = -1
        savedStateHandle[KEY_HISTORY_INDEX] = -1
        _canGoBack.value = false
        _canGoForward.value = false
    }

    fun goBack() {
        val idx = _historyIndex.value
        if (idx > 0) {
            val history = _navigationHistory.value
            val newIdx = idx - 1
            _historyIndex.value = newIdx
            savedStateHandle[KEY_HISTORY_INDEX] = newIdx
            loadTopic(history[newIdx], addToHistory = false)
        }
    }

    fun goForward() {
        val idx = _historyIndex.value
        val history = _navigationHistory.value
        if (idx < history.size - 1) {
            val newIdx = idx + 1
            _historyIndex.value = newIdx
            savedStateHandle[KEY_HISTORY_INDEX] = newIdx
            loadTopic(history[newIdx], addToHistory = false)
        }
    }

    private fun updateNavigationState() {
        val idx = _historyIndex.value
        val history = _navigationHistory.value
        _canGoBack.value = idx > 0
        _canGoForward.value = idx < history.size - 1
    }

    private fun getCss(): String {
        val colors = _themeColors ?: ThemeColors.light()
        return CssBuilder(colors).buildDocumentCss()
    }
}
