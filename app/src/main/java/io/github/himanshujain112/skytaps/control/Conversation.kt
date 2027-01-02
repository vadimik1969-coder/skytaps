package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.chat.UserNotice

private val imperative = Regex("""^(?:(?:can|could|would) you )?(?:please )?(?:open|click|tap|go|navigate|select|press|swipe|scroll|type|enter|choose|launch|switch|search|move|find|show|return|turn|play|watch|close|drag|expand|dismiss|slide|pull|lower|drop|bring|take|snap|capture|delete|remove|clear|set|mute|lock|hide|collapse|send|erase|discard|start)\b""")
private val russianAction = Regex(
    """^(?:(?:а|ну)\s+)?(?:(?:не\s+)?(?:мог(?:ла|ли)?\s+бы|можешь|можете|можно)\s+(?:ты\s+)?)?(?:пожалуйста\s+)?""" +
        """(?:открой|открыть|нажми|нажать|тапни|кликни|перейди|перейти|зайди|зайти|запусти|запустить|""" +
        """выбери|выбрать|нажмите|откройте|закрой|закрыть|сверни|свернуть|разверни|развернуть|""" +
        """прокрути|прокрутить|пролистай|пролистать|введи|ввести|напиши|написать|найди|найти|""" +
        """покажи|показать|удали|удалить|включи|включить|выключи|выключить|переключи|переключить)\b"""
)
internal fun isActionRequest(text: String): Boolean {
    val clean = canonical(text).removePrefix("hey nimbus ").removePrefix("nimbus ").removePrefix("actually ")
    if (imperative.containsMatchIn(clean) || russianAction.containsMatchIn(clean)) return true
    return isForeignActionRequest(text)
}

/** Arabic-script letters (Persian, Arabic, Urdu …). Normalised so Arabic ي/ك match Persian ی/ک. */
private val arabicScript = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\uFB50-\\uFDFF\\uFE70-\\uFEFF]")
internal fun persian(text: String) = canonical(text.replace('ي', 'ی').replace('ك', 'ک').replace('\u200c', ' '))

// Common Persian imperative verbs and verb stems. Persian places the verb last, so match anywhere.
private val persianAction = Regex(
    "(?<!\\p{L})(?:باز ?کن|ببند|بزن|برو|برگرد|پاک ?کن|حذف ?کن|بردار|بفرست|ارسال ?کن|بنویس|تایپ ?کن|" +
    "جستجو ?کن|سرچ ?کن|پیدا ?کن|پخش ?کن|اجرا ?کن|اسکرول|بکش|نگه ?دار|انتخاب ?کن|روشن ?کن|خاموش ?کن|" +
    "بگیر|نشون ?بده|نشان ?بده|بیار|بذار|بگذار|تنظیم ?کن|کم ?کن|زیاد ?کن|قفل ?کن|ضبط ?کن|زنگ ?بزن|" +
    "تماس ?بگیر|بخون|بخوان|لمس ?کن|کلیک ?کن|نگه ?داری|بالا ?برو|پایین ?برو|عوض ?کن|تغییر ?بده|" +
    "خالی ?کن|ببر|جابجا ?کن|جابه ?جا ?کن|بازش ?کن|پاکش ?کن|ببندش|حذفش ?کن|بفرستش|بده|بکن|کن)(?!\\p{L})"
)
private val foreignQuestion = Regex("(?:\\?|؟|^(?:چی|چه|چرا|چطور|چطوری|کی|کجا|کدام|کدوم|آیا|چند|چقدر)(?!\\p{L})|(?<!\\p{L})(?:چیه|کیه|کجاست|چنده)$)")
private val russianQuestion = Regex("""^(?:(?:а|ну)\s+)?(?:что|кто|кого|кому|кем|чей|чья|чьё|чьи|где|куда|откуда|когда|почему|зачем|как|сколько|какой|какая|какое|какие|который|которая|которое|которые|есть ли|можно ли|правда ли|неужели)(?!\p{L})""")

/** Any non-English request: Persian verbs are recognised directly. Other scripts are treated as actions
 * unless they look like a question, so the model (not an English regex) decides what to do. */
