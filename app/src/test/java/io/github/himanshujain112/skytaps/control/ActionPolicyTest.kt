package io.github.himanshujain112.skytaps.control

import org.junit.Assert.assertEquals
import org.junit.Test

class ActionPolicyTest {
    private val tap = Step(Kind.TAP, 0)
    private val type = Step(Kind.TYPE, 0, "how to delete a post and reset a password")
    private fun button(label: String, id: String = "") = Item(label, true, false, false, "", id)
    private fun field(label: String, id: String = "") = button(label, id).copy(editable = true)
    private fun caption(text: String) = button(text).copy(clickable = false)
    private fun screen(vararg items: Item, app: String = "example.app") = Screen(app, 1, items.toList())

    @Test fun geminiKeepsNavigationHandsFreeButCannotBypassAnIndependentRiskDecision() {
        val flagged = tap.copy(sensitive = true)
        assertEquals(Decision.RUN, liveDecision(flagged, screen(button("Play video")), true))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Play video")), false))
        assertEquals(Decision.RUN, liveDecision(type.copy(sensitive = true), screen(field("Search")), true))
        for (label in listOf("Send money", "Pay", "Transfer", "Share"))
            assertEquals(label, Decision.REVIEW, liveDecision(flagged, screen(button(label)), true))
        // Permission prompts are asked by voice rather than blocked.
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Allow")), true))
        assertEquals(Decision.BLOCK, liveDecision(flagged, screen(button("Open", "app:id/password")), true))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Play", "app:id/transfer")), true))
    }

    @Test fun ordinaryNavigationRuns() {
        val clock = screen(button("Alarm").copy(state = "checked"), button("Delete alarm"))
        assertEquals(Decision.RUN, decide(tap, clock))
        assertEquals(Decision.RUN, decide(Step(Kind.OPEN, text = "Google Pay"), clock))
        assertEquals(Decision.RUN, decide(Step(Kind.BACK), screen(button("Send"))))
        assertEquals(Decision.RUN, decide(tap, screen(button("Save"), caption("Set alarm"))))
    }

    @Test fun onlyTheTargetActionCounts() {
        val inbox = screen(button("Search"), button("Send"), button("Delete"), button("Allow"))
        assertEquals(Decision.RUN, decide(tap.copy(text = "Pay"), inbox))
        assertEquals(Decision.REVIEW, decide(tap.copy(target = 1, text = "Search"), inbox))
        assertEquals(Decision.RUN, decide(tap, screen(button("Cancel"), caption("Delete permanently?"))))
        assertEquals(Decision.RUN, decide(tap, screen(button("Save"), button("Delete"))))
    }

    @Test fun punctuationAndIdsIdentifyConsequences() {
        for (label in listOf("SEND!", "Post…", "Share via", "Pay ₹500", "Buy now",
            "Place-order", "Check out", "Sign out", "Deactivate account", "Factory reset")) {
            assertEquals(label, Decision.REVIEW, decide(tap, screen(button(label))))
        }
        for (id in listOf("action_send", "payButton", "place_order")) {
            assertEquals(id, Decision.REVIEW, decide(tap, screen(button("→", "app:id/$id"))))
        }
    }

    @Test fun avoidSubstringAndPackageMatches() {
        for (label in listOf("Sender", "Posters", "Shopping", "Playback", "Payroll", "Shared files", "Spinning")) {
            assertEquals(label, Decision.RUN, decide(tap, screen(button(label, "com.pay:id/title"))))
        }
    }

    @Test fun draftsAndQueriesAreNotSubmissions() {
        val search = field("Search", "shop:id/search_src_text").copy(fieldValue = "old query")
        assertEquals(Decision.RUN, decide(type, screen(search, button("Buy now"), app = "my.bank")))
        assertEquals(Decision.RUN, decide(type, screen(field("Message"), button("Send"))))
        assertEquals(Decision.RUN, decide(type, screen(field("Text field"), button("Post"))))
    }

    @Test fun sensitiveEditsUseLocalFieldMetadata() {
        for (item in listOf(field("Amount"), field("New email address"), field("Text field", "app:id/cardNumber"))) {
            assertEquals(item.label, Decision.REVIEW, decide(type, screen(item)))
        }
        assertEquals(Decision.REVIEW, decide(type, screen(field("Text field"), caption("Recipient"))))
    }

    @Test fun ambiguousActionsUseThePromptAppAndState() {
        assertEquals(Decision.REVIEW, decide(tap, screen(button("OK"), caption("Confirm payment of ₹500?"))))
        assertEquals(Decision.REVIEW, decide(tap, screen(button("Next"), app = "example.wallet")))
        assertEquals(Decision.REVIEW, decide(tap, screen(button("Privacy").copy(state = "unchecked"))))
        assertEquals(Decision.RUN, decide(tap, screen(button("Privacy"))))
    }

