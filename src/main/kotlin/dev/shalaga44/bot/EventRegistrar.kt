package dev.shalaga44.bot

import dev.kord.common.entity.Permission
import dev.kord.common.entity.Permissions
import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.behavior.channel.asChannelOf
import dev.kord.core.behavior.channel.createMessage
import dev.kord.core.behavior.edit
import dev.kord.core.behavior.interaction.response.edit
import dev.kord.core.behavior.interaction.response.respond
import dev.kord.core.behavior.interaction.modal
import dev.kord.core.behavior.interaction.respondEphemeral
import dev.kord.core.behavior.interaction.suggestString
import dev.kord.core.entity.Attachment
import dev.kord.core.entity.Message
import dev.kord.core.entity.channel.GuildChannel
import dev.kord.core.entity.channel.GuildMessageChannel
import dev.kord.core.entity.channel.MessageChannel
import dev.kord.core.entity.channel.TextChannel
import dev.kord.core.entity.channel.thread.ThreadChannel
import dev.kord.core.entity.interaction.ActionInteraction
import dev.kord.core.entity.interaction.ButtonInteraction
import dev.kord.core.entity.interaction.GuildAutoCompleteInteraction
import dev.kord.core.entity.interaction.GuildInteraction
import dev.kord.core.entity.interaction.Interaction
import dev.kord.core.entity.interaction.SubCommand
import dev.kord.core.event.gateway.ReadyEvent
import dev.kord.core.event.guild.GuildCreateEvent
import dev.kord.core.event.interaction.AutoCompleteInteractionCreateEvent
import dev.kord.core.event.interaction.ButtonInteractionCreateEvent
import dev.kord.core.event.interaction.ChatInputCommandInteractionCreateEvent
import dev.kord.core.event.interaction.SelectMenuInteractionCreateEvent
import dev.kord.core.event.interaction.ModalSubmitInteractionCreateEvent
import dev.kord.core.on
import dev.kord.rest.builder.component.actionRow
import dev.kord.rest.builder.component.*
import dev.kord.rest.builder.message.EmbedBuilder
import dev.kord.rest.builder.message.embed
import dev.shalaga44.embeds.ConfessionEmbedFactory
import dev.shalaga44.embeds.HelpEmbedFactory
import dev.shalaga44.services.ConfessionService
import dev.shalaga44.services.GuildConfigService
import dev.shalaga44.services.ModerationService
import dev.shalaga44.services.ReplyService
import dev.shalaga44.util.displayColor
import dev.shalaga44.util.stableEmojiIdentity
import dev.shalaga44.util.ImageUtil
import dev.shalaga44.util.CrashReporter
import io.ktor.client.request.forms.*
import dev.kord.rest.request.KtorRequestException
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import java.util.concurrent.ConcurrentHashMap
import java.time.Instant

private data class PendingConfession(
    val authorId: Snowflake,
    val content: String,
    val imageUrl: String?,
    val createdAt: Long = System.currentTimeMillis()
)

private const val PENDING_CONFESSION_MILLIS = 15 * 60 * 1000L

private const val SERVER_DROPDOWN = "dm-server:"
private const val CHANNEL_DROPDOWN = "dm-channel:"

private const val BEING_REVIEWED =
    "Someone else is reviewing this submission right now."

private const val ALREADY_REVIEWED =
    "This submission has already been reviewed."

private const val UNSUPPORTED_IMAGE =
    "That file type is not supported. Use a PNG, JPEG, WEBP or GIF image."

private val Interaction.guildId: Snowflake?
    get() {
        return (this as? GuildInteraction)?.guildId
    }

