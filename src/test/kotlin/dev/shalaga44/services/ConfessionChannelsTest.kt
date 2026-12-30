package dev.shalaga44.services

import dev.shalaga44.storage.tables.ConfessionChannelsTable
import dev.shalaga44.storage.tables.GuildSettingsTable
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.transaction
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfessionChannelsTest {

    private val service = GuildConfigService()

    @BeforeTest
    fun createDatabase() {
        val file = File.createTempFile("confessions", ".db").apply { deleteOnExit() }

        Database.connect("jdbc:sqlite:${file.absolutePath}", driver = "org.sqlite.JDBC")

        transaction {
            SchemaUtils.create(GuildSettingsTable, ConfessionChannelsTable)
        }

        service.configureChannel(GUILD, MAIN)
    }

    private fun settings(guildId: Long = GUILD) =
        service.getSettings(guildId) ?: error("missing settings")

    @Test
    fun `default channel is used when none is requested`() {
        service.addConfessionChannel(GUILD, EXTRA)

        assertEquals(MAIN, settings().resolveTargetChannel(null))
        assertEquals(listOf(MAIN, EXTRA), settings().confessionChannelIds)
    }

    @Test
    fun `only configured channels can be requested`() {
        service.addConfessionChannel(GUILD, EXTRA)

        assertEquals(EXTRA, settings().resolveTargetChannel(EXTRA.toString()))
        assertEquals(MAIN, settings().resolveTargetChannel(MAIN.toString()))
        assertNull(settings().resolveTargetChannel("999"))
        assertNull(settings().resolveTargetChannel("#memes"))
        assertNull(settings().resolveTargetChannel(""))
    }

    @Test
    fun `a channel is only added once`() {
        assertTrue(service.addConfessionChannel(GUILD, EXTRA))
        assertFalse(service.addConfessionChannel(GUILD, EXTRA))
        assertFalse(service.addConfessionChannel(GUILD, MAIN))
    }

    @Test
    fun `removing leaves the default in place`() {
        service.addConfessionChannel(GUILD, EXTRA)

        assertTrue(service.removeConfessionChannel(GUILD, EXTRA))
        assertFalse(service.removeConfessionChannel(GUILD, EXTRA))
        assertFalse(service.removeConfessionChannel(GUILD, MAIN))
        assertEquals(listOf(MAIN), settings().confessionChannelIds)
    }

    @Test
    fun `making an extra channel the default lists it once`() {
        service.addConfessionChannel(GUILD, EXTRA)
        service.configureChannel(GUILD, EXTRA)

        assertEquals(EXTRA, settings().confessionChannelId)
        assertEquals(emptyList(), settings().additionalChannelIds)
    }

    @Test
    fun `channels are kept per guild`() {
        service.configureChannel(OTHER_GUILD, 30)
        service.addConfessionChannel(GUILD, EXTRA)

        assertEquals(listOf(30L), settings(OTHER_GUILD).confessionChannelIds)
        assertFalse(service.removeConfessionChannel(OTHER_GUILD, EXTRA))
        assertNull(settings(OTHER_GUILD).resolveTargetChannel(EXTRA.toString()))
    }

    private companion object {
        const val GUILD = 1L
        const val OTHER_GUILD = 2L
        const val MAIN = 10L
        const val EXTRA = 20L
    }
}
