package dev.shalaga44.services

import dev.shalaga44.models.ReviewStatus
import dev.shalaga44.storage.tables.ConfessionChannelsTable
import dev.shalaga44.storage.tables.ConfessionsTable
import dev.shalaga44.storage.tables.GuildSettingsTable
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.transaction
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewTrackingTest {

    private val service = ConfessionService()

    @BeforeTest
    fun createDatabase() {
        val file = File.createTempFile("confessions", ".db").apply { deleteOnExit() }

        Database.connect("jdbc:sqlite:${file.absolutePath}", driver = "org.sqlite.JDBC")

        transaction {
            SchemaUtils.create(GuildSettingsTable, ConfessionChannelsTable, ConfessionsTable)
        }

        GuildConfigService().configureChannel(GUILD, CHANNEL)
    }

    private fun submit(): Int {
        Thread.sleep(2)

        return service.createConfession(
            guildId = GUILD,
            channelId = CHANNEL,
            authorId = 1,
            content = "hello",
            imageUrl = null,
            messageId = 0L
        ).id
    }

    private fun pendingIds(createdBefore: Long = Long.MAX_VALUE) =
        service.getPendingReviews(GUILD, createdBefore).map { it.id }

    @Test
    fun `only submissions marked pending are listed`() {
        val waiting = submit()
        val untracked = submit()
        service.markPendingReview(waiting, channelId = 5, messageId = 6)

        assertEquals(listOf(waiting), pendingIds())
        assertEquals(emptyList(), pendingIds(createdBefore = 0))
        assertEquals(5L, service.getConfessionById(waiting)?.reviewChannelId)
        assertEquals(6L, service.getConfessionById(waiting)?.reviewMessageId)
        assertTrue(service.getConfessionById(untracked)!!.awaitsReview)
    }

    @Test
    fun `a decided submission leaves the queue`() {
        val approved = submit()
        val rejected = submit()
        service.markPendingReview(approved, 5, 6)
        service.markPendingReview(rejected, 5, 7)

        service.setReviewStatus(approved, ReviewStatus.APPROVED)
        service.setReviewStatus(rejected, ReviewStatus.REJECTED)

        assertEquals(emptyList(), pendingIds())
        assertFalse(service.getConfessionById(approved)!!.awaitsReview)
        assertFalse(service.getConfessionById(rejected)!!.awaitsReview)
    }

    private companion object {
        const val GUILD = 1L
        const val CHANNEL = 10L
    }
}
