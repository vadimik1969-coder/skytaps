package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.Mode
import io.github.himanshujain112.skytaps.chat.UserNotice
import org.json.JSONObject
import org.json.JSONArray

/** Each observation can authorize at most one operation in the current spoken turn. */
internal class PhoneTurn(private val clock: () -> Long) {
    private var revision = 0
    private var snapshot: Screen? = null
    private var expires = 0L
    private var count = 0
    private var refreshes = 0
    private var terminal: String? = null
    private var completedAction: String? = null
    private var terminalUntil = 0L
    private var startingWindow: Pair<String, Int>? = null
    // A committed UI action is at-most-once for the current user intent, across apps
    // and provider/tool interruptions. Only a new independent spoken request resets it.
    private var committedAction: String? = null
    private var commitActionLocked = false
    // A delete menu item may only open the app's own confirmation dialog. Permit one
    // matching confirmation tap from that exact fresh dialog, then lock again.
    private var deleteConfirmationPending = false
    private var deleteConfirmationUsed = false
    private var deleteConfirmationScreen: Screen? = null
    private var deleteOrigin: Pair<Screen, Step>? = null
    val active get() = expires > clock()
    val hasActed get() = count > 0
    var epoch = 0
        private set

    fun begin(app: String? = null, window: Int? = null) {
        end()
        expires = clock() + PhoneService.TASK_MILLIS
        if (app != null && window != null) startingWindow = app to window
    }

    fun end() {
        epoch++
        count = 0
        refreshes = 0
        expires = 0
        snapshot = null
        terminal = null
        completedAction = null
        terminalUntil = 0
        startingWindow = null
    }

    // Gemini can ask to observe and then send the very action already performed on the phone.
    // Answer that duplicate with the original outcome without authorizing a second dispatch.
    fun finish(result: String, expected: Int, kind: Kind? = null): String {
        check(expected)
        end()
        terminal = result
        completedAction = when (kind) {
            Kind.OPEN -> "launch"
            Kind.SCROLL_TO -> "scroll_until"
            else -> kind?.name?.lowercase()
        }
        terminalUntil = clock() + 12_000
        return result
    }

    fun finishedResult(action: String? = null): String? = terminal.takeIf {
        clock() < terminalUntil && (action == null || action == completedAction)
    }

    fun newSpeech() {
        terminal = null
        completedAction = null
    }

    /** The first navigation or scroll can use a fresh local view in the original window.
     * Never reuse an unobserved model target ID for a tap or text entry. */
    fun initialNavigation(arguments: JSONObject, screen: Screen, expected: Int): Step? {
        check(expected)
        if (hasActed || snapshot != null || startingWindow != (screen.app to screen.window)) return null
        if (arguments.has("sensitive") && arguments.opt("sensitive") != false) return null
        val step = when (arguments.optString("action")) {
            "home" -> Step(Kind.HOME)
            "back" -> Step(Kind.BACK)
            "recents" -> Step(Kind.RECENTS)
            "new_tab" -> if (isChrome(screen.app)) Step(Kind.NEW_TAB) else return null
            "up", "down" -> {
                val direction = if (arguments.getString("action") == "down") Kind.DOWN else Kind.UP
                val id = screen.verticalTarget(direction) ?: return null
                Step(direction, id)
            }
            "scroll_until" -> {
                val anchor = (arguments.opt("text") as? String)?.let(::canonical) ?: return null
                if (anchor.length !in 1..72) return null
                Step(Kind.SCROLL_TO, text = anchor)
            }
            else -> return null
        }
        count++
        return step
    }

    fun resetActionGuard() {
        committedAction = null
        commitActionLocked = false
        deleteConfirmationPending = false
        deleteConfirmationUsed = false
        deleteConfirmationScreen = null
        deleteOrigin = null
    }

