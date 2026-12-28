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
    // Keep mutation guard across interrupted/restarted tool epochs.
    private var lastBudgetMutationKey: String? = null
    private var lastBudgetMutationKind: String? = null
    private var budgetMutationLocked = false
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

    fun resetBudgetMutationGuard() {
        lastBudgetMutationKey = null
        lastBudgetMutationKind = null
        budgetMutationLocked = false
    }

    /** After one budget mutation, allow only observation/scrolling until the user starts a new operation. */
    fun allowBudgetMutation(screen: Screen, step: Step): Boolean {
        if (screen.app != "com.webapp.budget") return true
        val item = screen.items.getOrNull(step.target)
        val id = item?.viewId?.substringAfterLast('/')?.lowercase().orEmpty()
        val label = canonical(item?.label.orEmpty())
        val box = item?.box()
        val rightEdge = screen.items.mapNotNull { it.box()?.right }.maxOrNull() ?: 0
        val add = step.kind == Kind.TAP && (
            id in setOf("addbtn", "add_btn", "savebtn", "save_btn") ||
                label.contains("добавить в таблицу") || label == "добавить" || label == "сохранить"
        )
        val sameRightColumn = step.kind == Kind.TAP && box != null && item?.label.isNullOrBlank() &&
            id.isBlank() && rightEdge > 0 && box.right >= (rightEdge * 0.92).toInt() &&
            box.width() <= 120 && box.height() <= 120 &&
            screen.items.count { other ->
                val otherBox = other.box()
                other.clickable && otherBox != null && otherBox.width() <= 120 && otherBox.height() <= 120 &&
                    kotlin.math.abs(otherBox.centerX() - box.centerX()) <= 16 &&
                    kotlin.math.abs(otherBox.centerY() - box.centerY()) >= 80
            } >= 2
        val delete = step.kind == Kind.TAP && (
            id.contains("delete") || id.contains("remove") || id.contains("trash") ||
                label.contains("удал") || label.contains("delete") || label.contains("remove") || sameRightColumn
        )
        val kind = when {
            add -> "add"
            delete -> "delete"
            else -> null
        }
        if (budgetMutationLocked) {
            if (kind == null && step.kind !in setOf(Kind.UP, Kind.DOWN, Kind.SCROLL_TO, Kind.WAIT)) return false
            if (kind != null && kind == lastBudgetMutationKind) return false
        }
        if (kind == null) return true
        lastBudgetMutationKey = screen.app + "|" + kind
        lastBudgetMutationKind = kind
        budgetMutationLocked = true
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
        val last = snapshot
        // A new app or window (for example a menu or the next app in a long task) needs fresh controls,
        // not a restart of the whole request.
        if (last != null && (screen.app != last.app || screen.window != last.window)) return true
        return last != screen || arguments.index("revision") != revision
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
        snapshot = null
        if (last == null || last != screen || arguments.index("revision") != revision)
            throw UserNotice("This view changed or was already used. Observe again.")
        val step = decodeStep(arguments.toString(), last)
        if (step.kind == Kind.DONE || step.kind == Kind.STOP) throw UserNotice("Unexpected action.")
        if (++count > PhoneService.STEP_BUDGET) throw UserNotice("${PhoneService.STEP_BUDGET} steps reached. Wait for another command.")
        refreshes = 0
        return step
    }
}


/** Gemini Live is already the single decision-maker and tool caller; never run a second transcript executor. */
internal fun shouldRunTranscriptExecutor(mode: Mode): Boolean = mode.provider != io.github.himanshujain112.skytaps.Provider.GEMINI