internal fun isForeignActionRequest(text: String): Boolean {
    val raw = text.trim()
    if (raw.isEmpty() || raw.length > 600) return false
    val latin = raw.count { it in 'a'..'z' || it in 'A'..'Z' }
    val letters = raw.count { it.isLetter() }
    if (letters == 0 || latin * 2 >= letters) return false
    val words = persian(raw)
    if (arabicScript.containsMatchIn(raw) && persianAction.containsMatchIn(words)) return true
    if (foreignQuestion.containsMatchIn(raw.trim()) || foreignQuestion.containsMatchIn(words) ||
        russianQuestion.containsMatchIn(canonical(raw))) return false
    return words.split(' ').count { it.isNotBlank() } >= 2
}

// Spoken answers to a voice approval question, in English and Persian (and a few common words elsewhere).
private val yes = setOf("yes", "yeah", "yep", "yup", "sure", "ok", "okay", "go ahead", "do it", "confirm", "confirmed",
    "yes please", "yes do it", "approve", "allow", "continue", "proceed", "of course", "correct", "right",
    "отправляй", "отправь", "отправить", "пошли", "да отправляй", "да отправь", "да отправить",
    "давай отправляй", "давай отправь", "отправляй сообщение", "отправь сообщение", "давай отправляй сообщение",
    "بله", "بلی", "آره", "اره", "آری", "باشه", "حتما", "حتماً", "انجام بده", "انجامش بده", "تایید", "تأیید",
    "تایید میکنم", "تأیید می کنم", "تایید می کنم", "اوکی", "درسته", "برو", "بفرست", "پرداخت کن", "بله انجام بده",
    "آره انجام بده", "آره بفرست", "بله بفرست", "si", "sí", "oui", "ja", "da", "evet", "نعم", "haan", "ha")
private val no = setOf("no", "nope", "don t", "do not", "dont", "cancel", "stop", "wait", "never mind", "nevermind",
    "not now", "no thanks", "نه", "نخیر", "خیر", "لغو", "لغو کن", "کنسل", "نکن", "نفرست", "صبر کن", "ولش کن", "بیخیال",
    "بی خیال", "non", "nein", "hayır", "لا", "nahi")

private fun answer(text: String) = persian(text).removePrefix("nimbus ").removeSuffix(" nimbus").trim()

/** A clear spoken yes. Only exact short answers count, never a yes buried inside a new request. */
internal fun isAffirmative(text: String): Boolean {
    val words = answer(text)
    if (words in yes) return true
    val parts = words.split(' ')
    if (parts.size <= 4 && parts.first() in yes && parts.none { it in no } &&
        parts.drop(1).all { it in yes || it in setOf("please", "lütfen", "لطفا", "لطفاً", "go", "ahead", "it", "do") }) return true
    // Natural Russian approval often includes conversational fillers before an explicit send imperative.
    val sendVerbs = setOf("отправляй", "отправь", "отправить", "пошли")
    val sendTail = when {
        parts.size >= 2 && parts.takeLast(2) in listOf(
            listOf("отправляй", "сообщение"), listOf("отправь", "сообщение"),
            listOf("отправить", "сообщение"), listOf("пошли", "сообщение")
        ) -> 2
        parts.last() in sendVerbs -> 1
        else -> 0
    }
    val fillers = setOf("ну", "пусть", "будет", "это", "ладно", "да", "хорошо", "давай", "ок", "окей",
        "сообщение", "его", "ее", "её", "тогда", "можно")
    return parts.size in 2..8 && sendTail > 0 &&
        parts.none { it in no } && parts.dropLast(sendTail).all { it in fillers }
}

internal fun isNegative(text: String): Boolean {
    val words = answer(text)
    return words in no || words.split(' ').let { it.size <= 4 && it.first() in no }
}

/** A short reply that is probably an answer to the pending question (any language) rather than a new task. */
internal fun isAnswerLike(text: String) = answer(text).split(' ').size <= 4 && !isActionRequest(text)

/** Ephemeral context for a user-started session. No raw screen trees, field values or dictation.
 * Kept across pauses and short interruptions; it expires after [CONTEXT_MILLIS] of inactivity. */
internal class Conversation(private val clock: () -> Long) {
    companion object {
        const val CONTEXT_MILLIS = 15 * 60_000L
        const val MAX_RECENT = 30
    }
    private val recent = ArrayDeque<String>()
    private var lastScroll: Step? = null
    private var scope: String? = null
    private var expires = 0L
    private var homeQuestion: String? = null
    var choice: Choice? = null
        private set

    data class Choice(val app: String, val list: List<String>, val position: Int, val destination: List<String>)

    fun reset() {
        scope = null
        recent.clear()
        forgetTargets()
        expires = 0L
    }

    fun forgetTargets() {
        choice = null
        lastScroll = null
        homeQuestion = null
    }

