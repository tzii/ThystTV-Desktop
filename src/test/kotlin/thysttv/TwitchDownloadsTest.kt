package thysttv

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class MediaPlaylistTest {
    private val base = "https://cdn.example/a/chunked/index.m3u8"

    @Test fun readsSegmentsTimesAndTheInitPart() {
        val list = parseMediaPlaylist("""
            #EXTM3U
            #EXT-X-MAP:URI="init-0.mp4"
            #EXT-X-PROGRAM-DATE-TIME:2026-12-18T10:00:00.500Z
            #EXTINF:10.000,
            0.mp4
            #EXTINF:9.5,live
            1-unmuted.mp4
            #EXTINF:2,Ad break
            https://ads.example/x.ts?token=secret
            #EXT-X-ENDLIST
        """.trimIndent(), base)
        assertTrue(list.ended)
        assertEquals(21_500, list.millis)
        assertEquals(listOf("https://cdn.example/a/chunked/0.mp4", "https://cdn.example/a/chunked/1-muted.mp4", "https://ads.example/x.ts?token=secret"), list.segments.map { it.url })
        assertEquals("https://cdn.example/a/chunked/init-0.mp4", list.segments[0].init)
        assertEquals(listOf("", "live", "Ad break"), list.segments.map { it.title })
        assertEquals(10_000, list.segments[1].at!! - list.segments[0].at!!)
        assertFalse("secret" in list.segments[2].toString())
    }

    @Test fun refusesWhatWouldBeSavedBroken() {
        for (bad in listOf("<html>", "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:1,\n0.ts", "#EXTM3U\n#EXTINF:1,\n#EXT-X-BYTERANGE:10@0\n0.ts",
            "#EXTM3U\n#EXTINF:1,\nhttp://cdn.example/0.ts", "#EXTM3U\n#EXT-X-MAP:URI=\"i.mp4\",BYTERANGE=\"10@0\"\n#EXTINF:1,\n0.mp4"))
            assertFailsWith<PlaybackUnavailable>(bad) { parseMediaPlaylist(bad, base) }
    }

    @Test fun picksWholeSegmentsAroundTheRange() {
        val segments = List(5) { MediaSegment("https://x/$it.ts", 10_000, "", null, null) }
        fun pick(from: Long, to: Long) = selectSegments(segments, from, to)?.let { listOf(it.first.toLong(), it.count.toLong(), it.startMillis, it.millis) }
        assertEquals(listOf(0L, 5L, 0L, 50_000L), pick(0, 50_000))
        assertEquals(listOf(1L, 2L, 10_000L, 20_000L), pick(19_999, 20_001))
        assertEquals(listOf(1L, 1L, 10_000L, 10_000L), pick(10_000, 20_000))
        assertNull(pick(50_000, 60_000))
        assertNull(pick(20_000, 20_000))
    }
}

/** Runs the real downloader against an in-memory Twitch. */
class TwitchDownloadsTest {
    private val video = HelixItem(HelixKind.VIDEO, "123", "Finals: A/B?", broadcasterId = "7", login = "alpha", vodDurationMillis = 50_000, gameId = "1", gameName = "Chess")
    private val stream = HelixItem(HelixKind.STREAM, "s1", "Alpha", broadcasterId = "7", login = "alpha", live = true)
    private val files = ConcurrentHashMap<String, () -> ByteArray>()
    private val requests = ConcurrentHashMap<String, AtomicInteger>()
    @Volatile private var offline = false
    @Volatile private var listed = true
    private val drops = AtomicInteger()
    private val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,FRAME-RATE=60\nhttps://cdn.example/hi/index.m3u8\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=852x480,FRAME-RATE=30\nhttps://cdn.example/lo/index.m3u8\n"

    private val gql = TwitchGql(post = { body ->
        if (drops.getAndUpdate { maxOf(0, it - 1) } > 0) throw IOException("no network")
        HelixReply(200, when {
            "users(ids" in body -> """{"data":{"users":[{"stream":${if (!listed) "null" else """{"id":"71","broadcaster":{"id":"7","login":"alpha","displayName":"Alpha"}}"""}}]}}"""
            "PlaybackAccessToken" in body -> """{"data":{"streamPlaybackAccessToken":{"signature":"s","value":"v"},"videoPlaybackAccessToken":{"signature":"s","value":"v"}}}"""
            "\"cursor\"" in body -> comments(null, 29 to "late", 41 to "after the end")
            else -> comments("next", 8 to "before", 12 to "hello", 20 to "Kappa wow")
        })
    })

