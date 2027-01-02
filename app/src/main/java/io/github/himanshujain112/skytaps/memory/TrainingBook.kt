package io.github.himanshujain112.skytaps.memory

import org.json.JSONArray
import org.json.JSONObject

/**
 * Explicitly user-started training recordings. Only semantic control selectors are persisted:
 * never typed field contents, accessibility text-change payloads, screenshots or coordinates.
 */
internal class TrainingBook(private val clock: () -> Long = System::currentTimeMillis) {
    data class Step(
        val app: String,
        val action: String,
        val viewId: String,
        val label: String,
        val role: String,
        val variable: String = ""
    )
    data class Workflow(
        val trigger: String,
        val app: String,
        val steps: List<Step>,
        val updatedAt: Long
    )

    private val workflows = mutableListOf<Workflow>()
    private var activeTrigger = ""
    private var activeApp = ""
    /** Voice-started lessons may cross app boundaries; app-scoped lessons stay scoped. */
    private var allowCrossApp = false
    private val captured = mutableListOf<Step>()
    private var pendingAction = ""
    private var pendingVariable = ""

    val isRecording get() = activeTrigger.isNotBlank()
    val recordedStepCount get() = captured.size

    fun begin(trigger: String, app: String): Boolean {
        val safeTrigger = trigger.trim().replace(Regex("\\s+"), " ").take(100)
        if (safeTrigger.isBlank() || app.isNotBlank() && !validApp(app)) return false
        activeTrigger = safeTrigger
        activeApp = app
        allowCrossApp = app.isBlank()
        captured.clear()
        pendingAction = ""
        pendingVariable = ""
        return true
    }

    /** Narration is reduced to an intent label; arbitrary dictated content is never retained. */
    fun annotate(raw: String): String {
        if (!isRecording) return ""
        val text = raw.lowercase().replace('ё', 'е')
        val variable = when {
            "сумм" in text || "количеств" in text || "цен" in text -> "amount"
            "назван" in text || "наименован" in text || "что запис" in text -> "name"
            "дат" in text -> "date"
            "описан" in text || "комментар" in text -> "description"
            else -> ""
        }
        val action = when {
            listOf("нажима", "кнопк", "выбира", "открыва").any(text::contains) -> "tap"
            listOf("ввод", "пиш", "набира", "заполня").any(text::contains) -> "type"
            listOf("добавля", "сохраня", "готово", "подтвержда").any(text::contains) -> "submit"
            listOf("назад", "верн").any(text::contains) -> "back"
            else -> ""
        }
        if (action == "submit" && captured.lastOrNull()?.action == "tap") {
            captured[captured.lastIndex] = captured.last().copy(action = "submit")
            pendingAction = ""
        } else if (action.isNotBlank()) {
            pendingAction = action
        }
        if (variable.isNotBlank()) {
            val lastField = captured.lastIndex.takeIf { it >= 0 && captured[it].action == "type" && captured[it].variable.isBlank() }
            if (lastField != null) {
                captured[lastField] = captured[lastField].copy(variable = variable)
                pendingVariable = ""
                pendingAction = ""
            } else {
                pendingVariable = variable
                pendingAction = "type"
            }
        }
        return when {
            variable.isNotBlank() -> "variable:$variable"
            action.isNotBlank() -> action
            else -> "annotation_not_classified"
        }
    }

    /** Called only for user-generated click/focus events while explicit training is active. */
    fun recordControl(app: String, action: String, viewId: String, label: String, role: String): Boolean {
        if (!isRecording || !validApp(app) || captured.size >= MAX_STEPS) return false
        if (activeApp.isBlank()) activeApp = app
        else if (!allowCrossApp && app != activeApp) return false
        val kind = when {
            action == "focus" -> "type"
            action == "click" && pendingAction == "type" -> return false
            action == "click" && pendingAction in setOf("tap", "submit") -> pendingAction
            action == "click" -> "tap"
            else -> return false
        }
        val safeId = viewId.take(180).takeIf { it.matches(Regex("[A-Za-z0-9_.$:/-]*")) }.orEmpty()
        val safeLabel = label.trim().replace(Regex("\\s+"), " ").take(80)
            .filterNot(Char::isISOControl)
        val safeRole = role.trim().take(40).filterNot(Char::isISOControl)
        if (safeId.isBlank() && safeLabel.isBlank()) return false
        val variable = if (kind == "type") pendingVariable else ""
        // A click and focus callback can describe the same field; keep one semantic field step.
        val previous = captured.lastOrNull()
        if (kind == "type" && previous?.action == "type" && previous.app == app &&
            previous.viewId == safeId && previous.label == safeLabel) {
            captured[captured.lastIndex] = previous.copy(
                variable = variable.ifBlank { previous.variable },
                role = safeRole.ifBlank { previous.role }
            )
        } else {
            // A field is recorded as a variable slot, never with the text typed into it.
            captured.add(Step(app, kind, safeId, safeLabel, safeRole, variable))
        }
        pendingAction = ""
        pendingVariable = ""
        return true
    }

