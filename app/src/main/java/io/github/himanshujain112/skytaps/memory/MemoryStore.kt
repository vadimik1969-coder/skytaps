package io.github.himanshujain112.skytaps.memory

import android.content.Context
import androidx.core.content.edit
import io.github.himanshujain112.skytaps.chat.AccountFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Encrypted on-device memory. The file lives in noBackupFilesDir and is sealed with an Android Keystore
 * AES-GCM key (see [AccountFile]), so it never leaves the phone through backups and no server is involved.
 */
class MemoryStore(context: Context) {
    private val file = AccountFile(context, "memory.bin", "skytaps.memory.v1")
    private val experienceFile = AccountFile(context, "experience.bin", "skytaps.experience.v1")
    private val trainingFile = AccountFile(context, "training.bin", "skytaps.training.v1")
    private val actionFile = AccountFile(context, "actions.bin", "skytaps.actions.v1")
    private val prefs = context.getSharedPreferences("memory", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private var book: MemoryBook? = null
    private var experienceBook: ExperienceBook? = null
    private var trainingBook: TrainingBook? = null
    private var actionJournal: ActionJournal? = null
    private var actionJournalLoadFailed = false
    private val on = MutableStateFlow(prefs.getBoolean("enabled", true))
    val enabled: StateFlow<Boolean> = on.asStateFlow()
    private val facts = MutableStateFlow(0)
    val count: StateFlow<Int> = facts.asStateFlow()

    /** Short-term context for this app process: what was said in the last minutes. Never stored. */
    internal val recent = ShortTermLog()

    fun setEnabled(value: Boolean) {
        prefs.edit { putBoolean("enabled", value) }
        on.value = value
    }

    private fun load(): MemoryBook = book ?: try {
        MemoryBook.fromJson(file.read())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // A lost Keystore key (for example after a device restore) makes old data unreadable. Start fresh.
        MemoryBook()
    }.also { book = it; facts.value = it.size }

    private fun loadExperience(): ExperienceBook = experienceBook ?: try {
        ExperienceBook.fromJson(experienceFile.read())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ExperienceBook()
    }.also { experienceBook = it }

    private fun loadTraining(): TrainingBook = trainingBook ?: try {
        TrainingBook.fromJson(trainingFile.read())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        TrainingBook()
    }.also { trainingBook = it }

    private suspend fun <T> useTraining(write: Boolean, block: (TrainingBook) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadTraining()
            val result = block(current)
            if (write) trainingFile.write(current.toJson())
            result
        }
    }

    /** Explicit training is opt-in; only semantic control selectors are stored, never entered values. */
    internal suspend fun beginTraining(trigger: String, app: String): Boolean =
        if (!on.value) false else runCatching { useTraining(true) { it.begin(trigger, app) } }.getOrDefault(false)

    internal suspend fun annotateTraining(narration: String): String =
        if (!on.value) "" else runCatching { useTraining(true) { it.annotate(narration) } }.getOrDefault("")

    internal suspend fun recordTrainingControl(app: String, action: String, viewId: String, label: String, role: String): Boolean =
        if (!on.value) false else runCatching {
            useTraining(true) { it.recordControl(app, action, viewId, label, role) }
        }.getOrDefault(false)

    internal suspend fun isTrainingRecording(): Boolean =
        if (!on.value) false else runCatching { useTraining(false) { it.isRecording } }.getOrDefault(false)

    internal suspend fun finishTraining(): TrainingBook.Workflow? =
        if (!on.value) null else runCatching { useTraining(true) { it.finish() } }.getOrNull()

    internal suspend fun cancelTraining() {
        runCatching { useTraining(true) { it.cancel() } }
    }

    internal suspend fun trainedWorkflow(app: String, request: String): TrainingBook.Workflow? =
        if (!on.value) null else runCatching { useTraining(false) { it.find(app, request) } }.getOrNull()

    internal suspend fun trainingPrompt(maxChars: Int = 5_000): String =
        if (!on.value || maxChars <= 0) "" else runCatching { useTraining(false) { it.prompt(maxChars) } }.getOrDefault("")

