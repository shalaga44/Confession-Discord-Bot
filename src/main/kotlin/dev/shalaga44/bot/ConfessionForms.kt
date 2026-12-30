package dev.shalaga44.bot

import dev.kord.common.entity.ComponentType
import dev.kord.common.entity.DiscordChatComponent
import dev.kord.common.entity.DiscordComponent
import dev.kord.common.entity.DiscordModal
import dev.kord.common.entity.DiscordModalComponent
import dev.kord.common.entity.DiscordSelectOption
import dev.kord.common.entity.TextInputStyle
import dev.kord.common.entity.optional.Optional
import dev.kord.common.entity.optional.OptionalBoolean
import dev.kord.core.entity.interaction.ModalSubmitInteraction
import dev.kord.rest.builder.component.SelectOptionBuilder
import dev.kord.rest.builder.interaction.ModalBuilder

const val CONFESSION_CHANNEL_FIELD = "confession-channel"
const val CONFESSION_CONTENT_FIELD = "confession-content"
const val CONFESSION_IMAGE_FIELD = "confession-image"
const val REPLY_CONTENT_FIELD = "reply-content"
const val REPLY_TARGET_FIELD = "reply-message-id"
const val REPLY_IMAGE_FIELD = "reply-image"

private const val SUBMISSION_OPTIONS_FIELD = "submission-options"
private const val SPOILER_OPTION = "spoiler"
private const val HIDE_CODENAME_OPTION = "hide-codename"

data class SubmissionOptions(
    val spoilerImage: Boolean = true,
    val hideCodename: Boolean = true
)

const val MAX_DROPDOWN_OPTIONS = 25

fun confessionModal(
    title: String,
    customId: String,
    channels: List<ChannelChoice>,
    selectedChannelId: Long?
): DiscordModal {
    val modal =
        ModalBuilder(title, customId)
            .apply { confessionForm(channels, selectedChannelId) }
            .toRequest()

    return modal.copy(
        components = modal.components.map { it.withOptionalDropdown() }
    )
}

private fun DiscordComponent.withOptionalDropdown(): DiscordComponent {
    val field =
        this as? DiscordModalComponent
            ?: return this

    val dropdown =
        (field.component.value as? DiscordChatComponent)
            ?.takeIf { it.type == ComponentType.StringSelect }
            ?: return this

    return field.copy(
        component = Optional(dropdown.copy(required = OptionalBoolean.Value(false)))
    )
}

private fun ModalBuilder.confessionForm(
    channels: List<ChannelChoice>,
    selectedChannelId: Long?
) {
    label("Confession") {
        textInput(TextInputStyle.Paragraph, CONFESSION_CONTENT_FIELD) {
            required = true
            placeholder = "Write your anonymous confession"
            allowedLength = 1..4000
        }
    }

    imageField(CONFESSION_IMAGE_FIELD)
    optionsField()

    if (channels.size > 1) {
        val shown =
            channels
                .sortedByDescending { it.id == selectedChannelId }
                .take(MAX_DROPDOWN_OPTIONS)

        label("Post in") {
            stringSelect(CONFESSION_CHANNEL_FIELD) {
                allowedValues = 0..1

                shown.forEach { channel ->
                    options.add(
                        SelectOptionBuilder(channel.label, channel.id.toString())
                            .apply { default = channel.id == selectedChannelId }
                    )
                }
            }
        }
    }
}

fun ModalBuilder.replyForm(targetMessageId: Long) {
    label("Reply") {
        textInput(TextInputStyle.Paragraph, REPLY_CONTENT_FIELD) {
            required = true
            placeholder = "Write your anonymous reply"
            allowedLength = 0..2000
        }
    }

    label("Message To Reply To") {
        textInput(TextInputStyle.Short, REPLY_TARGET_FIELD) {
            required = false
            value = targetMessageId.toString()
            placeholder = "Message ID or Discord message link"
        }
    }

    imageField(REPLY_IMAGE_FIELD)
    optionsField()
}

fun ModalSubmitInteraction.submissionOptions(): SubmissionOptions {
    val ticked =
        checkboxGroups[SUBMISSION_OPTIONS_FIELD]?.values
            ?: return SubmissionOptions()

    return SubmissionOptions(
        spoilerImage = SPOILER_OPTION in ticked,
        hideCodename = HIDE_CODENAME_OPTION in ticked
    )
}

private fun ModalBuilder.optionsField() {
    label("Options") {
        checkboxGroup(SUBMISSION_OPTIONS_FIELD) {
            options =
                mutableListOf(
                    tickedOption("Hide content", SPOILER_OPTION),
                    tickedOption("Hide codename", HIDE_CODENAME_OPTION)
                )
            required = false
            minValues = 0
            maxValues = 2
        }
    }
}

private fun tickedOption(
    label: String,
    value: String
) = DiscordSelectOption(
    label = label,
    value = value,
    default = OptionalBoolean.Value(true)
)

private fun ModalBuilder.imageField(customId: String) {
    label("Image (optional)") {
        fileUpload(customId) {
            required = false
            maxValues = 1
        }
    }
}
