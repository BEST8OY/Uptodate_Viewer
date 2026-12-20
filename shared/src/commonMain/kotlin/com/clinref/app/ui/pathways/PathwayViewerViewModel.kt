package com.clinref.app.ui.pathways

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.clinref.app.domain.pathways.EvaluatedExtensionTrace
import com.clinref.app.domain.pathways.PathwayDocument
import com.clinref.app.domain.pathways.PathwayExtension
import com.clinref.app.domain.pathways.PathwayFlowchartLayout
import com.clinref.app.domain.pathways.PathwayLinkReference
import com.clinref.app.domain.pathways.PathwayLinkResolver
import com.clinref.app.domain.pathways.PathwayLinkTarget
import com.clinref.app.domain.pathways.PathwayNode
import com.clinref.app.domain.pathways.PathwaySession
import com.clinref.app.domain.pathways.PathwaySessionSnapshot
import com.clinref.app.repository.PathwayRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PathwayViewerUiState(
    val isLoading: Boolean = true,
    val document: PathwayDocument? = null,
    val graph: PathwayFlowchartLayout.FlowchartGraph? = null,
    val snapshot: PathwaySessionSnapshot? = null,
    val extensionTraces: Map<String, EvaluatedExtensionTrace> = emptyMap(),
    val activePopup: PathwayLinkTarget.InfoPopup? = null,
    val noticeMessage: String? = null,
    val error: String? = null,
    val showNotifications: Boolean = false
)

class PathwayViewerViewModel(
    private val pathwayRepository: PathwayRepository
) : ViewModel() {

    private var session: PathwaySession? = null
    private var linkResolver: PathwayLinkResolver = PathwayLinkResolver()
    private var loadedPathwayId: String? = null
    private var openJob: Job? = null

    private val _uiState = MutableStateFlow(PathwayViewerUiState())
    val uiState: StateFlow<PathwayViewerUiState> = _uiState.asStateFlow()

    /** Idempotent open so returning from a linked topic article preserves the clinician's progress. */
    fun open(pathwayId: String) {
        if (loadedPathwayId == pathwayId && session != null) return
        openJob?.cancel()
        session = null
        loadedPathwayId = pathwayId
        openJob = viewModelScope.launch {
            _uiState.value = PathwayViewerUiState(isLoading = true)
            try {
                val doc = pathwayRepository.getPathwayDocument(pathwayId)
                if (doc == null) {
                    loadedPathwayId = null
                    _uiState.value = PathwayViewerUiState(
                        isLoading = false,
                        error = "Pathway $pathwayId is not available in utdpathways.db."
                    )
                    return@launch
                }
                val availableIds = pathwayRepository.getAvailablePathwayIds()
                linkResolver = pathwayRepository.createLinkResolver(availableIds)
                val newSession = PathwaySession(doc)
                session = newSession
                val graph = PathwayFlowchartLayout.compute(doc)
                _uiState.value = PathwayViewerUiState(
                    isLoading = false,
                    document = doc,
                    graph = graph,
                    snapshot = newSession.getSnapshot(),
                    extensionTraces = computeVisibleTraces(newSession)
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                loadedPathwayId = null
                _uiState.value = PathwayViewerUiState(
                    isLoading = false,
                    error = e.message ?: "Failed to open pathway $pathwayId"
                )
            }
        }
    }

    fun getSession(): PathwaySession? = session

    fun selectContentLink(linkId: String) {
        val s = session ?: return
        if (s.selectContentLink(linkId)) {
            s.tryAutoRoute()
            publish(s)
        }
    }

    fun jumpToNode(nodeId: String) {
        val s = session ?: return
        if (s.jumpToNode(nodeId)) {
            publish(s)
        }
    }

    fun goBackStep(): Boolean {
        val s = session ?: return false
        val moved = s.goBack()
        if (moved) publish(s)
        return moved
    }

    fun restart() {
        val s = session ?: return
        s.restart()
        publish(s)
    }

    fun selectRadioOption(extension: PathwayExtension, innerNodeId: String, optionId: String) {
        val s = session ?: return
        s.selectRadioOption(extension, innerNodeId, optionId)
        s.tryAutoRoute()
        publish(s)
    }

    fun toggleMultiOption(extension: PathwayExtension, innerNodeId: String, optionId: String) {
        val s = session ?: return
        s.toggleMultiOption(extension, innerNodeId, optionId)
        s.tryAutoRoute()
        publish(s)
    }

    fun updateInputValue(extension: PathwayExtension, innerNodeId: String, value: String) {
        val s = session ?: return
        s.updateInputValue(extension, innerNodeId, value)
        publish(s)
    }

    fun selectMatrixResponse(extension: PathwayExtension, innerNodeId: String, rowOptionId: String, responseValue: String) {
        val s = session ?: return
        s.selectMatrixResponse(extension, innerNodeId, rowOptionId, responseValue)
        s.tryAutoRoute()
        publish(s)
    }

    fun skipExtension(extension: PathwayExtension) {
        val s = session ?: return
        s.skipExtension(extension)
        publish(s)
    }

    fun resetExtension(extension: PathwayExtension) {
        val s = session ?: return
        s.resetExtension(extension)
        publish(s)
    }

    fun resolveLink(ref: PathwayLinkReference): PathwayLinkTarget {
        val doc = _uiState.value.document ?: return PathwayLinkTarget.Unavailable(ref.href, "Pathway not loaded.")
        return linkResolver.resolve(ref, doc)
    }

    fun showPopup(popup: PathwayLinkTarget.InfoPopup) {
        _uiState.value = _uiState.value.copy(activePopup = popup)
    }

    fun dismissPopup() {
        _uiState.value = _uiState.value.copy(activePopup = null)
    }

    fun showNotice(message: String) {
        _uiState.value = _uiState.value.copy(noticeMessage = message)
    }

    fun dismissNotice() {
        _uiState.value = _uiState.value.copy(noticeMessage = null)
    }

    fun toggleNotifications(forceShow: Boolean? = null) {
        val next = forceShow ?: !_uiState.value.showNotifications
        _uiState.value = _uiState.value.copy(showNotifications = next)
    }

    private fun publish(s: PathwaySession) {
        _uiState.value = _uiState.value.copy(
            snapshot = s.getSnapshot(),
            extensionTraces = computeVisibleTraces(s)
        )
    }

    private fun computeVisibleTraces(s: PathwaySession): Map<String, EvaluatedExtensionTrace> {
        val doc = s.document
        val links = s.getVisibleExtensionLinks()
        val traces = LinkedHashMap<String, EvaluatedExtensionTrace>(links.size)
        for (link in links) {
            val extNode = doc.nodes[link.to] as? PathwayNode.ExtensionNode ?: continue
            val ext = extNode.extension
            if (ext.id !in traces) {
                traces[ext.id] = s.evaluateExtension(ext)
            }
        }
        return traces
    }
}
