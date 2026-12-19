package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SevenTvTest {
    private fun emote(name: String, id: String = name, flags: Int = 0) =
        """{"id":"$id","name":"$name","flags":$flags,"data":{"name":"original","host":{"url":"//cdn.7tv.app/emote/$id","files":[{"name":"2x.webp"}]}}}"""
    private fun url(id: String) = "https://cdn.7tv.app/emote/$id/2x.webp"
    private val hello = """{"op":1,"d":{"heartbeat_interval":25000,"session_id":"s"}}"""

    private class Socket(vararg first: String) : IrcSocket {
        override val frames = Channel<String>(Channel.UNLIMITED).apply { first.forEach(::trySend) }
        val sent = mutableListOf<String>()
        override fun send(text: String) { sent += text }
        override fun close() { frames.close() }
    }

    @Test fun addsRemovesAndRenamesEmotesWhileTheChannelIsLive() = runBlocking {
        withTimeout(10_000) {
            val first = SevenTvSet("SET1", "OWNER", sevenTvEmotes(Json.parseToJsonElement("""{"emotes":[${emote("Old")},${emote("Gone")}]}""")))
            fun update(set: String, body: String) = """{"op":0,"d":{"type":"emote_set.update","body":{"id":"$set",$body}}}"""
            val socket = Socket(hello, """{"op":2,"d":{"count":1}}""", "not json", """{"op":5,"d":{"command":"SUBSCRIBE"}}""",
                update("OTHER", """"pulled":[{"key":"emotes","old_value":${emote("Old")}}]"""),
                update("SET1", """"pushed":[{"key":"emotes","value":${emote("New")}},{"key":"name","value":"x"}],"pulled":[{"key":"emotes","old_value":${emote("Gone")}}]"""),
                update("SET1", """"updated":[{"key":"emotes","old_value":${emote("Old")},"value":${emote("Better", "Old", 1)}}]"""))
            val steps = sevenTvUpdates("5", first, { socket }, { error("not needed") }).take(2).toList()
            assertEquals(setOf("Old", "New"), steps[0].emotes.keys)
            assertEquals(mapOf("New" to ChatEmote(url("New")), "Better" to ChatEmote(url("Old"), overlay = true)), steps[1].emotes)
            assertTrue(socket.sent.any { "emote_set.update" in it && "SET1" in it } && socket.sent.any { "user.update" in it && "OWNER" in it })
        }
    }

    @Test fun catchesUpAfterALostConnectionAndFollowsAnotherSet() = runBlocking {
        withTimeout(10_000) {
            val first = SevenTvSet("SET1", "OWNER", emptyMap())
            val sockets = ArrayDeque(listOf(Socket(hello, """{"op":4,"d":{}}"""), Socket(hello, """{"op":0,"d":{"type":"user.update","body":{"id":"OWNER"}}}""")))
            val replies = ArrayDeque(listOf("SET1" to "Missed", "SET2" to "Fresh"))
            val second = sockets[1]
            val steps = sevenTvUpdates("5", first, { sockets.removeFirst() }, { url ->
                assertEquals("https://7tv.io/v3/users/twitch/5", url)
                replies.removeFirst().let { (set, name) -> Json.parseToJsonElement("""{"user":{"id":"OWNER"},"emote_set":{"id":"$set","emotes":[${emote(name)}]}}""") }
            }, retryMillis = 1).take(2).toList()
            assertEquals(listOf("SET1" to setOf("Missed"), "SET2" to setOf("Fresh")), steps.map { it.id to it.emotes.keys })
            assertTrue(second.sent.any { "SET2" in it })
        }
    }

    @Test fun catchesUpLaterWhenThatDidNotWorkAtFirst() = runBlocking {
        withTimeout(10_000) {
            val sockets = ArrayDeque(listOf(Socket(hello, """{"op":4,"d":{}}"""), Socket(hello, """{"op":4,"d":{}}"""), Socket(hello)))
            val replies = ArrayDeque(listOf(null, """{"user":{"id":"OWNER"},"emote_set":{"id":"SET1","emotes":[${emote("Late")}]}}"""))
            val step = sevenTvUpdates("5", SevenTvSet("SET1", "OWNER", emptyMap()), { sockets.removeFirst() }, { replies.removeFirst()?.let(Json::parseToJsonElement) }, retryMillis = 1).first()
            assertEquals(setOf("Late"), step.emotes.keys)
        }
    }

    @Test fun peopleWhoDidNotFitAreAskedForNextTime() = runBlocking {
        withTimeout(10_000) {
            val asked = mutableListOf<String>()
            val people = SevenTvPeople(this, { body -> asked += body; Json.parseToJsonElement("""{"data":{"users":{}}}""") }, 1, { 0L })
            people.seen((1..250).map { "$it" })
            while (asked.none { "u250:" in it }) kotlinx.coroutines.delay(5)
            assertTrue(asked.none { "u1:" in it }, "The newest people go first")
            people.seen(listOf("1", "250"))
            while (asked.none { "u1:" in it }) kotlinx.coroutines.delay(5)
            assertEquals(1, asked.count { "u250:" in it })
        }
    }

    @Test fun aChannelEmoteGivesWayToAGlobalOneOfTheSameNameOnceRemoved() {
        val assets = ChatAssets(mapOf("Same" to ChatEmote("global"), "Other" to ChatEmote("other")))
        val with = assets.with(SevenTvSet("SET1", null, mapOf("Same" to ChatEmote("channel"))))
        assertEquals("channel", with.emotes["Same"]?.url)
        assertEquals(assets.emotes, with.with(SevenTvSet("SET1", null, emptyMap())).emotes)
    }

    private val person = """{"style":{"activeBadgeId":"BADGE1","activePaintId":"PAINT1"},
        "personalEmoteSet":{"emotes":{"items":[{"alias":"mine","flags":{"zeroWidth":false},"emote":{"id":"E1"}},{"alias":"bad","flags":{},"emote":{"id":"../x"}}]}}}"""
    private val paint = """{"id":"PAINT1","data":{"layers":[
        {"id":"L1","ty":{"__typename":"PaintLayerTypeLinearGradient","angle":90,"repeating":false,"stops":[{"at":0,"color":{"hex":"#FF0000FF"}},{"at":1,"color":{"hex":"#0000FFFF"}}]}},
        {"id":"L2","ty":{"__typename":"PaintLayerTypeImage"}},{"id":"L3","ty":{"__typename":"SomethingNew"}}],
        "shadows":[{"offsetX":1,"offsetY":1,"blur":2,"color":{"hex":"#00FF0080"}}]}}"""

    @Test fun asksForEachPersonOnceAndInGroups() = runBlocking {
        withTimeout(10_000) {
            val asked = mutableListOf<String>()
            var now = 0L
            val people = SevenTvPeople(this, { body ->
                asked += body
                when {
                    "paint(id:" in body -> Json.parseToJsonElement("""{"data":{"paints":{"pPAINT1":$paint}}}""")
                    "u7:" in body -> Json.parseToJsonElement("""{"data":{"users":{"u7":$person,"u8":null}}}""")
                    "u9:" in body -> Json.parseToJsonElement("""{"data":{"users":{"u9":$person}}}""")
                    else -> null
                }
            }, 1, { now })
            people.seen(listOf("7", "8", "7", "not a number", ""))
            while (people["7"] == null) kotlinx.coroutines.delay(5)
            people.seen(listOf("7", "8", "9"))
            while (people["9"] == null) kotlinx.coroutines.delay(5)
            kotlinx.coroutines.delay(50)
            assertEquals(3, asked.size, "A paint that is already known isn't asked for again")
            assertTrue("u7:" in asked[0] && "u8:" in asked[0] && "not a number" !in asked[0] && "PAINT1" in asked[1] && "u7:" !in asked[2])
            val style = people["7"]!!
            assertEquals("https://cdn.7tv.app/badge/BADGE1/2x.webp", style.badge)
            assertEquals(mapOf("mine" to ChatEmote(url("E1"))), style.emotes)
            assertEquals(listOf(PaintLayer.Linear(90f, false, listOf(0f to Color.Red, 1f to Color.Blue)), PaintLayer.Picture("https://cdn.7tv.app/paint/PAINT1/layer/L2/1x.webp")), style.paint?.layers)
            assertEquals(Color(0x8000FF00), style.paint?.shadows?.single()?.color)
            assertEquals(style, people["9"])
            assertNull(people["8"])
            // A failed question is asked again, but not at once. What is known stays.
            asked.clear()
            people.seen((100..180).map(Int::toString))
            while (asked.size < 4) kotlinx.coroutines.delay(5)
            kotlinx.coroutines.delay(50)
            people.seen(listOf("100"))
            kotlinx.coroutines.delay(50)
            assertEquals(4, asked.size, "81 people take four requests")
            now += 3 * 60_000
            people.seen(listOf("100", "7"))
            while (asked.size < 5) kotlinx.coroutines.delay(5)
            assertTrue("u100:" in asked[4] && "u7:" !in asked[4])
            assertEquals(style, people["7"])
        }
    }

    @Test fun showsTheRestWhenAPaintCannotBeLoaded() = runBlocking {
        withTimeout(10_000) {
            var now = 0L
            var works = false
            val people = SevenTvPeople(this, { body ->
                if ("paint(id:" !in body) Json.parseToJsonElement("""{"data":{"users":{"u7":$person}}}""")
                else if (works) Json.parseToJsonElement("""{"data":{"paints":{"pPAINT1":$paint}}}""") else error("offline")
            }, 1, { now })
            people.seen(listOf("7"))
            while (people["7"] == null) kotlinx.coroutines.delay(5)
            assertNull(people["7"]?.paint)
            assertEquals(setOf("mine"), people["7"]?.emotes?.keys)
            works = true
            now += 3 * 60_000
            people.seen(listOf("7"))
            while (people["7"]?.paint == null) kotlinx.coroutines.delay(5)
        }
    }

    @Test fun overlayEmotesGoOnTopOfTheOneBefore() {
        val emotes = mapOf("Cat" to ChatEmote("cat"), "Hat" to ChatEmote("hat", overlay = true), "Rain" to ChatEmote("rain", overlay = true))
        fun stacks(text: String) = chatPictures(text, withThirdPartyEmotes(text, emptyList(), emotes)).map { text.substring(it.start, it.end) to it.urls(true) }
        assertEquals(listOf("Cat Hat  Rain" to listOf("cat", "hat", "rain"), "Cat" to listOf("cat")), stacks("Cat Hat  Rain Cat"))
        assertEquals(listOf("Hat" to listOf("hat"), "Cat" to listOf("cat"), "Hat" to listOf("hat")), stacks("Hat Cat on Hat"))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun paintsNamesInTheirColors() {
        val stops = listOf(0f to Color.Red, 1f to Color.Blue)
        val paints = listOf(
            "Linear" to PaintLayer.Linear(90f, false, stops), "LinearDown" to PaintLayer.Linear(180f, false, stops), "Repeating" to PaintLayer.Linear(45f, true, listOf(0f to Color.Red, .2f to Color.Yellow)),
            "Radial" to PaintLayer.Radial(true, false, stops), "Ellipse" to PaintLayer.Radial(false, false, stops), "RadialAgain" to PaintLayer.Radial(true, true, listOf(0f to Color.Red, .1f to Color.White)),
            "OneStop" to PaintLayer.Linear(0f, false, stops.take(1)), "OneRepeated" to PaintLayer.Linear(0f, true, stops.take(1)), "Solid" to PaintLayer.Solid(Color.Green),
        )
        val shadow = PaintShadow(androidx.compose.ui.geometry.Offset(1f, 1f), 1f, Color(0xFF39D21E))
        runBlocking {
            withTimeout(10_000) {
                fun hex(c: Color) = "#%06X%02X".format(c.value.shr(32).toInt() and 0xFFFFFF, (c.alpha * 255).toInt())
                fun json(layer: PaintLayer) = when (layer) {
                    is PaintLayer.Solid -> """{"__typename":"PaintLayerTypeSingleColor","color":{"hex":"${hex(layer.color)}"}}"""
                    is PaintLayer.Linear -> """{"__typename":"PaintLayerTypeLinearGradient","angle":${layer.angle},"repeating":${layer.repeating},"stops":[${layer.stops.joinToString { (at, c) -> """{"at":$at,"color":{"hex":"${hex(c)}"}}""" }}]}"""
                    is PaintLayer.Radial -> """{"__typename":"PaintLayerTypeRadialGradient","shape":"${if (layer.circle) "CIRCLE" else "ELLIPSE"}","repeating":${layer.repeating},"stops":[${layer.stops.joinToString { (at, c) -> """{"at":$at,"color":{"hex":"${hex(c)}"}}""" }}]}"""
                    is PaintLayer.Picture -> error("unused")
                }
                val users = paints.indices.map { """"u$it":{"style":{"activePaintId":"P$it"}}""" }
                val found = paints.mapIndexed { i, (_, layer) -> """"pP$i":{"id":"P$i","data":{"layers":[{"id":"L","ty":${json(layer)}}],"shadows":[{"offsetX":1,"offsetY":1,"blur":1,"color":{"hex":"${hex(shadow.color)}"}}]}}""" }
                val people = SevenTvPeople(this, { Json.parseToJsonElement(if ("paint(id:" in it) """{"data":{"paints":{${found.joinToString()}}}}""" else """{"data":{"users":{${users.joinToString()}}}}""") }, 1)
                people.seen(paints.indices.map(Int::toString))
                while (people["${paints.lastIndex}"] == null) kotlinx.coroutines.delay(5)
                assertEquals(paints.map { listOf(it.second) }, paints.indices.map { people["$it"]?.paint?.layers })
                val lines = paints.mapIndexed { i, (name, _) -> TwitchChatLine("m$i", "$i", name, "in a message", null, 0xFF00FF, null) } +
                    TwitchChatLine("plain", "99", "Plain", "without a paint", null, 0xFF00FF, null)
                for (compact in listOf(true, false)) {
                    val scene = ImageComposeScene(360, 420)
                    try {
                        scene.setContent { TwitchChatContent(TwitchChatState("Live", lines, true), "sample", {}, {}, compact = compact, people = people) }
                        scene.render().close()
                        scene.render().use { image ->
                            System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { Files.write(Files.createDirectories(Path.of(it)).resolve("ThystTV-paints-$compact.png"), requireNotNull(image.encodeToData()).bytes) }
                            val bitmap = org.jetbrains.skia.Bitmap.makeFromImage(image)
                            val colors = buildMap<Int, Int> { for (y in 0 until image.height) for (x in 0 until image.width) merge(bitmap.getColor(x, y) and 0xF0F0F0, 1, Int::plus) }
                            assertTrue((colors[0x00F000] ?: 0) > 20, "The solid paint covers its name")
                            assertTrue((colors[0xF000F0] ?: 0) in 20..250, "Only the name without a paint keeps its Twitch color: ${colors[0xF000F0]}")
                        }
                    } finally { scene.close() }
                }
            }
        }
    }
}