    private fun comments(next: String?, vararg rows: Pair<Int, String>) = buildJsonObject {
        putJsonObject("data") { putJsonObject("video") { putJsonObject("comments") {
            putJsonArray("edges") {
                for ((at, text) in rows) addJsonObject {
                    put("cursor", next ?: "end")
                    putJsonObject("node") {
                        put("id", "m$at"); put("contentOffsetSeconds", at)
                        putJsonObject("commenter") { put("id", "9"); put("login", "bob"); put("displayName", "Bob") }
                        putJsonObject("message") {
                            put("userColor", "#FF8800")
                            putJsonArray("userBadges") { addJsonObject { put("setID", "moderator"); put("version", "1") } }
                            putJsonArray("fragments") {
                                if (text.startsWith("Kappa")) { addJsonObject { put("text", "Kappa"); putJsonObject("emote") { put("emoteID", "25") } }; addJsonObject { put("text", text.removePrefix("Kappa")) } }
                                else addJsonObject { put("text", text) }
                            }
                        }
                    }
                }
            }
            putJsonObject("pageInfo") { put("hasNextPage", next != null) }
        } } }
    }.toString()

    private fun test(block: suspend CoroutineScope.(Path, (TwitchDownloadStore?) -> TwitchDownloads) -> Unit) = runBlocking {
        val folder = Files.createTempDirectory("thysttv-download")
        val work = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            withTimeout(20_000) {
                block(folder) { store ->
                    TwitchDownloads(work, store, gql, TwitchStreams(gql) { if (offline) HelixReply(404, "[]") else HelixReply(200, master) }, fetch = { url, _, write ->
                        requests.getOrPut(url) { AtomicInteger() }.incrementAndGet()
                        val data = (files[url] ?: throw IOException("HTTP 404"))()
                        write(data, data.size)
                    }, liveChat = { chat }, retryMillis = 1, pollMillis = 5, waitMillis = 5)
                }
            }
        } finally {
            work.coroutineContext[Job]!!.cancelAndJoin()
            folder.toFile().deleteRecursively()
        }
    }

    private val chatSaved = CompletableDeferred<Unit>()
    /** Says something once the first part is saved, which is what asking for the next one means. */
    private var chat: Flow<TwitchChatState> = flow {
        while (requests["https://cdn.example/live/2.ts"] == null) delay(1)
        emit(TwitchChatState("Connected", listOf(
            TwitchChatLine("a", "9", "Bob", "hi there", null, 0xFF8800, "MOD", badges = listOf("moderator/1"))), online = true))
        chatSaved.complete(Unit)
        awaitCancellation()
    }
    private fun afterChat(part: () -> ByteArray): () -> ByteArray = { runBlocking { chatSaved.await() }; part() }

    private suspend fun TwitchDownload.reaches(vararg wanted: DownloadStatus) { while (status !in wanted) delay(2) }
    private fun vod(count: Int, init: String? = null) {
        val extension = if (init == null) "ts" else "mp4"
        val text = "#EXTM3U\n" + (init?.let { "#EXT-X-MAP:URI=\"$it\"\n" } ?: "") + (0 until count).joinToString("") { "#EXTINF:10.000,\n$it.$extension\n" } + "#EXT-X-ENDLIST"
        files["https://cdn.example/lo/index.m3u8"] = { text.toByteArray() }
        for (i in 0 until count) files["https://cdn.example/lo/$i.$extension"] = { "[$i]".toByteArray() }
        init?.let { files["https://cdn.example/lo/$it"] = { "<init>".toByteArray() } }
    }

    @Test fun savesTheChosenPartInOrderWithItsChat() = test { folder, create ->
        vod(5, "init.mp4")
        val download = create(null).start(DownloadRequest(video, "480p", 12_000, 35_000), folder)
        download.reaches(DownloadStatus.Done, DownloadStatus.Failed)
        assertEquals(DownloadStatus.Done, download.status, download.message)
        assertEquals("alpha - Finals A B [v123 0h00m12s-0h00m35s].mp4", download.file!!.fileName.toString())
        assertEquals("<init>[1][2][3]", Files.readString(download.file!!))
        assertEquals(1f, download.fraction)
        assertEquals(2, Files.list(folder).use { it.count() }, "Only the video and its chat remain")
        // The file starts with the part at 0:10, so the chat does too.
        val replay = ImportedChatReplay.open(download.chatFile!!, images = true)
        assertEquals(3, replay.messageCount)
        assertEquals("7", replay.channelId)
        val lines = replay.visible(replay.window(19_000))
        assertEquals(listOf(2_000L to "hello", 10_000L to "Kappa wow", 19_000L to "late"), lines.map { it.replayPositionMs to it.text })
        assertEquals(listOf(ChatEmoteSpan(0, 5, "25")), lines[1].emotes)
        assertEquals("MOD", lines[0].badge)
        assertEquals(listOf("moderator/1"), lines[0].badges)
        assertEquals(0xFF8800, lines[0].color)
    }

    @Test fun continuesWhereItStoppedAfterARestart() = test { folder, create ->
        vod(40)
        val gate = CompletableDeferred<Unit>()
        files["https://cdn.example/lo/20.ts"] = { runBlocking { withTimeoutOrNull(300) { gate.await() } }; throw IOException("gone") }
        val store = TwitchDownloadStore(folder.resolve("list.json"))
        val first = create(store).start(DownloadRequest(video, "480p", chat = false), folder)
        first.reaches(DownloadStatus.Failed)
        first.job!!.join()
        assertEquals("The connection to Twitch was lost. Resume to continue.", first.message)
        assertEquals(20 * 10_000L, first.savedMillis)
        files["https://cdn.example/lo/20.ts"] = { "[20]".toByteArray() }
        requests.clear()
        val again = create(store)
        val restored = again.all.single()
        assertEquals(DownloadStatus.Failed, restored.status)
        assertEquals(.5f, restored.fraction)
        again.resume(restored)
        restored.reaches(DownloadStatus.Done)
        assertEquals((0 until 40).joinToString("") { "[$it]" }, Files.readString(restored.file!!))
        assertNull(requests["https://cdn.example/lo/19.ts"], "Finished parts aren't fetched again")
    }

    @Test fun aShorterPlaylistCannotReplaceAPartialDownloadOrChangeItsEnd() = test { folder, create ->
        vod(8)
        files["https://cdn.example/lo/4.ts"] = { throw IOException("gone") }
        val store = TwitchDownloadStore(folder.resolve("queue.json"))
        val first = create(store).start(DownloadRequest(video, "480p", chat = false), folder)
        first.job!!.join()
        assertEquals(DownloadStatus.Failed, first.status)
        val saved = first.mark
        assertEquals(4, saved.parts)
        // The first playlist is shorter than the prefix. The second covers the prefix but not the end.
        for (count in listOf(3, 6, 8)) {
            vod(count)
            if (count == 8) {
                val url = "https://cdn.example/lo/index.m3u8"
                val changed = files.getValue(url)().decodeToString().replaceFirst("10.000", "12.000")
                files[url] = { changed.toByteArray() }
            }
            val queue = create(store)
            val retry = queue.all.single()
            queue.resume(retry)
            retry.job!!.join()
            assertEquals(DownloadStatus.Failed, retry.status)
            assertNull(retry.file)
            assertEquals(saved, retry.mark)
            assertEquals(80_000L, retry.to)
            assertEquals("[0][1][2][3]", Files.readString(retry.part))
        }
        vod(8)
        requests.clear()
        val queue = create(store)
        val retry = queue.all.single()
        queue.resume(retry)
        retry.job!!.join()
        assertEquals(DownloadStatus.Done, retry.status, retry.message)
        assertEquals("[0][1][2][3][4][5][6][7]", Files.readString(assertNotNull(retry.file)))
        assertNull(requests["https://cdn.example/lo/3.ts"])
    }

    private suspend fun interruptVideo(queue: TwitchDownloads, folder: Path, request: DownloadRequest, failAt: Int, parts: Int): TwitchDownload {
        vod(8)
        // A parallel fetch must not fail before the writer has committed the intended prefix.
        val written = CompletableDeferred<Unit>()
        files["https://cdn.example/lo/$failAt.ts"] = {
            runBlocking { withTimeoutOrNull(5_000) { written.await() } }
            throw IOException("gone")
        }
        val first = queue.start(request, folder)
        try {
            while (first.active && first.mark.parts < parts) delay(2)
        } finally {
            written.complete(Unit)
        }
        first.job!!.join()
        assertEquals(DownloadStatus.Failed, first.status)
        assertEquals(parts, first.mark.parts)
        return first
    }

    @Test fun aRequestedEndPastTheVideoResumesAtTheOriginalPlaylistLength() = test { folder, create ->
        val store = TwitchDownloadStore(folder.resolve("queue.json"))
        interruptVideo(create(store), folder, DownloadRequest(video, "480p", to = 90_000, chat = false), failAt = 4, parts = 4)
        vod(8)
        requests.clear()
        val queue = create(store)
        val retry = queue.all.single()
        queue.resume(retry)
        retry.job!!.join()
        assertEquals(DownloadStatus.Done, retry.status, retry.message)
        assertEquals(80_000L, retry.to)
        assertEquals("[0][1][2][3][4][5][6][7]", Files.readString(assertNotNull(retry.file)))
        assertNull(requests["https://cdn.example/lo/3.ts"])
    }

    @Test fun equalPrefixDurationCannotHideAShiftBeforeTheSelectedRange() = test { folder, create ->
        val store = TwitchDownloadStore(folder.resolve("queue.json"))
        val request = DownloadRequest(video, "480p", 15_000, 60_000, chat = false)
        val first = interruptVideo(create(store), folder, request, failAt = 3, parts = 2)
        vod(8)
        val url = "https://cdn.example/lo/index.m3u8"
        val shifted = files.getValue(url)().decodeToString().replaceFirst("10.000", "12.000")
        files[url] = { shifted.toByteArray() }
        val queue = create(store)
        val retry = queue.all.single()
        queue.resume(retry)
        retry.job!!.join()
        assertEquals(DownloadStatus.Failed, retry.status)
        assertEquals(first.mark, retry.mark)
        assertEquals("[1][2]", Files.readString(retry.part))
        vod(8)
        queue.resume(retry)
        retry.job!!.join()
        assertEquals(DownloadStatus.Done, retry.status, retry.message)
        assertEquals("[1][2][3][4][5]", Files.readString(assertNotNull(retry.file)))
    }

    @Test fun legacyPartialVideosResumeOnlyWithAKnownSegmentOrigin() = test { folder, create ->
        val store = TwitchDownloadStore(folder.resolve("queue.json"))
        vod(8)
        fun old(id: String, from: Long, to: Long, length: Long, content: String) =
            TwitchDownload(id, DownloadRequest(video, "480p", from, to, chat = false), folder.resolve(id)).apply {
                status = DownloadStatus.Paused
                totalMillis = length
                mark = DownloadMark(2, 6, 20_000)
                Files.writeString(part, content)
            }
        assertTrue(store.save(listOf(old("full", 0, 90_000, 80_000, "[0][1]"), old("slice", 15_000, 60_000, 50_000, "[1][2]"))))
        val queue = create(store)
        val (full, slice) = queue.all
        for (retry in queue.all) {
            queue.resume(retry)
            retry.job!!.join()
        }
        assertEquals(DownloadStatus.Done, full.status, full.message)
        assertEquals("[0][1][2][3][4][5][6][7]", Files.readString(assertNotNull(full.file)))
        assertEquals(DownloadStatus.Failed, slice.status)
        assertEquals("[1][2]", Files.readString(slice.part))
    }

    @Test fun pausingKeepsPartsAndDeletingRemovesThem() = test { folder, create ->
        vod(40)
        val held = CompletableDeferred<Unit>()
        files["https://cdn.example/lo/10.ts"] = { runBlocking { held.await() }; "[10]".toByteArray() }
        val downloads = create(null)
        val download = downloads.start(DownloadRequest(video, "480p", chat = false), folder)
        while (download.mark.parts < 10) delay(2)
        downloads.stop(download)
        assertEquals(DownloadStatus.Paused, download.status)
        held.complete(Unit)
        downloads.resume(download)
        download.reaches(DownloadStatus.Done)
        assertEquals((0 until 40).joinToString("") { "[$it]" }, Files.readString(download.file!!))
        downloads.remove(download)
        assertTrue(Files.exists(download.file!!), "A finished video stays")

        files["https://cdn.example/lo/10.ts"] = { throw IOException("gone") }
        val broken = downloads.start(DownloadRequest(video, "480p", chat = false), folder)
        assertEquals("${download.target.fileName} (2)", broken.target.fileName.toString())
        broken.reaches(DownloadStatus.Failed)
        assertTrue(Files.exists(broken.part))
        downloads.remove(broken)
        while (Files.exists(broken.part)) delay(2)
    }

    private fun liveParts(range: IntRange, adAt: Int? = null, ended: Boolean = false) = "#EXTM3U\n" + range.joinToString("") {
        "#EXT-X-PROGRAM-DATE-TIME:2026-12-18T10:00:%02d.000Z\n#EXTINF:2.000,${if (it == adAt) "Amazon|1" else "live"}\nhttps://cdn.example/live/$it.ts\n".format(it * 2)
    } + if (ended) "#EXT-X-ENDLIST" else ""

    @Test fun recordsALiveStreamWithoutAdsOrRepeatedParts() = test { folder, create ->
        for (i in 0..9) files["https://cdn.example/live/$i.ts"] = { "[$i]".toByteArray() }
        files.remove("https://cdn.example/live/5.ts")
        files["https://cdn.example/live/7.ts"] = afterChat { "[7]".toByteArray() }
        val polls = AtomicInteger()
        files["https://cdn.example/hi/index.m3u8"] = {
            when (val poll = polls.getAndIncrement()) {
                0 -> liveParts(0..2, adAt = 0)
                1 -> throw IOException("dropped")
                in 2..6 -> liveParts(1..4)
                else -> liveParts(3..7, ended = poll > 8)
            }.toByteArray()
        }
        val download = create(null).start(DownloadRequest(stream), folder)
        download.reaches(DownloadStatus.Done, DownloadStatus.Failed)
        assertEquals("[1][2][3][4][6][7]", Files.readString(download.file!!), download.message)
        assertEquals(12_000, download.savedMillis)
        val replay = ImportedChatReplay.open(assertNotNull(download.chatFile))
        assertEquals("hi there", replay.visible(replay.window(12_000)).single().text)
    }

    @Test fun aDiskProbeDuringChatCleanupCannotClaimANaturalEnd() = test { folder, create ->
        val cleaning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        chat = flow {
            try {
                chatSaved.complete(Unit)
                awaitCancellation()
            } finally {
                cleaning.complete(Unit)
                withContext(NonCancellable) { release.await() }
            }
        }
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..0, ended = true).toByteArray() }
        files["https://cdn.example/live/0.ts"] = afterChat { "[0]".toByteArray() }
        var space = Long.MAX_VALUE
        val guard = AlwaysRecord(create(null), { listOf(stream) }, {}, space = { space })
        val recording = guard.look(listOf(assertNotNull(channelOf(stream))), "best", folder).single()
        try {
            cleaning.await()
            assertEquals(DownloadStatus.Running, recording.status)
            space = 0L
            guard.look(emptyList(), "best", folder)
        } finally {
            release.complete(Unit)
        }
        recording.job!!.join()
        assertEquals(DownloadStatus.Done, recording.status)
        assertFalse(recording.stop.isCompleted)
        assertNull(recording.message)
    }

    @Test fun theDiskStopReasonIsVisibleAtWakeupAndAfterRestart() = test { folder, create ->
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..0).toByteArray() }
        files["https://cdn.example/live/0.ts"] = { "[0]".toByteArray() }
        val queue = TwitchDownloadStore(folder.resolve("queue.json"))
        val atWakeup = TwitchDownloadStore(folder.resolve("at-wakeup.json"))
        val downloads = create(queue)
        var space = Long.MAX_VALUE
        val guard = AlwaysRecord(downloads, { listOf(stream) }, {}, space = { space })
        val recording = guard.look(listOf(assertNotNull(channelOf(stream))), "best", folder).single()
        while (recording.mark.savedMillis == 0L) delay(2)
        // Model the fastest possible final save, before the caller of complete() resumes.
        recording.stop.invokeOnCompletion { atWakeup.save(downloads.all) }
        space = 0L
        guard.look(emptyList(), "best", folder)
        recording.job!!.join()
        val warning = tr("The disk is almost full, so the recording ended there.")
        assertEquals(warning, atWakeup.load().single().message)
        val restored = create(queue).all.single()
        assertEquals(DownloadStatus.Done, restored.status)
        assertEquals(warning, restored.message)
    }

    @Test fun waitingCostsNothingAndTheExactBoundaryClosesMediaAndChat() = test { folder, create ->
        listed = false
        val store = TwitchDownloadStore(folder.resolve("queue.json"))
        val downloads = create(store)
        val channel = assertNotNull(channelOf(stream))
        val download = downloads.start(DownloadRequest(channel, wait = true, limit = RecordingLimit.HalfHour), folder)
        drops.set(2)
        while (drops.get() != 0) delay(2)
        assertTrue(download.idle)
        assertEquals(0L, download.savedMillis)
        assertTrue(downloadState(download).contains("30 min"))
        assertFalse(Files.exists(download.part))
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..4, adAt = 0).replace("EXTINF:2.000", "EXTINF:900").toByteArray() }
        files["https://cdn.example/live/1.ts"] = { "[1]".toByteArray() }
        files["https://cdn.example/live/2.ts"] = afterChat { "[2]".toByteArray() }
        listed = true
        download.job!!.join()
        assertEquals(DownloadStatus.Done, download.status, download.message)
        assertEquals("[1][2]", Files.readString(assertNotNull(download.file)))
        assertEquals(1_800_000L, download.savedMillis)
        assertTrue(download.limitReached && download.stop.isCompleted)
        assertTrue(downloadState(download).contains("Limit reached"))
        assertFalse(Files.exists(download.part) || Files.exists(download.chatPart))
        assertFalse("https://cdn.example/live/3.ts" in requests.keys)
        val sidecar = Json.parseToJsonElement(Files.readString(assertNotNull(download.chatFile))).jsonObject
        assertEquals(900, sidecar.getValue("comments").jsonArray.single().jsonObject.getValue("contentOffsetSeconds").jsonPrimitive.int)
        val reopened = create(store)
        val loaded = reopened.all.single()
        assertEquals(RecordingLimit.HalfHour, loaded.request.limit)
        assertEquals("71", loaded.streamId)
        assertTrue(loaded.limitReached)
        val always = AlwaysRecord(reopened, { listOf(stream.copy(id = "71")) }, { error("already capped") }, space = { Long.MAX_VALUE })
        assertTrue(always.look(listOf(channel), "best", folder).isEmpty())
        reopened.remove(loaded)
        assertTrue(always.look(listOf(channel), "best", folder).isEmpty())
    }

    @Test fun aCappedWaitFromAnOldStreamCardKeepsTheActualBroadcastAfterRestart() = test { folder, create ->
        val store = TwitchDownloadStore(folder.resolve("queue.json"))
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..1, ended = true).replace("EXTINF:2.000", "EXTINF:1800").toByteArray() }
        files["https://cdn.example/live/0.ts"] = { "[0]".toByteArray() }
        val download = create(store).start(DownloadRequest(stream, chat = false, wait = true, limit = RecordingLimit.HalfHour), folder)
        download.job!!.join()
        assertEquals(DownloadStatus.Done, download.status, download.message)
        assertEquals("s1", download.item.id)
        assertEquals("71", download.streamId)
        assertTrue(download.limitReached)
        val restored = create(store)
        assertEquals("71", restored.all.single().streamId)
        val always = AlwaysRecord(restored, { listOf(stream.copy(id = "71")) }, { error("already capped") }, space = { Long.MAX_VALUE })
        assertTrue(always.look(listOf(assertNotNull(channelOf(stream))), "best", folder).isEmpty())
    }

    @Test fun aReconnectSkipsGapsAndRepeatedPartsAndFinishesTheCrossingSegment() = test { folder, create ->
        val polls = AtomicInteger()
        files["https://cdn.example/hi/index.m3u8"] = {
            when (polls.getAndIncrement()) {
                0 -> liveParts(0..1)
                in 1..3 -> { drops.set(2); throw IOException("offline") }
                else -> liveParts(1..6)
            }.replace("EXTINF:2.000", "EXTINF:899.5").toByteArray()
        }
        // Part 2 is unavailable. Neither it nor the repeated part 1 uses any of the hour.
        for (i in listOf(0, 1, 3, 4, 5, 6)) files["https://cdn.example/live/$i.ts"] = { "[$i]".toByteArray() }
        val download = create(null).start(DownloadRequest(stream, chat = false, limit = RecordingLimit.Hour), folder)
        download.job!!.join()
        assertEquals(DownloadStatus.Done, download.status, download.message)
        assertEquals(0, drops.get())
        assertEquals(4_497_500L, download.savedMillis)
        assertEquals("[0][1][3][4][5]", Files.readString(assertNotNull(download.file)))
        assertFalse("https://cdn.example/live/6.ts" in requests.keys)
        assertTrue(download.limitReached)
        assertNull(download.chatFile)
    }

    @Test fun aRetryUsesOnlyTheRemainingTimeAndThenLeavesTheNextBroadcastAlone() = test { folder, create ->
        val store = TwitchDownloadStore(folder.resolve("queue.json"))
        val downloads = create(store)
        var live = stream
        var now = 0L
        val always = AlwaysRecord(downloads, { listOf(live) }, {}, { now }, { Long.MAX_VALUE })
        suspend fun look() = always.look(listOf(assertNotNull(channelOf(stream))), "best", folder, mapOf("7" to RecordingLimit.TwoHours))
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..0, ended = true).replace("EXTINF:2.000", "EXTINF:3600").toByteArray() }
        files["https://cdn.example/live/0.ts"] = { "[0]".toByteArray() }
        val first = look().single()
        first.job!!.join()
        assertFalse(first.limitReached)
        assertTrue(look().isEmpty())
        now += AlwaysRecord.AGAIN_MS
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(1..3).replace("EXTINF:2.000", "EXTINF:3600").toByteArray() }
        for (i in 1..3) files["https://cdn.example/live/$i.ts"] = { "[$i]".toByteArray() }
        val retry = look().single()
        retry.job!!.join()
        assertEquals(3_600_000L, retry.request.previousMillis)
        assertEquals("[1]", Files.readString(assertNotNull(retry.file)))
        assertTrue(store.load().first().limitReached)
        repeat(3) {
            now += AlwaysRecord.AGAIN_MS * 10
            assertTrue(look().isEmpty())
        }
        live = stream.copy(id = "s2")
        val next = look().single()
        next.job!!.join()
        assertEquals(0L, next.request.previousMillis)
        assertEquals("[1][2]", Files.readString(assertNotNull(next.file)))
        assertTrue(next.limitReached)
    }

    @Test fun aRecordingOutlivesAShortNetworkOutage() = test { folder, create ->
        for (i in 0..5) files["https://cdn.example/live/$i.ts"] = { "[$i]".toByteArray() }
        val polls = AtomicInteger()
        files["https://cdn.example/hi/index.m3u8"] = {
            when (polls.getAndIncrement()) {
                0 -> liveParts(0..2)
                in 1..3 -> { drops.set(5); throw IOException("no network") }
                else -> liveParts(1..5, ended = true)
            }.toByteArray()
        }
        val download = create(null).start(DownloadRequest(stream, chat = false), folder)
        download.reaches(DownloadStatus.Done, DownloadStatus.Failed)
        assertEquals(0, drops.get(), "Asking Twitch for the stream failed as well")
        assertEquals("[0][1][2][3][4][5]", Files.readString(download.file!!), download.message)
    }

    @Test fun aRecordingThatFailsKeepsWhatItHas() = test { folder, create ->
        for (i in 0..1) files["https://cdn.example/live/$i.ts"] = { "[$i]".toByteArray() }
        files["https://cdn.example/live/2.ts"] = afterChat { error("disk full") }
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..2).toByteArray() }
        val download = create(null).start(DownloadRequest(stream), folder)
        download.reaches(DownloadStatus.Done, DownloadStatus.Failed)
        assertEquals(DownloadStatus.Done, download.status)
        assertEquals("[0][1]", Files.readString(download.file!!))
        assertNotNull(download.message)
        assertNotNull(download.chatFile)
        assertFalse(Files.exists(download.part))
    }

    @Test fun startsOverWhenTheSavedPartIsTooShort() = test { folder, create ->
        vod(40)
        files["https://cdn.example/lo/20.ts"] = { throw IOException("gone") }
        val downloads = create(null)
        val download = downloads.start(DownloadRequest(video, "480p", chat = false), folder)
        download.reaches(DownloadStatus.Failed)
        download.job!!.join()
        Files.writeString(download.part, "[0]")
        files["https://cdn.example/lo/20.ts"] = { "[20]".toByteArray() }
        downloads.resume(download)
        download.reaches(DownloadStatus.Done)
        assertEquals((0 until 40).joinToString("") { "[$it]" }, Files.readString(download.file!!))
    }

    @Test fun stoppingARecordingKeepsIt() = test { folder, create ->
        for (i in 0..2) files["https://cdn.example/live/$i.ts"] = { "[$i]".toByteArray() }
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..2).toByteArray() }
        val downloads = create(null)
        val download = downloads.start(DownloadRequest(stream), folder)
        while (download.savedMillis < 6_000) delay(2)
        assertTrue(downloads.recording)
        downloads.finishRecordings()
        assertEquals(DownloadStatus.Done, download.status, "The file is complete before the app closes")
        assertEquals("[0][1][2]", Files.readString(download.file!!))
        assertFalse(downloads.recording)
        // The same channel while it is offline.
        offline = true
        val none = downloads.start(DownloadRequest(stream), folder)
        none.reaches(DownloadStatus.Failed)
        assertEquals("This channel is offline.", none.message)
    }

    @Test fun aChannelPageStopBetweenPollsKeepsTheBroadcastIdWithoutACap() = test { folder, create ->
        files["https://cdn.example/hi/index.m3u8"] = { liveParts(0..0).toByteArray() }
        files["https://cdn.example/live/0.ts"] = { "[0]".toByteArray() }
        val downloads = create(null)
        val channel = assertNotNull(channelOf(stream))
        val manual = downloads.start(DownloadRequest(channel, chat = false), folder)
        while (manual.mark.savedMillis == 0L) delay(2)
        downloads.stop(manual)
        manual.job!!.join()
        assertEquals(DownloadStatus.Done, manual.status)
        assertEquals("71", manual.streamId)
        val guard = AlwaysRecord(downloads, { listOf(stream.copy(id = "71")) }, { error("already stopped") }, space = { Long.MAX_VALUE })
        assertTrue(guard.look(listOf(channel), "best", folder).isEmpty())
    }

    @Test fun aRecordingCanWaitForTheChannel() = test { folder, create ->
        files["https://cdn.example/live/0.ts"] = { "[0]".toByteArray() }
        // The network fails right after the channel goes live, longer than someone who is there would wait.
        val polls = AtomicInteger()
        files["https://cdn.example/hi/index.m3u8"] = {
            if (polls.getAndIncrement() < 12) throw IOException("no network")
            liveParts(0..0, ended = true).toByteArray()
        }
        offline = true
        listed = false
        val store = TwitchDownloadStore(folder.resolve("list.json"))
        val downloads = create(store)
        val request = DownloadRequest(HelixItem(HelixKind.CHANNEL, "7", "Alpha", broadcasterId = "7", login = "alpha"), chat = false, wait = true)
        val download = downloads.start(request, folder)
        val given = downloads.start(request, folder)
        drops.set(3)
        while (drops.get() > 0) delay(2)
        // Listed, but not playable yet.
        listed = true
        delay(50)
        assertTrue(download.idle && download.active && downloads.recording)
        assertEquals("Waiting for the channel to go live", downloadState(download))
        assertFalse(Files.exists(download.part), "Nothing is written while it waits")
        downloads.stop(given)
        given.reaches(DownloadStatus.Failed)
        assertEquals("Stopped before the channel went live.", given.message)
        assertTrue(store.load().all { it.request.wait })
        offline = false
        download.reaches(DownloadStatus.Done, DownloadStatus.Failed)
        assertEquals("[0]", Files.readString(download.file!!), download.message)
    }

    @Test fun anOlderActiveRecordingSurvivesAFullHistoryAndCanBeRecovered() = test { folder, create ->
        val queue = TwitchDownloadStore(folder.resolve("queue.json"))
        val recording = TwitchDownload("live", DownloadRequest(stream), folder.resolve("live")).apply {
            status = DownloadStatus.Running
            mark = DownloadMark(0, 3, 2_000)
        }
        Files.writeString(recording.part, "abc")
        val history = List(300) { index ->
            TwitchDownload("recent$index", DownloadRequest(video), folder.resolve("recent$index")).apply {
                status = DownloadStatus.Done
            }
        }
        assertTrue(queue.save(history + recording))
        val restored = create(queue).all
        assertEquals(300, restored.size)
        assertEquals(history.take(299).map { it.id }, restored.dropLast(1).map { it.id })
        val recovered = restored.last()
        assertEquals("live", recovered.id)
        assertEquals(DownloadStatus.Done, recovered.status)
        assertEquals("abc", Files.readString(assertNotNull(recovered.file)))
        assertFalse(Files.exists(recording.part))
    }

    @Test fun completedHistoryCannotDisplaceAnActiveVideoWhenARecordingNeedsASlot() = test { folder, create ->
        val queue = TwitchDownloadStore(folder.resolve("queue.json"))
        val history = List(299) { index ->
            TwitchDownload("done$index", DownloadRequest(video), folder.resolve("done$index")).apply {
                status = DownloadStatus.Done
            }
        }
        val partial = TwitchDownload("vod", DownloadRequest(video, "480p", chat = false), folder.resolve("vod")).apply {
            status = DownloadStatus.Running
            mark = DownloadMark(1, 3, 10_000)
        }
        val recording = TwitchDownload("live", DownloadRequest(stream), folder.resolve("live")).apply {
            status = DownloadStatus.Running
            mark = DownloadMark(0, 3, 2_000)
        }
        Files.writeString(partial.part, "[0]")
        Files.writeString(recording.part, "abc")
        assertTrue(queue.save(history + partial + recording))
        val restored = create(queue).all
        assertEquals(history.take(298).map { it.id } + listOf("vod", "live"), restored.map { it.id })
        val saved = restored[298]
        assertEquals(DownloadStatus.Paused, saved.status)
        assertEquals(partial.mark, saved.mark)
        assertEquals("[0]", Files.readString(saved.part))
        assertEquals("abc", Files.readString(assertNotNull(restored.last().file)))
    }

    @Test fun aRecordingInterruptedByClosingTheAppIsKept() = test { folder, create ->
        val store = TwitchDownloadStore(folder.resolve("list.json"))
        val running = TwitchDownload("x", DownloadRequest(stream), folder.resolve("alpha - now")).apply { status = DownloadStatus.Running; mark = DownloadMark(0, 3, 2_000) }
        val empty = TwitchDownload("y", DownloadRequest(stream), folder.resolve("alpha - later")).apply { status = DownloadStatus.Running }
        Files.writeString(running.part, "abc")
        ChatExport(running.chatPart, stream, "", 0).use { out ->
            for (i in 0..2) out.add(TwitchChatLine("m$i", "9", "Bob", "say \",{\"id\":\" $i", null, null, null), i.toLong())
        }
        // Writing stopped in the middle of the last message.
        Files.write(running.chatPart, Files.readAllBytes(running.chatPart).let { it.copyOf(it.size - 30) })
        assertTrue(store.save(listOf(running, empty)))
        val (kept, failed) = create(store).all
        assertEquals(DownloadStatus.Done, kept.status)
        assertEquals("abc", Files.readString(kept.file!!))
        val replay = ImportedChatReplay.open(assertNotNull(kept.chatFile))
        assertEquals(listOf("say \",{\"id\":\" 0", "say \",{\"id\":\" 1"), replay.visible(replay.window(5_000)).map { it.text })
        assertFalse(Files.exists(kept.chatPart))
        assertEquals(DownloadStatus.Failed, failed.status)
        // Every later start knows it too, even when the first one couldn't write it down.
        assertEquals(kept.file, create(store).all.first().file)
        assertTrue(store.save(listOf(running, empty)))
        assertEquals(Triple(DownloadStatus.Done, kept.file, kept.chatFile), create(store).all.first().let { Triple(it.status, it.file, it.chatFile) })
        Files.writeString(folder.resolve("list.json"), """{"format":"thysttv-twitch-downloads/1","items":[7,{"id":"z"},{"id":"z","status":"Done","target":"relative","item":{}}]}""")
        assertEquals(emptyList(), store.load())
    }

    @Test fun namesAreSafeAndDontRevealHiddenTitles() {
        val at = LocalDateTime.of(2026, 12, 18, 9, 5)
        assertEquals("alpha - 2026-12-18 09.05", downloadName(DownloadRequest(stream), false, at))
        assertEquals("alpha - [v123]", downloadName(DownloadRequest(video), true, at))
        assertEquals("alpha - Finals A B [v123]", downloadName(DownloadRequest(video), false, at))
        val long = downloadName(DownloadRequest(video.copy(title = "..\\..\\" + "x".repeat(400))), false, at)
        assertTrue(long.length < 130 && '\\' !in long, long)
    }

    @Test fun readsTimesTheWayPeopleWriteThem() {
        assertEquals(3_723_000, parseClock("1:02:03"))
        assertEquals(3_723_000, parseClock(" 62:03 "))
        assertEquals(90_000, parseClock("90"))
        for (bad in listOf("", "1:99", "a", "1:2:3:4", "-5", "1:")) assertNull(parseClock(bad), bad)
        assertEquals("1:02:03", clockText(3_723_999))
    }
}