class EventRegistrar(
    private val kord: Kord,
    ownerId: Long
) {

    private val confessionService = ConfessionService()
    private val crashReporter =
        CrashReporter(
            kord = kord,
            ownerId = ownerId
        )
    private val moderationService = ModerationService()
    private val guildConfigService = GuildConfigService()
    private val replyService = ReplyService(confessionService)
    private val destinations = ConfessionDestinations(kord, guildConfigService)
    private val reviewExpiry = ReviewExpiry(kord, confessionService)
    private val pendingConfessions = ConcurrentHashMap<String, PendingConfession>()

    private suspend fun resolveMemberColor(
        guildId: Long,
        authorId: Long
    ) = kord.getUser(
        Snowflake(authorId)
    )
        ?.asMember(Snowflake(guildId))
        ?.displayColor()

    suspend fun register() {
        registerReadyListener()
        registerGuildJoinListener()
        registerInteractionListener()
        registerButtonListener()
        registerModalListener()
        registerAutoCompleteListener()
        registerDropdownListener()
    }

    private suspend fun registerAutoCompleteListener() {
        kord.on<AutoCompleteInteractionCreateEvent> {
            runCatching {
                suggestChannels()
            }.onFailure {
                println(
                    "Autocomplete failed: ${interaction.command.rootName} - ${it.message}"
                )

                it.printStackTrace()
            }
        }
    }

    private suspend fun AutoCompleteInteractionCreateEvent.suggestChannels() {
        val command = interaction.command

        val removing =
            command.rootName == "config" &&
                (command as? SubCommand)?.name == "removechannel"

        if (command.rootName != "confess" && !removing) {
            return
        }

        val settings =
            (interaction as? GuildAutoCompleteInteraction)
                ?.let { guildConfigService.getSettings(it.guildId.value.toLong()) }

        val channelIds =
            if (removing) {
                settings?.additionalChannelIds
            } else {
                settings?.confessionChannelIds
            }.orEmpty()

        val typed =
            interaction.focusedOption.value
                .trim()
                .removePrefix("#")

        val suggestions =
            channelIds.mapNotNull { channelId ->
                val name =
                    (destinations.channelOrNull(channelId) as? GuildChannel)?.name

                val label =
                    when {
                        name == null && removing -> "Unavailable channel ($channelId)"
                        name == null -> return@mapNotNull null
                        channelId == settings?.confessionChannelId -> "#$name (default)"
                        else -> "#$name"
                    }

                label.take(100) to channelId.toString()
            }
                .filter { (label, _) -> label.contains(typed, ignoreCase = true) }
                .take(MAX_DROPDOWN_OPTIONS)

        interaction.suggestString {
            suggestions.forEach { (label, value) ->
                choice(label, value)
            }
        }
    }

    private suspend fun registerDropdownListener() {
        kord.on<SelectMenuInteractionCreateEvent> {
            runCatching {
                val componentId = interaction.componentId

                if (componentId.startsWith(SERVER_DROPDOWN) ||
                    componentId.startsWith(CHANNEL_DROPDOWN)
                ) {
                    handleDirectDestination(componentId)
                }
            }.onFailure {
                println(
                    "Dropdown interaction failed: ${interaction.componentId} - ${it.message}"
                )

                it.printStackTrace()

                crashReporter.report(
                    context =
                        """
                        Event Type: SelectMenuInteractionCreateEvent
                        Component ID: ${interaction.componentId}
                        User: ${interaction.user.id.value}
                        """.trimIndent(),
                    throwable = it
                )

                interaction.reportFailure()
            }
        }
    }

    private suspend fun ChatInputCommandInteractionCreateEvent.startDirectConfession() {
        val message =
            interaction.command.strings["message"]
                ?: return

        val image =
            interaction.command.attachments["image"]

        val response =
            interaction.deferEphemeralResponse()

        val moderation =
            moderationService.moderate(message)

        val refusal =
            when {
                !moderation.accepted -> moderation.reason ?: "Message rejected"
                image != null && !isSupportedImage(image) -> UNSUPPORTED_IMAGE
                else -> null
            }

        if (refusal != null) {
            response.respond { content = refusal }
            return
        }

        val servers =
            destinations.serversFor(interaction.user.id)

        if (servers.isEmpty()) {
            response.respond {
                content =
                    "None of your servers has a confession channel you can post in."
            }

            return
        }

        val expired =
            System.currentTimeMillis() - PENDING_CONFESSION_MILLIS

        pendingConfessions.values.removeIf { it.createdAt < expired }

        val key =
            interaction.id.value.toString()

        pendingConfessions[key] =
            PendingConfession(
                authorId = interaction.user.id,
                content = message,
                imageUrl = image?.url
            )

        response.respond {
            content = "Which server should this confession go to?"

            actionRow {
                stringSelect("$SERVER_DROPDOWN$key") {
                    placeholder = "Choose a server"

                    servers.take(MAX_DROPDOWN_OPTIONS).forEach { server ->
                        options.add(
                            SelectOptionBuilder(server.name.take(100), server.id.toString())
                        )
                    }
                }
            }
        }
    }

    private suspend fun SelectMenuInteractionCreateEvent.handleDirectDestination(
        componentId: String
    ) {
        val choosingServer =
            componentId.startsWith(SERVER_DROPDOWN)

        val parts =
            componentId.substringAfter(':').split(':')

        val key = parts[0]

        val selected =
            interaction.values.firstOrNull()?.toLongOrNull()
                ?: return

        val guildId =
            if (choosingServer) {
                selected
            } else {
                parts.getOrNull(1)?.toLongOrNull()
                    ?: return
            }

        val response =
            interaction.deferEphemeralMessageUpdate()

        suspend fun finish(text: String) {
            response.edit {
                content = text
                components = mutableListOf()
            }
        }

        val pending =
            pendingConfessions[key]
                ?.takeIf { it.authorId == interaction.user.id }
                ?: return finish("This confession has expired. Please run `/confess` again.")

        val server =
            destinations.serverFor(interaction.user.id, guildId)
                ?: return finish("You can no longer post there. Please run `/confess` again.")

        if (choosingServer && server.channels.size > 1) {
            response.edit {
                content = "Which channel in **${server.name}**?"
                components = mutableListOf()

                actionRow {
                    stringSelect("$CHANNEL_DROPDOWN$key:$guildId") {
                        placeholder = "Choose a channel"

                        server.channels.take(MAX_DROPDOWN_OPTIONS).forEach { channel ->
                            options.add(
                                SelectOptionBuilder(channel.label, channel.id.toString())
                            )
                        }
                    }
                }
            }

            return
        }

        val channel =
            if (choosingServer) {
                server.channels.single()
            } else {
                server.channels.firstOrNull { it.id == selected }
                    ?: return finish("You can no longer post there. Please run `/confess` again.")
            }

        pendingConfessions.remove(key)
            ?: return

        finish("Sending your confession...")

        submitConfession(
            guildId = server.id,
            requestedChannel = channel.id.toString(),
            authorId = pending.authorId.value.toLong(),
            content = pending.content,
            imageUrl = pending.imageUrl,
            responder = { finish("$it\nServer: **${server.name}**") }
        )
    }

    private fun isSupportedImage(attachment: Attachment): Boolean =
        ImageUtil.isSupportedMimeType(
            attachment.contentType?.substringBefore(';')
        )

    private suspend fun confessionChannelAt(
        guildId: Long,
        channelId: Long
    ): Long? {
        val configured =
            guildConfigService.getSettings(guildId)
                ?.confessionChannelIds
                ?: return null

        if (channelId in configured) {
            return channelId
        }

        return (destinations.channelOrNull(channelId) as? ThreadChannel)
            ?.parentId
            ?.value
            ?.toLong()
            ?.takeIf { it in configured }
    }

    private suspend fun registerReadyListener() {
        kord.on<ReadyEvent> {
            println("Connected as ${self.username}")
        }
    }

    private suspend fun registerGuildJoinListener() {
        return
        kord.on<GuildCreateEvent> {

            runCatching {
                val owner =
                    kord.getUser(guild.ownerId)
                        ?: return@runCatching

                val dmChannel =
                    owner.getDmChannel()

                dmChannel.createMessage {
                    content =
                        """
                        Thanks for adding confession-discord-bot to "${guild.name}".
                        
                        Run `/help section:admin` inside your server anytime for setup instructions.
                        """.trimIndent()

                    embed {
                        HelpEmbedFactory
                            .buildAdminHelpEmbed()
                            .invoke(this)
                    }
                }
            }.onFailure {
                println(
                    "Failed to send onboarding help for guild ${guild.id.value}: ${it.message}"
                )
            }
        }
    }

    private suspend fun registerInteractionListener() {
        kord.on<ChatInputCommandInteractionCreateEvent> {
            runCatching {
                val rootName = interaction.command.rootName

                if (interaction !is GuildInteraction &&
                    rootName in setOf("reply", "report", "config")
                ) {
                    interaction.respondEphemeral {
                        content = "`/$rootName` only works inside a server."
                    }

                    return@runCatching
                }

                when (rootName) {
                    "confess" -> handleConfession()
                    "reply" -> handleReply()
                    "report" -> handleReport()
                    "config" -> handleConfig()
                    "help" -> handleHelp()
                }
            }.onFailure {
                println(
                    "Interaction command failed: ${interaction.command.rootName} - ${it.message}"
                )

                it.printStackTrace()

                crashReporter.report(
                    context =
                        """
                        Event Type: ChatInputCommandInteractionCreateEvent
                        Command: ${interaction.command.rootName}
                        Guild: ${interaction.guildId?.value}
                        User: ${interaction.user.id.value}
                        """.trimIndent(),
                    throwable = it
                )

                interaction.reportFailure()
            }
        }
    }

    private suspend fun ActionInteraction.reportFailure() {
        val message =
            "An internal error occurred. Please try again, or tell a server administrator."

        runCatching {
            respondEphemeral { content = message }
        }.onFailure {
            runCatching {
                kord.rest.interaction.modifyInteractionResponse(applicationId, token) {
                    content = message
                }
            }
        }
    }

    private suspend fun registerButtonListener() {
        kord.on<ButtonInteractionCreateEvent> {
            runCatching {
                val componentId = interaction.componentId

                when {
                    componentId.startsWith("approve:") -> {
                        approveExclusively(componentId) { handleApprove(componentId) }
                    }

                    componentId.startsWith("approve-reply:") -> {
                        approveExclusively(componentId) { handleApproveReply(componentId) }
                    }

                    componentId.startsWith("reject:") -> {
                        handleRejectPrompt(componentId)
                    }

                    componentId.startsWith("reply-thread:") -> {
                        handleReplyThread(componentId)
                    }

                    componentId == "submit-confession" -> {
                        handleConfessionForm()
                    }

                    else -> {}
                }
            }.onFailure {
                println(
                    "Button interaction failed: ${interaction.componentId} - ${it.message}"
                )

                it.printStackTrace()

                crashReporter.report(
                    context =
                        """
                        Event Type: ButtonInteractionCreateEvent
                        Component ID: ${interaction.componentId}
                        Guild: ${interaction.guildId?.value}
                        User: ${interaction.user.id.value}
                        """.trimIndent(),
                    throwable = it
                )

                interaction.reportFailure()
            }
        }
    }

    private suspend fun registerModalListener() {
        kord.on<ModalSubmitInteractionCreateEvent> {
            runCatching {
                when {
                    interaction.modalId == "submit-confession-modal" -> {
                        handleSubmitConfessionModal()
                    }

                    interaction.modalId.startsWith("reply-modal:") -> {
                        handleReplyModal(interaction.modalId)
                    }

                    interaction.modalId.startsWith("reject-modal:") -> {
                        val confessionId =
                            interaction.modalId.substringAfter(':').toIntOrNull()

                        if (confessionId != null &&
                            !reviewExpiry.exclusively(confessionId) { handleRejectModal(interaction.modalId) }
                        ) {
                            interaction.respondEphemeral { content = BEING_REVIEWED }
                        }
                    }
                }
            }.onFailure {
                println(
                    "Modal interaction failed: ${interaction.modalId} - ${it.message}"
                )

                it.printStackTrace()

                crashReporter.report(
                    context =
                        """
                        Event Type: ModalSubmitInteractionCreateEvent
                        Modal ID: ${interaction.modalId}
                        Guild: ${interaction.guildId?.value}
                        User: ${interaction.user.id.value}
                        """.trimIndent(),
                    throwable = it
                )

                interaction.reportFailure()
            }
        }
    }

    private suspend fun ChatInputCommandInteractionCreateEvent.requireAdmin(): Boolean {
        val guildInteraction =
            interaction as? GuildInteraction
                ?: return false

        val member =
            interaction.user.asMember(guildInteraction.guildId)

        val permissions = member.getPermissions()

        if (permissions.values.contains(Permission.Administrator)) {
            return true
        }

        val settings =
            guildConfigService.getSettings(
                guildInteraction.guildId.value.toLong()
            )

        val authorizedRoles =
            settings?.moderatorRoleIds
                ?.toSet()
                ?: emptySet()

        val hasAuthorizedRole =
            member.roleIds.any {
                it.value.toLong() in authorizedRoles
            }

        if (!hasAuthorizedRole) {
            interaction.respondEphemeral {
                content =
                    "You do not have permission to use this command."
            }

            return false
        }

        return true
    }

    private suspend fun ButtonInteractionCreateEvent.requireModeratorAccess(): Boolean {
        val guildId =
            (interaction as? GuildInteraction)?.guildId
                ?.value
                ?.toLong()
                ?: return false

        val member =
            interaction.user.asMember(interaction.guildId!!)

        val permissions = member.getPermissions()

        if (permissions.values.contains(Permission.Administrator)) {
            return true
        }

        val settings =
            guildConfigService.getSettings(guildId)

        val authorizedRoles =
            settings?.moderatorRoleIds
                ?.toSet()
                ?: emptySet()

        val hasAuthorizedRole =
            member.roleIds.any {
                it.value.toLong() in authorizedRoles
            }

        if (!hasAuthorizedRole) {
            interaction.respondEphemeral {
                content =
                    "You do not have permission to perform this action."
            }

            return false
        }

        return true
    }

    private suspend fun ButtonInteractionCreateEvent.handleConfessionForm() {
        val guildId =
            interaction.guildId?.value?.toLong()
                ?: return

        val settings =
            guildConfigService.getSettings(guildId)

        val channels =
            settings?.let { destinations.channelChoices(it) }
                .orEmpty()

        val selected =
            confessionChannelAt(
                guildId = guildId,
                channelId = interaction.channelId.value.toLong()
            )
                ?: settings?.confessionChannelId

        kord.rest.interaction.createModalInteractionResponse(
            interaction.id,
            interaction.token,
            confessionModal(
                title = "Submit Anonymous Confession",
                customId = "submit-confession-modal",
                channels = channels,
                selectedChannelId = selected
            )
        )
    }

    private suspend fun ButtonInteractionCreateEvent.approveExclusively(
        componentId: String,
        approve: suspend () -> Unit
    ) {
        val confessionId =
            componentId.substringAfter(':').toIntOrNull()
                ?: return

        if (!reviewExpiry.exclusively(confessionId, approve)) {
            interaction.respondEphemeral { content = BEING_REVIEWED }
        }
    }

    private suspend fun ActionInteraction.isOpenForReview(
        submission: dev.shalaga44.models.Confession
    ): Boolean {
        val refusal =
            when {
                submission.guildId != guildId?.value?.toLong() -> "This submission no longer exists."
                !submission.awaitsReview -> ALREADY_REVIEWED
                else -> return true
            }

        respondEphemeral { content = refusal }

        return false
    }

    private suspend fun ButtonInteractionCreateEvent.handleApprove(
        componentId: String
    ) {
        if (!requireModeratorAccess()) {
            return
        }

        val confessionId =
            componentId.removePrefix("approve:")
                .toIntOrNull()
                ?: return

        val confession =
            confessionService.getConfessionById(
                confessionId = confessionId.toInt())
                ?: return

        if (!interaction.isOpenForReview(confession)) {
            return
        }

        val channel = kord.getChannel(
            Snowflake(confession.channelId)
        )
            ?.asChannelOf<MessageChannel>()
            ?: return

        val response =
            interaction.deferEphemeralResponse()

        val approvedImageUrl =
            confession.imageUrl?.let {
                interaction.message.attachments.firstOrNull()?.url ?: it
            }

        val publishedMessage = channel.createMessage {
            approvedImageUrl?.let { imageUrl ->
                val imageBytes =
                    java.net.URL(imageUrl)
                        .openStream()
                        .readBytes()

                val filename =
                    ImageUtil.attachmentFilename(
                        prefix = "confession",
                        id = confession.id,
                        imageUrl = imageUrl,
                        spoiler = confession.spoilerImage
                    )

                addFile(
                    name = filename,
                    contentProvider = ChannelProvider {
                        io.ktor.utils.io.ByteReadChannel(imageBytes)
                    }
                )
            }

            embed {
                val guildId =
                    (channel as? GuildChannel)
                        ?.guildId
                        ?.value
                        ?.toLong()

                val embedColor =
                    guildId?.let {
                        resolveMemberColor(
                            guildId = it,
                            authorId = confession.authorId
                        )
                    }

                ConfessionEmbedFactory
                    .buildConfessionEmbed(
                                confessionId = confession.publicConfessionId,
                        content = confession.content,
                        authorId = confession.authorId,
                        embedColor = embedColor
                    )
                    .invoke(this)

                publicCodename(confession)

                approvedImageUrl
                    ?.takeUnless { confession.spoilerImage }
                    ?.let {
                        image = "attachment://" +
                            ImageUtil.attachmentFilename(
                                prefix = "confession",
                                id = confession.id,
                                imageUrl = it,
                                spoiler = false
                            )
                    }
            }

            actionRow {
                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Secondary,
                    customId = "reply-thread:pending"
                ) {
                    label = "Reply"
                }
            }
        }

        publishedMessage.edit {
            actionRow {
                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Primary,
                    customId = "submit-confession"
                ) {
                    label = "Submit a Confession!"
                }

                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Secondary,
                    customId = "reply-thread:${publishedMessage.id.value}"
                ) {
                    label = "Reply"
                }
            }
        }

        confessionService.updateMessageId(
            confessionId = confession.id,
            messageId = publishedMessage.id.value.toLong()
        )

        confessionService.setReviewStatus(confession.id, dev.shalaga44.models.ReviewStatus.APPROVED)

        val reviewedAt =
            "<t:${Instant.now().epochSecond}:F>"

        interaction.message.edit {
            embed {
                ConfessionEmbedFactory
                    .buildConfessionEmbed(
                        confessionId = confession.publicConfessionId,
                        content = confession.content,
                        authorId = confession.authorId,
                        embedColor = resolveMemberColor(
                            guildId = confession.guildId,
                            authorId = confession.authorId
                        )
                    )
                    .invoke(this)

                field {
                    name = "Destination"
                    value = "<#${confession.channelId}>"
                    inline = true
                }

                field {
                    name = "Reviewed By"
                    value = interaction.user.mention
                    inline = true
                }

                field {
                    name = "Reviewed At"
                    value = reviewedAt
                    inline = true
                }

                footer {
                    text = "Approved"
                }
            }

            components = mutableListOf()
        }

        val jumpUrl =
            "https://discord.com/channels/${confession.guildId}/${confession.channelId}/${publishedMessage.id.value}"

        response.respond {
            content =
                "Confession #${confession.publicConfessionId} approved and published.\n$jumpUrl"

        }
    }

    private suspend fun ButtonInteractionCreateEvent.handleApproveReply(
        componentId: String
    ) {
        if (!requireModeratorAccess()) {
            return
        }

        val replyId =
            componentId.removePrefix("approve-reply:")
                .toIntOrNull()
                ?: return

        val reply =
            confessionService.getConfessionById(
                confessionId = replyId
            )
                ?: return

        if (!interaction.isOpenForReview(reply)) {
            return
        }

        val parentConfessionId =
            reply.parentConfessionId
                ?: return

        val parentConfession =
            confessionService.getConfessionById(
                confessionId = parentConfessionId
            )
                ?: return

        val thread =
            ensureReplyThread(parentConfession)
                ?: return

        val response =
            interaction.deferEphemeralResponse()

        val approvedImageUrl =
            reply.imageUrl?.let {
                interaction.message.attachments.firstOrNull()?.url ?: it
            }

        val targetMessageId =
            if (parentConfession.channelId == thread.id.value.toLong()) {
                parentConfession.messageId
            } else {
                null
            }

        val replyMessage = thread.createMessageWithSafeReference(targetMessageId, parentConfession.content) {
            approvedImageUrl?.let { imageUrl ->
                val imageBytes =
                    java.net.URL(imageUrl)
                        .openStream()
                        .readBytes()

                val filename =
                    ImageUtil.attachmentFilename(
                        prefix = "reply",
                        id = reply.id,
                        imageUrl = imageUrl,
                        spoiler = reply.spoilerImage
                    )

                addFile(
                    name = filename,
                    contentProvider = ChannelProvider {
                        io.ktor.utils.io.ByteReadChannel(imageBytes)
                    }
                )
            }

            embed {
                ConfessionEmbedFactory
                    .buildReplyEmbed(
                        confessionId = parentConfession.publicConfessionId,
                        content = reply.content,
                        authorId = reply.authorId,
                        embedColor = resolveMemberColor(
                            guildId = reply.guildId,
                            authorId = reply.authorId
                        )
                    )
                    .invoke(this)

                publicCodename(reply)

                approvedImageUrl
                    ?.takeUnless { reply.spoilerImage }
                    ?.let {
                        image = "attachment://" +
                            ImageUtil.attachmentFilename(
                                prefix = "reply",
                                id = reply.id,
                                imageUrl = it,
                                spoiler = false
                            )
                    }
            }
        }

        replyMessage.edit {
            actionRow {
                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Primary,
                    customId = "submit-confession"
                ) {
                    label = "Submit a Confession!"
                }

                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Secondary,
                    customId = "reply-thread:${replyMessage.id.value}"
                ) {
                    label = "Reply"
                }
            }
        }

        confessionService.updateMessageId(
            confessionId = reply.id,
            messageId = replyMessage.id.value.toLong()
        )

        confessionService.setReviewStatus(reply.id, dev.shalaga44.models.ReviewStatus.APPROVED)

        val reviewedAt =
            "<t:${Instant.now().epochSecond}:F>"

        interaction.message.edit {
            embed {
                ConfessionEmbedFactory
                    .buildReplyEmbed(
                        confessionId = parentConfession.id,
                        content = reply.content,
                        authorId = reply.authorId,
                        titleText = "Approved Anonymous Reply (#${parentConfession.publicConfessionId})",
                        embedColor = resolveMemberColor(
                            guildId = reply.guildId,
                            authorId = reply.authorId
                        )
                    )
                    .invoke(this)

                field {
                    name = "Reviewed By"
                    value = interaction.user.mention
                    inline = true
                }

                field {
                    name = "Reviewed At"
                    value = reviewedAt
                    inline = true
                }

                footer {
                    text = "Approved"
                }
            }

            components = mutableListOf()
        }

        response.respond {
            content =
                "Reply for confession #${parentConfession.publicConfessionId} approved and published."
        }
    }

    private suspend fun ButtonInteractionCreateEvent.handleReplyThread(
        componentId: String
    ) {
        val messageId =
            componentId.removePrefix("reply-thread:")
                .toLongOrNull()
                ?: return

        interaction.modal(
            title = "Submit a Reply",
            customId = "reply-modal:$messageId"
        ) {
            replyForm(messageId)
        }
    }

    private suspend fun ModalSubmitInteractionCreateEvent.handleReplyModal(
        modalId: String
    ) {
        val defaultMessageId =
            modalId.removePrefix("reply-modal:")
                .toLongOrNull()
                ?: return

        val response =
            interaction.deferEphemeralResponse()

        val components =
            interaction.textInputs

        val replyContent =
            components[REPLY_CONTENT_FIELD]?.value
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: run {
                    response.respond {
                        content = "Reply content is required."
                    }

                    return
                }

        val messageField =
            components[REPLY_TARGET_FIELD]?.value
                ?.trim()

        val resolvedMessageId =
            messageField
                ?.substringAfterLast("/")
                ?.toLongOrNull()
                ?: defaultMessageId

        val upload =
            interaction.resolvedObjects?.attachments?.values?.firstOrNull()

        if (upload != null && !isSupportedImage(upload)) {
            response.respond { content = UNSUPPORTED_IMAGE }
            return
        }

        val attachmentUrl =
            upload?.url

        val confession =
            confessionService.getConfessionByMessageId(
                guildId = interaction.guildId!!.value.toLong(),
                messageId = resolvedMessageId
            )
                ?: run {
                    response.respond {
                        content = "Unable to resolve reply target."
                    }

                    return
                }

        val (_, content) = replyService.buildReply(
            guildId = confession.guildId,
            confessionId = confession.publicConfessionId,
            content = replyContent
        )

        val thread =
            ensureReplyThread(confession)
                ?: run {
                    response.respond {
                        this.content = "Unable to create reply thread."
                    }

                    return
                }

        val settings =
            guildConfigService.getSettings(confession.guildId)

        val options =
            interaction.submissionOptions()

        val replyRecord =
            confessionService.createConfession(
                guildId = confession.guildId,
                channelId = thread.id.value.toLong(),
                authorId = interaction.user.id.value.toLong(),
                content = content,
                imageUrl = attachmentUrl,
                parentConfessionId = confession.id,
                messageId = 0L,
                spoilerImage = options.spoilerImage,
                hideCodename = options.hideCodename
            )

        reviewExpiry.sweepInBackground(confession.guildId)

        if (settings?.reviewEnabled == true) {
            val loggingChannelId =
                settings.loggingChannelId

            if (loggingChannelId != null) {
                val loggingChannel =
                    kord.getChannel(
                        Snowflake(loggingChannelId)
                    )
                        ?.asChannelOf<MessageChannel>()

                loggingChannel?.createMessage {
                    attachmentUrl?.let { resolvedImageUrl ->
                        val imageBytes =
                            java.net.URL(resolvedImageUrl)
                                .openStream()
                                .readBytes()

                        val filename =
                            ImageUtil.attachmentFilename(
                                prefix = "reply-review",
                                id = replyRecord.id,
                                imageUrl = resolvedImageUrl
                            )

                        addFile(
                            name = filename,
                            contentProvider = ChannelProvider {
                                io.ktor.utils.io.ByteReadChannel(imageBytes)
                            }
                        )
                    }

                    embed {
                        val submitter =
                            kord.getUser(Snowflake(replyRecord.authorId))
                                ?.asMemberOrNull(Snowflake(replyRecord.guildId))

                        ConfessionEmbedFactory
                            .buildReplyEmbed(
                                confessionId = confession.publicConfessionId,
                                content = content,
                                authorId = replyRecord.authorId,
                                titleText = "Pending Anonymous Reply (#${confession.publicConfessionId})",
                                embedColor = submitter?.displayColor()
                            )
                            .invoke(this)

                        field {
                            name = "Replying To"
                            value = replyingTo(confession)
                        }

                        submitter?.let {
                            field {
                                name = "Submitted By"
                                value = it.stableEmojiIdentity()
                                inline = true
                            }
                        }

                        footer {
                            text = "Pending Moderator Review"
                        }
                    }

                    actionRow {
                        interactionButton(
                            style = dev.kord.common.entity.ButtonStyle.Success,
                            customId = "approve-reply:${replyRecord.id}"
                        ) {
                            label = "Approve Reply"
                        }

                        interactionButton(
                            style = dev.kord.common.entity.ButtonStyle.Danger,
                            customId = "reject:${replyRecord.id}"
                        ) {
                            label = "Reject Reply"
                        }
                    }
                }?.also { card ->
                    confessionService.markPendingReview(
                        confessionId = replyRecord.id,
                        channelId = card.channelId.value.toLong(),
                        messageId = card.id.value.toLong()
                    )
                }
            }

            response.respond {
                this.content =
                    "Anonymous reply submitted for moderator review."
            }

            return
        }

        val targetMessageId =
            if (confession.channelId == thread.id.value.toLong()) {
                confession.messageId
            } else {
                null
            }

        val replyMessage = thread.createMessageWithSafeReference(targetMessageId, confession.content) {
            attachmentUrl?.let { imageUrl ->
                val imageBytes =
                    java.net.URL(imageUrl)
                        .openStream()
                        .readBytes()

                val filename =
                    ImageUtil.attachmentFilename(
                        prefix = "reply",
                        id = replyRecord.id,
                        imageUrl = imageUrl,
                        spoiler = replyRecord.spoilerImage
                    )

                addFile(
                    name = filename,
                    contentProvider = ChannelProvider {
                        io.ktor.utils.io.ByteReadChannel(imageBytes)
                    })
            }

            embed {
                ConfessionEmbedFactory
                    .buildReplyEmbed(
                        confessionId = confession.id,
                        content = content,
                        authorId = confession.authorId,
                        embedColor = resolveMemberColor(
                            guildId = confession.guildId,
                            authorId = confession.authorId
                        )
                    )
                    .invoke(this)

                publicCodename(replyRecord)

                attachmentUrl
                    ?.takeUnless { replyRecord.spoilerImage }
                    ?.let {
                        image = "attachment://" +
                            ImageUtil.attachmentFilename(
                                prefix = "reply",
                                id = replyRecord.id,
                                imageUrl = it,
                                spoiler = false
                            )
                    }
            }
        }

        replyMessage.edit {
            actionRow {
                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Secondary,
                    customId = "reply-thread:${replyMessage.id.value}"
                ) {
                    label = "Reply"
                }
            }
        }

        confessionService.updateMessageId(
            confessionId = replyRecord.id,
            messageId = replyMessage.id.value.toLong()
        )

        response.respond {
            this.content =
                "Anonymous reply delivered to confession #${confession.publicConfessionId}."
        }
    }

    private suspend fun ButtonInteractionCreateEvent.handleRejectPrompt(
        componentId: String
    ) {
        if (!requireModeratorAccess()) {
            return
        }

        val confessionId =
            componentId.removePrefix("reject:")
                .toIntOrNull()
                ?: return

        val submission =
            confessionService.getConfessionById(confessionId)
                ?: return

        if (!interaction.isOpenForReview(submission)) {
            return
        }

        interaction.modal(
            title = "Reject Confession",
            customId = "reject-modal:$confessionId"
        ) {
            label("Reason For Rejection") {
                textInput(dev.kord.common.entity.TextInputStyle.Paragraph, "reject-reason") {
                    required = true
                    placeholder =
                        "Explain why this confession was rejected"
                    allowedLength = 1..1000
                }
            }
        }
    }

    private suspend fun ModalSubmitInteractionCreateEvent.handleRejectModal(
        modalId: String
    ) {
        val confessionId =
            modalId.removePrefix("reject-modal:")
                .toLongOrNull()
                ?: return

        val confession =
            confessionService.getConfessionById(
                confessionId = confessionId.toInt()
            )
                ?: return

        if (!interaction.isOpenForReview(confession)) {
            return
        }

        val reason =
            interaction.textInputs["reject-reason"]
                ?.value
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: run {
                    interaction.respondEphemeral {
                        content = "Rejection reason is required."
                    }

                    return
                }

        reviewExpiry.reject(
            card = interaction.message,
            confession = confession,
            reviewer = interaction.user.id,
            reason = reason
        )

        interaction.respondEphemeral {
            content =
                "Confession #${confession.publicConfessionId} rejected."
        }
    }

    private suspend fun ChatInputCommandInteractionCreateEvent.handleConfession() {
        val guildId =
            (interaction as? GuildInteraction)?.guildId?.value?.toLong()
                ?: return startDirectConfession()

        val message =
            interaction.command.strings["message"]
                ?: return

        val image =
            interaction.command.attachments["image"]

        val response =
            interaction.deferEphemeralResponse()

        if (image != null && !isSupportedImage(image)) {
            response.respond { content = UNSUPPORTED_IMAGE }
            return
        }

        submitConfession(
            guildId = guildId,
            requestedChannel =
                interaction.command.strings["channel"]
                    ?: confessionChannelAt(
                        guildId = guildId,
                        channelId = interaction.channelId.value.toLong()
                    )?.toString(),
            authorId = interaction.user.id.value.toLong(),
            content = message,
            imageUrl = image?.url,
            responder = {
                response.respond {
                    this.content = it
                }
            }
        )
    }

    private suspend fun ModalSubmitInteractionCreateEvent.handleSubmitConfessionModal() {
        val guildId =
            interaction.guildId?.value?.toLong()
                ?: return

        val response =
            interaction.deferEphemeralResponse()

        val content =
            interaction.textInputs[CONFESSION_CONTENT_FIELD]
                ?.value
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: run {
                    response.respond {
                        this.content = "Confession content is required."
                    }

                    return
                }

        val upload =
            interaction.resolvedObjects?.attachments?.values?.firstOrNull()

        if (upload != null && !isSupportedImage(upload)) {
            response.respond { this.content = UNSUPPORTED_IMAGE }
            return
        }

        val requestedChannel =
            interaction.stringSelects[CONFESSION_CHANNEL_FIELD]
                ?.values
                ?.firstOrNull()
                ?: confessionChannelAt(
                    guildId = guildId,
                    channelId = interaction.channelId.value.toLong()
                )?.toString()

        submitConfession(
            guildId = guildId,
            requestedChannel = requestedChannel,
            authorId = interaction.user.id.value.toLong(),
            content = content,
            imageUrl = upload?.url,
            options = interaction.submissionOptions(),
            responder = {
                response.respond {
                    this.content = it
                }
            }
        )
    }

    private suspend fun submitConfession(
        guildId: Long,
        requestedChannel: String?,
        authorId: Long,
        content: String,
        imageUrl: String?,
        options: SubmissionOptions = SubmissionOptions(),
        responder: suspend (String) -> Unit
    ) {
        val moderation =
            moderationService.moderate(content)

        if (!moderation.accepted) {
            responder(
                moderation.reason ?: "Message rejected"
            )

            return
        }

        val settings =
            guildConfigService.getSettings(guildId)

        if (settings == null) {
            responder(
                """
                This server has not configured the confession bot yet.
                
                An administrator must run:
                `/config channel`
                """.trimIndent()
            )

            return
        }

        val channelId =
            settings.resolveTargetChannel(requestedChannel)

        if (channelId == null) {
            val available =
                settings.confessionChannelIds
                    .joinToString(", ") { "<#$it>" }

            responder(
                """
                That channel is not set up for confessions.
                
                Pick one from the suggestions: $available
                """.trimIndent()
            )

            return
        }

        if (settings.reviewEnabled &&
            settings.loggingChannelId == null
        ) {
            responder(
                """
                Review mode is enabled but no moderation logging channel is configured.
                
                An administrator must run:
                `/config logging`
                """.trimIndent()
            )

            return
        }

        val channel =
            destinations.channelOrNull(channelId) as? MessageChannel

        if (channel == null) {
            responder(
                """
                The confession channel is not available.
                
                An administrator needs to check the channel configuration with `/config listchannels`.
                """.trimIndent()
            )

            return
        }

        val confession =
            confessionService.createConfession(
                guildId = guildId,
                channelId = channelId,
                authorId = authorId,
                content = content,
                imageUrl = imageUrl,
                parentConfessionId = null,
                messageId = 0L,
                spoilerImage = options.spoilerImage,
                hideCodename = options.hideCodename
            )

        reviewExpiry.sweepInBackground(guildId)

        if (settings.reviewEnabled) {
            val loggingChannelId =
                settings.loggingChannelId
                    ?: return

            val loggingChannel =
                kord.getChannel(
                    Snowflake(loggingChannelId)
                )
                    ?.asChannelOf<MessageChannel>()

            loggingChannel?.createMessage {
                imageUrl?.let { resolvedImageUrl ->
                    val imageBytes =
                        java.net.URL(resolvedImageUrl)
                            .openStream()
                            .readBytes()

                    val filename =
                        ImageUtil.attachmentFilename(
                            prefix = "review",
                            id = confession.id,
                            imageUrl = resolvedImageUrl
                        )

                    addFile(
                        name = filename,
                        contentProvider = ChannelProvider {
                            io.ktor.utils.io.ByteReadChannel(imageBytes)
                        }
                    )
                }

                embed {
                    val member =
                        kord.getUser(
                            Snowflake(authorId)
                        )?.asMember(Snowflake(guildId))

                    ConfessionEmbedFactory
                        .buildConfessionEmbed(
                            confessionId = confession.id,
                            content = confession.content,
                            authorId = confession.authorId,
                            titleText = "<#$channelId>",
                            embedColor = member?.displayColor()
                        )
                        .invoke(this)

                    field {
                        name = "Destination"
                        value = "<#$channelId>"
                        inline = true
                    }

                    member?.let {
                        field {
                            name = "Submitted By"
                            value = it.stableEmojiIdentity()
                            inline = true
                        }
                    }

                    footer {
                        text = "Pending Moderator Review"
                    }
                }

                actionRow {
                    interactionButton(
                        style = dev.kord.common.entity.ButtonStyle.Success,
                        customId = "approve:${confession.id}"
                    ) {
                        label = "Approve"
                    }

                    interactionButton(
                        style = dev.kord.common.entity.ButtonStyle.Danger,
                        customId = "reject:${confession.id}"
                    ) {
                        label = "Reject"
                    }
                }
            }?.also { card ->
                confessionService.markPendingReview(
                    confessionId = confession.id,
                    channelId = card.channelId.value.toLong(),
                    messageId = card.id.value.toLong()
                )
            }

            responder(
                "Confession #${confession.publicConfessionId} submitted for moderator review."
            )

            return
        }

        val publishedMessage =
            channel.createMessage {
                imageUrl?.let { resolvedImageUrl ->
                    val imageBytes =
                        java.net.URL(resolvedImageUrl)
                            .openStream()
                            .readBytes()

                    val filename =
                        ImageUtil.attachmentFilename(
                            prefix = "confession",
                            id = confession.id,
                            imageUrl = resolvedImageUrl,
                            spoiler = confession.spoilerImage
                        )

                    addFile(
                        name = filename,
                        contentProvider = ChannelProvider {
                            io.ktor.utils.io.ByteReadChannel(imageBytes)
                        }
                    )
                }

                embed {
                    ConfessionEmbedFactory
                        .buildConfessionEmbed(
                            confessionId = confession.id,
                            content = confession.content,
                            authorId = confession.authorId,
                            embedColor = resolveMemberColor(
                                guildId = confession.guildId,
                                authorId = confession.authorId
                            )
                        )
                        .invoke(this)

                    publicCodename(confession)

                    imageUrl
                        ?.takeUnless { confession.spoilerImage }
                        ?.let {
                            image = "attachment://" +
                                ImageUtil.attachmentFilename(
                                    prefix = "confession",
                                    id = confession.id,
                                    imageUrl = it,
                                    spoiler = false
                                )
                        }
                }

                actionRow {
                    interactionButton(
                        style = dev.kord.common.entity.ButtonStyle.Primary,
                        customId = "submit-confession"
                    ) {
                        label = "Submit a Confession!"
                    }

                    interactionButton(
                        style = dev.kord.common.entity.ButtonStyle.Secondary,
                        customId = "reply-thread:${confession.messageId}"
                    ) {
                        label = "Reply"
                    }
                }
            }

        publishedMessage.edit {
            actionRow {
                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Primary,
                    customId = "submit-confession"
                ) {
                    label = "Submit a Confession!"
                }

                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Secondary,
                    customId = "reply-thread:${publishedMessage.id.value}"
                ) {
                    label = "Reply"
                }
            }
        }

        confessionService.updateMessageId(
            confessionId = confession.id,
            messageId = publishedMessage.id.value.toLong()
        )

        responder(
            "Confession #${confession.publicConfessionId} submitted successfully."
        )
    }

    private suspend fun ChatInputCommandInteractionCreateEvent.handleReply() {
        val confessionId =
            interaction.command.integers["confession_id"]
                ?.toInt()
                ?: return

        val reply =
            interaction.command.strings["reply"]
                ?: return

        val guildId =
            interaction.guildId?.value?.toLong()
                ?: return

        val (confession, content) = replyService.buildReply(
            guildId = guildId,
            confessionId = confessionId,
            content = reply
        )

        val thread =
            ensureReplyThread(confession)
                ?: return

        val settings =
            guildConfigService.getSettings(confession.guildId)

        val replyRecord =
            confessionService.createConfession(
                guildId = confession.guildId,
                channelId = thread.id.value.toLong(),
                authorId = interaction.user.id.value.toLong(),
                content = content,
                imageUrl = null,
                parentConfessionId = confession.id,
                messageId = 0L,
            )

        reviewExpiry.sweepInBackground(confession.guildId)

        if (settings?.reviewEnabled == true) {
            val loggingChannelId =
                settings.loggingChannelId

            if (loggingChannelId != null) {
                val loggingChannel =
                    kord.getChannel(
                        Snowflake(loggingChannelId)
                    )
                        ?.asChannelOf<MessageChannel>()

                loggingChannel?.createMessage {
                    embed {
                        val submitter =
                            kord.getUser(Snowflake(replyRecord.authorId))
                                ?.asMemberOrNull(Snowflake(replyRecord.guildId))

                        ConfessionEmbedFactory
                            .buildReplyEmbed(
                                confessionId = confession.id,
                                content = content,
                                authorId = replyRecord.authorId,
                                titleText = "Pending Anonymous Reply (#${confession.id})",
                                embedColor = submitter?.displayColor()
                            )
                            .invoke(this)

                        field {
                            name = "Replying To"
                            value = replyingTo(confession)
                        }

                        submitter?.let {
                            field {
                                name = "Submitted By"
                                value = it.stableEmojiIdentity()
                                inline = true
                            }
                        }

                        footer {
                            text = "Pending Moderator Review"
                        }
                    }

                    actionRow {
                        interactionButton(
                            style = dev.kord.common.entity.ButtonStyle.Success,
                            customId = "approve-reply:${replyRecord.id}"
                        ) {
                            label = "Approve Reply"
                        }

                        interactionButton(
                            style = dev.kord.common.entity.ButtonStyle.Danger,
                            customId = "reject:${replyRecord.id}"
                        ) {
                            label = "Reject Reply"
                        }
                    }
                }?.also { card ->
                    confessionService.markPendingReview(
                        confessionId = replyRecord.id,
                        channelId = card.channelId.value.toLong(),
                        messageId = card.id.value.toLong()
                    )
                }
            }

            interaction.respondEphemeral {
                this.content =
                    "Anonymous reply submitted for moderator review."
            }

            return
        }

        val targetMessageId =
            if (confession.channelId == thread.id.value.toLong()) {
                confession.messageId
            } else {
                null
            }

        val replyMessage = thread.createMessageWithSafeReference(targetMessageId, confession.content) {
            embed {
                ConfessionEmbedFactory
                    .buildReplyEmbed(
                        confessionId = confessionId,
                        content = content,
                        authorId = confession.authorId,
                        embedColor = resolveMemberColor(
                            guildId = confession.guildId,
                            authorId = confession.authorId
                        )
                    )
                    .invoke(this)
            }
        }

        replyMessage.edit {
            actionRow {
                interactionButton(
                    style = dev.kord.common.entity.ButtonStyle.Secondary,
                    customId = "reply-thread:${replyMessage.id.value}"
                ) {
                    label = "Reply"
                }
            }
        }

        confessionService.updateMessageId(
            confessionId = replyRecord.id,
            messageId = replyMessage.id.value.toLong()
        )

        interaction.respondEphemeral {
            this.content =
                "Anonymous reply delivered to confession #${confession.publicConfessionId}."
        }
    }


    private suspend fun ChatInputCommandInteractionCreateEvent.handleReport() {
        val confessionId =
            interaction.command.integers["confession_id"]
                ?: return

        interaction.respondEphemeral {
            content =
                "Confession #$confessionId has been flagged for moderator review."
        }
    }

    private suspend fun ChatInputCommandInteractionCreateEvent.handleConfig() {
        val guildInteraction =
            interaction as? GuildInteraction
                ?: return

        if (!requireAdmin()) {
            return
        }

        val guildId =
            guildInteraction.guildId.value.toLong()
        val subCommand =
            (interaction.command as? SubCommand)?.name

        when (subCommand) {
            "channel" -> {
                guildConfigService.configureChannel(
                    guildId = guildId,
                    channelId = interaction.channelId.value.toLong()
                )

                interaction.respondEphemeral {
                    content =
                        "Current channel configured as the confession channel."
                }
            }

            "addchannel" -> {
                val channelId =
                    interaction.channelId.value.toLong()

                val defaultChannelId =
                    guildConfigService.getSettings(guildId)
                        ?.confessionChannelId

                val message =
                    when {
                        defaultChannelId == null || destinations.channelOrNull(defaultChannelId) == null ->
                            "Set the default confession channel first with `/config channel`."

                        guildConfigService.addConfessionChannel(guildId, channelId) ->
                            "Current channel added as a confession channel."

                        else ->
                            "This channel is already a confession channel."
                    }

                interaction.respondEphemeral {
                    content = message
                }
            }

            "removechannel" -> {
                val requested =
                    interaction.command.strings["channel"]

                val channelId =
                    if (requested == null) {
                        interaction.channelId.value.toLong()
                    } else {
                        requested.toLongOrNull()
                    }

                val message =
                    when {
                        channelId == null ->
                            "Pick a channel from the suggestions."

                        guildConfigService.removeConfessionChannel(guildId, channelId) ->
                            "<#$channelId> is no longer a confession channel."

                        channelId == guildConfigService.getSettings(guildId)?.confessionChannelId ->
                            "<#$channelId> is the default channel. Run `/config channel` in another channel to change it."

                        else ->
                            "<#$channelId> is not a confession channel."
                    }

                interaction.respondEphemeral {
                    content = message
                }
            }

            "listchannels" -> {
                val settings =
                    guildConfigService.getSettings(guildId)

                val visible =
                    settings?.let { destinations.channelChoices(it) }
                        .orEmpty()
                        .map { it.id }
                        .toSet()

                interaction.respondEphemeral {
                    content =
                        if (settings == null) {
                            "No confession channel configured."
                        } else {
                            settings.confessionChannelIds.joinToString(
                                prefix = "Confession channels:\n",
                                separator = "\n"
                            ) {
                                val role = if (it == settings.confessionChannelId) " (default)" else ""
                                val problem = if (it in visible) "" else " - unavailable: deleted, or the bot cannot view it"

                                "<#$it>$role$problem"
                            }
                        }
                }
            }

            "review" -> {
                val current =
                    guildConfigService.getSettings(guildId)

                val enabled =
                    !(current?.reviewEnabled ?: false)

                guildConfigService.setReviewMode(
                    guildId = guildId,
                    enabled = enabled
                )

                interaction.respondEphemeral {
                    content =
                        "Review mode is now ${if (enabled) "enabled" else "disabled"}."
                }
            }

            "logging" -> {
                guildConfigService.configureLogging(
                    guildId = guildId,
                    channelId = interaction.channelId.value.toLong()
                )

                interaction.respondEphemeral {
                    content =
                        "Current channel configured as the moderation log channel."
                }
            }

            "addmodrole" -> {
                val roleId =
                    interaction.command.roles["role"]
                        ?.id
                        ?.value
                        ?.toLong()
                        ?: return

                guildConfigService.addModeratorRole(
                    guildId = guildId,
                    roleId = roleId
                )

                interaction.respondEphemeral {
                    content =
                        "Role <@&$roleId> can now administer the bot."
                }
            }

            "removemodrole" -> {
                val roleId =
                    interaction.command.roles["role"]
                        ?.id
                        ?.value
                        ?.toLong()
                        ?: return

                guildConfigService.removeModeratorRole(
                    guildId = guildId,
                    roleId = roleId
                )

                interaction.respondEphemeral {
                    content =
                        "Role <@&$roleId> no longer has bot administration access."
                }
            }

            "listmodroles" -> {
                val roles =
                    guildConfigService.getModeratorRoles(guildId)

                interaction.respondEphemeral {
                    content =
                        if (roles.isEmpty()) {
                            "No moderator roles configured."
                        } else {
                            roles.joinToString(
                                prefix = "Authorized moderator roles:\n",
                                separator = "\n"
                            ) {
                                "<@&$it>"
                            }
                        }
                }
            }

            else -> {
                interaction.respondEphemeral {
                    content = "Unknown configuration command."
                }
            }
        }
    }


    private suspend fun EmbedBuilder.publicCodename(
        submission: dev.shalaga44.models.Confession
    ) {
        if (submission.hideCodename) {
            return
        }

        val member =
            kord.getUser(Snowflake(submission.authorId))
                ?.asMemberOrNull(Snowflake(submission.guildId))
                ?: return

        field {
            name = "Submitted By"
            value = member.stableEmojiIdentity()
        }
    }

    private fun replyingTo(
        parent: dev.shalaga44.models.Confession
    ): String {
        val link =
            if (parent.messageId > 0) {
                "\n[Jump to message](https://discord.com/channels/${parent.guildId}/${parent.channelId}/${parent.messageId})"
            } else {
                ""
            }

        return parent.content.take(1024 - link.length) + link
    }

    private suspend fun ensureReplyThread(
        confession: dev.shalaga44.models.Confession
    ): GuildMessageChannel? {
        val rawChannel = kord.getChannel(
            Snowflake(confession.channelId)
        )
            ?: return null

        val existingThreadChannel =
            rawChannel.asChannelOrNull() as? GuildMessageChannel

        if (existingThreadChannel != null &&
            rawChannel !is TextChannel
        ) {
            return existingThreadChannel
        }

        val channel =
            rawChannel.asChannelOf<TextChannel>()

        val message = try {
            channel.getMessage(
                Snowflake(confession.messageId)
            )
        } catch (_: dev.kord.core.exception.EntityNotFoundException) {
            return findExistingReplyThread(confession)
        }

        val existingThread =
            message.fetchPublicThreadOrNull()

        if (existingThread != null) {
            return existingThread
        }

        return try {
            channel.startPublicThreadWithMessage(
                messageId = message.id,
                name = "confession-${confession.publicConfessionId}-replies"
            )
        } catch (_: Exception) {
            message.fetchPublicThreadOrNull()
                ?: findExistingReplyThread(confession)
        }
    }

    private suspend fun findExistingReplyThread(
        confession: dev.shalaga44.models.Confession
    ): GuildMessageChannel? {
        val threadChannel =
            kord.getChannel(
                Snowflake(confession.channelId)
            )
                ?.asChannelOrNull() as? GuildMessageChannel

        if (threadChannel != null &&
            threadChannel.name.startsWith("confession-${confession.publicConfessionId}-replies")
        ) {
            return threadChannel
        }

        return null
    }

    private suspend fun GuildMessageChannel.findReplyTargetMessageId(
        candidateMessageId: Long?,
        expectedContent: String?
    ): Snowflake? {
        candidateMessageId ?: return null

        val candidateSnowflake = Snowflake(candidateMessageId)

        try {
            getMessage(candidateSnowflake)
            return candidateSnowflake
        } catch (_: dev.kord.core.exception.EntityNotFoundException) {
        }

        expectedContent ?: return null

        return try {
            messages
                .take(500)
                .firstOrNull { message ->
                    message.embeds.any { embed -> embed.description == expectedContent }
                }
                ?.id
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun GuildMessageChannel.createMessageWithSafeReference(
        candidateMessageId: Long?,
        expectedContent: String?,
        builder: suspend dev.kord.rest.builder.message.create.UserMessageCreateBuilder.() -> Unit
    ): Message {
        val safeReferenceId = findReplyTargetMessageId(candidateMessageId, expectedContent)

        return try {
            createMessage {
                safeReferenceId?.let { messageReference = it }
                builder()
            }
        } catch (e: KtorRequestException) {
            if (safeReferenceId != null &&
                e.message?.contains("Unknown message", ignoreCase = true) == true
            ) {
                createMessage { builder() }
            } else {
                throw e
            }
        }
    }

    private suspend fun Message.fetchPublicThreadOrNull(): GuildMessageChannel? {
        val threadId =
            data.thread?.value?.id
                ?: return null

        return kord.getChannel(threadId)
            ?.asChannelOrNull() as? GuildMessageChannel
    }

    private suspend fun ChatInputCommandInteractionCreateEvent.handleHelp() {
        val section =
            interaction.command.strings["section"]

        interaction.respondEphemeral {
            embed {
                when (section) {
                    "admin" -> {
                        HelpEmbedFactory
                            .buildAdminHelpEmbed()
                            .invoke(this)
                    }

                    else -> {
                        HelpEmbedFactory
                            .buildUserHelpEmbed()
                            .invoke(this)
                    }
                }
            }
        }
    }
}