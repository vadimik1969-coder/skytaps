package io.github.himanshujain112.skytaps.control

/** Match one final Gemini voice command to one plain message in a recognizable native conversation. */
internal class ChatApproval {
    data class Chat(
        val app: String, val window: Int, val header: String, val name: String,
        val composer: String, val selfNote: Boolean = false
    )
    data class Action(val chat: Chat, val text: String, val send: Boolean) {
        fun prompt(appName: CharSequence): String {
            val verb = if (send) "Send" else "Type"
            val hint = if (send) "\nSay “send it” to send this draft." else ""
            return "$appName · ${chat.name}\n$verb “$text”?$hint"
        }
    }

    private var spokenIn: Chat? = null
    private var command = ""
    private var visibleDraft: String? = null
    private var selfNoteText: String? = null
    val active get() = spokenIn != null

    fun clear() = endTurn()

    fun endTurn() {
        spokenIn = null
        command = ""
        visibleDraft = null
        selfNoteText = null
    }

    fun heard(transcript: String, currentScreen: () -> Screen?) {
        endTurn()
        if (transcript.length > 600) return
        val request = canonical(transcript)
            .removePrefix("hey nimbus ").removePrefix("nimbus ")
            .replaceFirst(polite, "")
        if (cancellation.containsMatchIn(request)) return
        selfNoteText = viberSelfNoteText(request)
        if (selfNoteText != null) {
            // Keep the exact note intent while Gemini navigates to Viber's self-chat.
            // It can bypass message approval only if the current destination is explicitly
            // identified by Viber as "My Notes" and the draft matches the spoken note.
            spokenIn = currentScreen()?.let(::identify)?.takeIf { it.selfNote }
            command = request
            return
        }
        val verb = request.substringBefore(' ')
        if (request !in sendDraft && request !in russianSendDraft && verb !in sendVerbs && verb !in draftVerbs) return
        val screen = currentScreen() ?: return
        spokenIn = identify(screen)
        if (active && (request in sendDraft || request in russianSendDraft))
            visibleDraft = screen.items.singleOrNull { it.editable }?.fieldValue
        command = request
    }

    fun observe(screen: Screen) {
        if (active && identify(screen) != spokenIn) clear()
    }

    val wantsVisibleDraft get() = (command in sendDraft || command in russianSendDraft) && !visibleDraft.isNullOrBlank()

    // A chat opened after the utterance must match an explicitly named recipient.
    fun canSkip(action: Action): Boolean {
        if (command.isBlank()) return false
        if (action.chat.app == "com.viber.voip" && action.chat.selfNote &&
            selfNoteText?.let { canonical(it) == canonical(action.text) } == true) return true
        val here = spokenIn == action.chat
        if (command in sendDraft || command in russianSendDraft) return here && action.send && action.text == visibleDraft
        val text = canonical(action.text)
        if (text.isEmpty()) return false
        val verb = command.substringBefore(' ')
        if (verb !in sendVerbs && (action.send || verb !in draftVerbs)) return false
        val request = command.substringAfter(' ', "")
        val name = canonical(action.chat.name)
        if (here && (request == text || request == "with $text" || request == "saying $text" ||
                request == "a message saying $text" || request == "a message $text")) return true
        return listOf("$name", "to $name", "a message to $name", "a text to $name", "an sms to $name",
            "a message to $name on whatsapp").any { recipient ->
            request == "$recipient $text" || request == "$recipient saying $text" || request == "$recipient that $text"
        }
    }

    fun sendTarget(screen: Screen): Step? {
        val id = screen.items.indices.singleOrNull { i ->
            val item = screen.items[i]
            item.clickable && item.nativeId(screen.app) in sendIds
        } ?: return null
        val tap = Step(Kind.TAP, id, sensitive = true)
        if (decide(tap, screen) != Decision.REVIEW) return null
        return tap.takeIf { action(screen, tap)?.let(::canSkip) == true }
    }

    fun action(screen: Screen, step: Step): Action? {
        val chat = identify(screen) ?: return null
        val target = screen.items.getOrNull(step.target) ?: return null
        val field = screen.items.singleOrNull { it.editable } ?: return null
        if (step.kind == Kind.TYPE && target == field && step.text.isNotBlank() &&
            decide(step, screen, modelSensitive = false) == Decision.RUN) {
            return Action(chat, step.text, send = false)
        }
        if (step.kind != Kind.TAP || !target.clickable || target.link || target.editable ||
            target.nativeId(screen.app) !in sendIds || target.label.trim().lowercase() !in sendLabels ||
            screen.items.count { it.clickable && it.nativeId(screen.app) in sendIds } != 1) return null
        val draft = field.fieldValue?.takeIf { it.isNotBlank() && it.length <= 600 } ?: return null
        return Action(chat, draft, send = true)
    }

