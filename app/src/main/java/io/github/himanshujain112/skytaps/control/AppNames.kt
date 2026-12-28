package io.github.himanshujain112.skytaps.control

import java.text.Normalizer

/** Resolve launcher labels locally. Never send installed app names to a provider. */
internal data class AppName(val label: String, val packageName: String)

private val launcherAliases = mapOf(
    "com.android.chrome" to listOf("chrome", "google chrome", "chrome browser"),
    "com.instagram.android" to listOf("instagram", "insta gram", "insta"),
    "com.google.android.youtube" to listOf("youtube", "youtube app"),
    "com.android.vending" to listOf("play store", "google play", "google play store"),
    "com.google.android.apps.maps" to listOf("maps", "google maps"),
    "com.google.android.gm" to listOf("gmail", "google mail"),
    "com.google.android.googlequicksearchbox" to listOf("google", "google search"),
    "com.whatsapp" to listOf("whatsapp", "whats app")
)
// Persian names for common apps, so "اینستاگرام رو باز کن" resolves like "open Instagram".
// Common Russian names for installed apps; these stay entirely on-device.
private val russianAliases = mapOf(
    "com.whatsapp" to listOf("ватсап", "ватс ап", "вотсап"),
    "com.miui.notes" to listOf("заметки", "заметка", "notes", "mi notes", "xiaomi notes"),
    "com.webapp.budget" to listOf("бюджет", "траты", "traty", "budget"),
    "com.google.android.keep" to listOf("заметки google", "google keep", "keep"),
    "org.telegram.messenger" to listOf("телеграм", "телега"),
    "com.android.settings" to listOf("настройки"),
    "com.google.android.deskclock" to listOf("часы", "будильник"),
    "com.google.android.GoogleCamera" to listOf("камера"),
    "com.google.android.apps.photos" to listOf("фото", "галерея"),
    "com.google.android.calendar" to listOf("календарь"),
    "com.google.android.calculator" to listOf("калькулятор"),
    "com.google.android.apps.messaging" to listOf("сообщения", "смс"),
    "com.google.android.dialer" to listOf("телефон", "звонилка"),
    "com.google.android.contacts" to listOf("контакты"),
    "com.android.chrome" to listOf("хром", "гугл хром"),
    "com.instagram.android" to listOf("инстаграм", "инста"),
    "com.google.android.youtube" to listOf("ютуб", "ютюб"),
    "com.android.vending" to listOf("плей маркет", "гугл плей"),
    "com.google.android.apps.maps" to listOf("карты", "гугл карты"),
    "com.google.android.gm" to listOf("почта", "джимейл", "гмейл"),
    "com.google.android.googlequicksearchbox" to listOf("гугл", "поиск гугл")
)
private val persianAliases = mapOf(
    "com.whatsapp" to listOf("واتساپ", "واتس اپ"), "org.telegram.messenger" to listOf("تلگرام"),
    "com.android.settings" to listOf("تنظیمات"), "com.google.android.deskclock" to listOf("ساعت"),
    "com.google.android.GoogleCamera" to listOf("دوربین"), "com.google.android.apps.photos" to listOf("گالری"),
    "com.google.android.calendar" to listOf("تقویم"), "com.google.android.calculator" to listOf("ماشین حساب"),
    "com.google.android.apps.messaging" to listOf("پیامک"), "com.google.android.dialer" to listOf("تلفن"),
    "com.google.android.contacts" to listOf("مخاطبین"),
    "com.android.chrome" to listOf("کروم"), "com.instagram.android" to listOf("اینستاگرام", "اینستا"),
    "com.google.android.youtube" to listOf("یوتیوب"), "com.android.vending" to listOf("پلی استور", "گوگل پلی"),
    "com.google.android.apps.maps" to listOf("نقشه", "گوگل مپ"), "com.google.android.gm" to listOf("جیمیل"),
    "com.google.android.googlequicksearchbox" to listOf("گوگل")
)
private fun aliases(packageName: String) = launcherAliases[packageName].orEmpty() + persianAliases[packageName].orEmpty() + russianAliases[packageName].orEmpty()

