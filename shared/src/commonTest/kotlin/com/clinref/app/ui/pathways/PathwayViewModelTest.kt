package com.clinref.app.ui.pathways

import com.clinref.app.data.pathways.PathwayDao
import com.clinref.app.domain.pathways.PathwayDocument
import com.clinref.app.domain.pathways.PathwaySummaryItem
import com.clinref.app.domain.pathways.PathwayTocEntry
import com.clinref.app.domain.pathways.PathwayTocSpecialty
import com.clinref.app.repository.PathwayRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PathwayViewModelTest {
    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `browser viewmodel gracefully reports unavailable when utdpathways db is absent`() = runTest {
        val dao = mockk<PathwayDao>()
        every { dao.isAvailable() } returns false
        val vm = PathwayBrowserViewModel(PathwayRepository(dao, testDispatcher))
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.isAvailable)
    }

    @Test
    fun `browser viewmodel loads specialties, toggles expansion, and filters pathways`() = runTest {
        val dao = mockk<PathwayDao>()
        val sampleEntry = PathwayTocEntry(1, 2, "120063", "Corrected sodium", "base/120063.html", 10, "Nephrology")
        val summary = PathwaySummaryItem(2, "120063", "Corrected sodium", "base/120063.html", listOf("Nephrology"))
        every { dao.isAvailable() } returns true
        every { dao.getTocSpecialties() } returns listOf(PathwayTocSpecialty(10, "Nephrology", listOf(sampleEntry)))
        every { dao.getCanonicalPathways() } returns listOf(summary)
        every { dao.searchPathways("sodium") } returns listOf(summary)
        every { dao.searchPathways("zzz") } returns emptyList()

        val vm = PathwayBrowserViewModel(PathwayRepository(dao, testDispatcher), searchDebounceMs = 0L)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isAvailable)
        assertEquals(1, vm.uiState.value.specialties.size)

        vm.toggleSpecialty(10)
        assertTrue(10 in vm.uiState.value.expandedSpecialtyIds)
        vm.toggleSpecialty(10)
        assertFalse(10 in vm.uiState.value.expandedSpecialtyIds)

        vm.onSearchQueryChanged("sodium")
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.searchResults.size)

        vm.onSearchQueryChanged("zzz")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.searchResults.isEmpty())
    }

    @Test
    fun `viewer viewmodel open is idempotent and preserves step state across cross-link return`() = runTest {
        val dao = mockk<PathwayDao>()
        val doc = PathwayDocument(
            id = "120063",
            rootNodeId = "n1",
            title = "Sodium Pathway",
            nodes = mapOf(
                "n1" to com.clinref.app.domain.pathways.PathwayNode.ContentNode(
                    id = "n1",
                    title = "Start",
                    childrenIds = listOf("l1")
                ),
                "n2" to com.clinref.app.domain.pathways.PathwayNode.ContentNode(id = "n2", title = "Next"),
                "l1" to com.clinref.app.domain.pathways.PathwayNode.ContentLink(id = "l1", from = "n1", to = "n2", title = "Go")
            )
        )
        every { dao.getPathwayDocument("120063") } returns doc
        every { dao.getAvailablePathwayIds() } returns setOf("120063")

        val vm = PathwayViewerViewModel(PathwayRepository(dao, testDispatcher))
        vm.open("120063")
        advanceUntilIdle()
        vm.selectContentLink("l1")
        assertEquals("n2", vm.uiState.value.snapshot?.currentNodeId)

        // Simulate re-entry after returning from ContentRoute
        vm.open("120063")
        advanceUntilIdle()
        assertEquals("n2", vm.uiState.value.snapshot?.currentNodeId)
    }

    @Test
    fun `viewer viewmodel allows retrying a failed pathway switch instead of keeping stale session`() = runTest {
        val dao = mockk<PathwayDao>()
        val docA = PathwayDocument(
            id = "A",
            rootNodeId = "n1",
            title = "A",
            nodes = mapOf("n1" to com.clinref.app.domain.pathways.PathwayNode.ContentNode(id = "n1", title = "A1"))
        )
        val docB = PathwayDocument(
            id = "B",
            rootNodeId = "b1",
            title = "B",
            nodes = mapOf("b1" to com.clinref.app.domain.pathways.PathwayNode.ContentNode(id = "b1", title = "B1"))
        )
        every { dao.getPathwayDocument("A") } returns docA
        every { dao.getPathwayDocument("B") } returnsMany listOf(null, docB)
        every { dao.getAvailablePathwayIds() } returns setOf("A", "B")

        val vm = PathwayViewerViewModel(PathwayRepository(dao, testDispatcher))
        vm.open("A")
        advanceUntilIdle()
        assertEquals("A", vm.uiState.value.document?.id)

        // First attempt to open B fails
        vm.open("B")
        advanceUntilIdle()
        assertEquals(null, vm.uiState.value.document)
        assertTrue(vm.uiState.value.error?.contains("B") == true)

        // Retry opening B must NOT short-circuit on stale session A
        vm.open("B")
        advanceUntilIdle()
        assertEquals("B", vm.uiState.value.document?.id)
        assertEquals(null, vm.uiState.value.error)
    }
}
