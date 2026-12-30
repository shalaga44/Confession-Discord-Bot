package dev.shalaga44.services

import dev.shalaga44.storage.tables.ConfessionChannelsTable
import dev.shalaga44.storage.tables.ConfessionsTable
import dev.shalaga44.storage.tables.GuildSettingsTable
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ConfessionNumberingTest {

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

    private fun confess() =
        service.createConfession(
            guildId = GUILD,
            channelId = CHANNEL,
            authorId = 1,
            content = "hello",
            imageUrl = null,
            messageId = 0L
        )

    private fun existingConfession(number: Int) {
        transaction {
            ConfessionsTable.insert {
                it[guildId] = GUILD
                it[publicConfessionId] = number
                it[channelId] = CHANNEL
                it[authorId] = 1
                it[content] = "old"
                it[messageId] = number.toLong()
                it[createdAt] = 0
            }
        }
    }

    @Test
    fun `numbers count up from one`() {
        assertEquals(1, confess().publicConfessionId)
        Thread.sleep(2)
        assertEquals(2, confess().publicConfessionId)
    }

    @Test
    fun `a counter that fell behind skips past the numbers already used`() {
        existingConfession(1)
        existingConfession(16)

        assertEquals(17, confess().publicConfessionId)
        Thread.sleep(2)
        assertEquals(18, confess().publicConfessionId)
    }

    private companion object {
        const val GUILD = 1L
        const val CHANNEL = 10L
    }
}