    /** Final/irreversible controls are recognized from their accessible label or resource ID,
     * not from a particular app package. */
    fun isCommitAction(screen: Screen, step: Step, forceCommit: Boolean = false): Boolean {
        if (forceCommit) return true
        if (step.kind !in setOf(Kind.TAP, Kind.CUSTOM_ACTION)) return false
        val item = screen.items.getOrNull(step.target)
        val id = item?.viewId?.substringAfterLast('/')?.lowercase().orEmpty()
        val label = canonical(item?.label.orEmpty())
        val custom = canonical(step.text)
        val evidence = "$id $label $custom"
        val commitVerbs = setOf(
            "save", "submit", "send", "post", "publish", "delete", "remove",
            "trash", "confirm", "checkout", "purchase", "pay", "transfer", "insert",
            "сохран", "отправ", "публиков", "удал", "стер", "подтверд",
            "оплат", "заказ", "перев", "внес", "запис"
        )
        val tokens = evidence.split(' ')
        val strongCommit = tokens.any { token -> commitVerbs.any { token.startsWith(it) } }
        // "Add" can open a creation form rather than submit it. Treat it as final only
        // when the current screen already contains an editable field and the control is
        // an explicit Add button/record control.
        val addControl = label in setOf("add", "добавить", "добавить запись", "add record", "add entry", "create", "создать")
        val explicitAddButtonId = id in setOf("addbtn", "add_btn", "addbutton", "add_button")
        val addCommit = explicitAddButtonId || addControl && screen.items.any { it.editable }
        return strongCommit || addCommit
    }

    private fun isDeleteTarget(screen: Screen, step: Step): Boolean {
        if (step.kind !in setOf(Kind.TAP, Kind.CUSTOM_ACTION)) return false
        val item = screen.items.getOrNull(step.target) ?: return false
        val evidence = canonical(item.label + " " + item.viewId.substringAfterLast('/') + " " + step.text)
        return listOf("удал", "delete", "remove", "trash", "erase").any(evidence::contains)
    }

    private fun hasDeleteConfirmationPrompt(screen: Screen): Boolean {
        val text = canonical(screen.items.filter { !it.clickable }.joinToString(" ") { it.label })
        val asksToConfirm = text.contains("вы уверены") || text.contains("are you sure") ||
            text.contains("permanently")
        val namesDeletedItem = (text.contains("удал") || text.contains("delete") || text.contains("remove")) &&
            listOf("заметк", "запис", "note", "record", "item").any { text.contains(it) }
        return asksToConfirm || namesDeletedItem
    }

    private fun nativeAlertButtonPair(screen: Screen): Pair<Int, Int>? {
        val clickable = screen.items.indices.filter { screen.items[it].clickable && screen.items[it].enabled }
        if (clickable.size != 2) return null
        val positive = clickable.singleOrNull {
            screen.items[it].viewId.substringAfterLast('/') == "button1"
        } ?: return null
        val negative = clickable.singleOrNull {
            screen.items[it].viewId.substringAfterLast('/') == "button2"
        } ?: return null
        return positive to negative
    }

    private fun confirmationSignature(screen: Screen): String? {
        nativeAlertButtonPair(screen)?.let { return "android-alert:button1:button2" }
        val prompt = hasDeleteConfirmationPrompt(screen)
        val candidates = screen.items.indices.filter { index ->
            val item = screen.items[index]
            if (!item.clickable) return@filter false
            val label = canonical(item.label + " " + item.viewId.substringAfterLast('/'))
            val destructive = listOf("удал", "delete", "remove", "trash", "erase").any(label::contains)
            val affirmative = prompt && label in setOf("ok", "okay", "да", "yes", "confirm", "подтвердить", "подтверждаю")
            destructive || affirmative
        }
        return candidates.singleOrNull()?.let { index ->
            val item = screen.items[index]
            listOf(item.viewId.substringAfterLast('/'), canonical(item.label), item.role).joinToString("|")
        }
    }

    private fun sameDeleteConfirmationScreen(screen: Screen): Boolean {
        val saved = deleteConfirmationScreen ?: return false
        return screen.app == saved.app && screen.window == saved.window &&
            confirmationSignature(screen) != null &&
            confirmationSignature(screen) == confirmationSignature(saved)
    }

    private fun isDeleteConfirmationTarget(screen: Screen, step: Step): Boolean {
        if (step.kind !in setOf(Kind.TAP, Kind.CUSTOM_ACTION) || !sameDeleteConfirmationScreen(screen)) return false
        nativeAlertButtonPair(screen)?.let { (positive, _) -> return step.target == positive }
        val prompt = hasDeleteConfirmationPrompt(screen)
        val candidates = screen.items.indices.filter { index ->
            val item = screen.items[index]
            if (!item.clickable || !item.enabled) return@filter false
            val label = canonical(item.label + " " + item.viewId.substringAfterLast('/'))
            val destructive = listOf("удал", "delete", "remove", "trash", "erase").any(label::contains)
            val affirmative = prompt && label in setOf("ok", "okay", "да", "yes", "confirm", "подтвердить", "подтверждаю")
            destructive || affirmative
        }
        return candidates.size == 1 && candidates.single() == step.target
    }