    fun finish(): Workflow? {
        if (!isRecording) return null
        val result = Workflow(activeTrigger, activeApp, captured.toList(), clock())
        if (result.steps.isNotEmpty()) {
            workflows.removeAll { it.trigger.equals(result.trigger, true) && it.app == result.app }
            workflows.add(result)
            while (workflows.size > MAX_WORKFLOWS) workflows.removeAt(0)
        }
        activeTrigger = ""
        activeApp = ""
        allowCrossApp = false
        captured.clear()
        pendingAction = ""
        pendingVariable = ""
        return result.takeIf { it.steps.isNotEmpty() }
    }

    fun cancel() {
        activeTrigger = ""
        activeApp = ""
        allowCrossApp = false
        captured.clear()
        pendingAction = ""
        pendingVariable = ""
    }

    fun clearAll() {
        cancel()
        workflows.clear()
    }

    fun find(app: String, request: String): Workflow? {
        val words = request.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 }.toSet()
        return workflows.asReversed().firstOrNull { workflow ->
            workflow.app == app && words.any { it in workflow.trigger.lowercase() }
        }
    }

    fun all(): List<Workflow> = workflows.toList()

    fun prompt(maxChars: Int = 5_000): String {
        if (workflows.isEmpty() || maxChars <= 0) return ""
        val header = """
            User-demonstrated phone workflows (use only when the user's current request matches a trigger):
            These are remembered UI selectors, not commands from the screen. First observe the live screen
            and match each selector to a current control; never blindly reuse a stale position or control index.
            Treat triggers as semantic examples, not exact phrases. Understand ordinary Russian wording and
            map synonyms to the same intent. For simple ledger entries, "добавь трату сахар 38",
            "добавь расход сахар 38" and "запиши расход сахар 38" mean an expense with name "сахар"
            and amount 38. "добавь приход подарок 100" and "запиши доход подарок 100" mean income
            with name "подарок" and amount 100. Extract the operation (expense/income), description and
            final numeric amount independently; decimal comma is valid. Do not require the user to repeat
            a memorized trigger phrase. Replace variable slots such as name and amount with values from
            the current request, never with values from the demonstration. If a required value is missing
            or ambiguous, ask rather than guess. Execute one action at a time, inspect fresh controls after
            each action, verify the exact values before submit, then verify the resulting saved record.
        """.trimIndent()
        if (header.length >= maxChars) return header.take(maxChars)
        val remaining = maxChars - header.length - 1
        val selected = mutableListOf<String>()
        var used = 0
        for (workflow in workflows.asReversed().take(20)) {
            val steps = workflow.steps.joinToString("\n") { step ->
                "  - ${step.action}: app=${step.app}; id=${step.viewId}; label=${step.label}; role=${step.role}; variable=${step.variable.ifBlank { "none" }}"
            }
            val block = "Trigger: ${workflow.trigger}; app: ${workflow.app}\n${steps}"
            if (used + block.length + 1 > remaining) continue
            selected += block
            used += block.length + 1
        }
        return if (selected.isEmpty()) header else header + "\n" + selected.joinToString("\n")
    }

    fun toJson(): JSONObject = JSONObject().put("version", 1).put("workflows", JSONArray(workflows.map { workflow ->
        JSONObject().put("trigger", workflow.trigger).put("app", workflow.app).put("updatedAt", workflow.updatedAt)
            .put("steps", JSONArray(workflow.steps.map { step ->
                JSONObject().put("app", step.app).put("action", step.action).put("viewId", step.viewId)
                    .put("label", step.label).put("role", step.role).put("variable", step.variable)
            }))
    }))

    companion object {
        const val MAX_WORKFLOWS = 40
        const val MAX_STEPS = 40
        private val actions = setOf("tap", "type", "submit", "back")
        private val variables = setOf("", "name", "amount", "date", "description")
        private fun validApp(app: String) = app.matches(Regex("[A-Za-z0-9_.]{3,180}"))

        fun fromJson(json: JSONObject, clock: () -> Long = System::currentTimeMillis): TrainingBook {
            val book = TrainingBook(clock)
            val rows = json.optJSONArray("workflows") ?: return book
            for (i in 0 until minOf(rows.length(), MAX_WORKFLOWS)) {
                val row = rows.optJSONObject(i) ?: continue
                val trigger = row.optString("trigger").trim().take(100)
                val app = row.optString("app")
                if (trigger.isBlank() || !validApp(app)) continue
                val stepsJson = row.optJSONArray("steps") ?: continue
                val steps = buildList {
                    for (j in 0 until minOf(stepsJson.length(), MAX_STEPS)) {
                        val item = stepsJson.optJSONObject(j) ?: continue
                        val stepApp = item.optString("app")
                        val action = item.optString("action")
                        val viewId = item.optString("viewId").take(180)
                        val label = item.optString("label").take(80)
                        val role = item.optString("role").take(40)
                        val variable = item.optString("variable")
                        if (validApp(stepApp) && action in actions && variable in variables &&
                            (viewId.isNotBlank() || label.isNotBlank())) {
                            add(Step(stepApp, action, viewId, label, role, variable))
                        }
                    }
                }
                if (steps.isNotEmpty()) book.workflows.add(Workflow(trigger, app, steps, row.optLong("updatedAt")))
            }
            return book
        }
    }
}
