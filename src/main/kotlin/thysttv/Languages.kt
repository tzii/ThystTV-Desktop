package thysttv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.Json
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The languages of the app's own text, each under its own name. The files are in `resources/lang`. */
enum class AppLanguage(val code: String, val label: String) {
    /** What Windows uses, or English when there is no translation. */
    System("", ""),
    English("en", "English"), Arabic("ar", "العربية"), German("de", "Deutsch"), Spanish("es", "Español"), French("fr", "Français"),
    Galician("gl", "Galego"), Indonesian("id", "Bahasa Indonesia"), Italian("it", "Italiano"), Japanese("ja", "日本語"),
    Portuguese("pt-BR", "Português (Brasil)"), Russian("ru", "Русский"), Turkish("tr", "Türkçe"),
    SimplifiedChinese("zh-CN", "简体中文"), TraditionalChinese("zh-TW", "繁體中文");

    companion object {
        fun of(locale: Locale): AppLanguage = when (locale.language) {
            "zh" -> if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) TraditionalChinese else SimplifiedChinese
            else -> entries.drop(1).firstOrNull { it.code.substringBefore('-') == locale.language } ?: English
        }
    }
}

private class Words(val language: AppLanguage, val all: Map<String, String>)

private val none = Words(AppLanguage.English, emptyMap())
/** English until [speak] is called, also in tests. Text on screen follows when it changes. */
private var words by mutableStateOf(none)

/** The language in use, never [AppLanguage.System]. */
internal val spokenLanguage: AppLanguage get() = words.language

/** For names of days, months and languages. */
internal val textLocale: Locale get() = Locale.forLanguageTag(words.language.code)

/** A day of the last year, such as "Tue, 22 Dec". Each language has its own order. */
internal val shortDay: DateTimeFormatter get() =
    if (words.language == AppLanguage.English) DateTimeFormatter.ofPattern("EEE, d MMM", textLocale) else DateTimeFormatter.ofLocalizedPattern("MMMEd").withLocale(textLocale)

internal fun speak(chosen: AppLanguage, windows: Locale = Locale.getDefault(Locale.Category.DISPLAY)) {
    val language = if (chosen == AppLanguage.System) AppLanguage.of(windows) else chosen
    if (language != words.language) words = if (language == AppLanguage.English) none else Words(language, translations(language))
}

internal fun translations(language: AppLanguage): Map<String, String> =
    AppLanguage::class.java.getResourceAsStream("/lang/${language.code}.json")?.use { Json.decodeFromString<Map<String, String>>(it.readBytes().decodeToString()) }.orEmpty()

private val gap = Regex("\\{(\\d)}")
private val gapWithAt = Regex("@?\\{(\\d)}")

/**
 * [english] in the chosen language, with [values] in place of {0}, {1} and so on. What has no translation stays English.
 * Where one English word needs different translations, a note after a bar tells them apart, like "Clear|see-through".
 */
internal fun tr(english: String, vararg values: Any?): String {
    val translated = words.all[english]
    val text = translated ?: english.substringBefore('|')
    fun value(found: MatchResult) = values.getOrNull(found.groupValues[1].toInt())?.toString()
    // The window is laid out from left to right in every language. These invisible marks keep an Arabic sentence in its own order, and names and numbers in theirs.
    if (translated != null && words.language == AppLanguage.Arabic)
        return "\u2067" + gapWithAt.replace(text) { found -> value(found)?.let { "\u2068" + (if (found.value[0] == '@') "@" else "") + it + "\u2069" } ?: found.value } + "\u2069"
    return if (values.isEmpty()) text else gap.replace(text) { found -> value(found) ?: found.value }
}

/** Marks a text that is translated later, where [tr] gets it from a variable. */
internal fun word(english: String): String = english
