package thysttv

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.Locale
import kotlin.io.path.readText
import kotlin.math.ceil
import kotlin.test.*

class LanguagesTest {
    @AfterTest fun back() = speak(AppLanguage.English)

    private val gaps = Regex("\\{\\d}")
    /** Every text in the sources that is translated. */
    private val texts: Set<String> by lazy {
        val call = Regex("(?<![\\w.])(?:tr|word)\\(\"((?:[^\"\\\\]|\\\\.)*)\"")
        Files.list(Path.of("src/main/kotlin/thysttv")).use { files ->
            files.toList().filter { it.fileName.toString() != "Languages.kt" }.flatMap { file ->
                call.findAll(file.readText()).map { it.groupValues[1].replace("\\n", "\n").replace("\\\"", "\"").replace("\\$", "$") }
            }.toSet()
        }
    }

    /** A new text may stay English for a while, but a translation of something that is gone only confuses. */
    @Test fun everyTranslationBelongsToATextAndKeepsItsGaps() {
        assertTrue(texts.size > 800, "${texts.size}")
        for (language in AppLanguage.entries - AppLanguage.System - AppLanguage.English) {
            val words = translations(language)
            assertEquals(emptySet(), words.keys - texts, "${language.code}.json has texts the app doesn’t")
            for ((english, text) in words) {
                assertTrue(text.isNotBlank(), "${language.code}: $english")
                assertEquals(gaps.findAll(english).map { it.value }.sorted().toList(), gaps.findAll(text).map { it.value }.sorted().toList(), "${language.code}: $english")
            }
            println("${language.code}: ${words.size} of ${texts.size}")
        }
    }

    @Test fun textsFollowTheLanguageAndFallBackToEnglish() {
        assertEquals("Cancel", tr("Cancel"))
        assertEquals("Clear", tr("Clear|see-through"), "The note is never shown")
        speak(AppLanguage.German)
        assertEquals("Abbrechen", tr("Cancel"))
        assertEquals("Durchsichtig", tr("Clear|see-through"))
        assertEquals("Leeren", tr("Clear"))
        assertEquals("Raid zu {1} mit 5 Zuschauern", tr("Raiding {0} with {1} viewers", "{1}", 5), "A name isn’t read as a gap")
        assertEquals("Something new 3", tr("Something new {0}", 3))
        assertEquals("Einstellungen", tr(word("Settings")))
        assertEquals("Allgemein", SettingsGroup.General.label)
    }

    @Test fun windowsChoosesTheLanguageUnlessTheUserDid() {
        fun of(tag: String) = AppLanguage.of(Locale.forLanguageTag(tag))
        assertEquals(AppLanguage.German, of("de-AT"))
        assertEquals(AppLanguage.Portuguese, of("pt-PT"))
        assertEquals(AppLanguage.Indonesian, of("id-ID"))
        assertEquals(AppLanguage.SimplifiedChinese, of("zh-Hans-CN"))
        assertEquals(AppLanguage.TraditionalChinese, of("zh-Hant-HK"))
        assertEquals(AppLanguage.TraditionalChinese, of("zh-TW"))
        assertEquals(AppLanguage.English, of("sv-SE"))
        speak(AppLanguage.System, Locale.ITALY)
        assertEquals(AppLanguage.Italian, spokenLanguage)
        speak(AppLanguage.English, Locale.ITALY)
        assertEquals("Cancel", tr("Cancel"))
    }

    /** Without the marks, a sentence with a name or number in it comes out scrambled between left-to-right neighbours. */
    @Test fun arabicKeepsItsOrder() {
        speak(AppLanguage.Arabic)
        assertEquals("\u2067إلغاء\u2069", tr("Cancel"))
        assertEquals("\u2067تسجيل \u2068@some_one\u2069\u2069", tr("Record @{0}", "some_one"))
        assertEquals("Something new", tr("Something new"))
    }

    @Test fun arabicHeadingsKeepTheirEnd() {
        speak(AppLanguage.Arabic)
        val cut = mutableListOf<String>()
        ImageComposeScene(200, 200, Density(1.5f)) {
            val measurer = rememberTextMeasurer(0)
            for (style in listOf(ThystType.display, ThystType.heading, ThystType.metric)) for (text in listOf(tr("Popular"), tr("1 day"), tr("{0} min {1} s", 36, 7))) {
                fun measured(width: Int) = measurer.measure(text, style, maxLines = 1, overflow = TextOverflow.Ellipsis, constraints = Constraints(maxWidth = width)).multiParagraph
                if (measured(ceil(measured(Constraints.Infinity).maxIntrinsicWidth).toInt()).isLineEllipsized(0)) cut += text
            }
        }.use { it.render() }
        assertEquals(emptyList(), cut)
    }

    @Test fun daysAreWrittenInTheLanguagesOrder() {
        fun day() = LocalDate.of(2026, 12, 22).format(shortDay)
        assertEquals("Tue, 22 Dec", day())
        speak(AppLanguage.Japanese)
        assertEquals("12月22日(火)", day())
    }

    @Test fun languagesOfStreamsAreNamedInTheAppsLanguage() {
        assertEquals("German", streamLanguages["DE"])
        speak(AppLanguage.German)
        assertEquals("Deutsch", streamLanguages["DE"])
        assertEquals("OTHER", streamLanguages.keys.last())
    }
}