    /**
     * Reserve a final action durably before Accessibility dispatch. This safety journal remains
     * active even when the user's optional semantic memory is disabled.
     */
    internal suspend fun reserveCommitAction(
        spokenIntent: String,
        app: String,
        appVersion: String,
        action: String,
        targetSelector: String,
        screenStructure: String
    ): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = actionJournal ?: try {
                ActionJournal.fromJson(actionFile.read()).also { actionJournal = it }
            } catch (error: Exception) {
                actionJournalLoadFailed = true
                throw IllegalStateException("The encrypted action journal cannot be read.", error)
            }
            if (actionJournalLoadFailed)
                throw IllegalStateException("The encrypted action journal is unavailable.")
            val id = current.reserve(spokenIntent, app, appVersion, action, targetSelector, screenStructure)
                ?: return@withLock null
            try {
                actionFile.write(current.toJson())
            } catch (error: Exception) {
                actionJournalLoadFailed = true
                throw IllegalStateException("The action reservation could not be persisted.", error)
            }
            id
        }
    }

    internal suspend fun markCommitActionPendingConfirmation(id: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            if (actionJournalLoadFailed) return@withLock false
            val current = actionJournal ?: try {
                ActionJournal.fromJson(actionFile.read()).also { actionJournal = it }
            } catch (_: Exception) {
                actionJournalLoadFailed = true
                return@withLock false
            }
            if (!current.markPendingConfirmation(id)) return@withLock false
            try {
                actionFile.write(current.toJson())
            } catch (error: Exception) {
                actionJournalLoadFailed = true
                throw IllegalStateException("The pending delete confirmation state could not be persisted.", error)
            }
            true
        }
    }

    internal suspend fun markCommitActionUncertain(id: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            if (actionJournalLoadFailed) return@withLock false
            val current = actionJournal ?: try {
                ActionJournal.fromJson(actionFile.read()).also { actionJournal = it }
            } catch (_: Exception) {
                actionJournalLoadFailed = true
                return@withLock false
            }
            if (!current.markUncertain(id)) return@withLock false
            try {
                actionFile.write(current.toJson())
            } catch (error: Exception) {
                actionJournalLoadFailed = true
                throw IllegalStateException("The uncertain action state could not be persisted.", error)
            }
            true
        }
    }

    /** Resolve the newest uncertain action only after the user explicitly confirms its result. */
    internal suspend fun verifyLatestCommitAction(app: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            if (actionJournalLoadFailed) return@withLock false
            val current = actionJournal ?: try {
                ActionJournal.fromJson(actionFile.read()).also { actionJournal = it }
            } catch (_: Exception) {
                actionJournalLoadFailed = true
                return@withLock false
            }
            if (!current.confirmLatest(app)) return@withLock false
            try {
                actionFile.write(current.toJson())
            } catch (error: Exception) {
                actionJournalLoadFailed = true
                throw IllegalStateException("The verified action state could not be persisted.", error)
            }
            true
        }
    }

    internal suspend fun resolveCommitAction(id: String, verified: Boolean): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            if (actionJournalLoadFailed) return@withLock false
            val current = actionJournal ?: try {
                ActionJournal.fromJson(actionFile.read()).also { actionJournal = it }
            } catch (_: Exception) {
                actionJournalLoadFailed = true
                return@withLock false
            }
            if (!current.resolve(id, verified)) return@withLock false
            try {
                actionFile.write(current.toJson())
            } catch (error: Exception) {
                actionJournalLoadFailed = true
                throw IllegalStateException("The resolved action state could not be persisted.", error)
            }
            true
        }
    }

    private suspend fun <T> useExperience(write: Boolean, block: (ExperienceBook) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadExperience()
            val result = block(current)
            if (write) experienceFile.write(current.toJson())
            result
        }
    }

    /** Only coarse task categories and action kinds are retained; dictated text is never stored. */
    suspend fun experience(app: String, goal: String): List<String> =
        if (!on.value) emptyList() else runCatching { useExperience(false) { it.recall(app, goal) } }.getOrDefault(emptyList())

    suspend fun recordExperience(app: String, goal: String, actions: List<String>,
                                 outcome: String, evidence: String) {
        if (!on.value) return
        runCatching { useExperience(true) { it.record(app, goal, actions, outcome, evidence) } }
    }

    suspend fun rejectLatestExperience(app: String, goal: String): Boolean =
        if (!on.value) false else runCatching {
            useExperience(true) { it.rejectLatest(app, goal) }
        }.getOrDefault(false)

    suspend fun forgetExperience(app: String, goal: String): Int =
        if (!on.value) 0 else runCatching {
            useExperience(true) { it.forget(app, goal) }
        }.getOrDefault(0)

    private suspend fun <T> use(write: Boolean, block: (MemoryBook) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = load()
            val result = block(current)
            if (write) file.write(current.toJson())
            facts.value = current.size
            result
        }
    }

    suspend fun prompt(maxChars: Int = 4_000): String =
        if (!on.value || maxChars <= 0) "" else runCatching { use(false) { it.prompt(maxChars) } }.getOrDefault("")

    /** Saved facts related to a task, for the visual planner ("my pet" → its name). */
    suspend fun facts(query: String, limit: Int = 5): List<String> = if (!on.value) emptyList() else
        runCatching { use(false) { it.recall(query, limit) }.map { "User fact: $it" } }.getOrDefault(emptyList())

    suspend fun clear() {
        use(true) { it.clear() }
        useExperience(true) { it.clear() }
        useTraining(true) { it.clearAll() }
        recent.clear()
    }

    suspend fun refresh() { runCatching { use(false) { } } }

    suspend fun saveSession(summary: String) {
        if (!on.value || summary.isBlank()) return
        runCatching { use(true) { it.addSession(summary) } }
    }

    /** Handles the model's memory tool call and returns a JSON result for it. */
    suspend fun handle(arguments: JSONObject): String {
        val result = JSONObject()
        if (!on.value) return result.put("error", "Memory is turned off in Skytaps settings.").toString()
        val text = (arguments.opt("text") as? String).orEmpty().take(MemoryBook.MAX_FACT)
        try {
            when (arguments.optString("action")) {
                "remember" -> {
                    val saved = use(true) { it.remember(text) }
                    result.put("saved", true).put("alreadyKnown", saved == MemoryBook.Saved.ALREADY_KNOWN)
                }
                "recall" -> result.put("facts", JSONArray(use(false) { it.recall(text) }))
                "workflows" -> result.put("workflows", trainingPrompt())
                "forget" -> result.put("forgotten", use(true) { it.forget(text) })
                "forget_all" -> {
                    clear()
                    result.put("forgotten", "all")
                }
                else -> result.put("error", "Unknown memory action.")
            }
        } catch (e: IllegalArgumentException) {
            result.put("error", e.message ?: "Couldn't save that.")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            result.put("error", "Memory on this phone is unavailable right now.")
        }
        return result.toString()
    }
}
