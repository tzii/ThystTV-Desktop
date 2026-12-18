package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class ImportedChatReplayTest {
    private fun comment(id: String, second: Long, text: String = id) =
        """{"id":"$id","contentOffsetSeconds":$second,"commenter":{"displayName":"Alba","login":"alba"},
            "message":{"fragments":[{"text":"$text "},{"text":"Kappa","emote":{"emoteID":"25"}}],
            "userColor":"#88FF00","userBadges":[{"setID":"moderator"}]}}"""

    private fun androidFixture() =
        """{"video":{"id":"52"},"comments":[${comment("preroll", 99)},${comment("join", 100)},
            ${comment("first", 102)}],"startTime":100,
            "twitchEmotes":[{"id":"25","data":"${"x".repeat(75_000)}","url":"https://never.invalid/emote"}],
            "comments":[${comment("first", 102)},${comment("later", 104)},${comment("final", 135)}]}"""

    private fun read(raw: String) = ImportedChatReplay.read(StringReader(raw))
    private fun ImportedChatReplay.ids(position: Long) = visible(window(position)).map { it.id }

    @Test fun androidRepeatedCommentKeysAreAllReadAndAlignedToCroppedStart() {
        val replay = read(androidFixture())
        assertEquals(4, replay.messageCount)
        assertEquals(listOf("join"), replay.ids(0))
        assertEquals(listOf("join"), replay.ids(1_999))
        assertEquals(listOf("join", "first"), replay.ids(2_000))
        assertEquals(listOf("join", "first", "later"), replay.ids(4_000))
        val row = replay.visible(replay.window(2_000)).last()
        assertEquals("first Kappa", row.text)
        assertEquals("Alba", row.author)
        assertEquals("MOD", row.badge)
        assertEquals(0x88ff00, row.color)
        assertEquals(2_000L, row.replayPositionMs)
        assertTrue(row.emotes.isEmpty(), "Import never contacts external image providers")
    }

    @Test fun exactPlayheadAnchorsPauseSpeedAndSeeksWithoutWallClock() {
        val replay = read(androidFixture())
        val frozen = replay.window(4_000)
        repeat(5) { assertEquals(frozen, replay.window(4_000)) }
        assertEquals(listOf("final"), replay.ids(35_000))
        assertEquals(listOf("join", "first"), replay.ids(2_000))
        assertEquals(listOf("join"), replay.ids(1))
        assertTrue(replay.ids(45_000).none { it == "later" })
        assertTrue(replay.ids(-1L).isEmpty())
    }

    @Test fun localFormatSupportsMillisecondsStableOrderAndTerminalCrop() {
        val entries = (0..340).map { """{"atMs":1500,"author":"One","text":"m$it"}""" }
        val replay = read("""{"format":"thysttv-local-chat/1","messages":[${entries.joinToString(",")}]}""")
        assertTrue(replay.ids(1499).isEmpty())
        assertEquals(300, replay.ids(1500).size)
        val rows = replay.visible(replay.window(1500))
        assertEquals("m41", rows.first().text)
        assertEquals("m340", rows.last().text)
        assertTrue(replay.ids(21_501).isEmpty())
    }

    @Test fun malformedOversizedDuplicateMetadataAndAmbiguousFilesAreRejected() {
        for (invalid in listOf(
            "{}", "[]", """{"comments":[],"startTime":0}""",
            """{"comments":[${comment("hi", 1)}],"startTime":0,"startTime":1}""",
            """{"comments":[${comment("hi", 1)},],"startTime":0}""",
            """{"comments":[${comment("hi", 1)}],"startTime":1e309}""",
            """{"comments":[${comment("hi", 1)}]}{"comments":[${comment("hi", 1)}]}""",
            """{"comments":[${comment("hi", 1)}],"extra":[${"[".repeat(64)}0${"]".repeat(64)}]}""",
            """{"comments":[${comment("huge", 0, "q".repeat(33000))}]}""",
            """{"format":"thysttv-local-chat/1","messages":[],"comments":[${comment("hi", 1)}]}""",
        )) assertFails { read(invalid) }
    }

    @Test fun fileEntryReadsOnlyLocalJsonAndRejectsBadUtf8() {
        val file = Files.createTempFile("thyst-chat-test-", ".json")
        try {
            Files.writeString(file, androidFixture())
            assertEquals(4, ImportedChatReplay.open(file).messageCount)
            Files.write(file, byteArrayOf(0x7b, 0xC0.toByte(), 0xAF.toByte(), 0x7d))
            assertFails { ImportedChatReplay.open(file) }
        } finally { Files.deleteIfExists(file) }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun replayPaneDrawsImportedRowsInsideNativeChatWithOfflineData() {
        val replay = read(androidFixture())
        val position = MutableStateFlow(4_000L)
        val scene = ImageComposeScene(320, 280)
        try {
            scene.setContent { ImportedChatReplayPanel(replay, position, DesktopSettings(timestamps = true)) }
            scene.render().use { rendered ->
                requireNotNull(rendered.encodeToData()).use { encoded ->
                    val bytes = encoded.bytes
                    assertTrue(bytes.size > 2000, "Expected imported rows in Compose")
                    System.getenv("THYSTTV_SCREENSHOT_DIR")?.let {
                        Files.write(Files.createDirectories(Path.of(it)).resolve("ThystTV-Desktop-imported-chat.png"), bytes)
                    }
                }
            }
        } finally { scene.close() }
    }
}
