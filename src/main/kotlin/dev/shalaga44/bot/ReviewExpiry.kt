package dev.shalaga44.bot

import dev.kord.common.Color
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.MessageBehavior
import dev.kord.core.behavior.channel.createMessage
import dev.kord.core.behavior.edit
import dev.kord.rest.builder.message.embed
import dev.shalaga44.embeds.ConfessionEmbedFactory
import dev.shalaga44.models.Confession
import dev.shalaga44.models.ReviewStatus
import dev.shalaga44.services.ConfessionService
import dev.shalaga44.util.displayColor
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class ReviewExpiry(
    private val kord: Kord,
    private val confessionService: ConfessionService
) {

    private val sweeping = ConcurrentHashMap.newKeySet<Long>()
    private val deciding = ConcurrentHashMap.newKeySet<Int>()

    suspend fun exclusively(
        confessionId: Int,
        decision: suspend () -> Unit
    ): Boolean {
        if (!deciding.add(confessionId)) {
            return false
        }

        try {
            decision()
        } finally {
            deciding.remove(confessionId)
        }

        return true
    }

    fun sweepInBackground(guildId: Long) {
        if (!sweeping.add(guildId)) {
            return
        }

        kord.launch {
            try {
                sweep(guildId)
            } catch (e: Exception) {
                println("Could not expire old reviews in server $guildId: ${e.message}")
                e.printStackTrace()
            } finally {
                sweeping.remove(guildId)
            }
        }
    }

    private suspend fun sweep(guildId: Long) {
        val expired =
            confessionService.getPendingReviews(
                guildId = guildId,
                createdBefore = cutoff().toEpochMilliseconds()
            )

        for (pending in expired) {
            runCatching {
                exclusively(pending.id) {
                    val confession =
                        confessionService.getConfessionById(pending.id)

                    if (confession?.awaitsReview == true) {
                        expire(confession, reviewCard(confession))
                    }
                }
            }.onFailure {
                println("Could not expire review ${pending.id}: ${it.message}")
            }
        }
    }

    private fun reviewCard(confession: Confession): MessageBehavior? {
        val channelId = confession.reviewChannelId ?: return null
        val messageId = confession.reviewMessageId ?: return null

        return MessageBehavior(
            channelId = Snowflake(channelId),
            messageId = Snowflake(messageId),
            kord = kord
        )
    }

    private suspend fun expire(
        confession: Confession,
        card: MessageBehavior?
    ) {
        reject(
            card = card,
            confession = confession,
            reviewer = kord.selfId,
            reason = EXPIRED_REASON
        )
    }

    suspend fun reject(
        card: MessageBehavior?,
        confession: Confession,
        reviewer: Snowflake,
        reason: String
    ) {
        confessionService.setReviewStatus(confession.id, ReviewStatus.REJECTED)

        val reviewedAt =
            "<t:${Clock.System.now().epochSeconds}:F>"

        val authorColor =
            runCatching {
                kord.getUser(Snowflake(confession.authorId))
                    ?.asMember(Snowflake(confession.guildId))
                    ?.displayColor()
            }.getOrNull()

        runCatching {
            card?.edit {
                embed {
                    ConfessionEmbedFactory
                        .buildConfessionEmbed(
                            confessionId = confession.id,
                            content = confession.content,
                            authorId = confession.authorId,
                            embedColor = authorColor
                        )
                        .invoke(this)

                    field {
                        name = "Destination"
                        value = "<#${confession.channelId}>"
                        inline = true
                    }

                    field {
                        name = "Reviewed By"
                        value = "<@${reviewer.value}>"
                        inline = true
                    }

                    field {
                        name = "Reviewed At"
                        value = reviewedAt
                        inline = true
                    }

                    field {
                        name = "Reason"
                        value = reason
                    }

                    footer {
                        text = "Rejected"
                    }
                }

                components = mutableListOf()
            }
        }.onFailure {
            println("Could not update the review card for ${confession.id}: ${it.message}")
        }

        notifyAuthor(confession, reason)
    }

    private suspend fun notifyAuthor(
        confession: Confession,
        reason: String
    ) {
        runCatching {
            kord.getUser(Snowflake(confession.authorId))
                ?.getDmChannel()
                ?.createMessage {
                    embed {
                        title = "Confession Denied"
                        description =
                            """
                            Your confession has been denied in <#${confession.channelId}>.

                            "${confession.content}"
                            """.trimIndent()

                        field {
                            name = "Reason"
                            value = reason
                        }

                        color = Color(0xED4245)

                        footer {
                            text = "Confession #${confession.publicConfessionId}"
                        }
                    }
                }
        }
    }

    private fun cutoff(): Instant = Clock.System.now() - MAX_AGE

    private companion object {
        val MAX_AGE = 30.days

        const val EXPIRED_REASON = "Message expired"
    }
}