private val separators = Regex("[^\\p{L}\\p{N}]+")
internal fun canonical(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .lowercase().replace(separators, " ").trim()

private fun compact(value: String) = canonical(value).replace(" ", "")

internal data class LaunchRequest(val name: String, val remaining: String)

// Preserve the user's second instruction when it is too open-ended for localSequence.
private val launchThen = Regex("""(?i)^(?:(?:hey )?nimbus[, ]+)?(?:(?:can|could|would) you )?(?:please )?(?:open|launch|start|go to) (.{1,80}?)(?:[,;.] +(?:and |then )?| +(?:and then|then|and) +)(.+)$""")

internal fun launchRequest(text: String): LaunchRequest? {
    val parts = launchThen.matchEntire(text.trim())?.groupValues ?: return null
    val tail = parts[2].trim()
    if (!isActionRequest(tail) && !canonical(tail).startsWith("check ")) return null
    return LaunchRequest(parts[1].trim(), tail)
}

/** Match whole words in a free-form instruction, including brand aliases. */
internal fun AppName.mentionedIn(speech: String): Boolean {
    val words = " ${persian(speech)} "
    if ((aliases(packageName) + label).any {
        val name = persian(it)
        name.length >= 2 && " $name " in words
    }) return true
    // Persian and Russian speech recognition may attach endings to non-Latin app names. Accept a prefix match.
    if ((persianAliases[packageName].orEmpty() + russianAliases[packageName].orEmpty() + label).any { alias ->
        val name = persian(alias)
        name.length >= 3 && name.none { it in 'a'..'z' } && words.split(' ').any { it.startsWith(name) }
    }) return true
    // Speech in another script cannot be matched to a Latin app label locally; the model translated the name.
    return false
}

// Conservative speech-only fallback for short brand names with vowel and voicing errors.
// Never use this for UI taps, editable text, an exact match or competing apps.
private fun sound(name: String): String {
    if (name.length !in 5..12 || !name.all { it in 'a'..'z' }) return ""
    return name.replace("chr", "kr").replace("ph", "f").replace(Regex("[cgq]"), "k")
        .replace('b', 'p').replace('d', 't').replace('v', 'f')
        .replace(Regex("(?<!^)[aeiou]+"), "").replace(Regex("(.)\\1+"), "$1")
}

internal fun resolveApp(request: String, apps: List<AppName>, spoken: Boolean): AppName? {
    val input = canonical(request)
    if (input.isEmpty()) return null
    fun matches(query: String) = apps.filter { compact(it.label) == compact(query) }.distinctBy { it.packageName }
    val exact = matches(input)
    if (exact.isNotEmpty()) return exact.singleOrNull()
    val shortened = input.removePrefix("the ").removeSuffix(" for me").removeSuffix(" app").trim()
    if (shortened.isBlank()) return null
    val direct = matches(shortened)
    if (direct.isNotEmpty()) return direct.singleOrNull()
    val key = compact(shortened)
    val aliases = apps.filter { app -> aliases(app.packageName).any { compact(it) == key } }
    if (aliases.isNotEmpty()) return aliases.distinctBy { it.packageName }.singleOrNull()
    if (!spoken || ' ' in shortened) return null
    val heard = sound(key)
    if (heard.length < 3) return null
    // Only consider known app names, never general phonetic guesses on arbitrary apps.
    return apps.filter { app ->
        launcherAliases[app.packageName].orEmpty().any { alias ->
            ' ' !in alias && kotlin.math.abs(alias.length - key.length) <= 2 &&
                alias.trimEnd('e').lastOrNull() == key.trimEnd('e').lastOrNull() && sound(alias) == heard
        }
    }.distinctBy { it.packageName }.singleOrNull()
}
