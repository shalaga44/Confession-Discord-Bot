package dev.shalaga44.storage.tables

import org.jetbrains.exposed.sql.Table

object ConfessionChannelsTable : Table("confession_channels") {
    val guildId = long("guild_id")
    val channelId = long("channel_id")

    override val primaryKey = PrimaryKey(guildId, channelId)
}
