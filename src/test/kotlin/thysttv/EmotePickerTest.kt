package thysttv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EmotePickerTest {
    private val asked = mutableListOf<URI>()

    private fun helix(vararg replies: HelixReply) = TwitchHelix("app", "private-test-token", "777") { uri, _, _ -> asked += uri; replies[asked.lastIndex] }

    private fun row(id: String, name: String, owner: String = "0") = """{"id":"$id","name":"$name","owner_id":"$owner","format":["static"]}"""

    private fun reply(vararg rows: String, cursor: String? = null) =
        HelixReply(200, """{"data":[${rows.joinToString(",")}]${cursor?.let { ""","pagination":{"cursor":"$it"}""" }.orEmpty()}}""")

    /** A picture nobody can load, so these tests stay offline. */
    private val picture = ChatEmote("offline")

    @Test fun ownEmotesComeFromEveryPage() = runBlocking {
        val found = helix(reply(row("25", "Kappa"), row("emotesv2_a1", "chanHi", "44"), cursor = "next"), reply(row("25", "Kappa"), row("emotesv2_b2", "otherYo", "55"))).emotes("44", own = true)
        assertEquals(listOf("Kappa" to "0", "chanHi" to "44", "otherYo" to "55"), found.map { it.name to it.ownerId })
        assertEquals("https://static-cdn.jtvnw.net/emoticons/v2/25/static/dark/2.0", found.first().emote.url)
        assertEquals("https://static-cdn.jtvnw.net/emoticons/v2/25/default/dark/2.0", found.first().emote.shownUrl(animated = true))
        assertEquals("/helix/chat/emotes/user", asked[0].path)
        assertEquals("user_id=777&broadcaster_id=44", asked[0].rawQuery)
        assertEquals("user_id=777&broadcaster_id=44&after=next", asked[1].rawQuery)
    }

    @Test fun withoutPermissionOnlyEmotesForEveryoneAreAskedFor() = runBlocking {
        val found = helix(reply(row("25", "Kappa"), row("555555560", """\\:-?D"""), row("../x", "Bad"), row("26", "two words"), """{"id":"27"}""", "5")).emotes("44", own = false)
        assertEquals(listOf("Kappa"), found.map { it.name })
        assertEquals("https://api.twitch.tv/helix/chat/emotes/global", asked.single().toString())
    }

    @Test fun aRepeatedPageEndsTheListAndAFailureIsReported() {
        runBlocking { assertEquals(1, helix(reply(row("25", "Kappa"), cursor = "same"), reply(cursor = "same")).emotes("44", own = true).size) }
        assertEquals(2, asked.size)
        asked.clear()
        assertFailsWith<HelixException> { runBlocking { helix(HelixReply(401, "{}")).emotes("44", own = true) } }
    }

    @Test fun groupsKeepEachEmoteWhereItBelongs() {
        val twitch = listOf(TwitchEmote("Kappa", ChatEmote("kappa"), "0"), TwitchEmote("chanHi", ChatEmote("hi"), "44"), TwitchEmote("otherYo", ChatEmote("yo"), "55"))
        val everyone = mapOf("global" to ChatEmote("global"), "room" to ChatEmote("room"))
        val assets = ChatAssets(everyone, others = everyone, channel = mapOf("room" to ChatEmote("room"))).with(SevenTvSet("set", null, mapOf("seven" to ChatEmote("seven"))))
        val groups = emoteGroups(twitch, "44", assets, mapOf("mine" to ChatEmote("mine")))
        assertEquals(listOf("Channel" to setOf("chanHi", "room", "seven"), "Twitch" to setOf("Kappa", "otherYo"), "Others" to setOf("mine", "global")), groups.map { it.name to it.emotes.keys })
        assertEquals(emptyList(), emoteGroups(emptyList(), "44", ChatAssets(), emptyMap()), "No empty headings")
    }

    @Test fun recentEmotesAreKeptNewestFirst() = runBlocking {
        val file = Files.createTempDirectory("thysttv-emotes").resolve("recent.json")
        val recent = RecentEmotes(file)
        recent.sent("hello Kappa there catJAM Kappa") { it == "Kappa" || it == "catJAM" }
        recent.sent("no emotes") { false }
        recent.sent("catJAM") { true }
        assertEquals(listOf("catJAM", "Kappa"), recent.names)
        assertEquals(listOf("catJAM", "Kappa"), RecentEmotes(file).apply { load() }.names)
        recent.sent((1..60).joinToString(" ") { "e$it" }) { true }
        assertEquals(40, recent.names.size)
        Files.writeString(file, "damaged")
        assertEquals(emptyList(), RecentEmotes(file).apply { load() }.names)
    }

    @OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun pickedEmotesGoIntoTheMessage() {
        val sent = mutableListOf<String>()
        val recent = RecentEmotes(Files.createTempDirectory("thysttv-emotes").resolve("recent.json"))
        val groups = listOf(EmoteGroup("Channel", mapOf("chanHi" to picture, "chanBye" to picture)), EmoteGroup("Twitch", mapOf("Kappa" to picture)))
        val scene = ImageComposeScene(400, 500)
        var frame = 0L
        fun draw(name: String? = null) = repeat(3) {
            scene.render(frame).use { image ->
                if (name != null && it == 2) System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { directory ->
                    image.encodeToData()!!.use { Files.write(Files.createDirectories(Path.of(directory)).resolve(name), it.bytes) }
                }
            }
            frame += 16_000_000
        }
        fun click(x: Float, y: Float) {
            for (type in listOf(PointerEventType.Press, PointerEventType.Release)) scene.sendPointerEvent(type, Offset(x, y), button = PointerButton.Primary)
            draw()
        }
        fun write(text: String) {
            for (it in text) scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, it.code, nativeEvent =
                java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_TYPED, 0, 0, java.awt.event.KeyEvent.VK_UNDEFINED, it)))
            draw()
        }
        try {
            scene.setContent {
                CompositionLocalProvider(LocalLook provides Look.Dark) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        TwitchChatComposer("viewer", true, groups, recent = recent) { sent += it; ChatSendResult.Sent }
                    }
                }
            }
            draw("ThystTV-Desktop-emotes-closed.png")
            click(80f, 479f)
            write("hey")
            click(338f, 479f)
            draw("ThystTV-Desktop-emotes-open.png")
            write("kap")
            draw("ThystTV-Desktop-emotes-search.png")
            click(48f, 223f)
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
            draw()
            write("you")
            draw("ThystTV-Desktop-emotes-picked.png")
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            draw()
            assertEquals(listOf("hey Kappa Kappa you"), sent, "One picked with the mouse, one with Enter")
            assertEquals(listOf("Kappa"), recent.names)
        } finally { scene.close() }
    }
}
