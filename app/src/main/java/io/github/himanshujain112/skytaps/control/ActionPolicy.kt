package io.github.himanshujain112.skytaps.control

import java.text.Normalizer

internal enum class Decision { RUN, REVIEW, BLOCK }

private val punctuation = Regex("[^\\p{L}\\p{N}]+")
private val camelCase = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

private fun words(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase().replace(punctuation, " ").trim()

// Ignore the package prefix in resource IDs. A payment app can also have a search box.
private fun Item.evidence(): String {
    val id = viewId.substringAfterLast('/').replace(camelCase, " ")
    return words("$label $id $state")
}

private fun terms(vararg patterns: String) =
    Regex("(?<![\\p{L}\\p{N}])(?:${patterns.joinToString("|")})(?![\\p{L}\\p{N}])")

private val blocked = terms(
    "pass ?(?:word|code|key|phrase)s?", "m?pin", "otp", "one time (?:password|code|pin)",
    "(?:verification|security|recovery|backup|authentication|login|sms) code", "cvv", "cvc",
    "2fa", "two factor", "authenticator", "credentials?", "(?:secret|api) key", "seed phrase",
    "log ?in", "sign ?in", "biometric", "fingerprint", "unlock"
)
// Permission and install prompts are no longer touch-only: they are asked and answered by voice.
private val permissionTerms = terms("permissions?", "allow", "deny", "grant", "while using the app", "only this time")
private val protectedApp = terms("permissioncontroller", "permission controller", "packageinstaller")
// Only truly serious actions ask first (by voice in live sessions): money, messages to other people,
// account or security changes and factory resets. Ordinary device actions such as deleting a widget,
// removing an icon, clearing a list or dismissing a card run without asking.
private val consequential = terms(
    // Sending or publishing to other people.
    "send", "resend", "post", "repost", "publish", "share", "forward", "reply all", "upload", "invite",
    // Money.
    "pay", "make payment", "purchase", "buy", "check ?out", "place order", "order now", "subscribe",
    "transfer", "withdraw", "deposit", "refund", "book now", "top up", "recharge", "donate", "authori[sz]e",
    "unsubscribe", "cancel (?:order|subscription)",
    // Accounts, security and device resets.
    "(?:factory|hard) reset", "reset (?:all|device|phone)", "erase all (?:data|content)", "wipe (?:data|device|phone)",
    "sign ?(?:out|up)", "log ?out", "(?:create|add|change|close|delete|deactivate|disable|remove) account",
    "change (?:email|phone|address|password)"
)
private val sensitiveField = terms(
    "amount", "recipient", "payee", "beneficiary", "account (?:number|no)", "iban", "upi",
    "card (?:number|holder|expiry)", "credit card", "debit card", "routing number",
    "e ?mail", "phone", "mobile number", "address", "date of birth", "ssn", "tax id", "user ?name"
)
private val riskyContext = terms(
    "payments?", "transaction", "billing", "bank", "banking", "wallet", "paypal", "phonepe", "paytm",
    "subscription", "edit profile", "account settings", "privacy", "private account", "public profile",
    "location sharing", "factory reset"
)
private val ambiguous = setOf(
    "", "button", "yes", "ok", "okay", "continue", "proceed", "next", "done", "save", "apply",
    "accept", "agree", "i agree", "finish", "update", "enable", "disable", "confirm", "verify", "submit"
)
private val search = terms("search", "query", "find")
private val routineControls = setOf(
    "play", "play video", "pause", "pause video", "search", "back", "home",
    "previous", "new tab", "chats", "inbox", "messages", "close", "close app", "close application",
    "cancel", "dismiss", "expand", "next video", "full screen",
    "закрыть", "закрой", "закрыть приложение", "закрой приложение", "закрыть окно", "закрой окно",
    "закрыть страницу", "закрой страницу", "закрыть вкладку", "закрой вкладку",
    "закрыть диалог", "закрой диалог", "закрыть панель", "закрой панель", "закрыть меню", "закрой меню",
    "выйти", "выйди", "отмена", "отменить", "отмени", "свернуть", "сверни", "назад", "домой"
)

internal fun isRoutineControl(item: Item): Boolean {
    val label = words(item.label)
    val id = words(item.viewId.substringAfterLast('/').replace(camelCase, " "))
    return label in routineControls || id in routineControls ||
        id in setOf("close button", "close btn", "close icon", "cancel button", "cancel btn", "dismiss button")
}

private fun hasDestructiveWord(value: String): Boolean =
    words(value).split(' ').any { token ->
        token.startsWith("удал") || token.startsWith("очист") || token.startsWith("стер") ||
            token.startsWith("сотр") || token in setOf("delete", "remove", "clear", "erase", "trash")
    }

private fun Item.destructiveControlText(): String =
    words("$label ${viewId.substringAfterLast('/').replace(camelCase, " ")} ${actions.joinToString(" ")}")

/**
 * A direct voice command may authorize one matching delete/clear control in the active Gemini
 * session. It never overrides credential, permission, account, payment, or security safeguards.
 */
private fun explicitlyAuthorizesDestructiveAction(step: Step, screen: Screen, command: String): Boolean {
    if (step.kind !in setOf(Kind.TAP, Kind.CUSTOM_ACTION) || command.isBlank()) return false
    if (!hasDestructiveWord(command)) return false

    val item = screen.items.getOrNull(step.target) ?: return false
    val targetAction = words(item.destructiveControlText() + " " + step.text)
    if (!hasDestructiveWord(targetAction)) return false

    // Explicit voice intent may lift only the model's generic REVIEW flag.
    // Keep every independent hard safety gate here, without reapplying that model flag.
    val context = screen.items.asSequence()
        .filter { !it.clickable || it.editable }
        .joinToString(" | ") { it.evidence() }
    if (blocked.containsMatchIn(targetAction) || blocked.containsMatchIn(context) ||
        permissionTerms.containsMatchIn(targetAction) || permissionTerms.containsMatchIn(context) ||
        sensitiveField.containsMatchIn(targetAction) || sensitiveField.containsMatchIn(context) ||
        riskyContext.containsMatchIn(words(screen.app) + " | " + targetAction + " | " + context) ||
        consequential.containsMatchIn(targetAction + " | " + context)) return false

    // A row delete may have no Android collection row ID (common in WebView lists).
    // Use the controller's geometric row matcher before falling back to a unique non-row control.
    if (screen.isRowDeleteControl(step.target)) {
        if (screen.matchesRequestedRecord(step.target, command)) return true
        val visibleDeleteControls = screen.items.indices.count { screen.isRowDeleteControl(it) }
        if (item.row != null || visibleDeleteControls > 1) return false
    }

    // A non-row delete/clear action is eligible only when there is one unambiguous matching
    // destructive control on the current screen.
    val candidates = screen.items.indices.filter { index ->
        hasDestructiveWord(screen.items[index].destructiveControlText())
    }
    return candidates.size == 1 && candidates.single() == step.target
}

// Navigation is not a side effect. A direct request to open a channel/chat may
// authorize its matching row, but never a send, delete, permission or account control.
private fun explicitlyAuthorizesNavigation(step: Step, screen: Screen, command: String): Boolean {
    if (step.kind != Kind.TAP) return false
    val spoken = words(command)
    if (protectedApp.containsMatchIn(words(screen.app))) return false
    val navigation = terms("открой", "открыть", "перейди", "перейти", "open", "go to")
    if (!navigation.containsMatchIn(spoken)) return false
    val item = screen.items.getOrNull(step.target) ?: return false
    if (item.editable) return false
    val label = words(item.label)
    val requestedTokens = spoken.split(' ').filter { token ->
        token.length >= 3 && token !in setOf(
            "открой", "открыть", "перейди", "перейти", "канал", "каналы", "чат", "чаты",
            "верхняя", "верхний", "строка", "первый", "первая", "первую", "сверху",
            "top", "first", "row", "channel", "chat", "unread", "непрочитанных",
            "непрочитанный", "сообщения", "сообщений", "два", "две", "один", "одна"
        ) && !token.all(Char::isDigit)
    }
    if (requestedTokens.isEmpty()) return false
    val row = item.row
    val rowLabel = if (label.isNotBlank()) label else {
        if (row == null) return false
        words(screen.items.filter { it.row == row }.joinToString(" ") { it.label })
    }
    val directMatch = if (label.isNotBlank()) label.length >= 3 && spoken.contains(label)
        else requestedTokens.all { it in rowLabel.split(' ') }
    if (!directMatch) return false
    val target = item.evidence() + if (row != null) " " + rowLabel else ""
    val context = screen.items.asSequence().filter { !it.clickable || it.editable }
        .joinToString(" | ") { it.evidence() }
    if (hasDestructiveWord(target) || blocked.containsMatchIn(target + " | " + context) ||
        permissionTerms.containsMatchIn(target + " | " + context) ||
        consequential.containsMatchIn(target + " | " + context) ||
        riskyContext.containsMatchIn(words(screen.app) + " | " + target + " | " + context) ||
        sensitiveField.containsMatchIn(target)) return false
    if (label.isNotBlank())
        return screen.items.count { words(it.label) == label && it.clickable } == 1
    val matchingRows = screen.items.mapNotNull { it.row }.distinct().filter { candidateRow ->
        val candidateText = words(screen.items.filter { it.row == candidateRow }.joinToString(" ") { it.label })
        requestedTokens.all { it in candidateText.split(' ') }
    }
    if (matchingRows.size == 1) return matchingRows.single() == row
    val topRequested = terms("верхняя", "верхний", "верхнюю", "сверху", "первый", "первая", "первую", "top", "first").containsMatchIn(spoken)
    return topRequested && matchingRows.isNotEmpty() && row == matchingRows.minOrNull()
}

// Sending a message is permitted only after an explicit voice instruction to send.
// This does not authorize payment, account, permission or credential controls.
private fun explicitlyAuthorizesMessageSend(step: Step, screen: Screen, command: String): Boolean {
    if (step.kind != Kind.TAP) return false
    val spoken = words(command)
    if (terms("не отправляй", "не отправить", "не отправь", "не надо отправлять",
        "don't send", "do not send", "cancel sending", "отмени отправку").containsMatchIn(spoken)) return false
    if (terms("открой", "открыть", "перейди", "перейти", "open", "go to").containsMatchIn(spoken)) return false
    if (!terms("отправь", "отправить", "отправляй", "send").containsMatchIn(spoken)) return false
    val item = screen.items.getOrNull(step.target) ?: return false
    val target = item.evidence()
    if (!terms("send", "отправить", "отправь", "отправка").containsMatchIn(target)) return false
    val context = screen.items.asSequence().filter { !it.clickable || it.editable }
        .joinToString(" | ") { it.evidence() }
    val nonMessageConsequential = terms(
        "money", "payment", "payments", "transfer", "withdraw", "deposit", "purchase",
        "buy", "checkout", "order", "subscribe", "donate", "top up", "recharge",
        "account", "profile", "security", "permission", "password"
    )
    if (blocked.containsMatchIn(target + " | " + context) ||
        permissionTerms.containsMatchIn(target + " | " + context) ||
        riskyContext.containsMatchIn(words(screen.app) + " | " + target + " | " + context) ||
        nonMessageConsequential.containsMatchIn(target) ||
        hasDestructiveWord(target) || sensitiveField.containsMatchIn(target)) return false
    return screen.items.count { it.clickable && terms("send", "отправить", "отправь", "отправка").containsMatchIn(it.evidence()) } == 1
}

/** A live model sometimes flags every tap in a sequence. Only relax that flag on explicit, matched user intent. */
internal fun liveDecision(
    step: Step,
    screen: Screen,
    geminiLive: Boolean,
    voiceCommand: String? = null
): Decision {
    val normal = decide(step, screen)
    if (!geminiLive || normal != Decision.REVIEW) return normal

    if (!voiceCommand.isNullOrBlank()) {
        // An explicit "send it" is the user's confirmation for the consequential send control.
        // Evaluate it before the generic consequential-action rule, which intentionally marks
        // every Send button REVIEW even when the user has just authorized this exact message.
        if (explicitlyAuthorizesMessageSend(step, screen, voiceCommand)) return Decision.RUN

        // Other intent-based relaxations may only lift the model's generic sensitivity flag;
        // all independent safety decisions remain in force.
        val independent = decide(step, screen, modelSensitive = false)
        if (independent != Decision.BLOCK && explicitlyAuthorizesNavigation(step, screen, voiceCommand))
            return Decision.RUN
        if (independent == Decision.RUN &&
            explicitlyAuthorizesDestructiveAction(step, screen, voiceCommand)) return Decision.RUN
    }

    // Keep the established hands-free exception for safe routine controls even when the
    // live model did not attach a voiceCommand to the individual tap.
    if (!step.sensitive || decide(step, screen, modelSensitive = false) != Decision.RUN) return normal
    return when (step.kind) {
        Kind.HOME, Kind.BACK, Kind.RECENTS, Kind.DOWN, Kind.UP -> Decision.RUN
        Kind.TYPE, Kind.TAP -> {
            val target = screen.items.getOrNull(step.target) ?: return Decision.BLOCK
            val context = screen.items.asSequence()
                .filter { !it.clickable || it.editable }
                .joinToString(" | ") { it.evidence() }
            val routineIsSafe = isRoutineControl(target) &&
                target.state !in setOf("checked", "unchecked") &&
                !blocked.containsMatchIn(context) &&
                !permissionTerms.containsMatchIn(context) &&
                !riskyContext.containsMatchIn(words(screen.app) + " | " + target.evidence() + " | " + context) &&
                !consequential.containsMatchIn(target.evidence() + " | " + context)
            if (isSearchField(target) || step.kind == Kind.TAP && routineIsSafe)
                Decision.RUN else normal
        }
        else -> normal
    }
}

internal fun decide(step: Step, screen: Screen, modelSensitive: Boolean = step.sensitive): Decision {
    val ordinary = if (modelSensitive) Decision.REVIEW else Decision.RUN
    if (step.kind !in setOf(Kind.TAP, Kind.TYPE, Kind.LONG_PRESS, Kind.DRAG, Kind.CUSTOM_ACTION)) return ordinary
    val item = screen.items.getOrNull(step.target) ?: return Decision.BLOCK
    val target = item.evidence()
    val app = words(screen.app)
    if (blocked.containsMatchIn(target)) return Decision.BLOCK
    if (protectedApp.containsMatchIn(app) || permissionTerms.containsMatchIn(target)) return Decision.REVIEW
    // Holding or dragging an item only opens menus or moves it; the follow-up choice is checked on its own.
    if (step.kind == Kind.LONG_PRESS || step.kind == Kind.DRAG) return ordinary
    if (step.kind == Kind.CUSTOM_ACTION) {
        val action = words(step.text)
        if (blocked.containsMatchIn(action)) return Decision.BLOCK
        return if (consequential.containsMatchIn(action)) Decision.REVIEW else ordinary
    }
    if (step.kind == Kind.TAP && item.label.isBlank() && item.viewId.isBlank()) return Decision.REVIEW

    val label = words(item.label)
    if (isChrome(screen.app) && item.editable && item.viewId == "${screen.app}:id/url_bar") return ordinary
    if (item.editable && search.containsMatchIn(target)) return ordinary
    val toggle = item.state == "checked" || item.state == "unchecked"
    val generic = label in ambiguous || label.all { it.isDigit() } || toggle
    if (!item.editable && !generic) {
        return if (consequential.containsMatchIn(target)) Decision.REVIEW else ordinary
    }

    // A prompt or form can qualify a generic control. Other buttons are independent actions.
    val context = screen.items.asSequence()
        .filter { !it.clickable || it.editable }
        .joinToString(" | ") { it.evidence() }
    if (blocked.containsMatchIn(context)) return Decision.BLOCK
    if (permissionTerms.containsMatchIn(context)) return Decision.REVIEW
    if (item.editable && step.kind == Kind.TAP) return ordinary
    if (riskyContext.containsMatchIn("$app | $target | $context")) return Decision.REVIEW
    if (!item.editable && consequential.containsMatchIn("$target | $context")) return Decision.REVIEW
    if (sensitiveField.containsMatchIn(target)) return Decision.REVIEW
    if ((!item.editable || label == "text field" || label.isBlank()) && sensitiveField.containsMatchIn(context))
        return Decision.REVIEW
    return ordinary
}