    fun enter(app: String) {
        if (clock() >= expires) reset()
        else if (app != scope) forgetTargets()
        scope = app
        expires = clock() + CONTEXT_MILLIS
    }

    fun remember(app: String, action: Step, before: Screen? = null) {
        enter(app)
        if (action.kind in setOf(Kind.UP, Kind.DOWN, Kind.SCROLL_TO)) lastScroll = action
        if (action.kind in setOf(Kind.SEARCH, Kind.NEW_TAB, Kind.OPEN, Kind.HOME, Kind.PAGE_HOME)) {
            choice = null
            lastScroll = null
        }
        val detail = when (action.kind) {
            Kind.TAP, Kind.LONG_PRESS -> before?.items?.getOrNull(action.target)?.takeUnless { it.editable }
                ?.label?.take(48).orEmpty()
            Kind.SCROLL_TO, Kind.RESULT, Kind.OPEN, Kind.SEARCH -> action.text.take(90)
            else -> ""
        }
        recent.addLast("${action.kind} $detail".trim())
        if (recent.size > MAX_RECENT) recent.removeFirst()
    }

    fun history(app: String): List<String> {
        enter(app)
        return recent.toList()
    }

    fun resolve(text: String, app: String): List<Step>? {
        enter(app)
        val words = canonical(text)
        if (homeQuestion == app) {
            homeQuestion = null
            when (words) {
                "phone", "the phone", "my phone", "launcher", "android" -> return listOf(Step(Kind.HOME, text = "phone"))
                "site", "website", "the website", "this app", "the app", "app", "page" -> return listOf(Step(Kind.PAGE_HOME))
            }
        }
        if (words in setOf("keep going", "continue scrolling", "scroll more", "keep scrolling", "a bit more"))
            return lastScroll?.let { listOf(it) }
        val clean = text.trim().replaceFirst(Regex("(?i)^(?:actually|no)[, ]+"), "")
        return localSequence(clean)
    }

    fun home(screen: Screen, explicit: Boolean): Step {
        enter(screen.app)
        val options = screen.items.indices.filter {
            val item = screen.items[it]
            item.clickable && !item.editable && canonical(item.label) in setOf("home", "home page", "homepage", "home tab")
        }
        val choice = options.singleOrNull()
        if (choice != null && (explicit || recent.isNotEmpty())) {
            val tap = Step(Kind.TAP, choice)
            if (decide(tap, screen) == Decision.RUN) return tap
        }
        if (explicit) throw UserNotice("I can’t identify a unique Home link here.")
        if (isChrome(screen.app) || options.isNotEmpty()) {
            homeQuestion = screen.app
            throw UserNotice(if (isChrome(screen.app)) "Website or phone home?" else "App or phone home?")
        }
        return Step(Kind.HOME, text = "phone")
    }

    fun picked(page: Screen, target: Int, after: Screen) {
        val links = page.linksInOrder()
        val index = links.indexOf(target)
        if (index < 0 || after.app != page.app) return
        enter(after.app)
        choice = Choice(page.app, links.map { page.items[it].label }, index, after.linksInOrder().map { after.items[it].label })
    }
}

internal suspend fun PhoneService.selectResult(rank: String, context: Conversation, guard: () -> Unit): String {
    var page = readScreen().view
    context.enter(page.app)
    val prior = context.choice
    if (rank == "other" && prior == null) throw UserNotice("Which result should I open?")
    if (prior != null) {
        val now = page.linksInOrder().map { page.items[it].label }
        if (prior.list != now) {
            if (now != prior.destination || !isChrome(page.app)) throw UserNotice("The results changed. Name the link to open.")
            if (rank == "other" && prior.list.size != 2) throw UserNotice("Which result should I open?")
            val back = act(page, Step(Kind.BACK), guard)
            if (back.app != prior.app) throw UserNotice("I couldn’t get back to the same results.")
            page = awaitView(back, guard) { current ->
                current.linksInOrder().map { current.items[it].label } == prior.list
            } ?: throw UserNotice("The list changed. Which link should I open?")
        }
    }
    val id = page.resultTarget(rank, prior?.position) ?: throw UserNotice("Which visible link should I open?")
    guard()
    val next = act(page, Step(Kind.TAP, id), guard)
    if (next.app == page.app && next.linksInOrder().map { next.items[it].label } ==
        page.linksInOrder().map { page.items[it].label }) throw UserNotice("I couldn’t verify that result opened.")
    context.picked(page, id, next)
    return "Opened the result."
}