    /** Arm one follow-up only when a delete tap opened an actual confirmation surface. */
    fun armDeleteConfirmation(before: Screen, step: Step, after: Screen): Boolean {
        if (!commitActionLocked || deleteConfirmationUsed || !isDeleteTarget(before, step) ||
            after.app != before.app || after == before) return false
        val prompt = hasDeleteConfirmationPrompt(after)
        val cancel = after.items.any { item ->
            item.clickable && canonical(item.label) in setOf("отмена", "cancel", "нет", "no")
        }
        val candidates = after.items.indices.filter { index ->
            val item = after.items[index]
            if (!item.clickable || !item.enabled) return@filter false
            val label = canonical(item.label + " " + item.viewId.substringAfterLast('/'))
            val destructive = listOf("удал", "delete", "remove", "trash", "erase").any(label::contains)
            val affirmative = prompt && label in setOf("ok", "okay", "да", "yes", "confirm", "подтвердить", "подтверждаю")
            destructive || affirmative
        }
        val nativeAlert = after.window != before.window && nativeAlertButtonPair(after) != null
        if ((candidates.size != 1 && !nativeAlert) ||
            !(prompt || after.window != before.window && cancel || nativeAlert)) return false
        deleteConfirmationPending = true
        deleteConfirmationScreen = after
        deleteOrigin = before to step
        return true
    }

    fun deleteConfirmationPending(screen: Screen): Boolean =
        deleteConfirmationPending && sameDeleteConfirmationScreen(screen)

    fun allowsDeleteConfirmation(screen: Screen, step: Step): Boolean =
        deleteConfirmationPending && isDeleteConfirmationTarget(screen, step)

    fun pendingDeleteOrigin(): Pair<Screen, Step>? = deleteOrigin

    fun clearDeleteOrigin() { deleteOrigin = null }

    /** Once a final action is dispatched, permit only observation and scrolling, except for
     * one app-owned confirmation tap that follows a fresh, explicit delete dialog. */
    fun allowAction(screen: Screen, step: Step, forceCommit: Boolean = false): Boolean {
        val observational = step.kind in setOf(Kind.UP, Kind.DOWN, Kind.SCROLL_TO, Kind.WAIT)
        if (commitActionLocked && !observational) {
            if (!deleteConfirmationPending || !isDeleteConfirmationTarget(screen, step)) return false
            deleteConfirmationPending = false
            deleteConfirmationUsed = true
            deleteConfirmationScreen = null
        }
        if (isCommitAction(screen, step, forceCommit)) {
            commitActionLocked = true
            val item = screen.items.getOrNull(step.target)
            committedAction = listOf(
                screen.app,
                item?.viewId.orEmpty(),
                canonical(item?.label.orEmpty()),
                step.kind.name.lowercase()
            ).joinToString("|")
        }
        return true
    }

    fun check(expected: Int) {
        if (expected != epoch || expires <= clock())
            throw UserNotice("Task stopped. Wait for a new voice request.")
    }

    fun launched(expected: Int) {
        check(expected)
        check(!hasActed)
        snapshot = null
        count++
    }

    fun continueFrom(screen: Screen, expected: Int, completed: Int, remaining: List<String>, history: List<String>): String {
        check(expected)
        check(!hasActed && completed in 0 until PhoneService.STEP_BUDGET && remaining.isNotEmpty())
        count = completed
        return JSONObject(observe(screen, expected, history))
            .put("completed", false)
            .put("stepsCompleted", completed)
            .put("remaining", JSONArray(remaining))
            .put("next", "Continue the user's request from this screen. Do not repeat completed steps. Ask if ambiguous.")
            .toString()
    }

    fun observe(screen: Screen, expected: Int, history: List<String> = emptyList()): String {
        check(expected)
        snapshot = screen
        return screen.observation().put("revision", ++revision).apply {
            if (history.isNotEmpty()) put("recentActions", JSONArray(history))
        }.toString()
    }

    fun requiresObservation(arguments: JSONObject, screen: Screen): Boolean {
        check(epoch)
        val last = snapshot ?: return true
        if (arguments.index("revision") != revision) return true
        // Never carry a target across apps or windows.
        if (screen.app != last.app || screen.window != last.window) return true
        if (last == screen) return false
        // Accessibility can reorder unrelated nodes while an app is settling. Keep a one-use
        // observation only when its exact target can be uniquely rebound by stable identity.
        val step = runCatching { decodeStep(arguments.toString(), last) }.getOrNull() ?: return true
        return last.rebindStableTarget(screen, step) == null
    }

