package io.github.himanshujain112.skytaps.control

import org.junit.Assert.*
import org.junit.Test

class ChatApprovalTest {
    private val approval = ChatApproval()
    private val send = Step(Kind.TAP, 2, sensitive = true)
    private val type = Step(Kind.TYPE, 1, "On my way!", sensitive = true)

    private fun chat(name: String = "Alex", draft: String = "On my way!", app: String = "com.whatsapp"): Screen {
        fun item(id: String, label: String) = Item(label, true, false, false, "", "$app:id/$id")
        return Screen(app, 9, listOf(
            item("conversation_contact_name", name),
            item("entry", "Message").copy(editable = true, fieldValue = draft),
            item("send", "Send")
        ))
    }

    @Test fun anExplicitMatchingVoiceRequestWorksOnTheFirstMessageButTypingNeverImpliesSend() {
        val screen = chat()
        val writing = requireNotNull(approval.action(screen, type))
        val sending = requireNotNull(approval.action(screen, send))
        assertEquals(Decision.REVIEW, decide(send, screen))
        assertFalse(approval.canSkip(sending))
        approval.heard("send on my way") { screen }
        assertTrue(approval.canSkip(writing))
        assertTrue(approval.canSkip(sending))
        approval.endTurn()
        assertFalse(approval.canSkip(sending))
        approval.heard("please type on my way") { screen }
        assertTrue(approval.canSkip(writing))
        assertFalse(approval.canSkip(sending))
    }

    @Test fun sendItIsBoundToTheExactDraftThatWasVisibleWhenSpoken() {
        approval.heard("Send it.") { chat() }
        assertEquals(send, approval.sendTarget(chat()))
        assertNull(approval.sendTarget(chat("Sam")))
        assertNull(approval.sendTarget(chat(draft = "Edited")))
        assertTrue(approval.canSkip(requireNotNull(approval.action(chat(), send))))
        assertFalse(approval.canSkip(requireNotNull(approval.action(chat(draft = "Changed"), send))))
        assertFalse(approval.canSkip(requireNotNull(approval.action(chat(), type))))
        assertNull(approval.action(chat(draft = ""), send))
    }

    @Test fun theModelCannotInventTheRecipientOrContentOrTakeSilenceAsPermission() {
        val message = requireNotNull(approval.action(chat(), send))
        for (text in listOf("yes", "don't send it", "stop sending", "send something else",
            "send a message to Sam saying on my way", "read the message", "did you send it", "")) {
            approval.heard(text) { chat() }
            assertFalse(text, approval.canSkip(message))
        }
        approval.heard("Send a message to Alex saying on my way") { chat() }
        assertTrue(approval.canSkip(message))
    }

    @Test fun aNewConversationRequiresAnExactSpokenNameAndMessage() {
        val inbox = chat().copy(items = emptyList())
        val screen = chat(app = "com.google.android.apps.messaging")
        approval.heard("Send an SMS to Alex saying on my way") { inbox }
        assertEquals(send, approval.sendTarget(screen))
        assertNull(approval.sendTarget(screen.copy(items = chat("Sam", app = screen.app).items)))
        assertNull(approval.sendTarget(chat(draft = "On my way tomorrow", app = screen.app)))
        approval.endTurn()
        assertNull(approval.sendTarget(screen))
        approval.heard("send it") { inbox }
        assertNull(approval.sendTarget(screen))
    }

    @Test fun losingTheChatOrEndingTheSessionRevokesTheRequestEvenIfTheNameReturns() {
        val original = requireNotNull(approval.action(chat(), send))
        for (next in listOf(chat("Sam"), chat().copy(window = 10), chat(app = "com.whatsapp.w4b"),
            chat().copy(items = emptyList()))) {
            approval.heard("Send it") { chat() }
            approval.observe(next)
            assertFalse(approval.active)
            assertFalse(approval.canSkip(original))
        }
        approval.heard("Send it") { null }
        assertFalse(approval.active)
        approval.heard("Send it") { chat() }
        approval.clear()
        assertFalse(approval.active)
    }

