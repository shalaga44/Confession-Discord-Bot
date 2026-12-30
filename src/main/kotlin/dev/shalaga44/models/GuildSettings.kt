package dev.shalaga44.models

data class GuildSettings(
    val guildId: Long,
    val confessionChannelId: Long,
    val reviewEnabled: Boolean,
    val loggingChannelId: Long?,
    val moderatorRoleIds: List<Long>,
    val additionalChannelIds: List<Long> = emptyList()
) {

    val confessionChannelIds: List<Long>
        get() = (listOf(confessionChannelId) + additionalChannelIds).distinct()

    fun resolveTargetChannel(requested: String?): Long? =
        if (requested == null) {
            confessionChannelId
        } else {
            requested.toLongOrNull()
                ?.takeIf { it in confessionChannelIds }
        }
}