package dev.shalaga44.storage.tables

import dev.shalaga44.models.ReviewStatus
import org.jetbrains.exposed.dao.id.IntIdTable

object ConfessionsTable : IntIdTable("confessions") {
    val guildId = long("guild_id")
    val publicConfessionId = integer("public_confession_id")
    val channelId = long("channel_id")
    val authorId = long("author_id")
    val content = text("content")
    val imageUrl = text("image_url").nullable()
    val parentConfessionId = integer("parent_confession_id").nullable()
    val messageId = long("message_id")
    val createdAt = long("created_at")
    val deleted = bool("deleted").default(false)
    val spoilerImage = bool("spoiler_image").default(true)
    val hideCodename = bool("hide_codename").default(true)
    val reviewStatus = enumerationByName<ReviewStatus>("review_status", 16).nullable()
    val reviewChannelId = long("review_channel_id").nullable()
    val reviewMessageId = long("review_message_id").nullable()

    init {
        index(
            isUnique = true,
            columns = arrayOf(guildId, publicConfessionId)
        )

        index(
            isUnique = true,
            columns = arrayOf(guildId, messageId)
        )

        index(
            customIndexName = "idx_confessions_pending_review",
            isUnique = false,
            guildId,
            reviewStatus,
            createdAt
        )
    }
}