    @Test fun onlyUnambiguousNativeMessageControlsQualifyForVoiceSend() {
        val screen = chat()
        val (title, field, button) = screen.items
        for (items in listOf(
            listOf(title, field, button, title), listOf(title, field, button, field),
            listOf(title, field, button, button), listOf(title.copy(label = "New chat"), field, button),
            listOf(title.copy(viewId = ""), field, button), listOf(title, field, button.copy(link = true)),
            listOf(title, field, button.copy(viewId = "com.whatsapp:id/pay")),
            listOf(title, field, button, button.copy(viewId = "com.whatsapp:id/attachment_preview"))
        )) assertNull(approval.action(screen.copy(items = items), send))
        for (label in listOf("Send money", "Send location", "Delete", "Allow", "Buy", "Share", "Forward")) {
            assertNull(approval.action(screen.copy(items = listOf(title, field, button.copy(label = label))), send))
        }
        assertNull(approval.action(chat(app = "com.android.chrome"), send))
        assertNull(approval.action(screen, Step(Kind.LONG_PRESS, 2)))
        assertNull(approval.action(screen.copy(items = listOf(title, field.copy(label = "Password"), button)), type))
    }

    private fun viber(text: String = "Привет", title: String = ""): Screen = Screen("com.viber.voip", 920, listOf(
        Item(title, true, false, false, "0 100 1080 273", "com.viber.voip:id/toolbar", role = "interactive control"),
        Item("Сообщение...", true, true, false, "117 1832 895 2185",
            "com.viber.voip:id/send_text", fieldValue = text, role = "text field"),
        Item("Отправить", true, false, false, "919 2043 1055 2179",
            "com.viber.voip:id/btn_send", role = "button")
    ))

    @Test fun russianSendConfirmationAuthorizesOnlyTheVisibleViberDraft() {
        val screen = viber()
        approval.heard("Да, отправляй.") { screen }
        assertEquals(Step(Kind.TAP, 2, sensitive = true), approval.sendTarget(screen))
    }

    @Test fun explicitTextNoteInViberMyNotesCanBeTypedAndSavedWithoutASecondSendApproval() {
        val inbox = Screen("com.viber.voip", 919, listOf(
            Item("Чаты", true, false, false, "", "com.viber.voip:id/toolbar")
        ))
        approval.heard("Добавь заметку купить молоко в Viber") { inbox }
        val screen = viber(text = "", title = "Мои заметки")
        val typing = requireNotNull(approval.action(screen, Step(Kind.TYPE, 1, "купить молоко")))
        val typedScreen = viber(text = "купить молоко", title = "Мои заметки")
        val sending = requireNotNull(approval.action(typedScreen, Step(Kind.TAP, 2, sensitive = true)))
        assertTrue(approval.canSkip(typing))
        assertTrue(approval.canSkip(sending))
        val otherChatSend = requireNotNull(approval.action(
            viber(text = "купить молоко", title = "Алексей"), Step(Kind.TAP, 2, sensitive = true)))
        assertFalse(approval.canSkip(otherChatSend))
        val changedDraft = requireNotNull(approval.action(
            typedScreen, Step(Kind.TAP, 2, sensitive = true))).copy(text = "другой текст")
        assertFalse(approval.canSkip(changedDraft))
    }

    @Test fun viberAuthorizationIsBoundToTheExactDraftAndNativeSendButton() {
        val screen = viber()
        approval.heard("Отправляй сообщение.") { screen }
        assertNull(approval.sendTarget(viber("Другой текст")))
        val noSend = screen.copy(items = screen.items.dropLast(1))
        approval.heard("Да, отправляй.") { noSend }
        assertNull(approval.sendTarget(noSend))
    }

}
