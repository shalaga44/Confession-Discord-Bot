package dev.shalaga44.models

data class Confession(
    val id: Int,
    val publicConfessionId: Int,
    val guildId: Long,
    val channelId: Long,
    val authorId: Long,
    val content: String,
    val imageUrl: String?,
    val parentConfessionId: Int?,
    val messageId: Long,
    val createdAt: Long,
    val deleted: Boolean,
    val spoilerImage: Boolean = true,
    val hideCodename: Boolean = true,
    val reviewStatus: ReviewStatus? = null,
    val reviewChannelId: Long? = null,
    val reviewMessageId: Long? = null
) {
    val awaitsReview: Boolean
        get() = reviewStatus == ReviewStatus.PENDING || (reviewStatus == null && messageId <= 0)
}