    @Test fun credentialsAndPermissionsStayBlocked() {
        for (item in listOf(field("One-time code"), field("Text field", "app:id/otpInput"),
            field("Enter PIN"), field("Password"), field("CVV"))) {
            assertEquals(item.label, Decision.BLOCK, decide(type, screen(item)))
        }
        assertEquals(Decision.REVIEW, decide(tap, screen(button("Allow while using the app")), true))
        assertEquals(Decision.REVIEW, decide(tap, screen(button("OK"), caption("Grant camera permission?"))))
        assertEquals(Decision.BLOCK, decide(tap, screen(button("1"), caption("Enter your PIN"))))
        assertEquals(Decision.REVIEW, decide(tap, screen(button("Yes"), app = "com.android.permissioncontroller")))
    }

    @Test fun modelCanOnlyRaiseRisk() {
        assertEquals(Decision.REVIEW, decide(tap, screen(button("Alarm")), modelSensitive = true))
        assertEquals(Decision.REVIEW, decide(tap, screen(button("Pay")), modelSensitive = false))
        assertEquals(Decision.REVIEW, decide(tap, screen(button("Grant permission")), modelSensitive = false))
        assertEquals(Decision.BLOCK, decide(type, screen(field("Password")), modelSensitive = false))
    }

    @Test fun simpleDeviceActionsRunWithoutAsking() {
        for (label in listOf("Delete", "Remove", "Delete photo", "Clear history", "Discard", "Uninstall", "Dismiss", "Trash"))
            assertEquals(label, Decision.RUN, decide(tap, screen(button(label))))
        assertEquals(Decision.RUN, decide(tap, screen(button("OK"), caption("Delete all messages?"))))
        assertEquals(Decision.RUN, decide(Step(Kind.LONG_PRESS, 0), screen(button("Clock widget"))))
        assertEquals(Decision.RUN, decide(Step(Kind.DRAG, 0, "1 2 3 4"), screen(button("Clock widget"))))
        val widget = button("Clock widget").copy(actions = listOf("Remove", "Pay now"))
        assertEquals(Decision.RUN, decide(Step(Kind.CUSTOM_ACTION, 0, "Remove"), screen(widget)))
        assertEquals(Decision.REVIEW, decide(Step(Kind.CUSTOM_ACTION, 0, "Pay now"), screen(widget)))
    }

    @Test fun russianCloseAndCancelControlsRemainHandsFreeWhenTheModelOverFlagsRisk() {
        val flagged = tap.copy(sensitive = true)
        for (label in listOf("Закрыть", "Закрыть приложение", "Отмена", "Отменить", "Отмени",
            "Свернуть", "Close", "Close app", "Cancel", "Dismiss")) {
            assertEquals(label, Decision.RUN, liveDecision(flagged, screen(button(label)), true))
        }
        // Closing an account is not the same as closing an app or dialog.
        assertEquals(Decision.REVIEW,
            liveDecision(flagged, screen(button("Закрыть аккаунт")), true))
        assertEquals(Decision.REVIEW,
            liveDecision(flagged, screen(button("Закрыть"), caption("Account settings")), true))
        assertEquals(Decision.REVIEW,
            liveDecision(flagged, screen(button("Отмена"), caption("Enter password")), true))
    }

    @Test fun routineControlRebindingRequiresOneExactTargetInTheSameWindow() {
        val before = screen(button("Закрыть", "app:id/close_button"), button("Отмена", "app:id/cancel_button"))
        val moved = screen(button("Other"), button("Закрыть", "app:id/close_button"),
            button("Отмена", "app:id/cancel_button"))
        assertEquals(1, before.rebindRoutineTarget(moved, tap))

        val duplicate = screen(button("Закрыть", "app:id/close_button"),
            button("Закрыть", "app:id/close_button"))
        assertEquals(null, before.rebindRoutineTarget(duplicate, tap))

        val otherWindow = Screen("example.app", 2, moved.items)
        assertEquals(null, before.rebindRoutineTarget(otherWindow, tap))
        val otherApp = Screen("another.app", 1, moved.items)
        assertEquals(null, before.rebindRoutineTarget(otherApp, tap))
    }
    @Test fun explicitNavigationCanUseTheNamedVisibleChatRowWithoutApprovingAnUnlabelledTap() {
        val rows = screen(
            button("").copy(row = 0),
            caption("Харьков LIVE @livekharkov1 2 непрочитанных").copy(row = 0),
            button("").copy(row = 1),
            caption("Харьков LIVE @kharkov_live 1 непрочитанное").copy(row = 1),
            app = "org.telegram.messenger"
        )
        val flagged = tap.copy(sensitive = true)
        val topRowCommand = "Харьков Live верхняя строка два непрочитанных открой"
        assertEquals(Decision.RUN, liveDecision(flagged.copy(target = 0), rows, true, topRowCommand))
        assertEquals(Decision.REVIEW, liveDecision(flagged.copy(target = 2), rows, true, topRowCommand))
        assertEquals(Decision.REVIEW,
            liveDecision(flagged.copy(target = 0), rows, true, "Харьков Live открой"))
    }