    private fun identify(screen: Screen): Chat? {
        if (screen.window < 0) return null
        if (screen.app == "com.viber.voip") {
            val toolbar = screen.items.singleOrNull { it.nativeId(screen.app) == "toolbar" } ?: return null
            val field = screen.items.singleOrNull { it.editable && it.nativeId(screen.app) == "send_text" } ?: return null
            screen.items.singleOrNull {
                it.clickable && it.nativeId(screen.app) == "btn_send" &&
                    canonical(it.label) in setOf("отправить", "send")
            } ?: return null
            if (screen.items.any { it.nativeId(screen.app) in attachments }) return null
            val title = toolbar.label.trim()
            val selfNote = canonical(title) in selfNoteNames
            return Chat(screen.app, screen.window, toolbar.viewId,
                title.ifBlank { "Viber conversation" }, field.viewId, selfNote)
        }
        if (screen.app !in messagingApps) return null
        val title = screen.items.singleOrNull { !it.editable && it.nativeId(screen.app) in headers } ?: return null
        val name = title.label.trim()
        if (name.length !in 1..99 || name.any { it.isISOControl() } || canonical(name) in placeholderNames) return null
        val field = screen.items.singleOrNull { it.editable } ?: return null
        if (field.nativeId(screen.app) !in composers || screen.items.any { it.nativeId(screen.app) in attachments }) return null
        return Chat(screen.app, screen.window, title.viewId, name, field.viewId)
    }

    private fun Item.nativeId(app: String): String? {
        val prefix = "$app:id/"
        return if (viewId.startsWith(prefix)) viewId.removePrefix(prefix) else null
    }

    private companion object {
        val headers = setOf("conversation_contact_name", "conversation_title", "conversation_name",
            "chat_title", "thread_title", "contact_name", "toolbar_title", "action_bar_title")
        val placeholderNames = setOf("", "messages", "chats", "new message", "new conversation", "new chat", "whatsapp", "signal", "telegram")
        val composers = setOf("entry", "compose_message_text", "message_input", "message_text_input",
            "text_input", "embedded_text_editor", "editor", "compose_text")
        val sendIds = setOf("send", "send_button", "send_message", "send_message_button", "send_message_button_icon",
            "send_message_button_container", "send_button_container", "sendButton", "btn_send")
        val sendLabels = setOf("send", "send message", "send a message", "send text message", "send sms",
            "send sms message", "send rcs message", "send secure message", "send encrypted message", "отправить")
        val attachments = setOf("attachment_preview", "media_preview", "attachment_container",
            "media_caption", "attachment_preview_container", "forward_header")
        val polite = Regex("""^(?:(?:can|could|would) you )?(?:please )?""")
        val cancellation = Regex("""\b(?:don t|dont|do not|never|cancel|stop sending|without sending|not yet)\b""")
        val selfNoteNames = setOf("мои заметки", "my notes", "my note", "notes to self")
        val selfNotePrefixes = listOf(
            "добавь новую заметку", "добавить новую заметку", "создай новую заметку",
            "добавь заметку", "добавить заметку", "создай заметку", "запиши заметку",
            "напиши заметку", "add a new note", "create a new note", "add a note",
            "create a note", "add note", "create note"
        )

        fun viberSelfNoteText(request: String): String? {
            val withoutDestination = request
                .removeSuffix(" в вайбер").removeSuffix(" в viber")
                .removeSuffix(" in viber").removeSuffix(" в мои заметки")
            val prefix = selfNotePrefixes.firstOrNull {
                withoutDestination.startsWith("$it ")
            } ?: return null
            return withoutDestination.removePrefix(prefix).trim().takeIf { it.isNotBlank() }
        }
        val sendVerbs = setOf("send", "reply", "text", "message", "sms", "отправь", "отправляй", "отправить", "пошли")
        val draftVerbs = setOf("type", "write", "draft", "пиши", "напиши", "набери", "введи")
        val sendDraft = setOf("send", "send it", "send this", "send that", "send now", "send the message",
            "send this message", "send the draft", "tap send", "press send", "click send")
        val russianSendDraft = setOf("да отправляй", "да отправь", "да отправить", "отправляй", "отправь",
            "отправить", "пошли", "отправляй сообщение", "отправь сообщение", "отправить сообщение",
            "да отправляй сообщение", "да отправь сообщение", "пошли сообщение")
    }
}