    fun refreshReason(arguments: JSONObject, screen: Screen): String {
        val last = snapshot ?: return "missing_snapshot"
        if (screen.app != last.app) return "app_changed"
        if (screen.window != last.window) return "window_changed"
        if (last != screen) return "controls_changed"
        if (arguments.index("revision") != revision) return "revision_mismatch"
        return "unknown"
    }
    fun refresh(screen: Screen, expected: Int, history: List<String> = emptyList()): String {
        if (++refreshes > 3) throw UserNotice("The screen is still changing. Try again when it settles.")
        return JSONObject(observe(screen, expected, history))
            .put("retry", "No action was taken. Reconsider the target using these updated controls and revision.").toString()
    }

    /** A screenshot-coordinate action consumes the same one-use observation as a numbered control. */
    fun consumePoint(arguments: JSONObject, screen: Screen, expected: Int) {
        check(expected)
        val last = snapshot
        snapshot = null
        if (last == null || last != screen || arguments.index("revision") != revision)
            throw UserNotice("This view changed or was already used. Observe again.")
        if (++count > PhoneService.STEP_BUDGET)
            throw UserNotice("${PhoneService.STEP_BUDGET} steps reached. Wait for another command.")
        refreshes = 0
    }

    fun consume(arguments: JSONObject, screen: Screen): Step {
        check(epoch)
        val last = snapshot
        if (last == null || arguments.index("revision") != revision ||
            last.app != screen.app || last.window != screen.window) {
            snapshot = null
            throw UserNotice("This view changed or was already used. Observe again.")
        }
        val decoded = decodeStep(arguments.toString(), last)
        val step = if (last == screen) decoded else {
            val rebound = last.rebindStableTarget(screen, decoded)
                ?: run {
                    snapshot = null
                    throw UserNotice("The target changed. Observe the current screen again.")
                }
            decoded.copy(target = rebound).also(screen::validate)
        }
        snapshot = null
        if (step.kind == Kind.DONE || step.kind == Kind.STOP) throw UserNotice("Unexpected action.")
        if (++count > PhoneService.STEP_BUDGET) throw UserNotice("${PhoneService.STEP_BUDGET} steps reached. Wait for another command.")
        refreshes = 0
        return step
    }
}


/** Gemini Live is already the single decision-maker and tool caller; never run a second transcript executor. */
internal fun shouldRunTranscriptExecutor(mode: Mode): Boolean = mode.provider != io.github.himanshujain112.skytaps.Provider.GEMINI


/** Recognizes a fresh, explicit phone-control request so the previous turn's final-action lock cannot block it. */
internal fun isIndependentPhoneRequest(text: String): Boolean {
    val normalized = canonical(text)
    val explicit = listOf(
        "добавь", "добавить", "внеси", "запиши", "удали", "удалить",
        "открой", "открыть", "запусти", "запустить", "перейди", "покажи", "найди",
        "прочитай", "прочитать", "зачитай", "зачитать", "озвучь", "озвучить", "read aloud", "read messages", "read unread",
        "создай", "сделай", "закрой", "закрыть", "закрывай", "закройте", "сверни",
        "выйди", "вернись", "отмени", "назад", "нажми", "нажать", "тапни", "кликни", "выбери",
        "включи", "выключи", "сохрани", "сохранить", "отправь", "отправляй", "отправить", "пошли",
        "опубликуй", "опубликовать", "подтверди", "подтвердить", "оплати", "оплатить",
        "закажи", "заказать", "переведи", "перевести",
        "open", "launch", "add", "delete", "remove", "show", "find", "close", "dismiss",
        "back", "go back", "tap", "click", "press", "select", "save", "submit", "send",
        "post", "publish", "confirm", "pay", "purchase", "transfer", "cancel"
    ).any { phrase ->
        Regex("(^| )" + Regex.escape(phrase) + "( |$)").containsMatchIn(normalized)
    }
    val clarification = listOf(
        "надо нажать", "нужно нажать", "красный крестик", "крестик справа",
        "в таблицу", "клавиатуру", "проверь", "проверить", "не добавил", "не добавила",
        "не сохрани", "не получилось", "не работает"
    ).any(normalized::contains)
    return explicit && !clarification
}
