package io.github.himanshujain112.skytaps.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import io.github.himanshujain112.skytaps.CommandActivity
import io.github.himanshujain112.skytaps.voiceTraceActionPolicy
import io.github.himanshujain112.skytaps.GeminiVision
import io.github.himanshujain112.skytaps.Mode
import io.github.himanshujain112.skytaps.Provider
import io.github.himanshujain112.skytaps.Skytaps
import io.github.himanshujain112.skytaps.voiceTrace
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticCode
import io.github.himanshujain112.skytaps.diagnostics.DiagnosticRecorder
import io.github.himanshujain112.skytaps.chat.UserNotice
import io.github.himanshujain112.skytaps.live.ListeningService
import io.github.himanshujain112.skytaps.live.PhoneTool
import io.github.himanshujain112.skytaps.gemini.computerStep
import io.github.himanshujain112.skytaps.skydive.SkydiveService
import io.github.himanshujain112.skytaps.skydive.Typist
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class PhoneService : AccessibilityService() {
    companion object {
        private val service = MutableStateFlow<PhoneService?>(null)
        val current = service.asStateFlow()
        /** Steps one request may take, and how long it may run, before Nimbus pauses. */
        internal const val STEP_BUDGET = 40
        internal const val TASK_MILLIS = 600_000L
        /** Longest time to watch the screen for a described moment, and the pause between checks. */
        internal const val WATCH_MILLIS = 240_000L
        internal const val WATCH_INTERVAL = 2_000L
        internal const val WATCH_LIVE_INTERVAL = 900L
        internal const val WATCH_CHECKS = 150
    }

    /** A reviewed action that runs only after a spoken yes on the same screen. */
    private class VoiceApproval(val screen: Screen, val step: Step, val prompt: String, val until: Long) {
        val expired get() = SystemClock.elapsedRealtime() > until

        fun resolve(now: Screen): Step? {
            if (now.app != screen.app || now.window != screen.window) return null
            val old = screen.items.getOrNull(step.target) ?: return null
            val oldId = old.viewId.substringAfterLast('/').lowercase()
            if (screen.app == "com.viber.voip" && oldId == "btn_send") {
                val oldDraft = screen.items.singleOrNull { it.editable }?.fieldValue
                val currentDraft = now.items.singleOrNull { it.editable }?.fieldValue
                if (oldDraft.isNullOrBlank() || oldDraft != currentDraft) return null
            }
            val oldBox = old.box()
            val matches = now.items.indices.filter { index ->
                val candidate = now.items[index]
                if (!candidate.enabled || candidate.clickable != old.clickable ||
                    candidate.editable != old.editable || candidate.role != old.role) return@filter false
                val sameId = old.viewId.isNotBlank() && candidate.viewId == old.viewId &&
                    (old.label.isBlank() || candidate.label.isBlank() ||
                        canonical(old.label) == canonical(candidate.label))
                val newBox = candidate.box()
                val sameLabel = old.viewId.isBlank() && old.label.isNotBlank() &&
                    canonical(old.label) == canonical(candidate.label) && oldBox != null && newBox != null &&
                    kotlin.math.abs(((oldBox.left + oldBox.right) / 2) - ((newBox.left + newBox.right) / 2)) <= 80 &&
                    kotlin.math.abs(((oldBox.top + oldBox.bottom) / 2) - ((newBox.top + newBox.bottom) / 2)) <= 80
                sameId || sameLabel
            }
            return matches.singleOrNull()?.let { step.copy(target = it) }
        }

        fun matches(now: Screen) = resolve(now) != null
    }
    internal class VoiceApprovalNeeded(val prompt: String) : Exception()

    private fun approvalResult(needed: VoiceApprovalNeeded): JSONObject {
        handled = true
        voiceTrace("voice approval requested")
        return JSONObject().put("confirmationRequired", true).put("question", needed.prompt)
            .put("next", "Ask the user this question out loud in their language, then wait for their spoken answer. " +
                "If they agree, call phone with action confirm. Do not confirm for them.")
    }

    private suspend fun performApproved(pending: VoiceApproval, guard: () -> Unit): String {
        voiceApproval = null
        guard()
        val page = readScreen().view
        val resolvedStep = pending.resolve(page)
            ?: throw UserNotice("The target changed or is ambiguous, so I didn't perform the approved action.")
        val reboundApproval = VoiceApproval(page, resolvedStep, pending.prompt, pending.until)
        val committed = turn.isCommitAction(page, resolvedStep)
        val target = page.items.getOrNull(resolvedStep.target)
        val viberDraft = if (page.app == "com.viber.voip" && resolvedStep.kind == Kind.TAP &&
            target?.viewId?.substringAfterLast('/') == "btn_send")
            page.items.singleOrNull { it.editable }?.fieldValue?.takeIf { !it.isNullOrBlank() } else null
        if (committed) {
            commitActionInFlight = true
            commitVerificationPending = true
            commitVerificationObserved = false
            commitOutcomeVerified = false
            commitOutcomeReason = "The app did not provide visible proof that the requested result completed."
            suppressUnverifiedAudio = true
            verificationWarningSent = false
            voiceTrace("approved final action entered verification guard")
        }
        approvedStep = reboundApproval
        try {
            var after = act(page, resolvedStep, guard)
            if (committed) commitVerificationObserved = true
            conversation.remember(after.app, resolvedStep, page)
            if (resolvedStep.kind == Kind.TAP) conversation.picked(page, resolvedStep.target, after)
            return if (viberDraft != null && !commitOutcomeVerified)
                "The Send action was attempted, but Viber did not show the outgoing message. Delivery is unverified."
            else verifiedAction(resolvedStep)
        } finally {
            approvedStep = null
            if (committed) finishCommittedToolIfNeeded()
        }
    }

    private fun runApproved(pending: VoiceApproval) {
        actionRequest = true
        val epoch = turn.epoch
        directTask = scope.async {
            val guard = { turn.check(epoch) }
            try {
                val summary = withTimeout(TASK_MILLIS) { performApproved(pending, guard) }
                guard()
                val current = readScreen().view
                if (commitVerificationPending) commitVerificationObserved = true
                handled = true
                val unverifiedCommit = commitVerificationPending && !commitOutcomeVerified
                val observation = JSONObject(turn.observe(current, epoch, conversation.history(current.app)))
                    .put("completed", commitOutcomeVerified)
                    .put("taskStatus", when {
                        unverifiedCommit -> "attempted_unverified"
                        commitOutcomeVerified -> "completed"
                        else -> "in_progress"
                    })
                    .put("actionStatus", when {
                        unverifiedCommit -> "commit_action_dispatched_once"
                        commitOutcomeVerified -> "outcome_verified"
                        else -> "action_returned"
                    })
                    .put("result", if (unverifiedCommit) commitOutcomeReason else summary)
                    .put("error", if (unverifiedCommit) commitOutcomeReason else JSONObject.NULL)
                    .put("deliveryStatus", if (current.app == "com.viber.voip" &&
                        (commitVerificationPending || commitOutcomeVerified))
                        if (commitOutcomeVerified) "verified" else "unverified" else JSONObject.NULL)
                    .put("next", if (unverifiedCommit)
                        "The approved final action was attempted, but the requested outcome is NOT verified. Do not say sent, saved, created, deleted, done or successful. Tell the user in Russian that you could not confirm the result and state this exact reason: " + commitOutcomeReason + ". Do not tap again."
                    else if (commitOutcomeVerified)
                        "The requested result is visibly verified by the controller. You may report only the outcome supported by this screen."
                    else
                        "The approved action returned. Inspect the fresh screen and verify the user's requested outcome before reporting completion.")
                result(if (unverifiedCommit) "Не могу подтвердить результат. " + commitOutcomeReason.orEmpty()
                    else if (commitOutcomeVerified) "Результат проверен."
                    else "Проверяю результат.")
                observation
            } catch (needed: VoiceApprovalNeeded) {
                approvalResult(needed)
            } catch (_: TimeoutCancellationException) {
                interruptResult("Action timed out.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val reason = (error as? UserNotice)?.message ?: "Couldn’t verify the request. Check the phone."
                commitVerificationPending = true
                commitVerificationObserved = true
                commitOutcomeVerified = false
                commitOutcomeReason = reason
                failureExplanationPending = true
                pendingFailureReason = reason
                suppressUnverifiedAudio = true
                verificationWarningSent = false
                interruptResult(reason)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var task: Job? = null
    private val overlay by lazy {
        FloatingControls(
            this,
            trainingActive = { trainingRecording },
            onTrainingToggle = ::toggleTrainingFromBubble
        ) { planner.captions.value || planner.selected.value == Provider.LOCAL }
    }
    internal val planner get() = (application as Skytaps).planner
    private val live get() = ListeningService.active.value
    private var clearMessage: Job? = null
    private val turn = PhoneTurn(SystemClock::elapsedRealtime)
    private val conversation = Conversation(SystemClock::elapsedRealtime)
    private val chatApproval = ChatApproval()
    private val photos by lazy { PhotoSession(this) }
    private var panelTransition = false
    private var takingScreenshot = false
    internal var confirmingPhoto = false
        private set
    internal val privateInteraction get() = photos.capturing || confirmingPhoto || panelTransition || takingScreenshot
    private val activePackage get() = rootInActiveWindow?.packageName?.toString().orEmpty()
    private val toolLock = Mutex()
    private var review: CompletableDeferred<Boolean>? = null
    private var ignoreOwnEventsUntil = 0L
    private var openingApp: String? = null
    @Volatile private var openingAppSeen = false
    @Volatile private var lastWindowPackage: String? = null
    private var layoutUntil = 0L
    private var touched = false
    private var nextUtterance = true
    private var directTask: Deferred<JSONObject?>? = null
    private var remainingSteps: List<Step> = emptyList()
    private var launchSpeech = ""
    /** True only for a finalized user utterance received by the active live voice session. */
    private var launchSpeechTrusted = false
    private var actionRequest = false
    private var directKind: Kind? = null
    private var handled = false
    /** A serious action waiting for the user's spoken yes. Survives provider interruptions. */
    private var voiceApproval: VoiceApproval? = null
    private var approvedStep: VoiceApproval? = null
    private var spokeSinceQuestion = false
    private val trainingGate = TrainingRecorderGate()
    private val trainingRecording get() = trainingGate.isActive
    private val trainingWrites = mutableListOf<Job>()
    private var trainingCleanup: Job? = null
    internal var visualPlanning = false
        private set
    /** The request the Custom provider is working on, kept while it waits for a spoken answer. */
    internal var compatGoal: String? = null
    /** Speaks results for providers without their own voice (Custom provider). Set by the live session. */
    internal var speaker: ((String) -> Unit)? = null
    @Volatile private var commitActionInFlight = false
    @Volatile private var deferredToolInterrupt = false
    private var queuedSpeechAfterCommit: String? = null
    private var pendingMiuiNoteText: String? = null
    @Volatile private var commitVerificationPending = false
    @Volatile private var commitVerificationObserved = false
    @Volatile private var commitOutcomeVerified = false
    @Volatile private var commitOutcomeReason: String? = null
    @Volatile private var failureExplanationPending = false
    @Volatile private var pendingFailureReason: String? = null
    @Volatile private var suppressUnverifiedAudio = false
    @Volatile private var verificationWarningSent = false
    internal val suppressGeminiAudio get() = suppressUnverifiedAudio

    internal fun overlayBusy(text: String) = overlay.busy(text, ::stop)

    /** Asks a review question out loud outside live sessions; a spoken yes or no completes [answer]. */
    private fun askByVoice(question: String, answer: CompletableDeferred<Boolean>): Job = scope.launch {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return@launch
        val voice = io.github.himanshujain112.skytaps.live.AndroidVoice(this@PhoneService, planner.speechLanguage.value.resolve())
        try {
            repeat(2) {
                val heard = voice.askOnce(if (it == 0) "$question Say yes or no." else "Yes or no?") ?: return@repeat
                when {
                    isAffirmative(heard) -> { answer.complete(true); return@launch }
                    isNegative(heard) -> { answer.complete(false); return@launch }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The buttons still work.
        } finally {
            voice.close()
        }
    }
    /** The Nimbus panel and voice both toggle only the recorder, never the live assistant. */
    internal fun toggleTrainingFromBubble() {
        if (trainingRecording) finishTrainingRecordingAsync()
        else scope.launch { startTrainingRecording("новое действие") }
    }

    /** Explicit voice-controlled teaching; samples click/focus events only while enabled. */
    internal fun acceptTrainingSpeech(utterance: String): Boolean {
        val text = utterance.trim()
        if (text.isBlank()) return trainingRecording
        val normalized = text.lowercase().replace('ё', 'е')
        val stopNow = trainingRecording && (normalized in setOf("стоп", "стоп обучение", "остановить") || normalized.startsWith("стоп "))
        val finish = stopNow || listOf("обучение закончено", "закончи обучение", "заверши обучение",
            "останови обучение", "остановить обучение", "останови режим обучения", "остановить режим обучения",
            "выключи обучение", "выключить обучение", "сохранить обучение", "готово обучение").any(normalized::contains)
        if (finish) {
            val wasRecording = trainingRecording
            if (wasRecording) finishTrainingRecordingAsync()
            return wasRecording || !stopNow
        }
        val start = listOf("начать обучение", "начинаем обучение", "включи обучение",
            "включи режим обучения", "режим обучения", "режим научить", "научи меня", "научи", "научить")
            .any(normalized::contains)
        if (start) {
            if (trainingRecording) {
                result("Режим обучения уже включён. Показывай действия или скажи «стоп».")
                return true
            }
            val trigger = text.replace(Regex("(?i)включи режим обучения|начать обучение|начинаем обучение|включи обучение|режим обучения|режим научить|научи меня|научить|научи"), "")
                .trim().ifBlank { "новое действие" }.take(100)
            scope.launch { startTrainingRecording(trigger) }
            return true
        }
        if (trainingRecording) {
            scope.launch { (application as Skytaps).memory.annotateTraining(text) }
            return true
        }
        return false
    }

    private suspend fun startTrainingRecording(trigger: String) {
        trainingCleanup?.join()
        // Bind the lesson to the first real app action, not to the launcher or keyboard
        // that happened to be in the foreground when the user spoke the training command.
        val started = (application as Skytaps).memory.beginTraining(trigger, "")
        if (started) {
            trainingGate.start()
            voiceTrace("training started")
        }
        result(if (started) "Обучение началось. Показывай действия и объясняй их голосом. Скажи «обучение закончено», когда закончишь."
            else "Не удалось начать обучение. Проверь, что память SkyTaps включена.")
    }

    private fun finishTrainingRecordingAsync() {
        trainingCleanup = scope.launch { finishTrainingRecording() }
    }

    private suspend fun finishTrainingRecording() {
        if (!trainingGate.stop()) return
        val sessionWasLive = live
        val pendingWrites = trainingWrites.size
        val workflow = saveTrainingRecording()
        voiceTrace("training finished steps=${workflow?.steps?.size ?: 0} pendingWrites=$pendingWrites")
        if (!sessionWasLive || live) {
            result(if (workflow == null) "Обучение остановлено: последовательность действий не удалось сохранить."
                else "Обучение сохранено: ${workflow.steps.size} действий. Теперь можешь вызывать его обычной командой.")
        }
    }

    private suspend fun saveTrainingRecording(): io.github.himanshujain112.skytaps.memory.TrainingBook.Workflow? {
        trainingWrites.toList().joinAll()
        trainingWrites.clear()
        return (application as Skytaps).memory.finishTraining()
    }

    /** A live disconnect must not leave narration interception enabled for the next session. */
    private fun finalizeTrainingOnDisconnect() {
        if (!trainingGate.stop()) return
        val writes = trainingWrites.toList()
        trainingWrites.clear()
        trainingCleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            writes.joinAll()
            (application as Skytaps).memory.finishTraining()
        }
    }

    private fun captureTrainingEvent(event: AccessibilityEvent) {
        if (!trainingRecording || event.eventTime <= ignoreOwnEventsUntil) return
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_FOCUSED) return
        val app = event.packageName?.toString().orEmpty()
        if (app.isBlank() || app == packageName || app == "com.android.systemui" ||
            app == "com.android.inputmethod.latin" || app == "com.google.android.inputmethod.latin") return
        val home = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
        if (app == home) return
        val node = event.source ?: return
        if (!node.isVisibleToUser || node.isPassword) return
        val editable = node.isEditable
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED && !editable) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && !node.isClickable) return
        val label = if (editable) {
            (node.hintText?.toString() ?: node.contentDescription?.toString()).orEmpty().ifBlank { "Поле ввода" }
        } else {
            (node.contentDescription?.toString() ?: node.text?.toString()).orEmpty()
        }
        val role = if (editable) "text field" else node.className?.toString()?.substringAfterLast('.')?.take(40).orEmpty()
        val action = if (editable || event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) "focus" else "click"
        val viewId = node.viewIdResourceName.orEmpty()
        // Copy only the semantic selector now; AccessibilityEvent nodes may be recycled after callback.
        // Completed Job handles are not useful after the write finishes. Prune them while
        // training is active so a long lesson cannot retain an ever-growing list of jobs.
        trainingWrites.removeAll { it.isCompleted }
        trainingWrites += scope.launch {
            (application as Skytaps).memory.recordTrainingControl(app, action, viewId, label, role)
        }
    }

    /** A short message on the floating Nimbus (spoken too when a voice is attached). */
    internal fun announce(text: String) = result(text)
    internal fun pendingQuestion(): String? = voiceApproval?.takeUnless { it.expired }?.prompt
    internal suspend fun confirmPending(guard: () -> Unit): String {
        val pending = voiceApproval?.takeUnless { it.expired } ?: throw UserNotice("Nothing is waiting for confirmation.")
        if (!spokeSinceQuestion) throw UserNotice("Wait for the user to answer the question out loud.")
        return performApproved(pending, guard)
    }
    internal fun rememberAction(after: Screen, step: Step, before: Screen) {
        conversation.remember(after.app, step, before)
        if (step.kind == Kind.TAP) conversation.picked(before, step.target, after)
    }
    internal fun checkScreenUnchanged(expected: Screen) {
        if (readScreen().view != expected) throw UserNotice("The screen changed; look again.")
    }
    internal suspend fun launchApp(name: String, guard: () -> Unit): String? =
        openApp(name, spoken = live, beforeLaunch = guard)?.also { conversation.remember(activePackage, Step(Kind.OPEN, text = it)) }
    internal suspend fun localStep(step: Step, guard: () -> Unit): String = executeLocal(listOf(step), guard)
    internal suspend fun swipeAt(x1: Int, y1: Int, x2: Int, y2: Int) {
        ignoreOwnEventsUntil = SystemClock.uptimeMillis() + 1_200
        FrameHub.markInput()
        overlay.point("$x1 $y1 ${x1 + 1} ${y1 + 1}", Kind.DOWN)
        if (!swipeGesture(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat())) throw UserNotice("The swipe didn’t go through.")
        delay(350)
    }
    internal suspend fun pointGesture(x: Int, y: Int, hold: Boolean) {
        ignoreOwnEventsUntil = SystemClock.uptimeMillis() + if (hold) 2_000 else 800
        FrameHub.markInput()
        overlay.point("$x $y ${x + 1} ${y + 1}", if (hold) Kind.LONG_PRESS else Kind.TAP)
        val done = if (hold) longPressAt(x.toFloat(), y.toFloat()) else tapAt(x.toFloat(), y.toFloat())
        if (!done) throw UserNotice("The tap didn’t go through.")
        delay(300)
    }
    /** Mute model audio only while a phone action is executing. Replies, results and approval
     * questions are spoken so the user never has to read the screen. */
    internal val speechMuted get() = directTask?.isActive == true || toolLock.isLocked
    internal val awaitingAction get() = directTask?.isActive == true || toolLock.isLocked || review != null ||
        planner.selected.value == Provider.GEMINI && (handled || actionRequest || !nextUtterance)
    internal var loadingResults = false
    private var apps: Deferred<Map<AppName, ComponentName>>? = null
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = dismiss()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        service.value = this
        voiceTrace("accessibility service connected")
        DiagnosticRecorder.record(DiagnosticCode.SERVICE_CONNECTED, verified = true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName == null) return
        // Record foreground transitions before any temporary UI/camera guards.
        // These guards may suppress ordinary screen processing, but must never hide
        // the only reliable signal that a requested app actually opened.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val changedPackage = event.packageName.toString()
            lastWindowPackage = changedPackage
            if (changedPackage == openingApp) openingAppSeen = true
        }
        captureTrainingEvent(event)
        if (event.packageName == packageName) return
        if (chatApproval.active && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Keyboards can open a window without changing the underlying conversation.
            val screen = runCatching { readScreen().view }.getOrNull()
            if (screen == null) chatApproval.clear() else chatApproval.observe(screen)
        }
        if (photos.capturing || panelTransition || takingScreenshot) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (review != null && !confirmingPhoto && event.packageName != reviewPackage) review?.complete(false)
            return
        }
        if (event.eventTime <= ignoreOwnEventsUntil || (!live && task?.isActive != true)) return
        // Chrome updates its URL and page position as results arrive. A passive update to
        // an unfocused field doesn't mean the user took over. Clicks still interrupt.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && event.source?.isFocused == false) return
        // A scroll event (Accessibility type 4096) is not proof of user takeover.
        // It is commonly emitted by our own swipe, inertial scrolling, and live page layout.
        // Treat explicit clicks/long-clicks as takeover; a scroll alone must not cancel the task.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) return
        // The user changed the app while we were observing, deciding or waiting for approval.
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) chatApproval.clear()
        if (task?.isActive == true || review != null || toolLock.isLocked || (live && turn.active)) {
            voiceTrace("manual takeover event ${event.eventType}")
            FrameHub.markInput()
            conversation.forgetTargets()
            task?.cancel()
            interruptTools()
            touched = true
            result("You have control. ${if (live) "Say another command to continue." else ""}".trim())
        }
    }

    // Skydive input and disconnect hooks adapted from MobileRun Portal on 2026-12-19.
    // AGPL-3.0-or-later. See NOTICE.md.
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): InputMethod =
        Typist.Connection(this).also { Typist.connection = it }

    override fun onUnbind(intent: Intent?): Boolean {
        val currentInstance = service.value === this
        voiceTrace("accessibility service unbound current=$currentInstance instance=${System.identityHashCode(this)}")
        if (currentInstance) {
            DiagnosticRecorder.record(DiagnosticCode.SERVICE_DISCONNECTED, verified = true)
            SkydiveService.accessibilityLost()
        }
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        val currentInstance = service.value === this
        voiceTrace("accessibility service interrupted current=$currentInstance instance=${System.identityHashCode(this)}")
        // A delayed callback from an old AccessibilityService instance must not stop
        // the listening session owned by a replacement instance.
        if (currentInstance) dismiss()
    }

    override fun onDestroy() {
        val currentInstance = service.value === this
        voiceTrace("accessibility service destroyed current=$currentInstance instance=${System.identityHashCode(this)}")
        if (currentInstance) {
            service.value = null
            SkydiveService.accessibilityLost()
            dismiss()
        }
        runCatching { unregisterReceiver(screenOff) }
        // Do not let a stale instance hide Nimbus or stop a newly connected service.
        scope.cancel()
        super.onDestroy()
    }

    fun dismiss() {
        // Opening the app may dismiss Nimbus, but must not cancel local Hi Bubble standby.
        if (ListeningService.active.value) ListeningService.stop()
        liveEnded(null)
    }

    fun liveEnded(message: String?, keepNimbusVisible: Boolean = false) {
        // Keep the conversation context; it expires on its own after a quiet period.
        chatApproval.clear()
        voiceApproval = null
        approvedStep = null
        photos.clear()
        apps?.cancel()
        apps = null
        interruptTools()
        finalizeTrainingOnDisconnect()
        touched = false
        clearMessage?.cancel()
        task?.cancel()
        task = null
        // Explicit disconnect hides Nimbus. An unexpected Live interruption returns to
        // local wake standby with the mascot still visible on screen.
        if (keepNimbusVisible) overlay.showWakeStandby() else overlay.hideAfterDisconnect()
        if (!message.isNullOrBlank()) {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** Shows only the red Nimbus mascot; no caption or transcript is rendered. */
    internal fun showOfflineWake() = overlay.offline()

    fun preparingLive() {
        overlay.reactivate()
        chatApproval.clear()
        photos.clear()
        apps = scope.async(Dispatchers.IO) { launcherApps() }
        task?.cancel()
        task = null
        overlay.busy("Starting live listening…", ::stop)
    }

    /** A pause keeps the conversation and short-term context so Resume continues where it left off. */
    fun pauseLive() {
        chatApproval.clear()
        voiceApproval = null
        interruptTools()
        touched = false
        clearMessage?.cancel()
        task?.cancel()
        task = null
        overlay.paused(ListeningService::resume, ::stop)
    }

    internal suspend fun speechHints(): SpeechHints {
        val names = apps?.await() ?: withContext(Dispatchers.IO) { launcherApps() }
        return SpeechHints(names.keys.toList())
    }

    fun listening(text: String) {
        if (!live || task?.isActive == true || review != null) return
        clearMessage?.cancel()
        overlay.listening(text.ifBlank { "Listening…" }, ::stop)
    }

    fun cancelAction(silent: Boolean = false) {
        chatApproval.clear()
        voiceApproval = null
        interruptTools()
        task?.cancel()
        task = null
        if (!silent) result("Command cancelled.")
    }

    private fun stop() {
        if (live) ListeningService.stop() else showControls()
    }

    private fun result(message: String) {
        if (live && launchSpeech.isNotBlank() && message.isNotBlank())
            DiagnosticRecorder.speech(DiagnosticCode.ASSISTANT_RESPONSE, message, "assistant_result")
        speaker?.invoke(message)
        if (!live) return overlay.result(message, ::showControls)
        overlay.listening(message, ::stop)
        clearMessage?.cancel()
        clearMessage = scope.launch {
            delay(5500)
            listening("")
        }
    }

    fun showControls() {
        overlay.reactivate()
        overlay.clearPointer()
        review?.complete(false)
        task?.cancel()
        task = null
        overlay.idle({ compose(true) }, { compose(false) })
    }

    private fun compose(voice: Boolean) {
        overlay.hide()
        startActivity(CommandActivity.intent(this, voice))
    }

    fun runCommand(command: String) {
        if (confirmingPhoto) return
        // Local live mode: a spoken yes or no answers the pending approval question.
        voiceApproval?.takeIf { live }?.let { pending ->
            val custom = planner.selected.value == Provider.COMPAT
            voiceApproval = null
            if (!pending.expired && isAffirmative(command)) {
                task?.cancel()
                task = scope.launch {
                    try {
                        val goal = compatGoal
                        result(withTimeout(TASK_MILLIS) {
                            val done = performApproved(pending) {}
                            // The Custom provider continues the rest of the request after the approved step.
                            if (custom && goal != null) agentTurn(goal, {}, resumed = true) else done
                        })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        result((e as? UserNotice)?.message ?: "Couldn't complete this command safely.")
                    }
                }
                return
            }
            if (isNegative(command)) {
                compatGoal = null
                return result("Cancelled.")
            }
            // Any other short answer: the Custom provider's model judges it and may call confirm.
            if (custom && !pending.expired && isAnswerLike(command)) {
                voiceApproval = pending
                spokeSinceQuestion = true
            }
        }
        if (!live) conversation.forgetTargets()
        launchSpeech = command.take(600)
        launchSpeechTrusted = false
        DiagnosticRecorder.beginTurn()
        DiagnosticRecorder.speech(DiagnosticCode.VOICE_COMMAND_RECEIVED, launchSpeech, "phone_executor_command")
        if (isIndependentPhoneRequest(command)) turn.resetActionGuard()
        voiceTrace("command ${localSequence(command)?.firstOrNull()?.kind ?: "unmatched"}")
        touched = false
        review?.complete(false)
        clearMessage?.cancel()
        task?.cancel()
        task = scope.launch {
            try {
                overlay.busy(if (live) command else "Preparing command…", ::stop)
                // Wait for the keyboard and our translucent activity to release the other app.
                if (!live) delay(500)
                result(withTimeout(TASK_MILLIS) { execute(command) })
            } catch (_: TimeoutCancellationException) {
                overlay.clearPointer()
                result("Task timed out.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (missing: UnresolvedControl) {
                result(missing.hint)
            } catch (needed: VoiceApprovalNeeded) {
                result("${needed.prompt} Say yes or no.")
            } catch (notice: UserNotice) {
                voiceTrace("command stopped before completion")
                overlay.clearPointer()
                result(notice.message.orEmpty())
            } catch (_: java.io.IOException) {
                result("Connection lost. Please try again.")
            } catch (_: Exception) {
                result("Couldn't complete this command safely. Try a shorter request.")
            }
        }
    }

    private var reviewPackage: String? = null

    fun interruptTools() {
        if (commitActionInFlight) {
            deferredToolInterrupt = true
            voiceTrace("tool interruption deferred until committed action verification")
            return
        }
        remainingSteps = emptyList()
        chatApproval.endTurn()
        directKind = null
        actionRequest = false
        handled = false
        overlay.clearPointer()
        directTask?.cancel()
        directTask = null
        launchSpeech = ""
        launchSpeechTrusted = false
        turn.end()
        nextUtterance = true
        review?.complete(false)
        review = null
        reviewPackage = null
        clearMessage?.cancel()
        if (live) listening("")
    }

    private fun finishCommittedToolIfNeeded() {
        if (!commitActionInFlight) return
        commitActionInFlight = false
        val pending = queuedSpeechAfterCommit
        queuedSpeechAfterCommit = null
        val interrupted = deferredToolInterrupt
        deferredToolInterrupt = false
        if (pending != null) {
            interruptTools()
            scope.launch { spoken(pending, true) }
        } else if (interrupted) {
            interruptTools()
        }
    }

    fun speechStarted() {
        if (commitActionInFlight) {
            deferredToolInterrupt = true
            voiceTrace("new speech waits for committed action verification")
            return
        }
        commitVerificationPending = false
        commitVerificationObserved = false
        commitOutcomeVerified = false
        commitOutcomeReason = null
        failureExplanationPending = false
        pendingFailureReason = null
        suppressUnverifiedAudio = false
        verificationWarningSent = false
        chatApproval.endTurn()
        // A new utterance is a new task boundary. Do not let tool calls queued by the
        // previous Gemini response inherit the next turn's screen and epoch.
        if (turn.active || !nextUtterance || toolLock.isLocked || directTask?.isActive == true) {
            voiceTrace("new speech interrupted previous task")
            interruptTools()
        } else {
            turn.newSpeech()
        }
    }

    fun spoken(text: String, final: Boolean) {
        if (!live || text.isBlank() || confirmingPhoto) return
        if (commitActionInFlight) {
            if (final) {
                queuedSpeechAfterCommit = text.take(600)
                deferredToolInterrupt = true
                voiceTrace("new utterance queued until committed action verification")
            }
            return
        }
        if (nextUtterance) {
            remainingSteps = emptyList()
            review?.complete(false)
            clearMessage?.cancel()
            actionRequest = false
            handled = false
            directTask?.cancel()
            directTask = null
            launchSpeech = ""
            launchSpeechTrusted = false
            voiceTrace("speech detected")
            val root = rootInActiveWindow
            turn.begin(root?.packageName?.toString(), root?.windowId)
            DiagnosticRecorder.beginTurn()
            touched = false
            nextUtterance = false
        }
        listening(text.takeLast(260))
        if (!final) return
        nextUtterance = true
        (application as Skytaps).memory.recent.add(user = true, text = text)
        val correction = text.lowercase()
        if (listOf("не сделал", "не сохрани", "не добавил", "не получилось", "не работает",
                "это не то", "ошиб", "didn't do", "not done", "not saved", "wrong result", "failed")
                .any(correction::contains)) {
            val correctedApp = activePackage
            scope.launch {
                if ((application as Skytaps).memory.rejectLatestExperience(correctedApp, text))
                    voiceTrace("experience lesson rejected by user")
            }
        } else if (listOf("сохранилось", "все сохранилось", "всё сохранилось",
                "запись добавилась", "запись появилась", "вижу запись", "запись на месте",
                "it worked", "saved correctly", "the record is there").any(correction::contains)) {
            val confirmedApp = activePackage
            scope.launch {
                if ((application as Skytaps).memory.verifyLatestCommitAction(confirmedApp))
                    voiceTrace("final action verified by explicit user feedback")
            }
        }
        voiceApproval?.let { pending ->
            if (pending.expired) {
                voiceApproval = null
                return@let
            }
            when {
                isAffirmative(text) -> {
                    voiceTrace("voice approval granted")
                    spokeSinceQuestion = true
                    runApproved(pending)
                    return
                }
                isNegative(text) -> {
                    voiceApproval = null
                    suppressUnverifiedAudio = false
                    result("Cancelled.")
                    return
                }
                // Another answer: let the model judge it, and allow its confirm only after this reply.
                isAnswerLike(text) -> spokeSinceQuestion = true
                else -> voiceApproval = null
            }
        }
        if (planner.mode.value == Mode.GEMINI_LIVE) {
            chatApproval.heard(text) { runCatching { readScreen().view }.getOrNull() }
        }
        val plan = if (chatApproval.wantsVisibleDraft) listOf(Step(Kind.SEND_DRAFT))
            else conversation.resolve(text, activePackage).orEmpty()
        val first = plan.firstOrNull()
        if (isIndependentPhoneRequest(text)) turn.resetActionGuard()
        directKind = plan.lastOrNull()?.kind
        voiceTrace("speech final ${first?.kind ?: "unmatched"}")
        if (turn.hasActed) return
        actionRequest = first != null || isActionRequest(text)
        // Keep the complete spoken request for intent matching; the persistent journal stores only its hash.
        launchSpeech = text.take(600)
        launchSpeechTrusted = true
        if (actionRequest) DiagnosticRecorder.speech(DiagnosticCode.VOICE_COMMAND_RECEIVED, launchSpeech, "gemini_phone_request")
        // Gemini Live already owns the spoken conversation and phone-tool loop.
        // Starting visualTask here creates a second, independent executor that can
        // tap after Gemini has already completed the same action.
        if (!shouldRunTranscriptExecutor(planner.mode.value)) {
            voiceTrace("gemini owns phone actions; transcript executor skipped")
            return
        }
        val single = plan.size == 1
        val browser = (plan.isBrowserTask() || single && first?.kind == Kind.SEARCH) && isChrome(activePackage)
        val quick = single && (first?.kind in directKinds || first?.kind in deviceKinds || first?.kind == Kind.SEND_DRAFT)
        val compound = plan.isDirectSequence()
        val direct = browser || quick || compound || single && first?.kind == Kind.OPEN
        val vision = planner.visualModel()
        val launch = if (!compound && vision.model != null && (first == null || first.kind == Kind.OPEN))
            launchRequest(text) else null
        if (!direct && !(actionRequest && vision.model != null)) return
        val epoch = turn.epoch
        directTask = scope.async {
            val guard = { turn.check(epoch) }
            var pending = plan
            val track: (List<Step>) -> Unit = { pending = it }
            try {
                val summary = withTimeout(TASK_MILLIS) {
                    fun canUseVision() = vision.model != null
                    suspend fun performSteps(steps: List<Step>): String = try {
                        executeLocal(steps, guard, track)
                    } catch (missing: UnresolvedControl) {
                        val remainder = pending.visualRemainder()
                        if (!canUseVision() || remainder == null) throw missing
                        guard()
                        visualTask(remainder, vision, guard, STEP_BUDGET - (plan.size - pending.size)) ?: throw missing
                    }
                    when {
                        // Long or open-ended requests run as one goal across apps, parts and screens.
                        launch != null -> runGoal(text, vision, guard)
                        !direct || first == null -> if (canUseVision()) runGoal(text, vision, guard) else null
                        first.kind == Kind.OPEN -> {
                            val opened = openApp(first.text, spoken = true, beforeLaunch = guard)
                            if (opened == null) {
                                if (single) {
                                    val page = readScreen().view
                                    val target = localTarget(Step(Kind.TAP, text = first.text), page)
                                    if (target != null && decide(target, page) == Decision.RUN) {
                                        val next = act(page, target, guard)
                                        conversation.remember(next.app, target, page)
                                        conversation.picked(page, target.target, next)
                                        return@withTimeout "Opened ${first.text.take(65)}."
                                    }
                                }
                                return@withTimeout if (canUseVision()) visualTask(text, vision, guard) else null
                            }
                            conversation.remember(activePackage, first)
                            if (single) "Opened $opened." else performSteps(plan.drop(1))
                        }
                        else -> {
                            if (first.kind in setOf(Kind.TAP, Kind.LONG_PRESS, Kind.DOWN, Kind.UP) &&
                                localTarget(first, readScreen().view) == null)
                                return@withTimeout if (canUseVision()) visualTask(text, vision, guard) else null
                            performSteps(plan)
                        }
                    }
                } ?: return@async null
                guard()
                handled = true
                // A dispatched sequence is not proof of the requested outcome. Let Gemini
                // inspect the fresh screen before reporting success to the user.
                val current = readScreen().view
                val captureUnverified = first?.kind == Kind.CAPTURE &&
                    summary.contains("photo saving is not verified", ignoreCase = true)
                JSONObject(turn.observe(current, epoch, conversation.history(current.app)))
                    .put("completed", false)
                    .put("taskStatus", "attempted_unverified")
                    .put("actionStatus", if (captureUnverified) "shutter_dispatched" else "direct_sequence_dispatched")
                    .put("verificationRequired", true)
                    .put("result", summary)
                    .put("next", if (captureUnverified)
                        "The shutter was pressed in the already-open camera, but saving is not verified. Inspect the current camera screen. Do not claim a photo was saved and do not press the shutter again automatically."
                    else
                        "The local action sequence returned, but the user's requested outcome has not been verified by the controller. Inspect this fresh screen and continue only from current controls. Do not claim completion from the sequence summary, a tap, navigation or changed screen alone. Do not repeat an action that may already have been dispatched.")
            } catch (needed: VoiceApprovalNeeded) {
                guard()
                approvalResult(needed)
            } catch (goal: RemainingGoal) {
                guard()
                JSONObject().put("pendingIndex", 1).put("pendingApp", activePackage).put("followUp", goal.text)
            } catch (missing: UnresolvedControl) {
                guard()
                if (pending.isEmpty()) return@async interruptResult(missing.hint)
                remainingSteps = pending
                voiceTrace("sequence needs screen ${pending.first().kind} remaining=${pending.size}")
                result(missing.hint)
                JSONObject().put("pendingIndex", plan.size - pending.size)
                    .put("pendingApp", activePackage)
            } catch (_: TimeoutCancellationException) {
                interruptResult("Action timed out.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                interruptResult((error as? UserNotice)?.message ?: "Couldn’t verify the request. Check the phone.")
            }
        }
    }

    private fun interruptResult(reason: String): JSONObject {
        handled = true
        overlay.clearPointer()
        voiceTrace("direct task unverified")
        result(reason)
        return JSONObject().put("stopped", true).put("error", reason)
    }

    private class RemainingGoal(val text: String) : Exception()

    /** Runs a whole spoken request part by part, keeping its state across app switches. */
    private suspend fun runGoal(text: String, choice: GeminiVision, guard: () -> Unit): String {
        val plan = TaskPlan.parse(text)
        voiceTrace("goal with ${plan.parts.size} parts")
        while (!plan.finished) {
            guard()
            val part = plan.current ?: break
            val outcome = when (part.kind) {
                TaskPlan.Kind.REPORT -> ""
                TaskPlan.Kind.LAUNCH -> {
                    val opened = openApp(part.target, spoken = true, beforeLaunch = guard)
                    if (opened != null) {
                        plan.spend("Opened $opened")
                        (application as Skytaps).memory.recordExperience(activePackage, "open $opened",
                            listOf("OPEN"), "verified", "result_verified")
                        conversation.remember(activePackage, Step(Kind.OPEN, text = opened))
                        "opened $opened"
                    } else visualTask("Open ${part.target}", choice, guard, plan = plan)
                        ?: throw UserNotice("I couldn’t open ${part.target.take(40)}.")
                }
                TaskPlan.Kind.WATCH -> watchFor(part.target, part.action, choice, guard, plan)
                TaskPlan.Kind.VISUAL -> visualTask(part.text, choice, guard, plan = plan)
                    ?: throw UserNotice("I couldn’t see the screen to continue.")
            }
            plan.complete(outcome)
        }
        return plan.summary()
    }

    /**
     * Watches the screen (for example a playing video) and asks a vision model whether the described moment is
     * visible. With live video it checks the newest keyframes (a short burst) about once a second; otherwise a
     * screenshot every few seconds. When the moment appears, performs the action. Capped by [WATCH_MILLIS].
     */
    private suspend fun watchFor(
        moment: String, action: String, guard: () -> Unit, plan: TaskPlan?,
        shows: suspend (List<String>) -> Boolean, other: suspend (String) -> String?
    ): String {
        val deadline = SystemClock.elapsedRealtime() + WATCH_MILLIS
        var checks = 0
        var since = 0L
        overlay.busy("Watching…", ::stop)
        while (SystemClock.elapsedRealtime() < deadline && checks < WATCH_CHECKS) {
            guard()
            val images = if (FrameHub.running.value) {
                FrameHub.burst(since).also { burst -> burst.lastOrNull()?.let { since = it.capturedNanos } }.map { it.jpeg }
            } else listOfNotNull(runCatching { visualFrame(readScreen().view) }.getOrNull()?.jpeg)
            if (images.isNotEmpty()) {
                checks++
                if (shows(images)) {
                    voiceTrace("watched moment found after $checks checks")
                    guard()
                    val done = when {
                        action.startsWith("pause") || action.startsWith("stop") -> {
                            pauseMedia()
                            "paused at “${moment.take(60)}”"
                        }
                        action.startsWith("mute") -> {
                            muteMedia()
                            "muted at “${moment.take(60)}”"
                        }
                        action.contains("screenshot") -> screenshot(guard).let { "took a screenshot at “${moment.take(60)}”" }
                        else -> other(action) ?: "found “${moment.take(60)}”"
                    }
                    plan?.spend("Watched until ${moment.take(60)}")
                    return done
                }
            }
            delay(if (FrameHub.running.value) WATCH_LIVE_INTERVAL else WATCH_INTERVAL)
        }
        throw UserNotice("I didn’t see “${moment.take(60)}” in time.")
    }

    private suspend fun watchFor(moment: String, action: String, choice: GeminiVision, guard: () -> Unit, plan: TaskPlan? = null): String {
        val app = application as Skytaps
        val model = app.planner.visionModel.value.ifBlank { choice.model ?: GeminiVision.FLASH.model!! }
        return watchFor(moment, action, guard, plan, { app.gemini.frameShows(model, moment, it.last()) }) {
            visualTask("$it now", choice, guard, plan = plan)
        }
    }

    /** Watch for the Custom (OpenAI-compatible) provider. */
    internal suspend fun watchWithAgent(moment: String, then: String, guard: () -> Unit, plan: TaskPlan): String =
        watchFor(moment, then.lowercase(), guard, plan, { agentShows(moment, it) }) { null }

    private fun mediaKey(code: Int) {
        val audio = getSystemService(android.media.AudioManager::class.java)
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
    }
    private fun pauseMedia() = mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
    private fun muteMedia() = getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(
        android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, 0)

    private fun coordinateFallbackBlocked(goal: String): Boolean =
        Regex("""(удал|очист|стер|сотр|добав|созда|сохран|запис|редакт|измен|обнов|отправ|посл|оплат|куп|заказ|перев|плат[её]ж|подпис|publish|send|delete|remove|clear|save|add|create|write|edit|update|submit|purchase|transfer|pay)\w*""",
            RegexOption.IGNORE_CASE).containsMatchIn(goal)

    private fun coordinateScrollGoal(goal: String): Boolean =
        Regex("""(прокрут|пролист|листа|листай|scroll|swipe|трек|песн|track|playlist|плейлист|song)""",
            RegexOption.IGNORE_CASE).containsMatchIn(goal)

    private suspend fun visualTask(
        goal: String, choice: GeminiVision, guard: () -> Unit, budget: Int = STEP_BUDGET, plan: TaskPlan? = null
    ): String? {
        if (goal.length > 600 || choice.model == null) return null
        if (launchSpeech.isBlank()) launchSpeech = goal
        // Within a goal, the history is the whole task's, so progress survives app switches.
        val history = plan?.history ?: conversation.history(activePackage).toMutableList()
        var lastVisualTap: String? = null
        val limit = plan?.remainingSteps ?: budget
        var acted = false
        var waits = 0
        visualPlanning = true
        try {
            repeat(limit) { index ->
                guard()
                if (!planner.images.value || choice.model == null)
                    throw UserNotice("Visual planning stopped because screen images are disabled.")
                val page = readScreen().view
                val frame = visualFrame(page) ?: run {
                    delay(360)
                    guard()
                    visualFrame(page)
                } ?: if (!acted) return null else throw UserNotice("Visual planning paused on this screen.")
                guard()
                overlay.busy("Checking the screen…", ::stop)
                voiceTrace("visual planning step $index")
                val app = application as Skytaps
                // The model sees the current part, the whole request and facts the user asked Nimbus to keep.
                val lessons = app.memory.experience(page.app, goal)
                val context = listOfNotNull(plan?.context()) + lessons + app.memory.facts(goal) + app.memory.recent.recent()
                val response = app.gemini.visualStep(choice, goal, history.takeLast(25), frame.jpeg,
                    context, app.planner.visionModel.value)
                guard()
                checkScreen(page)
                val action = computerStep(response, page, frame.viewport)
                if (action.kind == Kind.DONE) {
                    // Gemini's DONE is a claim, not evidence. A previous tap or changed screen
                    // cannot prove the requested outcome (for example, that a form was saved).
                    app.memory.recordExperience(page.app, goal, history.takeLast(8),
                        "attempted_unverified", "model_claim_only")
                    throw UserNotice("I tried, but I couldn't verify that the requested result was completed. Please check the app.")
                }
                if (action.kind == Kind.WAIT && ++waits > 2) throw UserNotice("The page is still loading.")
                if (action.kind == Kind.TAP && action.target == -1) {
                    val signature = action.points()?.joinToString(",")
                        ?: throw UserNotice("The visual tap coordinates are invalid.")
                    if (signature == lastVisualTap)
                        throw UserNotice("The same unverified visual tap would be repeated. Stopped to avoid a duplicate action.")
                    lastVisualTap = signature
                }
                val next = try {
                    act(page, action, guard)
                } catch (error: Exception) {
                    if (action.kind != Kind.WAIT) app.memory.recordExperience(page.app, goal,
                        (history + action.kind.name).takeLast(8), "failed", "action_not_verified")
                    throw error
                }
                if (action.kind != Kind.WAIT) {
                    acted = true
                    app.memory.recordExperience(page.app, goal, (history + action.kind.name).takeLast(8),
                        "attempted_unverified", "screen_changed_only")
                    conversation.remember(next.app, action, page)
                    if (action.kind == Kind.TAP) conversation.picked(page, action.target, next)
                }
                if (plan != null) plan.spend(page.describe(action)) else history.add(page.describe(action))
            }
            throw UserNotice("I paused after $limit steps.")
        } finally {
            visualPlanning = false
        }
    }

    fun responseEnded() {
        if (!live || touched || !nextUtterance || !turn.active || !actionRequest ||
            handled || turn.hasActed || toolLock.isLocked || directTask?.isActive == true) return
        voiceTrace("spoken action had no tool")
        turn.end()
        result("No phone action was taken. Try naming the visible control.")
    }

    private fun containsSuccessClaim(text: String): Boolean {
        val value = canonical(text)
        return listOf("отправлено", "доставлено", "сохранено", "создано", "удалено",
            "успешно", "готово", "sent", "delivered", "saved", "created", "deleted",
            "completed", "done", "successfully").any(value::contains)
    }

    private fun isSafeFailureExplanation(text: String): Boolean {
        val value = canonical(text)
        val failure = listOf("не могу", "не удалось", "не получается", "не получилось", "не подтверж",
            "не вижу", "не видно", "не отправ", "не сохрани", "не найден", "не отвечает",
            "не сработ", "не поддерж", "нет доступа", "недоступ", "заблок", "отклон",
            "запрещ", "ошиб", "отказ", "could not", "couldnt", "cant", "unable",
            "unavailable", "not available", "not found", "rejected", "blocked", "denied",
            "permission", "failed", "not verified", "not delivered", "not sent", "not saved")
            .map { value.indexOf(it) }.filter { it >= 0 }.minOrNull()
            ?: return false
        val success = listOf("отправлено", "доставлено", "сохранено", "создано", "удалено",
            "успешно", "готово", "sent", "delivered", "saved", "created", "deleted",
            "completed", "done").map { value.indexOf(it) }.filter { it >= 0 }.minOrNull()
        return success == null || failure < success
    }

    fun answer(text: String) {
        if (!live || touched || text.isBlank()) return
        if (voiceApproval != null && containsSuccessClaim(text) && !isSafeFailureExplanation(text)) {
            suppressUnverifiedAudio = true
            voiceTrace("assistant success claim held while a phone action awaits user approval")
            return
        }
        if (pendingMiuiNoteText != null && containsSuccessClaim(text) && !isSafeFailureExplanation(text)) {
            suppressUnverifiedAudio = true
            voiceTrace("assistant note-save claim held until the note is visible in the list")
            return
        }
        if (failureExplanationPending && !isSafeFailureExplanation(text)) {
            suppressUnverifiedAudio = true
            if (!verificationWarningSent) {
                verificationWarningSent = true
                listening("Не удалось выполнить действие. " + pendingFailureReason.orEmpty())
            }
            return
        }
        if (failureExplanationPending && isSafeFailureExplanation(text)) suppressUnverifiedAudio = false
        if (voiceApproval != null && !containsSuccessClaim(text)) suppressUnverifiedAudio = false
        if (commitVerificationPending && !commitVerificationObserved) {
            suppressUnverifiedAudio = true
            if (!verificationWarningSent) {
                verificationWarningSent = true
                voiceTrace("assistant output held until commit verification observation")
                listening("Проверяю результат.")
                speaker?.invoke("Проверяю результат.")
            }
            return
        }
        if (commitVerificationPending && commitVerificationObserved && !commitOutcomeVerified) {
            if (!isSafeFailureExplanation(text)) {
                suppressUnverifiedAudio = true
                if (!verificationWarningSent) {
                    verificationWarningSent = true
                    listening("Не могу подтвердить результат. " + commitOutcomeReason.orEmpty())
                }
                return
            }
            suppressUnverifiedAudio = false
            voiceTrace("assistant is reporting an unverified outcome as a failure")
        }
        if (!awaitingAction) listening(text.trim().takeLast(500))
    }

    /** Diagnostic snapshots intentionally omit visible text and typed values. */
    private fun traceScreen(stage: String, screen: Screen) {
        val controls = screen.items.withIndex()
            .filter { it.value.clickable || it.value.editable || it.value.scrollable }
            .take(24)
            .joinToString(";") { (index, item) ->
                val role = item.role.replace(Regex("[^A-Za-z0-9 _-]"), "").take(24).ifBlank { "control" }
                val id = item.viewId.substringAfterLast('/').take(48)
                index.toString() + ":" + role + ":" +
                    (if (item.clickable) "tap" else "") + (if (item.editable) " edit" else "") +
                    (if (item.scrollable) " scroll" else "") + ":id=" + id + ":box=" + item.bounds + ":state=" + item.state
            }
        voiceTrace("screen $stage app=${screen.app} window=${screen.window} total=${screen.items.size} tappable=${screen.items.count { it.clickable }} editable=${screen.items.count { it.editable }} scrollable=${screen.items.count { it.scrollable }} controls=[$controls]")
    }

    private fun traceStep(stage: String, screen: Screen, step: Step) {
        val item = screen.items.getOrNull(step.target)
        val id = item?.viewId?.substringAfterLast('/')?.take(48).orEmpty()
        voiceTrace("action $stage kind=${step.kind} app=${screen.app} window=${screen.window} target=${step.target} role=${item?.role.orEmpty()} id=$id box=${item?.bounds.orEmpty()} clickable=${item?.clickable ?: false} editable=${item?.editable ?: false} enabled=${item?.enabled ?: false} state=${item?.state.orEmpty()} typedLength=${if (step.kind == Kind.TYPE || step.kind == Kind.SEARCH) step.text.length else 0}")
    }
    suspend fun tool(arguments: JSONObject): String {
        val action = arguments.optString("action").takeIf { it in PhoneTool.actions }
        voiceTrace("tool received action=${action ?: "unknown"} active=${turn.active} epoch=${turn.epoch} revision=${arguments.opt("revision") ?: "none"}")
        if (action != null) {
            val received = launchSpeech.ifBlank { action }
            DiagnosticRecorder.speech(DiagnosticCode.VOICE_COMMAND_RECEIVED, received,
                if (launchSpeech.isBlank()) "phone_tool_action" else "phone_tool_request")
        }
        // A fast tool call can arrive just before the corresponding input transcript.
        // It must still have a spoken turn before receiving any controls.
        if ((!turn.active || !nextUtterance) && !touched && action in setOf("observe", "launch", "back", "home",
                "recents", "new_tab", "up", "down", "scroll_until", "notifications", "quick_settings", "close_shade", "confirm", "watch")) {
            withTimeoutOrNull(950) { while ((!turn.active || !nextUtterance) && live && !touched) delay(25) }
        }
        val epoch = turn.epoch
        return toolLock.withLock {
            try {
                var attemptedStep: Step? = null
                try {
                action?.let(turn::finishedResult)?.let { completed ->
                    voiceTrace("late tool ignored")
                    return@withLock completed
                }
                if (!turn.active || epoch != turn.epoch || confirmingPhoto) return@withLock JSONObject()
                    .put("stopped", true).put("error", "No current spoken request.").toString()
                turn.check(epoch)
                if (!nextUtterance) return@withLock JSONObject().put("error", "Wait for the end of the command.").toString()
                val localResult = directTask?.await()
                turn.check(epoch)
                directTask = null
                if (localResult != null) {
                    if (localResult.has("pendingIndex")) {
                        val page = readScreen().view
                        if (page.app != localResult.getString("pendingApp")) throw UserNotice("The app changed.")
                        val rest = if (localResult.has("followUp")) listOf(localResult.getString("followUp"))
                            else remainingSteps.map { it.kind.name.lowercase() }
                        return@withLock turn.continueFrom(page, epoch, localResult.getInt("pendingIndex"),
                            rest, conversation.history(page.app))
                    }
                    voiceTrace("tool reused direct task")
                    if (!localResult.optBoolean("completed", false) && localResult.has("taskStatus"))
                        return@withLock localResult.toString()
                    return@withLock turn.finish(localResult.toString(), epoch, directKind)
                }
                if (action == "watch") {
                    val moment = (arguments.opt("text") as? String)?.trim().orEmpty()
                    if (moment.isBlank() || moment.length > 300) throw UserNotice("Describe what to watch for.")
                    if (!planner.images.value) throw UserNotice("Turn on screen images in Settings to watch the screen.")
                    val choice = planner.visualModel().takeIf { it.model != null } ?: GeminiVision.FLASH
                    watchFor(moment, "pause", choice, { turn.check(epoch) })
                    turn.check(epoch)
                    val current = readScreen().view
                    handled = true
                    val observation = JSONObject(turn.observe(current, epoch, conversation.history(current.app)))
                        .put("completed", false)
                        .put("taskStatus", "attempted_unverified")
                        .put("actionStatus", "pause_dispatched")
                        .put("verificationRequired", true)
                        .put("result", "The requested moment was found and a pause command was sent; playback state is not yet verified.")
                        .put("next", "Inspect this fresh screen and verify that playback is actually paused. If the screen does not prove it, report that the pause could not be confirmed. Do not claim completion from the media-key command alone.")
                    result("I found the requested moment and sent the pause command. I’m checking whether playback actually stopped.")
                    return@withLock observation.toString()
                }
                if (action == "confirm") {
                    val pending = voiceApproval?.takeUnless { it.expired }
                        ?: return@withLock JSONObject().put("error", "Nothing is waiting for confirmation.").toString()
                    if (!spokeSinceQuestion) return@withLock JSONObject()
                        .put("error", "Wait for the user to answer the question out loud.").toString()
                    val summary = performApproved(pending) { turn.check(epoch) }
                    handled = true
                    result(summary)
                    val current = readScreen().view
                    return@withLock JSONObject(turn.observe(current, epoch, conversation.history(current.app)))
                        .put("completed", false)
                        .put("taskStatus", "in_progress")
                        .put("actionStatus", "action_verified")
                        .put("result", summary)
                        .put("next", "The approved action was performed and checked, but this does not prove the user's whole request is complete. Inspect this fresh screen and verify the requested outcome before replying.") 
                        .toString()
                }
                if (action == "launch" && !turn.hasActed && launchSpeech.isNotBlank() &&
                    (!arguments.has("sensitive") || arguments.opt("sensitive") == false) && arguments.opt("text") is String) {
                    val request = arguments.getString("text")
                    if (request.isBlank() || request.length > 80 || request.any { it.isISOControl() })
                        throw UserNotice("Invalid app name.")
                    val candidate = resolveApp(request, apps?.await()?.keys?.toList().orEmpty(), true)
                    if (candidate == null || !candidate.mentionedIn(launchSpeech)) {
                        DiagnosticRecorder.appLaunch(DiagnosticCode.APP_LAUNCH_UNVERIFIED,
                            "unknown", false, "app_name_unresolved")
                        val page = readScreen().view
                        return@withLock turn.refresh(page, epoch, conversation.history(page.app))
                    }
                    DiagnosticRecorder.appLaunch(DiagnosticCode.APP_LAUNCH_REQUESTED,
                        candidate.packageName, false, "launch_requested")
                    val opened = try {
                        openApp(request, spoken = true) { turn.check(epoch) }
                            ?: throw UserNotice("I couldn’t match that app name.")
                    } catch (notice: UserNotice) {
                        DiagnosticRecorder.appLaunch(DiagnosticCode.APP_LAUNCH_UNVERIFIED,
                            candidate.packageName, false, "foreground_not_confirmed")
                        throw notice
                    }
                    DiagnosticRecorder.appLaunch(DiagnosticCode.APP_LAUNCH_VERIFIED,
                        candidate.packageName, true, "foreground_confirmed")
                    turn.check(epoch)
                    turn.launched(epoch)
                    (application as Skytaps).memory.recordExperience(activePackage, "open $opened",
                        listOf("OPEN"), "verified", "result_verified")
                    conversation.remember(activePackage, Step(Kind.OPEN, text = opened))
                    // Launch confirmation and the next screen observation are one hand-off.
                    // Do not return only a bare "opened" flag: Gemini needs fresh controls
                    // from the destination app before it can continue the spoken request.
                    var current: Screen? = null
                    // Android can announce the foreground window before MIUI publishes a
                    // readable Accessibility root. Do not turn that short hand-off gap into
                    // a false "app failed to open" report.
                    for (attempt in 0 until 18) {
                        turn.check(epoch)
                        current = runCatching { readScreen().view }.getOrNull()
                        if (current?.app == candidate.packageName) break
                        delay(120)
                    }
                    val destination = current?.takeIf { it.app == candidate.packageName }
                    if (destination == null) {
                        val pending = JSONObject()
                            .put("opened", opened)
                            .put("launchVerified", true)
                            .put("screenReady", false)
                            .put("completed", false)
                            .put("taskStatus", "in_progress")
                            .put("actionStatus", "launch_verified_controls_pending")
                            .put("result", "Android confirmed the requested app is in the foreground; its Accessibility controls are not ready yet.")
                            .put("next", "The app launch is already verified. Do not launch it again and do not report failure. Call observe again after the destination screen finishes loading, then continue the user's request.")
                        result("Приложение $opened открыто. Экран ещё загружается.")
                        return@withLock pending.toString()
                    }
                    val observation = JSONObject(turn.observe(destination, epoch, conversation.history(destination.app)))
                        .put("opened", opened)
                        .put("launchVerified", true)
                        .put("screenReady", true)
                        .put("completed", false)
                        .put("taskStatus", "in_progress")
                        .put("actionStatus", "launch_verified_screen_ready")
                        .put("result", "The requested app launch was verified.")
                        .put("next", "The requested app is open. These are its fresh controls. Continue the user's request using this screen; do not report a launch failure.")
                    result("Opened $opened. Checking the screen.")
                    return@withLock observation.toString()
                }
                if (action in setOf("notifications", "quick_settings", "close_shade")) {
                    val requested = deviceCommand(launchSpeech)
                    if (requested == null || requested.kind.name.lowercase() != action || turn.hasActed)
                        throw UserNotice("Ask directly to open or close the notification panel.")
                    val outcome = changePanel(requested.kind) { turn.check(epoch) }
                    result(outcome)
                    return@withLock turn.finish(JSONObject().put("completed", true).put("result", outcome).toString(), epoch, requested.kind)
                }
                val screen = readScreen().view
                if (action == "observe") {
                    traceScreen("observe", screen)
                    val observation = JSONObject(turn.observe(screen, epoch, conversation.history(screen.app)))
                    if (turn.deleteConfirmationPending(screen)) {
                        observation.put("deleteConfirmationPending", true)
                            .put("next", "The app is showing a confirmation dialog for the user's explicit delete request. Tap its single Delete/Confirm control once; do not ask the user to repeat or approve the deletion.")
                    }
                    if (commitVerificationPending) {
                        commitVerificationObserved = true
                        if (commitOutcomeVerified) {
                            commitVerificationPending = false
                            suppressUnverifiedAudio = false
                        } else {
                            suppressUnverifiedAudio = true
                            commitOutcomeReason = commitOutcomeReason
                                ?: "The fresh screen did not prove that the requested result completed."
                        }
                        DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_OBSERVATION_REFRESHED, screen.items.size, true,
                            if (commitOutcomeVerified) "post_action_outcome_verified" else "post_action_outcome_unverified",
                            commitOutcomeVerified)
                        voiceTrace("commit result re-observed outcomeVerified=$commitOutcomeVerified")
                    }
                    val memory = (application as Skytaps).memory
                    val lessons = memory.experience(screen.app, launchSpeech)
                    val trained = memory.trainedWorkflow(screen.app, launchSpeech)
                    val trainedSteps = org.json.JSONArray(trained?.steps.orEmpty()
                        .filter { it.app == screen.app }.map { step ->
                            JSONObject().put("action", step.action).put("viewId", step.viewId)
                                .put("label", step.label).put("role", step.role).put("variable", step.variable)
                        })
                    observation.put("appLearning", JSONObject()
                        .put("status", when {
                            trained != null -> "user_taught_workflow_available"
                            lessons.isNotEmpty() -> "prior_experience_available"
                            else -> "no_verified_workflow_yet"
                        })
                        .put("lessons", org.json.JSONArray(lessons))
                        .put("trainedWorkflow", if (trained == null) JSONObject.NULL else JSONObject()
                            .put("trigger", trained.trigger).put("steps", trainedSteps))
                        .put("instruction", "Use learned selectors only as hints. Match every selector against this live screen; never reuse old control indexes or coordinates. Never guess a destructive target. A direct user command authorizes deletion of the exact named note or record; if the app opens a confirmation dialog, confirm it once as part of the same request. If the target row is ambiguous, ask instead of guessing."))
                    return@withLock observation.toString()
                }
                if (action == "tap_point" || action == "long_press_point") {
                    val requestWords = canonical(launchSpeech).split(' ')
                    val deleteIntent = requestWords.any { it.startsWith("удал") || it == "стереть" ||
                        it == "delete" || it == "remove" }
                    turn.consumePoint(arguments, screen, epoch)
                    if (!planner.images.value)
                        throw UserNotice("Turn on Share screen images to point at a visible button.")
                    val frame = visualFrame(screen)
                        ?: throw UserNotice("I couldn't get a fresh screen image. Try again when the screen settles.")
                    if (frame.lease != null && !FrameHub.valid(frame.lease)) {
                        val current = readScreen().view
                        return@withLock turn.refresh(current, epoch, conversation.history(current.app))
                    }
                    checkScreenUnchanged(screen)
                    val (x, y) = pointOnScreen(arguments, "x", "y", frame.viewport)
                    val hold = action == "long_press_point"
                    val target = screen.itemAt(x, y) { if (hold) true else it.clickable || it.editable }
                    if (deleteIntent && action == "tap_point" &&
                        (target == null || !screen.isRowDeleteControl(target) || !screen.matchesRequestedRecord(target, launchSpeech))) {
                        throw UserNotice("I can delete only when this fresh point identifies the delete control for the exact requested row.")
                    }
                    val after = if (target != null) {
                        val step = Step(if (hold) Kind.LONG_PRESS else Kind.TAP, target,
                            if (hold) "$x $y" else "", arguments.optBoolean("sensitive"))
                        val updated = act(screen, step) { turn.check(epoch) }
                        conversation.remember(updated.app, step, screen)
                        if (step.kind == Kind.TAP) conversation.picked(screen, step.target, updated)
                        updated
                    } else {
                        if (arguments.optBoolean("sensitive"))
                            throw UserNotice("Point at a labelled control for that action.")
                        pointGesture(x, y, hold)
                        readScreen().view
                    }
                    val actionLabel = if (target != null) {
                        screen.items[target].label.ifBlank { screen.items[target].role.ifBlank { "visible control" } }
                    } else "screen position"
                    val observation = JSONObject(turn.observe(after, epoch, conversation.history(after.app)))
                        .put("lastAction", if (hold) "long-pressed $actionLabel" else "tapped $actionLabel")
                        .put("completed", false)
                        .put("taskStatus", "in_progress")
                        .put("actionStatus", "dispatched_unverified")
                        .put("verificationRequired", true)
                        .put("next", "The controller dispatched one input and captured a fresh screen. This is NOT task completion. Inspect this screen, compare it with the user's requested outcome, and continue with a new action only if needed. Never say done unless the requested outcome is visibly verified.")
                    voiceTrace("tool sent ${if (hold) "LONG_PRESS_POINT" else "TAP_POINT"}")
                    result(if (hold) "Long press sent. Checking the updated screen." else "Tap sent. Checking the updated screen.")
                    return@withLock observation.toString()
                }
                val step = turn.initialNavigation(arguments, screen, epoch) ?: run {
                    if (turn.requiresObservation(arguments, screen)) {
                        voiceTrace("tool needs current controls reason=${turn.refreshReason(arguments, screen)} app=${screen.app} window=${screen.window} revision=${arguments.opt("revision") ?: "none"}")
                        return@withLock turn.refresh(screen, epoch, conversation.history(screen.app))
                    }
                    turn.consume(arguments, screen)
                }
                attemptedStep = step
                val targetItem = screen.items.getOrNull(step.target)
                if (isViberVoiceMessageMismatch(screen, step, launchSpeech))
                    throw UserNotice("Это кнопка голосового сообщения Viber. Ты попросил обычный текст; я не запускаю запись голоса. Нужно выбрать поле ввода сообщения.")
                val targetLabel = targetItem?.label.orEmpty()
                val normalizedTarget = canonical(targetLabel)
                val targetId = targetItem?.viewId?.substringAfterLast('/')?.lowercase().orEmpty()
                val deleteControl = (step.kind == Kind.CUSTOM_ACTION &&
                    canonical(step.text).let { it.contains("удал") || it.contains("delete") || it.contains("remove") }) ||
                    (step.kind == Kind.TAP && screen.isRowDeleteControl(step.target))
                val requestWords = canonical(launchSpeech).split(' ')
                val deleteIntent = requestWords.any { it.startsWith("удал") || it == "стереть" ||
                    it == "delete" || it == "remove" }
                val recordRequest = deleteIntent && (
                    listOf("трат", "расход", "приход", "доход", "запис", "операц",
                        "платеж", "transaction", "expense", "income", "record", "дубликат")
                        .any(canonical(launchSpeech)::contains) ||
                    canonical(launchSpeech).contains("одну из них") ||
                    canonical(launchSpeech).contains("одно из них") ||
                    normalizedTarget.contains("удалить запись") || normalizedTarget.contains("delete record"))
                if (deleteControl && recordRequest &&
                    !screen.matchesRequestedRecord(step.target, launchSpeech)) {
                    throw UserNotice("I can't safely match this delete control to the requested record. Nothing was deleted.")
                }
                val rowDeleteCommit = deleteIntent && step.kind == Kind.TAP && deleteControl &&
                    screen.matchesRequestedRecord(step.target, launchSpeech)
                val commitAction = turn.isCommitAction(screen, step, rowDeleteCommit)
                val noteSaveCheckForPendingText = pendingMiuiNoteText != null &&
                    isMiuiNoteExitAction(screen, step)
                val outcomeVerificationExpected = commitAction || noteSaveCheckForPendingText
                if (!outcomeVerificationExpected) commitOutcomeVerified = false
                if (commitAction) {
                    commitActionInFlight = true
                    voiceTrace("committed action reserved; provider interruptions will wait for outcome observation")
                }
                traceStep("validated", screen, step)
                var after = try {
                    if (commitAction) {
                        withContext(NonCancellable) { withTimeout(75_000) { act(screen, step) { turn.check(epoch) } } }
                    } else {
                        withTimeoutOrNull(75_000) { act(screen, step) { turn.check(epoch) } }
                            ?: throw UserNotice("Approval timed out.")
                    }
                } catch (changed: ChangedTarget) {
                    DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_UNVERIFIED,
                        changed.screen.items.size, null, "target_changed", false)
                    overlay.clearPointer()
                    return@withLock turn.refresh(changed.screen, epoch, conversation.history(changed.screen.app))
                } catch (notice: UserNotice) {
                    val reason = when {
                        notice.message.orEmpty().contains("couldn't verify", ignoreCase = true) -> "screen_unchanged"
                        notice.message.orEmpty().contains("declined this action", ignoreCase = true) -> "accessibility_rejected"
                        notice.message.orEmpty().contains("target moved", ignoreCase = true) -> "target_moved"
                        notice.message.orEmpty().contains("screen changed", ignoreCase = true) -> "screen_changed"
                        else -> "action_failed"
                    }
                    DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_UNVERIFIED,
                        null, null, reason, false)
                    throw notice
                }
                traceStep("performed", screen, step)
                traceScreen("after-${step.kind.name.lowercase()}", after)
                val commitTap = commitAction && step.kind == Kind.TAP
                if (commitTap) {
                    // A final action can open the IME or leave it visible. Dismiss it once,
                    // then inspect the resulting screen; never re-dispatch the final action.
                    delay(180)
                    turn.check(epoch)
                    if (isInputMethodVisible()) dismissInputMethodAfterTyping { turn.check(epoch) }
                    after = readScreen().view
                    traceScreen("after-commit-action-refresh", after)
                }
                if (commitAction) {
                    commitVerificationPending = !commitOutcomeVerified
                    commitVerificationObserved = commitOutcomeVerified
                    suppressUnverifiedAudio = !commitOutcomeVerified
                    verificationWarningSent = false
                    DiagnosticRecorder.actionResult(
                        if (commitOutcomeVerified) DiagnosticCode.ACTION_VERIFIED else DiagnosticCode.ACTION_UNVERIFIED,
                        after.items.size, true,
                        if (commitOutcomeVerified) "outcome_verified" else "awaiting_outcome_check",
                        commitOutcomeVerified
                    )
                }
                if (step.kind == Kind.TYPE) {
                    val matched = after.items.any { it.editable && it.fieldValue == step.text }
                    voiceTrace("action verification kind=TYPE fieldMatched=$matched typedLength=${step.text.length} editableAfter=${after.items.count { it.editable }}")
                    DiagnosticRecorder.actionResult(if (matched) DiagnosticCode.ACTION_VERIFIED else DiagnosticCode.ACTION_UNVERIFIED, after.items.size, true, if (matched) "field_value_matched" else "field_value_missing", matched)
                } else if (step.kind == Kind.TAP) {
                    val priorId = targetItem?.viewId.orEmpty()
                    val stillVisible = priorId.isNotBlank() && after.items.any { it.viewId == priorId }
                    val changed = screen.window != after.window || screen.app != after.app
                    voiceTrace("action verification kind=TAP targetIdStillVisible=$stillVisible windowChanged=$changed appChanged=${screen.app != after.app}")
                    if (!commitAction) {
                        val verified = !stillVisible || changed
                        DiagnosticRecorder.actionResult(if (verified) DiagnosticCode.ACTION_VERIFIED else DiagnosticCode.ACTION_UNVERIFIED, after.items.size, true, if (verified) "target_or_window_changed" else "target_still_present", verified)
                    }
                }
                if (step.kind != Kind.WAIT) conversation.remember(after.app, step, screen)
                if (step.kind == Kind.TAP) conversation.picked(screen, step.target, after)
                if (step.kind == Kind.TYPE && planner.mode.value == Mode.GEMINI_LIVE && chatApproval.sendTarget(after) != null) {
                    val summary = sendDraft { turn.check(epoch) }
                    handled = true
                    result(summary)
                    val current = readScreen().view
                    return@withLock JSONObject(turn.observe(current, epoch, conversation.history(current.app)))
                        .put("completed", commitOutcomeVerified)
                        .put("taskStatus", if (commitOutcomeVerified) "completed" else "attempted_unverified")
                        .put("actionStatus", if (commitOutcomeVerified) "outcome_verified" else "send_pressed")
                        .put("deliveryStatus", if (commitOutcomeVerified) "verified" else "unverified")
                        .put("error", if (commitOutcomeVerified) JSONObject.NULL else commitOutcomeReason)
                        .put("result", summary)
                        .put("stop", true)
                        .put("next", if (commitOutcomeVerified)
                            "The outgoing message is visible in the conversation and the composer is empty. You may say it was sent."
                        else
                            "Delivery is NOT verified. Do not claim it was sent. Tell the user in Russian that Viber did not show the outgoing message and delivery cannot be confirmed. Do not press Send again.")
                        .toString()
                }
                // Resolve the follow-up in the conversation, never against IDs from the inbox.
                val video = remainingSteps.videoAfterChat(step, screen, after)
                if (video != null) {
                    remainingSteps = listOf(video)
                    try {
                        val summary = activateMedia(video) { turn.check(epoch) }
                        remainingSteps = emptyList()
                        handled = true
                        result(summary)
                        return@withLock turn.finish(JSONObject().put("completed", true)
                            .put("result", summary).toString(), epoch, Kind.TAP)
                    } catch (_: UnresolvedControl) {
                        val current = readScreen().view
                        if (current.app != after.app) throw UserNotice("The app changed.")
                        return@withLock JSONObject(turn.observe(current, epoch, conversation.history(current.app)))
                            .put("completed", false).put("next", "Play the requested video in this chat. Ask if ambiguous.")
                            .toString()
                    }
                }
                val observation = turn.observe(after, epoch, conversation.history(after.app))
                val deleteConfirmationPending = turn.deleteConfirmationPending(after)
                voiceTrace("tool verified ${step.kind}")
                // The tool response carries the observation; do not announce task success here.
                // The individual input may have been accepted, but the user's whole goal is still
                // owned by Gemini and must be checked against this fresh observation.
                val scrollAtBoundary = isUnchangedScroll(step, screen, after)
                JSONObject(observation)
                    .put("completed", outcomeVerificationExpected && commitOutcomeVerified)
                    .put("outcomeVerified", outcomeVerificationExpected && commitOutcomeVerified)
                    .put("taskStatus", when {
                        outcomeVerificationExpected && !commitOutcomeVerified -> "attempted_unverified"
                        outcomeVerificationExpected -> "completed"
                        else -> "in_progress"
                    })
                    .put("actionStatus", when {
                        deleteConfirmationPending -> "delete_confirmation_pending"
                        outcomeVerificationExpected && commitOutcomeVerified -> "outcome_verified"
                        outcomeVerificationExpected -> "commit_action_dispatched_once"
                        step.kind == Kind.WAIT -> "observed"
                        else -> "action_returned"
                    })
                    .put("error", if (outcomeVerificationExpected && !commitOutcomeVerified) commitOutcomeReason else JSONObject.NULL)
                    .put("scrollChanged", step.kind in setOf(Kind.UP, Kind.DOWN) && !scrollAtBoundary)
                    .put("next", when {
                        deleteConfirmationPending -> "The first Delete tap opened an app confirmation dialog. Observe the dialog and tap its single Delete/Confirm control once; this is already authorized by the user's explicit request. Then observe again and verify the exact item disappeared."
                        outcomeVerificationExpected && !commitOutcomeVerified -> "The final action was attempted exactly once, but the requested result is NOT verified. Do not say it succeeded. Tell the user in Russian that you could not confirm the result and state this exact reason: " + commitOutcomeReason + ". Do not tap again."
                        outcomeVerificationExpected -> "The requested result is visibly verified. You may report only the outcome supported by this screen."
                        scrollAtBoundary -> "The scroll input was accepted but the visible screen did not move. Treat this as a scroll boundary; do not repeat the same direction. Use the fresh controls to continue or stop scrolling."
                        else -> "This is an action-level result, not completion of the user's request. Inspect the fresh screen and continue until the requested outcome itself is verified."
                    })
                    .toString()
            } catch (needed: VoiceApprovalNeeded) {
                if (epoch == turn.epoch) turn.finish(approvalResult(needed).toString(), epoch) else
                    JSONObject().put("stopped", true).put("error", "Task stopped.").toString()
            } catch (cancelled: CancellationException) {
                voiceTrace("tool cancelled exception=${cancelled.javaClass.simpleName} epoch=$epoch currentEpoch=${turn.epoch} active=${turn.active} live=$live")
                if (live && epoch == turn.epoch && !confirmingPhoto) interruptTools()
                throw cancelled
            } catch (notice: UserNotice) {
                val reason = notice.message ?: "Couldn't safely perform that action."
                if (epoch == turn.epoch && turn.active) {
                    // If Accessibility cannot perform a non-destructive tap or scroll, switch
                    // immediately to Gemini Computer Use when screen images are enabled.
                    val failedStep = attemptedStep
                    val visualFailure = reason in setOf("action_failed", "accessibility_rejected") ||
                        reason.contains("visual fallback required", ignoreCase = true) ||
                        reason.contains("declined this action", ignoreCase = true) ||
                        reason.contains("couldn't verify a change", ignoreCase = true) ||
                        reason.contains("couldn't find", ignoreCase = true) ||
                        reason.contains("could not find", ignoreCase = true) ||
                        reason.contains("control is unavailable", ignoreCase = true) ||
                        reason.contains("no safe clear area", ignoreCase = true)
                    val supportedVisualKind = failedStep == null ||
                        failedStep.kind in setOf(Kind.TAP, Kind.SCROLL_TO, Kind.UP, Kind.DOWN)
                    val isVisualRecoveryCandidate = planner.images.value && visualFailure && supportedVisualKind &&
                        (failedStep?.kind != Kind.TAP || !coordinateFallbackBlocked(launchSpeech)) &&
                        (failedStep != null || !coordinateFallbackBlocked(launchSpeech))
                    if (isVisualRecoveryCandidate) {
                        val choice = GeminiVision.FLASH
                        if (choice.model != null) {
                            val visualGoal = launchSpeech +
                                "\nAccessibility could not complete the requested action (kind=${failedStep?.kind ?: "unresolved"}, reason=${reason}). Inspect a fresh screenshot. Identify the requested visible target from the user's command. First determine whether the requested result already happened; do not repeat a possibly completed action."
                            try {
                                visualTask(visualGoal, choice, { turn.check(epoch) }, budget = 2)
                            } catch (fallbackError: CancellationException) {
                                throw fallbackError
                            } catch (fallbackError: Exception) {
                                voiceTrace("visual fallback ended type=${fallbackError.javaClass.simpleName}")
                            }
                            val fresh = runCatching { readScreen().view }.getOrNull()
                            if (fresh != null && epoch == turn.epoch) {
                                failureExplanationPending = true
                                pendingFailureReason = reason
                                suppressUnverifiedAudio = true
                                handled = true
                                overlay.clearPointer()
                                val observation = JSONObject(turn.observe(fresh, epoch, conversation.history(fresh.app)))
                                    .put("completed", false)
                                    .put("taskStatus", "attempted_unverified")
                                    .put("actionStatus", "visual_fallback_attempted")
                                    .put("result", "Accessibility failed; Gemini Computer Use inspected the fresh screen and may have dispatched a visual action.")
                                    .put("next", "Inspect this fresh screen and verify the user's requested result. Never repeat an action that may already have been dispatched.")
                                result("Переключаю анализ на изображение экрана. Проверяю результат.")
                                return@withLock observation.toString()
                            }
                        }
                    }
                    // A rejected/stale tool call must not destroy the whole Gemini turn.
                    // If visual recovery is unavailable, let Gemini observe the fresh controls.
                    handled = true
                    overlay.clearPointer()
                    val failureCode = when {
                        reason.contains("final action", ignoreCase = true) -> "final_action_guard"
                        reason.contains("declined this action", ignoreCase = true) -> "accessibility_rejected"
                        reason.contains("couldn't verify", ignoreCase = true) -> "outcome_unverified"
                        reason.contains("screen changed", ignoreCase = true) -> "screen_changed"
                        reason.contains("target moved", ignoreCase = true) -> "target_moved"
                        reason.contains("unavailable", ignoreCase = true) -> "target_unavailable"
                        else -> "recoverable_action_failure"
                    }
                    voiceTrace("tool recoverable failure code=" + failureCode + " epoch=" + epoch + " active=" + turn.active)
                    val fresh = runCatching { readScreen().view }.getOrNull()
                    if (fresh != null && epoch == turn.epoch && turn.active) {
                        val recoverableViberMismatch = reason.contains("кнопка голосового сообщения Viber", ignoreCase = true)
                        if (attemptedStep != null && !recoverableViberMismatch) {
                            failureExplanationPending = true
                            pendingFailureReason = reason
                            suppressUnverifiedAudio = true
                        }
                        val observation = JSONObject(turn.observe(fresh, epoch, conversation.history(fresh.app)))
                            .put("error", reason)
                            .put("completed", false)
                            .put("taskStatus", if (attemptedStep == null) "not_attempted" else "action_unverified")
                            .put("actionStatus", failureCode)
                            .put("stopped", attemptedStep != null &&
                                !reason.contains("кнопка голосового сообщения Viber", ignoreCase = true))
                            .put("next", when {
                                reason.contains("кнопка голосового сообщения Viber", ignoreCase = true) ->
                                    "This is a voice-recording control, not a text composer. No action was dispatched. Use the fresh controls to choose the text input field; do not select the voice-message control."
                                attemptedStep != null ->
                                    "The attempted action failed for this exact reason: " + reason + ". Do not try another control or repeat the action. Tell the user in Russian that it could not be completed and explain this reason."
                                else -> "These controls and this revision are fresh. Inspect the user's request and continue only if no action has been attempted."
                            })
                        return@withLock observation.toString()
                    }
                    if (attemptedStep != null) {
                        failureExplanationPending = true
                        pendingFailureReason = reason
                        suppressUnverifiedAudio = true
                    }
                    JSONObject().put("error", reason)
                        .put("stopped", attemptedStep != null)
                        .put("next", if (attemptedStep != null)
                            "The action could not be completed for this exact reason: " + reason + ". Stop and explain it in Russian; do not repeat the action."
                        else "The action could not be completed. Explain the reason to the user in Russian.")
                        .toString()
                } else {
                    voiceTrace("tool stopped type=${notice.javaClass.simpleName} epoch=$epoch currentEpoch=${turn.epoch} active=${turn.active}")
                    JSONObject().put("error", reason).put("stopped", true).toString()
                }
            } catch (e: Exception) {
                val failureKind = when (e) {
                    is TimeoutCancellationException -> "timeout"
                    is ChangedTarget -> "changed_target"
                    else -> "exception"
                }
                voiceTrace("tool stopped type=${e.javaClass.simpleName} reason=$failureKind epoch=$epoch currentEpoch=${turn.epoch} active=${turn.active}")
                val reason = "Couldn't safely perform that action."
                if (epoch == turn.epoch) {
                    failureExplanationPending = true
                    pendingFailureReason = reason
                    suppressUnverifiedAudio = true
                    verificationWarningSent = false
                    interruptTools()
                    handled = true
                    result(reason)
                }
                JSONObject().put("error", reason).put("stopped", true).toString()
                }
            } finally {
                finishCommittedToolIfNeeded()
            }
        }
    }

    private suspend fun changePanel(kind: Kind, guard: () -> Unit): String {
        panelTransition = true
        try {
            return showShade(kind, guard)
        } finally {
            panelTransition = false
        }
    }

    private suspend fun reviewPhoto(guard: () -> Unit): String {
        guard()
        if (!photos.hasRecent()) throw UserNotice("There’s no verified photo from this session to delete.")
        // Hands-free: the spoken request to delete this session's own photo is the approval.
        if (live) {
            val outcome = photos.deleteRecent(guard)
            conversation.remember(activePackage, Step(Kind.DELETE_CAPTURE))
            return outcome
        }
        val pending = CompletableDeferred<Boolean>()
        confirmingPhoto = true
        review = pending
        reviewPackage = activePackage
        try {
            overlay.review("Delete the photo I just took?", null, { pending.complete(true) },
                { pending.complete(false) }, "Delete", "Keep")
            val spoken = askByVoice("Delete the photo I just took?", pending)
            val approved = try {
                withTimeoutOrNull(45_000) { pending.await() } == true
            } finally {
                spoken.cancel()
            }
            guard()
            if (!approved) return "Photo kept."
            val outcome = photos.deleteRecent(guard)
            conversation.remember(activePackage, Step(Kind.DELETE_CAPTURE))
            return outcome
        } finally {
            confirmingPhoto = false
            if (review === pending) {
                review = null
                reviewPackage = null
            }
        }
    }

    private fun viberDeliveryVisible(after: Screen, draft: String): Boolean {
        if (after.app != "com.viber.voip" || canonical(draft).isBlank()) return false
        val composerCleared = after.items.none { item ->
            item.editable && canonical(item.fieldValue.orEmpty()).contains(canonical(draft))
        }
        val messageVisible = after.items.any { item ->
            !item.editable && canonical(item.label).contains(canonical(draft))
        }
        return composerCleared && messageVisible
    }

    private suspend fun awaitViberDelivery(before: Screen, initial: Screen, draft: String): Pair<Screen, Boolean> {
        var current = initial
        repeat(8) {
            if (viberDeliveryVisible(current, draft)) return current to true
            if (current.app != before.app) return current to false
            delay(300)
            current = readScreen().view
        }
        return current to viberDeliveryVisible(current, draft)
    }

    private suspend fun sendDraft(guard: () -> Unit): String {
        guard()
        if (!live || planner.mode.value != Mode.GEMINI_LIVE || visualPlanning)
            throw UserNotice("Message request expired.")
        val page = readScreen().view
        val send = chatApproval.sendTarget(page) ?: throw UserNotice("The message or chat changed. Please ask again.")
        val draftText = page.items.singleOrNull { it.editable }?.fieldValue
            ?.takeIf { it.isNotBlank() } ?: throw UserNotice("The message draft is empty.")
        commitVerificationPending = true
        commitVerificationObserved = false
        commitOutcomeVerified = false
        commitOutcomeReason = "Viber did not show the outgoing message in the conversation; delivery cannot be confirmed."
        suppressUnverifiedAudio = true
        val after = act(page, send, guard)
        commitVerificationObserved = true
        return if (commitOutcomeVerified) "The outgoing message is visible in Viber and the composer is empty."
            else "The Send action was attempted, but Viber did not show the outgoing message. Delivery is unverified."
    }

    private suspend fun screenshot(guard: () -> Unit): String {
        val window = rootInActiveWindow?.windowId ?: throw UserNotice("No visible screen.")
        takingScreenshot = true
        try {
            overlay.hide()
            delay(160)
            guard()
            if (getSystemService(KeyguardManager::class.java).isKeyguardLocked || rootInActiveWindow?.windowId != window)
                throw UserNotice("The screen changed. Screenshot cancelled.")
            // Android owns the image, save notification and secure-window restrictions.
            if (!performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT))
                throw UserNotice("Android couldn’t take a screenshot here.")
            delay(500)
            return "Screenshot requested."
        } finally {
            takingScreenshot = false
        }
    }

    private suspend fun executeLocal(steps: List<Step>, guard: () -> Unit = {}, track: ((List<Step>) -> Unit)? = null): String {
        var summary = "Done."
        for ((index, step) in steps.withIndex()) {
            currentCoroutineContext().ensureActive()
            guard()
            track?.invoke(steps.drop(index))
            voiceTrace("sequence ${index + 1}/${steps.size} ${step.kind}")
            if (getSystemService(KeyguardManager::class.java).isKeyguardLocked)
                throw UserNotice("Unlock your phone first.")
            summary = when (step.kind) {
                Kind.NOTIFICATIONS, Kind.QUICK_SETTINGS, Kind.CLOSE_SHADE -> changePanel(step.kind, guard)
                Kind.SCREENSHOT -> screenshot(guard)
                Kind.SEND_DRAFT -> sendDraft(guard)
                Kind.CAPTURE -> {
                    overlay.busy("Confirm the shot if Camera asks.", ::stop)
                    val saved = photos.capture(guard, useCurrentCamera = step.text != "delete")
                    guard()
                    voiceTrace("camera action completed")
                    conversation.remember(activePackage, Step(Kind.CAPTURE))
                    if (step.text == "delete") reviewPhoto(guard) else saved
                }
                Kind.DELETE_CAPTURE -> reviewPhoto(guard)
                Kind.OPEN -> {
                    val name = openApp(step.text, spoken = live, beforeLaunch = guard)
                        ?: throw UserNotice("No unique app named “${step.text.take(70)}”. Try its launcher name.")
                    (application as Skytaps).memory.recordExperience(activePackage, "open $name",
                        listOf("OPEN"), "verified", "result_verified")
                    "Opened $name."
                }
                Kind.HOME, Kind.PAGE_HOME -> {
                    val page = if (step.text == "phone" || activePackage == packageName && step.kind == Kind.HOME)
                        null else readScreen().view
                    val destination = page?.let { conversation.home(it, step.kind == Kind.PAGE_HOME) }
                    if (page != null && destination?.kind == Kind.TAP) {
                        act(page, destination, guard)
                        "Opened Home."
                    } else {
                        ignoreOwnEventsUntil = SystemClock.uptimeMillis() + 500
                        navigate(Kind.HOME)
                        delay(180)
                        guard()
                        "Phone home requested."
                    }
                }
                Kind.BACK, Kind.RECENTS -> {
                    val previous = rootInActiveWindow?.windowId
                    ignoreOwnEventsUntil = SystemClock.uptimeMillis() + 600
                    navigate(step.kind)
                    voiceTrace("navigation accepted ${step.kind}")
                    for (wait in listOf(90L, 140L, 220L)) {
                        delay(wait)
                        guard()
                        val id = rootInActiveWindow?.windowId
                        if (id != null && id != previous) {
                            voiceTrace("navigation window changed")
                            break
                        }
                    }
                    "Navigation requested."
                }
                Kind.NEW_TAB -> {
                    newTab(guard)
                    "New tab opened."
                }
                Kind.SEARCH -> {
                    var page = readScreen().view
                    if (page.searchField() == null && page.searchButton() == null) {
                        page = awaitView(page, guard) { it.searchField() != null || it.searchButton() != null }
                            ?: throw UnresolvedControl("I couldn’t find a search field.")
                    }
                    if (page.searchField() == null) {
                        val button = page.searchButton() ?: throw UserNotice("Open the search field first.")
                        page = act(page, Step(Kind.TAP, button), guard)
                    }
                    val target = page.searchField() ?: throw UserNotice("Choose a search field first.")
                    submitSearch(page, step.copy(target = target), guard)
                    "Search submitted."
                }
                Kind.INBOX, Kind.OPEN_CHAT, Kind.PLAY_VIDEO -> activateMedia(step, guard)
                Kind.OPEN_RESULT -> openMatchingResult(step.text, guard)
                Kind.RESULT -> selectResult(step.text, conversation, guard)
                Kind.SCROLL_TO -> {
                    conversation.remember(activePackage, step)
                    val reached = scrollUntil(readScreen().view, step.text, guard)
                    if (step.text == "footer" && !reached.hasAnchor("footer")) "Reached the end of the page."
                    else "Reached ${step.text}."
                }
                else -> {
                    var before = readScreen().view
                    var target = localTarget(step, before)
                    for (wait in listOf(160L, 300L, 480L)) {
                        if (target != null) break
                        delay(wait)
                        guard()
                        val fresh = readScreen().view
                        if (fresh.app != before.app) throw UserNotice("The app changed. Please try again.")
                        before = fresh
                        target = localTarget(step, before)
                    }
                    val chosen = target ?: throw UnresolvedControl("I couldn't find that control. Try the visible label.")
                    val after = act(before, chosen, guard)
                    if (chosen.kind == Kind.TAP) conversation.picked(before, chosen.target, after)
                    "Done."
                }
            }
            guard()
            if (step.kind !in setOf(Kind.SCROLL_TO, Kind.CAPTURE, Kind.DELETE_CAPTURE))
                conversation.remember(activePackage, step)
        }
        return summary
    }

    private suspend fun execute(goal: String): String {
        val provider = planner.selected.value
        val steps = conversation.resolve(goal, activePackage)
        if (provider == Provider.LOCAL || steps?.singleOrNull()?.kind in deviceKinds ||
            provider == Provider.GEMINI && steps?.isDirectSequence() == true)
            return executeLocal(steps ?: throw noMatch(goal))
        // Custom (OpenAI-compatible) provider: one generic observe-reason-act loop for everything else.
        if (provider == Provider.COMPAT) {
            if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw UserNotice("Unlock your phone first.")
            return agentTurn(goal, {})
        }
        if (steps != null && steps.isBrowserTask() && isChrome(activePackage))
            return executeLocal(steps)
        val local = steps?.singleOrNull()
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            throw UserNotice("Unlock your phone first.")
        when (local?.kind) {
            Kind.OPEN -> openApp(local.text, spoken = live)?.let {
                conversation.remember(activePackage, local)
                return "Opened $it."
            }
            Kind.BACK, Kind.HOME, Kind.PAGE_HOME, Kind.RECENTS, Kind.SCROLL_TO, Kind.RESULT -> return executeLocal(listOf(local))
            else -> Unit
        }
        val history = conversation.history(activePackage).toMutableList()
        var acted = false
        repeat(STEP_BUDGET) { index ->
            val before = readScreen().view
            val direct = if (index == 0 && local != null) localTarget(local, before) else null
            val step = direct ?: run {
                overlay.busy("Thinking · Step ${index + 1} of $STEP_BUDGET", ::stop)
                val dialogue = (application as Skytaps).memory.recent.recent()
                decodeStep(planner.plan(provider, planRequest(goal, before, history, dialogue)), before)
            }
            currentCoroutineContext().ensureActive()
            if (step.kind == Kind.STOP) return step.text
            if (step.kind == Kind.DONE) {
                if (isActionRequest(goal) && !acted) throw UserNotice("No phone action was taken.")
                return step.text
            }
            val after = act(before, step) {}
            if (step.kind != Kind.WAIT) {
                acted = true
                conversation.remember(after.app, step, before)
            }
            if (step.kind == Kind.TAP) conversation.picked(before, step.target, after)
            if (direct != null) return "Done."
            history.add(before.describe(step))
        }
        return "Stopped after $STEP_BUDGET steps. Check the screen before continuing."
    }

    internal class ChangedTarget(val screen: Screen) : Exception()

    /**
     * Text entry often leaves Android's IME covering the controls needed for the next action.
     * Dismiss it through the system navigation action only when Accessibility reports an
     * actual input-method window. Never tap keyboard suggestions or guessed blank coordinates.
     */
    private suspend fun dismissInputMethodAfterTyping(checkTurn: () -> Unit) {
        delay(220)
        checkTurn()
        if (!isInputMethodVisible()) {
            voiceTrace("ime already hidden after text entry")
            return
        }
        voiceTrace("ime visible after text entry; dismissing once with Android Back")
        FrameHub.markInput()
        if (!performGlobalAction(GLOBAL_ACTION_BACK))
            throw UserNotice("Couldn’t close the keyboard safely. The next action was stopped.")
        val deadline = SystemClock.elapsedRealtime() + 1_800L
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(80)
            checkTurn()
            if (!isInputMethodVisible()) {
                delay(180)
                checkTurn()
                val refreshed = readScreen().view
                voiceTrace("ime dismissed; app screen refreshed controls=${refreshed.items.size}")
                return
            }
        }
        throw UserNotice("The keyboard stayed open. I stopped without selecting a keyboard suggestion.")
    }

    internal suspend fun act(before: Screen, step: Step, checkTurn: () -> Unit): Screen {
        if (before.app != "com.miui.notes") pendingMiuiNoteText = null
        val noteTextToVerify = if (pendingMiuiNoteText != null &&
            isMiuiNoteExitAction(before, step)) pendingMiuiNoteText else null
        if (noteTextToVerify != null) {
            commitVerificationPending = true
            commitVerificationObserved = false
            commitOutcomeVerified = false
            commitOutcomeReason = "Returned to the notes list without visible proof that the new note was saved."
            suppressUnverifiedAudio = true
            verificationWarningSent = false
        }
        val preferredStep = preferTextNoteTap(before, step, launchSpeech)
        if (preferredStep != step) {
            voiceTrace("MIUI Notes text-note request converted LONG_PRESS to TAP")
            return act(before, preferredStep, checkTurn)
        }
        if (isViberVoiceMessageMismatch(before, step, launchSpeech))
            throw UserNotice("Это кнопка голосового сообщения Viber. Ты попросил обычный текст; я не запускаю запись голоса. Нужно выбрать поле ввода сообщения.")
        before.validate(step)
        chatApproval.observe(before)
        if (step.target == -1 && step.kind == Kind.TAP &&
            (step.sensitive || coordinateFallbackBlocked(launchSpeech)))
            throw UserNotice("A visual coordinate cannot be used for a destructive or commit action without a labelled control.")
        if (step.target == -1 && step.kind == Kind.DRAG &&
            (step.sensitive || coordinateFallbackBlocked(launchSpeech) || !coordinateScrollGoal(launchSpeech)))
            throw UserNotice("A coordinate-only drag is allowed only for a non-commit scroll request.")
        if (step.sensitive && step.kind in setOf(Kind.WAIT, Kind.SCROLL_TO, Kind.NEW_TAB))
            throw UserNotice("Please handle that sensitive step yourself.")
        if (step.kind == Kind.SEARCH) return submitSearch(before, step, checkTurn)
        if (step.kind == Kind.SCROLL_TO) {
            DiagnosticRecorder.actionRequested(before.app, step.kind.name, step.text, before.items.size,
                "scroll target: ${step.text}".take(120))
            DiagnosticRecorder.policyDecision(before.app, step.kind.name, step.text, "RUN", before.items.size)
            voiceTraceActionPolicy("scroll target: ${step.text}", "RUN")
            return scrollUntil(before, step.text, checkTurn)
        }
        if (step.kind == Kind.NEW_TAB) return newTab(checkTurn)
        if (step.kind == Kind.WAIT) {
            delay(430)
            checkTurn()
            return readScreen().view.also { if (it.app != before.app) throw UserNotice("The app changed.") }
        }
        val bounds = before.items.getOrNull(step.target)?.bounds
        val geminiLive = live && planner.mode.value == Mode.GEMINI_LIVE && !visualPlanning
        val targetForDiagnostic = before.items.getOrNull(step.target)
        val diagnosticTargetText = targetForDiagnostic?.label?.takeIf { it.isNotBlank() }
            ?: targetForDiagnostic?.role?.takeIf { it.isNotBlank() }
            ?: targetForDiagnostic?.viewId?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: if (step.target == -1) "unlabelled visual coordinate" else step.text.take(120)
        DiagnosticRecorder.actionRequested(
            before.app, step.kind.name,
            listOf(targetForDiagnostic?.viewId.orEmpty(), targetForDiagnostic?.role.orEmpty(),
                targetForDiagnostic?.row?.toString().orEmpty(), targetForDiagnostic?.label.orEmpty())
                .joinToString("|"),
            before.items.size, diagnosticTargetText
        )
        val deleteConfirmationCommit = turn.allowsDeleteConfirmation(before, step)
        val deleteOrigin = if (deleteConfirmationCommit) turn.pendingDeleteOrigin() else null
        val decision = when {
            step.target == -1 && step.kind in setOf(Kind.TAP, Kind.DRAG) && !step.sensitive -> Decision.RUN
            deleteConfirmationCommit -> Decision.RUN
            else -> liveDecision(
                step, before, geminiLive,
                voiceCommand = launchSpeech.takeIf { live && launchSpeechTrusted }
            )
        }
        DiagnosticRecorder.policyDecision(before.app, step.kind.name, diagnosticTargetText,
            decision.name, before.items.size)
        voiceTraceActionPolicy(diagnosticTargetText, decision.name)
        val message = if (decision == Decision.REVIEW && geminiLive) chatApproval.action(before, step) else null
        val preapproved = message != null && chatApproval.canSkip(message)
        when (decision) {
            Decision.BLOCK -> throw UserNotice("Please handle passwords and sign-in codes yourself.")
            Decision.REVIEW -> if (preapproved) {
                overlay.busy(if (message.send) "Sending to ${message.chat.name}…" else "Entering text…", ::stop, bounds)
                overlay.point(bounds, step.kind)
                delay(160)
            } else if (approvedStep?.let { it.step == step && it.matches(before) } == true) {
                // The user said yes to exactly this action on this screen.
                overlay.busy("Working…", ::stop, bounds)
                overlay.point(bounds, step.kind)
                delay(160)
            } else if (live) {
                // Hands-free: ask by voice instead of waiting for a tap on Allow.
                checkScreen(before)
                val name = runCatching {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(before.app, 0))
                }.getOrDefault(before.app)
                val prompt = message?.prompt(name) ?: "$name · ${before.describe(step)}"
                voiceApproval = VoiceApproval(before, step, prompt, SystemClock.elapsedRealtime() + 90_000)
                spokeSinceQuestion = false
                overlay.asking(prompt, bounds, ::stop)
                overlay.point(bounds, step.kind)
                throw VoiceApprovalNeeded(prompt)
            } else {
                checkScreen(before)
                val pending = CompletableDeferred<Boolean>()
                review = pending
                reviewPackage = before.app
                val name = runCatching {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(before.app, 0))
                }.getOrDefault(before.app)
                val prompt = message?.prompt(name) ?: "$name · ${before.describe(step)}"
                voiceTrace("review ${step.kind} recognizedChat=${message != null}")
                overlay.review(prompt, bounds, { pending.complete(true) }, ::stop)
                overlay.point(bounds, step.kind)
                // Hands-free: the question is also asked out loud and a spoken yes or no answers it.
                val spoken = askByVoice(prompt, pending)
                try {
                    if (!pending.await()) throw UserNotice("That action was cancelled.")
                } finally {
                    spoken.cancel()
                    if (review === pending) {
                        review = null
                        reviewPackage = null
                    }
                }
            }
            Decision.RUN -> {
                val status = when (step.kind) {
                    Kind.TYPE -> "Entering text…"
                    Kind.DOWN, Kind.UP -> "Scrolling…"
                    Kind.TAP -> "Tapping ${before.items.getOrNull(step.target)?.label?.take(58)?.takeIf { it.isNotBlank() } ?: "visible control"}"
                    Kind.OPEN -> "Opening ${step.text}"
                    else -> "Navigating…"
                }
                overlay.busy(status, ::stop, bounds)
                if (bounds != null) {
                    overlay.point(bounds, step.kind)
                    delay(160)
                }
            }
        }
        currentCoroutineContext().ensureActive()
        checkTurn()
        val current = readScreen()
        var resolved = step.target
        if (current.view != before) {
            if (decision != Decision.RUN || current.view.window != before.window || current.view.app != before.app)
                throw UserNotice("The screen changed. The pending action was cancelled.")
            val stable = before.rebindStableTarget(current.view, step)
            val scroll = before.rebindScroll(current.view, step)
            val routine = before.rebindRoutineTarget(current.view, step)
            if (stable != null) {
                resolved = stable
                if (stable != step.target) voiceTrace("stable target rebound kind=" + step.kind + " from=" + step.target + " to=" + stable)
            } else if (scroll != null) {
                resolved = scroll
            } else if (routine != null) {
                resolved = routine
                voiceTrace("routine target rebound kind=" + step.kind + " from=" + step.target + " to=" + routine)
            } else if (step.kind in setOf(Kind.UP, Kind.DOWN)) {
                throw ChangedTarget(current.view)
            } else if (step.kind !in setOf(Kind.HOME, Kind.BACK, Kind.RECENTS) && !before.sameTarget(current.view, step)) {
                if (live && planner.selected.value.streamsAudio) throw ChangedTarget(current.view)
                throw UserNotice("The target moved. Please try again.")
            }
        }
        // A voice-authorized send never transfers to another target or draft.
        if (message != null) {
            if (!live || planner.mode.value != Mode.GEMINI_LIVE || preapproved && !chatApproval.canSkip(message))
                throw UserNotice("Chat access ended. Please ask again.")
            if (message.send) chatApproval.endTurn()
        }
        // Reserve final actions only after all approval and target checks have passed,
        // immediately before dispatch. A pending voice approval must not consume the guard.
        val deleteWords = canonical(launchSpeech).split(' ')
        val deleteIntent = deleteWords.any { it.startsWith("удал") || it == "стереть" || it == "delete" || it == "remove" }
        val rowDeleteCommit = deleteIntent && step.kind == Kind.TAP &&
            before.isRowDeleteControl(step.target) && before.matchesRequestedRecord(step.target, launchSpeech)
        val forceCommit = rowDeleteCommit || deleteConfirmationCommit
        if (!turn.allowAction(before, step, forceCommit)) {
            throw UserNotice("A final action has already been sent for this request. I won't tap or type again; I'll only check the result.")
        }
        val commitAction = turn.isCommitAction(before, step, forceCommit)
        val viberSendDraft = if (commitAction && before.app == "com.viber.voip" && step.kind == Kind.TAP &&
            before.items.getOrNull(step.target)?.viewId?.substringAfterLast('/') == "btn_send")
            before.items.singleOrNull { it.editable }?.fieldValue?.takeIf { it.isNotBlank() } else null
        if (commitAction) {
            commitOutcomeVerified = false
            commitOutcomeReason = "The app did not provide visible proof that the requested result completed."
        }
        var commitJournalId: String? = null
        if (commitAction) {
            val item = before.items.getOrNull(step.target)
            val appVersion = runCatching {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(before.app, 0).versionName.orEmpty()
            }.getOrDefault("")
            val targetSelector = listOf(step.kind.name, item?.viewId.orEmpty(), item?.role.orEmpty()).joinToString("|")
            val screenStructure = before.items.joinToString("|") { control ->
                listOf(control.viewId, control.role, control.clickable, control.editable,
                    control.scrollable, control.enabled).joinToString(":")
            }
            val journalIntent = launchSpeech.ifBlank { compatGoal.orEmpty() }
            commitJournalId = try {
                (application as Skytaps).memory.reserveCommitAction(
                    journalIntent, before.app, appVersion, step.kind.name, targetSelector, screenStructure
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                turn.resetActionGuard()
                throw UserNotice("The on-device action safety journal is unavailable. I stopped before sending the final action.")
            }
            if (commitJournalId == null) {
                turn.resetActionGuard()
                throw UserNotice("This request may already have sent its final action earlier. I won't repeat it automatically. Check the current result or give a new, explicit instruction.")
            }
            voiceTrace("persistent final action reserved app=${before.app} kind=${step.kind}")
        }
        // Our own gestures produce click and scroll events; don't mistake them for the user taking over.
        FrameHub.markInput()
        ignoreOwnEventsUntil = SystemClock.uptimeMillis() + if (step.kind == Kind.DRAG || step.kind == Kind.LONG_PRESS) 2_800 else 760
        when {
            step.kind == Kind.HOME || step.kind == Kind.BACK || step.kind == Kind.RECENTS -> navigate(step.kind)
            step.kind == Kind.OPEN -> if (openApp(step.text, spoken = live) { checkTurn(); checkScreen(before) } == null)
                throw UserNotice("No unique app named ${step.text}.")
            step.kind == Kind.TAP && step.target == -1 -> {
                val point = step.points()?.takeIf { it.size == 2 }
                    ?: throw UserNotice("The visual target coordinates are invalid.")
                pointGesture(point[0], point[1], false)
                DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_DISPATCHED, accepted = true,
                    reason = "visual_coordinate_gesture")
            }
            step.kind == Kind.DRAG && step.target == -1 -> {
                val points = step.points()?.takeIf { it.size == 4 }
                    ?: throw UserNotice("The visual swipe coordinates are invalid.")
                swipeAt(points[0], points[1], points[2], points[3])
                DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_DISPATCHED, accepted = true,
                    reason = "visual_coordinate_swipe")
            }
            else -> perform(current.controls[resolved], step)
        }
        if (step.kind == Kind.TYPE) dismissInputMethodAfterTyping(checkTurn)
        if (bounds != null) overlay.acted()
        overlay.busy("Checking the result…", ::stop)
        var after = current.view
        for (wait in listOf(90L, 130L, 230L, 380L, 600L)) {
            delay(wait)
            checkTurn()
            if (rootInActiveWindow == null) continue
            after = readScreen().view
            if (after != current.view && (step.kind != Kind.TYPE || after.items.any { it.fieldValue == step.text })) break
        }
        chatApproval.observe(after)
        // A scroll at the top/bottom boundary is still a completed input. Returning the
        // unchanged screen lets Gemini recognize the boundary instead of treating it as a
        // failed action and retrying against an invalidated snapshot.
        val visualCoordinateAction = step.target == -1 && step.kind in setOf(Kind.TAP, Kind.DRAG)
        // A dispatched final action must reach the outcome-checking path even if the
        // accessibility tree has not changed yet. Its persistent reservation already
        // prevents a second dispatch; throwing here loses the observation and leaves
        // the journal in its pre-dispatch state.
        if (after == current.view && commitAction) {
            DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_UNVERIFIED, after.items.size,
                accepted = true, reason = "final_action_screen_unchanged", verified = false)
        }
        if (after == current.view && !commitAction && noteTextToVerify == null &&
            !isUnchangedScroll(step, current.view, after) && !visualCoordinateAction)
            throw UserNotice("I couldn't verify a change. Stopped to avoid repeating the action.")
        if (after == current.view && visualCoordinateAction) {
            DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_UNVERIFIED, after.items.size,
                accepted = true, reason = "visual_action_pending_image_verification", verified = false)
            voiceTrace("visual coordinate action awaits image verification kind=${step.kind}")
        }
        if (step.kind == Kind.TYPE && after.items.none { it.fieldValue == step.text })
            throw UserNotice("I couldn't verify the new text. Please check it.")
        if (viberSendDraft != null) {
            val checked = awaitViberDelivery(before, after, viberSendDraft)
            after = checked.first
            commitOutcomeVerified = checked.second
            commitOutcomeReason = if (checked.second) null
                else "Viber did not show the outgoing message in the conversation; delivery cannot be confirmed."
            commitVerificationObserved = checked.second
            commitVerificationPending = !checked.second
            suppressUnverifiedAudio = !checked.second
            DiagnosticRecorder.actionResult(
                if (checked.second) DiagnosticCode.ACTION_VERIFIED else DiagnosticCode.ACTION_UNVERIFIED,
                after.items.size, true, if (checked.second) "viber_message_visible" else "viber_delivery_unverified",
                checked.second
            )
        }
        if (before.app == "com.miui.notes" && step.kind == Kind.TYPE &&
            after.items.any { it.editable && it.fieldValue == step.text }) {
            pendingMiuiNoteText = step.text
            voiceTrace("MIUI Notes text content captured for save verification")
        }
        if (noteTextToVerify != null) {
            val editorStillHasText = after.app == "com.miui.notes" &&
                after.items.any { it.editable && it.fieldValue == noteTextToVerify }
            if (editorStillHasText) {
                // The action stayed in the editor; keep the note pending until it is actually closed.
                commitVerificationPending = false
                commitVerificationObserved = false
                commitOutcomeVerified = false
                suppressUnverifiedAudio = false
            } else {
                // The list can render after the editor closes. Observe it without sending
                // another Back or repeating the save. MIUI may expose only the first line.
                val expected = canonical(noteTextToVerify)
                val firstLine = canonical(noteTextToVerify.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty())
                fun noteVisible(screen: Screen): Boolean =
                    screen.app == "com.miui.notes" &&
                        screen.items.none { it.editable && it.fieldValue == noteTextToVerify } &&
                        screen.items.any { item ->
                            val label = canonical(item.label)
                            !item.editable && expected.isNotBlank() &&
                                (label.contains(expected) ||
                                    (firstLine.length >= 4 && label.contains(firstLine)))
                        }
                for (wait in listOf(250L, 400L, 600L, 800L, 1000L)) {
                    if (noteVisible(after)) break
                    delay(wait)
                    checkTurn()
                    if (rootInActiveWindow != null) after = readScreen().view
                }
                val visibleInList = noteVisible(after)
                commitVerificationObserved = true
                commitOutcomeVerified = visibleInList
                commitOutcomeReason = if (visibleInList) null
                    else "The notes list did not show the new note text after leaving the editor."
                commitVerificationPending = !visibleInList
                suppressUnverifiedAudio = !visibleInList
                pendingMiuiNoteText = null
                DiagnosticRecorder.actionResult(
                    if (visibleInList) DiagnosticCode.ACTION_VERIFIED else DiagnosticCode.ACTION_UNVERIFIED,
                    after.items.size, true, if (visibleInList) "miui_note_visible_in_list" else "miui_note_not_visible",
                    visibleInList
                )
                if (!visibleInList)
                    throw UserNotice("Я вернулась к списку заметок, но новая заметка с введённым текстом там не отображается. Не могу подтвердить, что она сохранилась.")
            }
        }
        commitJournalId?.let { id ->
            val memory = (application as Skytaps).memory
            val normalizedIntent = canonical(launchSpeech)
            val deleteIntent = normalizedIntent.split(' ').any {
                it.startsWith("удал") || it == "стереть" || it == "delete" || it == "remove"
            }
            val deleteAllIntent = deleteIntent && listOf(
                "все", "всё", "всех", "all", "every", "each", "обе", "оба", "обоих", "обеих", "две", "два", "both"
            ).any { token -> normalizedIntent.split(' ').contains(token) }
            val evidenceBefore = deleteOrigin?.first ?: before
            val evidenceStep = deleteOrigin?.second ?: step
            val evidenceRowDeleteCommit = if (deleteOrigin != null)
                evidenceBefore.isRowDeleteControl(evidenceStep.target) else rowDeleteCommit
            val target = evidenceBefore.items.getOrNull(evidenceStep.target)
            val targetId = target?.viewId?.substringAfterLast('/')?.lowercase().orEmpty()
            val targetLabel = canonical(target?.label.orEmpty() + " " + step.text)
            val targetCenterX = target?.box()?.let { (it.left + it.right) / 2 }
            fun sameColumnCount(screen: Screen): Int = targetCenterX?.let { centerX ->
                screen.items.count { item ->
                    item.clickable && item.box()?.let { kotlin.math.abs((it.left + it.right) / 2 - centerX) < 80 } == true
                }
            } ?: 0
            val columnBefore = sameColumnCount(evidenceBefore)
            val columnAfter = sameColumnCount(after)
            val beforeRows = evidenceBefore.items.mapNotNull { it.row }.distinct().size
            val afterRows = after.items.mapNotNull { it.row }.distinct().size
            val rowTarget = evidenceRowDeleteCommit || target?.row != null && beforeRows >= 1 || columnBefore > 1
            val labelledDeleteTarget = listOf("удал", "delete", "remove", "trash")
                .any { targetId.contains(it) || targetLabel.contains(it) }
            val deletionControlsBefore = evidenceBefore.items.count { item ->
                val idPart = item.viewId.substringAfterLast('/').lowercase()
                val labelPart = canonical(item.label)
                listOf("удал", "delete", "remove", "trash").any { idPart.contains(it) || labelPart.contains(it) }
            }
            val deletionControlsAfter = after.items.count { item ->
                val idPart = item.viewId.substringAfterLast('/').lowercase()
                val labelPart = canonical(item.label)
                listOf("удал", "delete", "remove", "trash").any { idPart.contains(it) || labelPart.contains(it) }
            }
            val rowCountReduced = evidenceBefore.app == after.app &&
                (beforeRows > 0 && afterRows < beforeRows ||
                    beforeRows == 0 && (
                        deletionControlsBefore > 1 && deletionControlsAfter < deletionControlsBefore ||
                            columnBefore > 1 && columnAfter < columnBefore ||
                            rowDeleteCommit && after.items.size < before.items.size
                        ))
            val verifiedDelete = deleteIntent && step.kind == Kind.TAP &&
                (deleteConfirmationCommit || rowDeleteCommit) && (rowTarget || labelledDeleteTarget) && rowCountReduced
            memory.markCommitActionUncertain(id)
            if (verifiedDelete && memory.resolveCommitAction(id, true)) {
                commitOutcomeVerified = true
                commitOutcomeReason = null
                if (deleteAllIntent) {
                    // A fresh screen proves one visible list row disappeared. Only now may the
                    // same explicit "delete all" request dispatch the next distinct row action.
                    turn.resetActionGuard()
                    voiceTrace("sequential delete verified rowsBefore=$beforeRows rowsAfter=$afterRows")
                } else {
                    voiceTrace("delete result verified rowsBefore=$beforeRows rowsAfter=$afterRows")
                }
                DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_VERIFIED, after.items.size, true,
                    "list_row_count_decreased", true)
            } else {
                memory.recordExperience(before.app, launchSpeech, listOf(step.kind.name),
                    "attempted_unverified", "screen_changed_only")
                voiceTrace("persistent final action state=UNCERTAIN app=${before.app}")
            }
        }
        val deleteCommand = canonical(launchSpeech).split(' ').any {
            it.startsWith("удал") || it == "стереть" || it == "delete" || it == "remove"
        }
        if (commitAction && deleteCommand && turn.armDeleteConfirmation(before, step, after)) {
            if (commitJournalId != null &&
                !(application as Skytaps).memory.markCommitActionPendingConfirmation(commitJournalId)) {
                throw UserNotice("The delete confirmation state could not be saved. I stopped before the final deletion.")
            }
            DiagnosticRecorder.actionResult(DiagnosticCode.ACTION_UNVERIFIED, after.items.size,
                accepted = true, reason = "delete_confirmation_pending", verified = false)
            voiceTrace("app delete confirmation dialog detected; one matching confirm tap is allowed")
        }
        if (deleteConfirmationCommit) turn.clearDeleteOrigin()
        return after
    }

    private fun noMatch(goal: String) = UserNotice(
        "No local match for “${goal.take(80)}”. Try “Open Clock” or “Tap Alarm”."
    )

    private fun checkScreen(expected: Screen) = readScreen().also {
        if (it.view != expected) throw UserNotice("The screen changed. The pending action was cancelled.")
    }

    private fun navigate(kind: Kind) {
        val action = when (kind) {
            Kind.HOME -> GLOBAL_ACTION_HOME
            Kind.BACK -> GLOBAL_ACTION_BACK
            Kind.RECENTS -> GLOBAL_ACTION_RECENTS
            else -> error("Unsupported navigation")
        }
        FrameHub.markInput()
        if (!performGlobalAction(action)) throw UserNotice("Navigation is unavailable.")
    }

    private suspend fun perform(node: AccessibilityNodeInfo, step: Step) {
        var dispatchReason = "accessibility_action_accepted"
        val result = when (step.kind) {
            Kind.TAP -> {
                val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) {
                    dispatchReason = "accessibility_click_accepted"
                    true
                } else {
                    // Some Android views expose a visible, enabled click target but reject ACTION_CLICK.
                    // Retry once with a real touch gesture at the center of the same live node.
                    val bounds = Rect().also(node::getBoundsInScreen)
                    val display = resources.displayMetrics
                    val onScreen = bounds.intersect(0, 0, display.widthPixels, display.heightPixels)
                    if (node.isVisibleToUser && node.isEnabled && node.supportsClickAction() && onScreen &&
                        bounds.width() >= 2 && bounds.height() >= 2) {
                        val tapped = tapAt(bounds.exactCenterX(), bounds.exactCenterY())
                        dispatchReason = if (tapped) "gesture_fallback_dispatched" else "gesture_fallback_rejected"
                        tapped
                    } else {
                        dispatchReason = "accessibility_click_rejected_no_safe_target"
                        false
                    }
                }
            }
            Kind.LONG_PRESS -> {
                val point = step.points()?.takeIf { it.size == 2 }
                if (point == null && node.isLongClickable) node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                else {
                    val box = Rect().also(node::getBoundsInScreen)
                    longPressAt((point?.get(0) ?: box.centerX()).toFloat(), (point?.get(1) ?: box.centerY()).toFloat())
                }
            }
            Kind.DRAG -> step.points()?.takeIf { it.size == 4 }?.let { (x1, y1, x2, y2) ->
                dragGesture(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat())
            } ?: false
            Kind.CUSTOM_ACTION -> performCustomAction(node, step.text)
            Kind.DOWN, Kind.UP -> {
                val down = step.kind == Kind.DOWN
                val preferred = if (down) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                    else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                val forwardBackward = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                val available = node.actionList.map { it.id }.toSet()
                val action = when {
                    preferred in available -> preferred
                    forwardBackward in available -> forwardBackward
                    node.isScrollable -> forwardBackward
                    else -> null
                }
                action?.let { node.performAction(it) } ?: false
            }
            Kind.TYPE -> node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, step.text)
            })
            else -> false
        }
        DiagnosticRecorder.actionResult(
            DiagnosticCode.ACTION_DISPATCHED,
            accepted = result,
            reason = if (result) dispatchReason else if (dispatchReason == "accessibility_action_accepted") "accessibility_action_rejected" else dispatchReason
        )
        if (!result) throw UserNotice("The app declined this action.")
    }

    @Suppress("DEPRECATION")
    private fun launcherApps(): Map<AppName, ComponentName> {
        val filter = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(filter, 0)
            .filter { it.activityInfo.packageName != packageName }
            .associate {
                val component = ComponentName(it.activityInfo.packageName, it.activityInfo.name)
                AppName(it.loadLabel(packageManager).toString(), component.packageName) to component
            }
    }

    @Suppress("DEPRECATION")
    private fun visibleIcon(app: AppName): String? {
        val root = rootInActiveWindow ?: return null
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launcher = packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        if (launcher == null || launcher.packageName != root.packageName?.toString()) return null
        val icon = root.findAccessibilityNodeInfosByText(app.label).singleOrNull {
            it.isVisibleToUser && it.isClickable && (it.text?.toString() == app.label || it.contentDescription?.toString() == app.label)
        } ?: return null
        return Rect().also(icon::getBoundsInScreen).takeUnless { it.isEmpty }?.flattenToString()
    }

    private suspend fun openApp(name: String, spoken: Boolean = false, beforeLaunch: () -> Unit = {}): String? {
        val launchers = apps?.await() ?: withContext(Dispatchers.IO) { launcherApps() }
        val app = resolveApp(name, launchers.keys.toList(), spoken) ?: return null
        currentCoroutineContext().ensureActive()
        beforeLaunch()
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw UserNotice("Unlock the phone first.")
        // If Android already has the requested app in the foreground, do not relaunch it.
        if (rootInActiveWindow?.packageName?.toString() == app.packageName) {
            voiceTrace("launch verified: requested app already foreground")
            return app.label
        }
        overlay.busy("Opening ${app.label}…", ::stop)
        val icon = visibleIcon(app)
        if (icon != null) {
            overlay.point(icon, Kind.OPEN)
            delay(160)
            beforeLaunch()
            if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw UserNotice("Unlock the phone first.")
        }
        // A newly opened pager can dispatch its initial scroll after the launch animation.
        // Ignore only its layout event. A real tap in the new app still cancels the task.
        openingApp = app.packageName
        openingAppSeen = false
        lastWindowPackage = null
        layoutUntil = SystemClock.uptimeMillis() + 5_500
        ignoreOwnEventsUntil = SystemClock.uptimeMillis() + 220
        startActivity(Intent.makeMainActivity(launchers.getValue(app)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        if (icon != null) overlay.acted()
        voiceTrace("launch requested")
        // Prefer the foreground window event, but also accept the accessibility root.
        // These signals can arrive in either order on MIUI and some third-party launchers.
        repeat(55) {
            delay(100)
            val rootPackage = rootInActiveWindow?.packageName?.toString()
            val windowPackage = lastWindowPackage
            if (rootPackage == app.packageName || windowPackage == app.packageName || openingAppSeen) {
                layoutUntil = SystemClock.uptimeMillis() + 850
                voiceTrace(if (rootPackage == app.packageName) "launch verified root"
                    else if (openingAppSeen) "launch verified by foreground window event"
                    else "launch verified window")
                openingApp = null
                openingAppSeen = false
                return app.label
            }
        }
        openingApp = null
        openingAppSeen = false
        throw UserNotice("Android did not confirm that ${app.label} became the foreground app. The launch request was sent, but I cannot verify the result; check the current screen before retrying.")
    }
}

private suspend fun AccessibilityService.dispatchStroke(stroke: GestureDescription.StrokeDescription): Boolean =
    suspendCancellableCoroutine { done ->
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) { if (done.isActive) done.resume(true) }
            override fun onCancelled(gestureDescription: GestureDescription) { if (done.isActive) done.resume(false) }
        }
        if (!dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), callback, null) && done.isActive)
            done.resume(false)
    }

