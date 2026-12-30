package dev.shalaga44.bot

import dev.kord.common.entity.Permission
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.channel.Channel
import dev.kord.core.entity.channel.TopGuildChannel
import dev.kord.core.entity.channel.GuildChannel
import dev.kord.core.entity.channel.thread.ThreadChannel
import dev.kord.core.supplier.EntitySupplyStrategy
import dev.shalaga44.models.GuildSettings
import dev.shalaga44.services.GuildConfigService
import kotlin.time.Clock

data class ChannelChoice(
    val id: Long,
    val name: String,
    val isDefault: Boolean
) {
    val label: String
        get() = (if (isDefault) "#$name (default)" else "#$name").take(100)
}

data class ServerChoice(
    val id: Long,
    val name: String,
    val channels: List<ChannelChoice>
)

class ConfessionDestinations(
    private val kord: Kord,
    private val guildConfigService: GuildConfigService
) {

    suspend fun channelOrNull(channelId: Long): Channel? {
        val channel =
            runCatching {
                kord.getChannel(Snowflake(channelId))
            }.getOrNull()
                ?: return null

        val flags =
            channel.data.flags.value?.code ?: 0

        return channel.takeIf { flags and OBFUSCATED_CHANNEL_FLAG == 0 }
    }

    suspend fun channelChoices(settings: GuildSettings): List<ChannelChoice> =
        settings.confessionChannelIds.mapNotNull { channelId ->
            val name =
                (channelOrNull(channelId) as? GuildChannel)?.name
                    ?: return@mapNotNull null

            ChannelChoice(
                id = channelId,
                name = name,
                isDefault = channelId == settings.confessionChannelId
            )
        }

    suspend fun serversFor(userId: Snowflake): List<ServerChoice> =
        guildConfigService.getAllSettings()
            .mapNotNull { serverFor(userId, it) }
            .sortedBy { it.name.lowercase() }

    suspend fun serverFor(
        userId: Snowflake,
        guildId: Long
    ): ServerChoice? =
        guildConfigService.getSettings(guildId)
            ?.let { serverFor(userId, it) }

    private suspend fun serverFor(
        userId: Snowflake,
        settings: GuildSettings
    ): ServerChoice? =
        runCatching {
            val guild =
                kord.getGuildOrNull(Snowflake(settings.guildId))
                    ?: return null

            val member =
                guild.withStrategy(EntitySupplyStrategy.rest)
                    .getMemberOrNull(userId)
                    ?: return null

            val timedOut =
                member.communicationDisabledUntil
                    ?.let { it > Clock.System.now() } == true

            if (member.isPending || timedOut) {
                return null
            }

            val channels =
                channelChoices(settings)
                    .filter { canView(userId, it.id) }

            if (channels.isEmpty()) {
                return null
            }

            ServerChoice(
                id = settings.guildId,
                name = guild.name,
                channels = channels
            )
        }.onFailure {
            println("Could not check server ${settings.guildId} for a direct message: ${it.message}")
        }.getOrNull()

    private suspend fun canView(
        userId: Snowflake,
        channelId: Long
    ): Boolean {
        val channel =
            channelOrNull(channelId)

        val permissionSource =
            if (channel is ThreadChannel) {
                channelOrNull(channel.parentId.value.toLong())
            } else {
                channel
            } as? TopGuildChannel
                ?: return false

        return Permission.ViewChannel in
            permissionSource.withStrategy(EntitySupplyStrategy.rest)
                .getEffectivePermissions(userId)
    }

    private companion object {
        const val OBFUSCATED_CHANNEL_FLAG = 1 shl 17
    }
}
