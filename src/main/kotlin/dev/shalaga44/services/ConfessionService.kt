package dev.shalaga44.services

import dev.shalaga44.models.Confession
import dev.shalaga44.models.ReviewStatus
import dev.shalaga44.storage.tables.ConfessionsTable
import dev.shalaga44.storage.tables.GuildSettingsTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction

class ConfessionService {

    fun createConfession(
        guildId: Long,
        channelId: Long,
        authorId: Long,
        content: String,
        imageUrl: String?,
        parentConfessionId: Int? = null,
        messageId: Long,
        spoilerImage: Boolean = true,
        hideCodename: Boolean = true
    ): Confession {
        return transaction {
            val currentCounter =
                GuildSettingsTable
                    .select(GuildSettingsTable.nextConfessionId)
                    .where {
                        GuildSettingsTable.id eq guildId
                    }
                    .firstOrNull()
                    ?.get(GuildSettingsTable.nextConfessionId)
                    ?: error(
                        "Guild is not configured. Run /config channel first."
                    )

            val highestNumber =
                ConfessionsTable
                    .select(ConfessionsTable.publicConfessionId.max())
                    .where {
                        ConfessionsTable.guildId eq guildId
                    }
                    .firstOrNull()
                    ?.get(ConfessionsTable.publicConfessionId.max())
                    ?: 0

            val number =
                maxOf(currentCounter, highestNumber + 1)

            GuildSettingsTable.update({
                GuildSettingsTable.id eq guildId
            }) {
                it[nextConfessionId] = number + 1
            }

            val createdAt = System.currentTimeMillis()

            val persistedMessageId =
                if (messageId == 0L) {
                    -createdAt
                } else {
                    messageId
                }

            ConfessionsTable.insert {
                it[ConfessionsTable.guildId] = guildId
                it[publicConfessionId] = number
                it[ConfessionsTable.channelId] = channelId
                it[ConfessionsTable.authorId] = authorId
                it[ConfessionsTable.content] = content
                it[ConfessionsTable.imageUrl] = imageUrl
                it[ConfessionsTable.parentConfessionId] = parentConfessionId
                it[ConfessionsTable.messageId] = persistedMessageId
                it[ConfessionsTable.createdAt] = createdAt
                it[ConfessionsTable.spoilerImage] = spoilerImage
                it[ConfessionsTable.hideCodename] = hideCodename
            }

            getConfession(
                guildId = guildId,
                publicConfessionId = number
            )
                ?: error("Failed to create confession")
        }
    }

    fun getConfession(
        guildId: Long,
        publicConfessionId: Int
    ): Confession? {
        return transaction {
            ConfessionsTable
                .selectAll()
                .where {
                    (ConfessionsTable.guildId eq guildId) and
                        (ConfessionsTable.publicConfessionId eq publicConfessionId)
                }
                .firstOrNull()
                ?.toConfession()
        }
    }

    fun getConfessionByMessageId(
        guildId: Long,
        messageId: Long
    ): Confession? {
        return transaction {
            ConfessionsTable
                .selectAll()
                .where {
                    (ConfessionsTable.guildId eq guildId) and
                        (ConfessionsTable.messageId eq messageId)
                }
                .firstOrNull()
                ?.toConfession()
        }
    }

    fun getConfessionById(
        confessionId: Int
    ): Confession? {
        return transaction {
            ConfessionsTable
                .selectAll()
                .where {
                    ConfessionsTable.id eq confessionId
                }
                .firstOrNull()
                ?.toConfession()
        }
    }

    fun markPendingReview(
        confessionId: Int,
        channelId: Long,
        messageId: Long
    ) {
        transaction {
            ConfessionsTable.update({
                ConfessionsTable.id eq confessionId
            }) {
                it[reviewStatus] = ReviewStatus.PENDING
                it[reviewChannelId] = channelId
                it[reviewMessageId] = messageId
            }
        }
    }

    fun setReviewStatus(
        confessionId: Int,
        status: ReviewStatus
    ) {
        transaction {
            ConfessionsTable.update({
                ConfessionsTable.id eq confessionId
            }) {
                it[reviewStatus] = status
            }
        }
    }

    fun getPendingReviews(
        guildId: Long,
        createdBefore: Long
    ): List<Confession> {
        return transaction {
            ConfessionsTable
                .selectAll()
                .where {
                    (ConfessionsTable.guildId eq guildId) and
                        (ConfessionsTable.reviewStatus eq ReviewStatus.PENDING) and
                        (ConfessionsTable.createdAt less createdBefore)
                }
                .map {
                    it.toConfession()
                }
        }
    }

    fun updateMessageId(
        confessionId: Int,
        messageId: Long
    ) {
        transaction {
            ConfessionsTable.update({
                ConfessionsTable.id eq confessionId
            }) {
                it[ConfessionsTable.messageId] = messageId
            }
        }
    }

    fun recent(limit: Int = 20): List<Confession> {
        return transaction {
            ConfessionsTable
                .selectAll()
                .orderBy(ConfessionsTable.createdAt, SortOrder.DESC)
                .limit(limit)
                .map {
                    it.toConfession()
                }
        }
    }

    private fun ResultRow.toConfession(): Confession {
        return Confession(
            id = this[ConfessionsTable.id].value,
            publicConfessionId = this[ConfessionsTable.publicConfessionId],
            guildId = this[ConfessionsTable.guildId],
            channelId = this[ConfessionsTable.channelId],
            authorId = this[ConfessionsTable.authorId],
            content = this[ConfessionsTable.content],
            imageUrl = this[ConfessionsTable.imageUrl],
            parentConfessionId = this[ConfessionsTable.parentConfessionId],
            messageId = this[ConfessionsTable.messageId],
            createdAt = this[ConfessionsTable.createdAt],
            deleted = this[ConfessionsTable.deleted],
            spoilerImage = this[ConfessionsTable.spoilerImage],
            hideCodename = this[ConfessionsTable.hideCodename],
            reviewStatus = this[ConfessionsTable.reviewStatus],
            reviewChannelId = this[ConfessionsTable.reviewChannelId],
            reviewMessageId = this[ConfessionsTable.reviewMessageId]
        )
    }
}