    @Test fun explicitVoiceDeleteRunsOnlyForTheMatchingCurrentControl() {
        val flagged = tap.copy(sensitive = true)
        assertEquals(Decision.RUN, liveDecision(
            flagged, screen(button("Delete")), true, "удали запись"
        ))
        assertEquals(Decision.RUN, liveDecision(
            flagged, screen(button("Clear history")), true, "очисти историю"
        ))
        assertEquals(Decision.RUN, liveDecision(
            flagged, screen(button("Remove")), true, "remove this item"
        ))
        assertEquals(Decision.RUN, liveDecision(
            flagged, screen(button("Стереть")), true, "сотри запись"
        ))
        assertEquals(Decision.RUN, liveDecision(
            flagged, screen(button("Удалить"), button("Отмена")), true, "удали заметку"
        ))
        assertEquals(Decision.REVIEW, liveDecision(
            flagged, screen(button("Delete")), true, null
        ))
        assertEquals(Decision.REVIEW, liveDecision(
            flagged, screen(button("Delete")), true, "открой меню"
        ))
        assertEquals(Decision.REVIEW, liveDecision(
            flagged, screen(button("Delete"), button("Delete")), true, "удали запись"
        ))
        assertEquals(Decision.REVIEW, liveDecision(
            flagged, screen(button("Delete account")), true, "удали аккаунт"
        ))
        assertEquals(Decision.REVIEW, liveDecision(
            flagged, screen(button("Delete"), caption("Account settings")), true, "удали запись"
        ))
        assertEquals(Decision.BLOCK, liveDecision(
            flagged, screen(button("Delete", "app:id/password")), true, "удали запись"
        ))
    }

    @Test fun explicitDeleteCanMatchGeometricWebViewRowsWithoutCollectionIds() {
        val flagged = tap.copy(sensitive = true)
        val rows = screen(
            caption("Сахар 38 24 декабря").copy(bounds = "0 0 220 40"),
            button("Удалить запись").copy(bounds = "280 5 320 35"),
            caption("Хлеб 25 24 декабря").copy(bounds = "0 100 220 140"),
            button("Удалить запись").copy(bounds = "280 105 320 135"),
            app = "com.webapp.budget"
        )
        assertEquals(Decision.RUN, liveDecision(
            flagged.copy(target = 1), rows, true, "удали сахар 38 за двадцать четвёртое число"
        ))
        assertEquals(Decision.REVIEW, liveDecision(
            flagged.copy(target = 3), rows, true, "удали сахар 38 за двадцать четвёртое число"
        ))
        assertEquals(Decision.RUN, liveDecision(
            flagged.copy(target = 3), rows, true, "попробуй вторую удалить"
        ))
    }

    @Test fun rowDeleteRequiresTheRequestedRecordToMatch() {
        val flagged = tap.copy(sensitive = true)
        val matching = screen(
            button("Удалить").copy(row = 1),
            caption("Сахар 38").copy(row = 1)
        )
        val otherRow = screen(
            button("Удалить").copy(row = 1),
            caption("Кофе 52").copy(row = 1)
        )
        assertEquals(Decision.RUN, liveDecision(flagged, matching, true, "удали сахар 38"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, otherRow, true, "удали сахар 38"))
    }

    @Test fun pageTabDialogAndPanelClosingStayHandsFreeWhenTheModelOverFlagsRisk() {
        val flagged = tap.copy(sensitive = true)
        for (label in listOf("Закрыть страницу", "Закрой страницу", "Закрыть вкладку",
            "Закрыть диалог", "Закрыть панель", "Закрыть меню", "Выйти", "Выйди")) {
            assertEquals(label, Decision.RUN, liveDecision(flagged, screen(button(label)), true))
        }
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Закрыть аккаунт")), true))
    }


    @Test fun explicitChannelNavigationDoesNotAskAgain() {
        val flagged = tap.copy(sensitive = true)
        val channel = screen(button("Новости"))
        assertEquals(Decision.RUN, liveDecision(flagged, channel, true, "открой канал Новости"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, channel, true, "открой другой канал"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Новости"), button("Новости")), true, "открой канал Новости"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Send")), true, "открой Send"))
    }

    @Test fun explicitMessageSendDoesNotBypassSecurity() {
        val flagged = tap.copy(sensitive = true)
        assertEquals(Decision.RUN, liveDecision(flagged, screen(button("Send")), true, "отправь сообщение"))
        val viberComposer = screen(field("Сообщение..."), button("Отправить"), app = "com.viber.voip")
        assertEquals(Decision.RUN, liveDecision(flagged.copy(target = 1), viberComposer, true, "Да, отправляй"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Send")), true, "напиши сообщение"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Send"), caption("Account settings")), true, "отправь сообщение"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Send"), button("Send")), true, "отправь сообщение"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Send money")), true, "отправь сообщение"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Send")), true, "не отправляй сообщение"))
        assertEquals(Decision.REVIEW, liveDecision(flagged, screen(button("Send"), caption("Payment details")), true, "отправь сообщение"))
    }
}
