package com.clinref.app.repository

import com.clinref.app.data.ContentDao
import com.clinref.app.data.SearchDao
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ContentRepositoryTest {

    private val contentDao: ContentDao = mockk(relaxed = true)
    private val searchDao: SearchDao = mockk(relaxed = true)

    @Test
    fun `caches topic content per trimmed id`() {
        every { contentDao.getTopicContent("100") } returns ContentDao.TopicContent(
            bodyHtml = "<p>Body</p>",
            title = "Atrial Fibrillation"
        )
        val repo = ContentRepository(contentDao, searchDao)

        val first = repo.getTopicContent("100")
        val second = repo.getTopicContent(" 100 ")

        verify(exactly = 1) { contentDao.getTopicContent("100") }
        assertSame(first, second)
        assertEquals("Atrial Fibrillation", first?.title)
    }

    @Test
    fun `evicts eldest entry beyond capacity and keeps recent entries`() {
        every { contentDao.getTopicContent(any()) } answers {
            val id = firstArg<String>()
            ContentDao.TopicContent(bodyHtml = "<p>$id</p>", title = "Topic $id")
        }
        val repo = ContentRepository(contentDao, searchDao)
        val cap = ContentRepository.MAX_CACHED_TOPICS

        (1..cap).forEach { repo.getTopicContent(it.toString()) }
        // Touch entry 1 so entry 2 becomes the least-recently-used item.
        repo.getTopicContent("1")
        repo.getTopicContent((cap + 1).toString())

        repo.getTopicContent("1")
        repo.getTopicContent("2")

        verify(exactly = 1) { contentDao.getTopicContent("1") }
        verify(exactly = 2) { contentDao.getTopicContent("2") }
    }

    @Test
    fun `does not cache null misses`() {
        every { contentDao.getTopicContent("999") } returns null
        val repo = ContentRepository(contentDao, searchDao)

        assertNull(repo.getTopicContent("999"))
        assertNull(repo.getTopicContent("999"))

        verify(exactly = 2) { contentDao.getTopicContent("999") }
    }
}
