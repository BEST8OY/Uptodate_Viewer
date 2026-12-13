package com.clinref.app.ui.search

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.SavedStateHandle
import com.clinref.app.data.SearchDao
import com.clinref.app.domain.Audience
import com.clinref.app.domain.SearchResult
import com.clinref.app.repository.SearchRepository
import com.clinref.app.repository.SearchRepositoryOutcome
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val searchRepository: SearchRepository = mockk(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(
        savedStateHandle: SavedStateHandle = SavedStateHandle()
    ): SearchViewModel {
        return SearchViewModel(
            searchRepository = searchRepository,
            savedStateHandle = savedStateHandle,
            ioDispatcher = testDispatcher
        )
    }

    @Test
    fun `onQueryChanged with query length less than or equal to 2 clears suggestions`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        viewModel.onQueryChanged("he")
        advanceUntilIdle()

        assertTrue(viewModel.suggestions.value.isEmpty())
        verify(exactly = 0) { searchRepository.getSuggestions(any()) }
    }

    @Test
    fun `onQueryChanged with query length greater than 2 debounces and fetches suggestions`() = runTest(testDispatcher) {
        every { searchRepository.getSuggestions("heart") } returns listOf("heart failure", "heart attack")
        val viewModel = createViewModel()

        viewModel.onQueryChanged("heart")

        // Before debounce period
        advanceTimeBy(200)
        assertTrue(viewModel.suggestions.value.isEmpty())

        // Complete debounce (300ms total)
        advanceTimeBy(150)
        advanceUntilIdle()

        assertEquals(listOf("heart failure", "heart attack"), viewModel.suggestions.value)
    }

    @Test
    fun `search with blank query is ignored`() = runTest(testDispatcher) {
        val viewModel = createViewModel()

        viewModel.search("   ")
        advanceUntilIdle()

        assertFalse(viewModel.isLoading.value)
        assertTrue(viewModel.searchResults.value.isEmpty())
        verify(exactly = 0) { searchRepository.searchTopics(any(), any()) }
    }

    @Test
    fun `search with valid query populates results and clears suggestions and loading`() = runTest(testDispatcher) {
        val expectedResults = listOf(
            SearchResult.Topic("Heart Failure Management", "topic-101"),
            SearchResult.Graphic("Heart Anatomy", "graphic-202")
        )
        every { searchRepository.searchTopics("heart", Audience.ALL) } returns expectedResults
        val viewModel = createViewModel()

        viewModel.search("heart")
        advanceUntilIdle()

        assertFalse(viewModel.isLoading.value)
        assertNull(viewModel.error.value)
        assertEquals(expectedResults, viewModel.searchResults.value)
        assertTrue(viewModel.suggestions.value.isEmpty())
    }

    @Test
    fun `search failure records error message and turns off loading`() = runTest(testDispatcher) {
        every { searchRepository.searchTopics("asthma", Audience.ALL) } throws RuntimeException("Database error")
        val viewModel = createViewModel()

        viewModel.search("asthma")
        advanceUntilIdle()

        assertFalse(viewModel.isLoading.value)
        assertEquals("Database error", viewModel.error.value)
        assertTrue(viewModel.searchResults.value.isEmpty())
    }

    @Test
    fun `onAudienceChanged updates selected audience and re-runs search if query is non-empty`() = runTest(testDispatcher) {
        val patientResults = listOf(
            SearchResult.Topic("Heart Failure (Patient Education)", "topic-patient-1")
        )
        every { searchRepository.searchTopics("heart", Audience.PATIENT) } returns patientResults
        val viewModel = createViewModel()

        viewModel.searchQueryState.value = "heart"
        viewModel.onAudienceChanged(Audience.PATIENT)
        advanceUntilIdle()

        assertEquals(Audience.PATIENT, viewModel.selectedAudience.value)
        assertEquals(patientResults, viewModel.searchResults.value)
    }

    @Test
    fun `restoring saved query from SavedStateHandle auto-initiates search on creation`() = runTest(testDispatcher) {
        val restoredResults = listOf(
            SearchResult.Topic("Hypertension", "topic-303")
        )
        every { searchRepository.searchTopics("hypertension", Audience.ALL) } returns restoredResults

        val savedState = SavedStateHandle(mapOf("search_query" to "hypertension"))
        val viewModel = createViewModel(savedState)
        advanceUntilIdle()

        assertEquals(restoredResults, viewModel.searchResults.value)
    }

    @Test
    fun `rapid audience toggle cancels prior query and retains latest audience results`() = runTest(testDispatcher) {
        val adultResults = listOf(SearchResult.Topic("Adult Asthma", "topic-adult"))
        val pediatricResults = listOf(SearchResult.Topic("Pediatric Asthma", "topic-pediatric"))

        every { searchRepository.searchTopics("asthma", Audience.ADULT) } returns adultResults
        every { searchRepository.searchTopics("asthma", Audience.PEDIATRIC) } returns pediatricResults

        val viewModel = createViewModel()
        viewModel.searchQueryState.value = "asthma"

        viewModel.onAudienceChanged(Audience.ADULT)
        viewModel.onAudienceChanged(Audience.PEDIATRIC)
        advanceUntilIdle()

        assertEquals(Audience.PEDIATRIC, viewModel.selectedAudience.value)
        assertEquals(pediatricResults, viewModel.searchResults.value)
        verify(exactly = 0) { searchRepository.searchTopics("asthma", Audience.ADULT) }
    }

    @Test
    fun `onQueryChanged with blank query clears searchResults notice and loading`() = runTest(testDispatcher) {
        val expectedResults = listOf(SearchResult.Topic("Heart Failure Management", "101"))
        every { searchRepository.searchTopics("heart", Audience.ALL) } returns expectedResults
        val viewModel = createViewModel()

        viewModel.search("heart")
        advanceUntilIdle()
        assertEquals(expectedResults, viewModel.searchResults.value)

        viewModel.onQueryChanged("")
        assertTrue(viewModel.searchResults.value.isEmpty())
        assertTrue(viewModel.suggestions.value.isEmpty())
        assertNull(viewModel.searchNotice.value)
        assertFalse(viewModel.isLoading.value)
    }

    @Test
    fun `search auto-refines via suggestions on empty submit and surfaces anchor_fallback notice`() = runTest(testDispatcher) {
        val pneumoniaResults = listOf(SearchResult.Topic("Community-acquired pneumonia", "555"))
        every { searchRepository.searchTopicsWithMeta("pneumon", Audience.ALL) } returns SearchRepositoryOutcome(
            results = emptyList(),
            matchType = SearchDao.SearchMatchType.EMPTY,
            effectiveQuery = "pneumon"
        )
        every { searchRepository.getSuggestions("pneumon") } returns listOf("pneumonia")
        every { searchRepository.searchTopics("pneumonia", Audience.ALL) } returns pneumoniaResults

        val viewModel = createViewModel()
        viewModel.search("pneumon")
        advanceUntilIdle()

        assertEquals(pneumoniaResults, viewModel.searchResults.value)
        assertEquals("Showing results for 'pneumonia'", viewModel.searchNotice.value)

        val ibuprofenResults = listOf(SearchResult.Topic("Ibuprofen: Drug information", "777"))
        every { searchRepository.searchTopicsWithMeta("warfarin ibuprofen", Audience.ALL) } returns SearchRepositoryOutcome(
            results = ibuprofenResults,
            matchType = SearchDao.SearchMatchType.ANCHOR_FALLBACK,
            effectiveQuery = "ibuprofen",
            droppedTokens = listOf("warfarin")
        )

        viewModel.search("warfarin ibuprofen")
        advanceUntilIdle()

        assertEquals(ibuprofenResults, viewModel.searchResults.value)
        assertEquals("Showing results for 'ibuprofen' (unmatched: warfarin)", viewModel.searchNotice.value)
    }

    @Test
    fun `onSearchModeChanged switches to FULL_TEXT and queries searchFullText with snippets`() = runTest(testDispatcher) {
        val ftsResults = listOf(
            SearchResult.Topic(
                title = "Management of chronic constipation in adults",
                topicId = "2636",
                sectionId = "H3894129084",
                sectionTitle = "High-fiber foods",
                snippet = "Dietary fiber from fruits and prunes..."
            ),
            SearchResult.Graphic(
                title = "Amount of fiber in different foods",
                graphicId = "122822",
                subtype = "graphic_table",
                parentTopicTitle = "Management of chronic constipation in adults",
                snippet = "Prunes | 1 cup | 12.4 g"
            )
        )
        every { searchRepository.hasFtsDatabase() } returns true
        every { searchRepository.searchFullText("fiber foods", Audience.ALL) } returns ftsResults

        val viewModel = createViewModel()
        assertTrue(viewModel.isFullTextAvailable)

        viewModel.searchQueryState.value = "fiber foods"
        viewModel.onSearchModeChanged(SearchViewModel.SearchMode.FULL_TEXT)
        advanceUntilIdle()

        assertEquals(SearchViewModel.SearchMode.FULL_TEXT, viewModel.selectedSearchMode.value)
        assertEquals(ftsResults, viewModel.searchResults.value)
        verify(exactly = 1) { searchRepository.searchFullText("fiber foods", Audience.ALL) }
    }

    @Test
    fun `buildHighlightedSnippet styles delimited matches and strips stray delimiters`() {
        val color = Color.Blue
        val annotated = buildHighlightedSnippet("Eat \u0001prunes\u0002 and \u0001apples\u0002 daily\u0002", color)
        assertEquals("Eat prunes and apples daily", annotated.text)
        assertEquals(2, annotated.spanStyles.size)
        assertTrue(annotated.spanStyles.all { it.item.fontWeight == FontWeight.SemiBold && it.item.color == color })
        assertEquals("prunes", annotated.text.substring(annotated.spanStyles[0].start, annotated.spanStyles[0].end))
        assertEquals("apples", annotated.text.substring(annotated.spanStyles[1].start, annotated.spanStyles[1].end))
    }
}