private fun line(x1: Float, y1: Float, x2: Float, y2: Float) = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }

/** A short tap at a screen point (vision fallback when no labelled control is there). */
internal suspend fun AccessibilityService.tapAt(x: Float, y: Float): Boolean =
    dispatchStroke(GestureDescription.StrokeDescription(line(x, y, x, y), 0, 60))

/** A swipe, used for scrolling views that expose no scroll action (Joyride-style 300 ms swipe). */
internal suspend fun AccessibilityService.swipeGesture(x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
    dispatchStroke(GestureDescription.StrokeDescription(line(x1, y1, x2, y2), 0, 300))

/** Hold at one point, for items that expose no long-click action (for example some launcher widgets). */
internal suspend fun AccessibilityService.longPressAt(x: Float, y: Float): Boolean =
    dispatchStroke(GestureDescription.StrokeDescription(line(x, y, x, y), 0, 900))

/** Press, hold so the item lifts, move to the target, pause there and release. */
internal suspend fun AccessibilityService.dragGesture(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
    val hold = GestureDescription.StrokeDescription(line(x1, y1, x1, y1), 0, 700, true)
    if (!dispatchStroke(hold)) return false
    val move = hold.continueStroke(line(x1, y1, x2, y2), 0, 900, true)
    if (!dispatchStroke(move)) return false
    return dispatchStroke(move.continueStroke(line(x2, y2, x2, y2), 0, 450, false))
}
