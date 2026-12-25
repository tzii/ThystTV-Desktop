package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.BasicStroke
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

private data class SettingsShot(val name: String, val theme: ThemeChoice, val group: SettingsGroup, val width: Int)

/**
 * Deterministic offscreen UI gallery for visual hill-climbing and design council reviews.
 * Runs only when THYSTTV_GALLERY is set to an output directory.
 */
@OptIn(ExperimentalComposeUiApi::class)
class UiGalleryTest {

    private val fixedNow = Instant.parse("2026-12-20T20:00:00Z").toEpochMilli()
    private val fixedDate = LocalDate.of(2026, 12, 20)

    private data class CaptureSpec(
        val file: String,
        val screen: String,
        val state: String,
        val theme: ThemeChoice,
        val width: Int,
        val height: Int,
        val scale: Float = 1f,
        val description: String,
    )

    private fun makeStreamThumb(seed: Int, width: Int = 640, height: Int = 360): ImageBitmap {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val palettes = listOf(
                Pair(java.awt.Color(0x28, 0x1E, 0x4E), java.awt.Color(0xD4, 0x6A, 0x92)),
                Pair(java.awt.Color(0x0E, 0x26, 0x3D), java.awt.Color(0x24, 0x9E, 0xA0)),
                Pair(java.awt.Color(0x24, 0x16, 0x38), java.awt.Color(0x6D, 0x4A, 0xFF)),
                Pair(java.awt.Color(0x2E, 0x18, 0x1B), java.awt.Color(0xE0, 0x6D, 0x3B)),
                Pair(java.awt.Color(0x11, 0x29, 0x24), java.awt.Color(0x2E, 0xB8, 0x86)),
                Pair(java.awt.Color(0x1D, 0x22, 0x3A), java.awt.Color(0x52, 0x7E, 0xF2)),
            )
            val (c1, c2) = palettes[seed % palettes.size]
            g.paint = GradientPaint(0f, 0f, c1, width.toFloat(), height.toFloat(), c2)
            g.fillRect(0, 0, width, height)

            // Scene geometry so thumbnails resemble real varied broadcasts (highlights + dark corners)
            g.color = java.awt.Color(255, 255, 255, 42)
            val sunX = ((seed * 137) % 360) + 140
            val sunY = ((seed * 71) % 120) + 70
            g.fillOval(sunX - 75, sunY - 75, 150, 150)

            // Layered horizon / stage silhouettes
            for (layer in 0..2) {
                val poly = java.awt.Polygon()
                poly.addPoint(0, height)
                val steps = 28
                for (i in 0..steps) {
                    val t = i.toDouble() / steps
                    val wave = sin(t * (4.0 + layer * 2.5) + seed * 1.3 + layer) * (28 - layer * 5)
                    val y = (height * (0.58 + layer * 0.12) + wave).toInt()
                    poly.addPoint((t * width).toInt(), y)
                }
                poly.addPoint(width, height)
                g.color = java.awt.Color(12 + layer * 6, 14 + layer * 6, 26 + layer * 10, 150 + layer * 30)
                g.fillPolygon(poly)
            }

            // Subtle webcam-style inset card in lower corner for authentic Twitch look
            val camW = 128
            val camH = 82
            val camX = if (seed % 2 == 0) width - camW - 18 else 18
            val camY = height - camH - 18
            g.color = java.awt.Color(16, 18, 28, 200)
            g.fillRoundRect(camX, camY, camW, camH, 10, 10)
            g.color = java.awt.Color(255, 255, 255, 70)
            g.stroke = BasicStroke(2f)
            g.drawRoundRect(camX, camY, camW, camH, 10, 10)
            g.color = java.awt.Color(210, 214, 232, 130)
            g.fillOval(camX + camW / 2 - 14, camY + 16, 28, 28)
            g.fillArc(camX + camW / 2 - 26, camY + 46, 52, 42, 0, 180)
        } finally {
            g.dispose()
        }
        return img.toComposeImageBitmap()
    }

    private fun makeGameCover(seed: Int, width: Int = 285, height: Int = 380): ImageBitmap {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val palettes = listOf(
                Pair(java.awt.Color(0x2D, 0x1B, 0x5E), java.awt.Color(0xC8, 0x5A, 0x9E)),
                Pair(java.awt.Color(0x0D, 0x2E, 0x4A), java.awt.Color(0x30, 0xB8, 0xD4)),
                Pair(java.awt.Color(0x3B, 0x16, 0x26), java.awt.Color(0xE8, 0x62, 0x45)),
                Pair(java.awt.Color(0x13, 0x33, 0x29), java.awt.Color(0x45, 0xD1, 0x9C)),
                Pair(java.awt.Color(0x25, 0x1E, 0x42), java.awt.Color(0x7B, 0x61, 0xFF)),
                Pair(java.awt.Color(0x30, 0x24, 0x12), java.awt.Color(0xE5, 0xA8, 0x3B)),
            )
            val (c1, c2) = palettes[seed % palettes.size]
            g.paint = GradientPaint(0f, 0f, c1, 0f, height.toFloat(), c2)
            g.fillRect(0, 0, width, height)
            g.color = java.awt.Color(255, 255, 255, 38)
            g.fillOval(width / 2 - 80, height / 3 - 80, 160, 160)
            g.color = java.awt.Color(15, 16, 24, 150)
            g.fillRect(0, height - 90, width, 90)
        } finally {
            g.dispose()
        }
        return img.toComposeImageBitmap()
    }

    private fun sampleLoader(): ThumbnailLoader {
        val cache = buildMap {
            for (i in 0..5) put("gallery://stream/$i", makeStreamThumb(i))
            for (i in 0..5) put("gallery://game/$i", makeGameCover(i))
        }
        return object : ThumbnailLoader {
            override fun peek(url: String): ImageBitmap? = cache[url]
            override suspend fun load(url: String): ImageBitmap? = cache[url]
        }
    }

    private fun sampleStreams(): List<HelixItem> = listOf(
        HelixItem(
            HelixKind.STREAM, "s1", "NamiDraws",
            "Art · Cozy evening illustration & color studies — Q&A open!",
            "101", "namidraws", 3_420, thumbnail = "gallery://stream/0", live = true,
            url = "https://www.twitch.tv/namidraws", gameId = "g1", gameName = "Art",
            startedAt = fixedNow - 134 * 60_000L,
        ),
        HelixItem(
            HelixKind.STREAM, "s2", "PixelMoth",
            "Hollow Knight · Any% no-hit practice — sub 35 attempts with live splits",
            "102", "pixelmoth", 12_480, thumbnail = "gallery://stream/1", live = true,
            url = "https://www.twitch.tv/pixelmoth", gameId = "g2", gameName = "Hollow Knight",
            startedAt = fixedNow - 242 * 60_000L,
        ),
        HelixItem(
            HelixKind.STREAM, "s3", "LunaSynth",
            "Music · Modular synth jam · late night ambient loops & viewer requests",
            "103", "lunasynth", 940, thumbnail = "gallery://stream/2", live = true,
            url = "https://www.twitch.tv/lunasynth", gameId = "g3", gameName = "Music",
            startedAt = fixedNow - 78 * 60_000L,
        ),
        HelixItem(
            HelixKind.STREAM, "s4", "BorealisSpeedruns",
            "Retro · Super Metroid reverse boss order marathon warmup (PB 51:12)",
            "104", "borealis", 512, thumbnail = "gallery://stream/3", live = true,
            url = "https://www.twitch.tv/borealis", gameId = "g4", gameName = "Retro",
            startedAt = fixedNow - 48 * 60_000L,
        ),
        HelixItem(
            HelixKind.STREAM, "s5", "KiraCast",
            "夜更かしお絵かき配信 · Character sheet polish & palette tests",
            "105", "kiracast", 1_865, thumbnail = "gallery://stream/4", live = true,
            url = "https://www.twitch.tv/kiracast", gameId = "g1", gameName = "Art",
            startedAt = fixedNow - 310 * 60_000L,
        ),
        HelixItem(
            HelixKind.STREAM, "s6", "WispEngineering",
            "Software and Game Development · Building a custom Vulkan renderer from scratch on Windows",
            "106", "wispeng", 428, thumbnail = "gallery://stream/5", live = true,
            url = "https://www.twitch.tv/wispeng", gameId = "g5", gameName = "Software and Game Development",
            startedAt = fixedNow - 22 * 60_000L,
        ),
    )

    private fun sampleGames(): List<HelixItem> = listOf(
        HelixItem(HelixKind.GAME, "g6", "Just Chatting", viewers = 214_500, thumbnail = "gallery://game/5"),
        HelixItem(HelixKind.GAME, "g1", "Art", viewers = 28_400, thumbnail = "gallery://game/0"),
        HelixItem(HelixKind.GAME, "g2", "Hollow Knight", viewers = 19_120, thumbnail = "gallery://game/1"),
        HelixItem(HelixKind.GAME, "g3", "Music", viewers = 15_850, thumbnail = "gallery://game/2"),
        HelixItem(HelixKind.GAME, "g4", "Retro", viewers = 9_430, thumbnail = "gallery://game/3"),
        HelixItem(HelixKind.GAME, "g5", "Software and Game Development", viewers = 6_210, thumbnail = "gallery://game/4"),
    )

    private fun sampleChat(): TwitchChatState {
        val base = Instant.ofEpochMilli(fixedNow)
        return TwitchChatState(
            status = "Connected",
            online = true,
            rules = listOf("Slow mode · 5s"),
            lines = listOf(
                TwitchChatLine("m1", "u1", "pixelmoth", "the rim lighting on those clouds is looking so clean tonight", base.minusSeconds(42), 0xB7A1FF, null, login = "pixelmoth"),
                TwitchChatLine("m2", "u2", "nico", "Buonasera chat! Just tuned in from Padova", base.minusSeconds(35), 0x60F5D0, null, login = "nico", label = "First message here"),
                TwitchChatLine("m3", "u3", "LunaSynth", "what brush pack are you using for the soft foliage shadows?", base.minusSeconds(24), 0xFFB8CC, null, login = "lunasynth"),
                TwitchChatLine("m4", "u4", "borealis", "Wait that color shift from violet to amber tied the whole foreground together", base.minusSeconds(15), 0xFFD086, null, login = "borealis",
                    reply = ChatQuote("lunasynth", "LunaSynth", "what brush pack are you using for the soft foliage shadows?")),
                TwitchChatLine("m5", "u5", "kiracast", "gg clean palette choice today, really cozy stream", base.minusSeconds(6), 0x89DFC7, null, login = "kiracast"),
            ),
        )
    }

    private fun sampleStats(): Pair<WatchStats, TwitchWatchLog> {
        var stats = WatchStats()
        var log = TwitchWatchLog()
        val streams = sampleStreams()
        val hours = listOf(14, 19, 20, 21, 22, 18, 21)
        val durations = listOf(45L, 95L, 120L, 60L, 145L, 80L, 110L)
        for (i in hours.indices) {
            val day = fixedDate.minusDays((6 - i).toLong())
            val end = day.atTime(hours[i], 30).toInstant(ZoneOffset.UTC)
            val ms = durations[i] * 60_000L
            stats = stats.addAt(DemoItem("twitch-live", "", "", "", false, 0, ""), ms, end, ZoneOffset.UTC)
            log = log.add(streams[i % streams.size], ms, day)
        }
        return stats to log
    }

    private fun makeGateway(streams: List<HelixItem>, games: List<HelixItem>): TwitchGateway = object : TwitchGateway {
        override suspend fun login(client: String, readChat: Boolean, writeChat: Boolean, moderate: Boolean) =
            TwitchSession("galleryclient123", "token", "42", "reader", setOf("user:read:follows", "user:read:chat", CHAT_WRITE_SCOPE, CLIP_SCOPE), fixedNow + 86_400_000L)
        override suspend fun validate(session: TwitchSession) = session
        override suspend fun revoke(session: TwitchSession) {}
        override suspend fun list(session: TwitchSession, page: CatalogPage) = streams
        override suspend fun browse(page: CatalogPage, follows: List<HelixItem>, after: String?) =
            CatalogRows(if (page.section == TwitchSection.Games) games else streams)
    }

    @Composable
    private fun SampleVideoCanvas(modifier: Modifier) {
        Canvas(modifier.fillMaxSize()) {
            drawRect(Brush.radialGradient(listOf(Color(0xFF5A37A8), Color(0xFF1D1C3D), Color(0xFF0A0C14)), Offset(size.width * .62f, size.height * .38f), size.width * .85f))
            // Soft stage elements so video feels like a real frame
            drawCircle(Color(0x55FFAF87), size.minDimension * .18f, Offset(size.width * .65f, size.height * .36f))
            drawRect(Color(0xAA10121E), Offset(0f, size.height * .72f), Size(size.width, size.height * .28f))
        }
    }

    @Test
    fun renderUiGallery() {
        val dir = System.getenv("THYSTTV_GALLERY")?.takeIf { it.isNotBlank() }?.let(Path::of) ?: return
        Files.createDirectories(dir)
        val loader = sampleLoader()
        val streams = sampleStreams()
        val games = sampleGames()
        val chatState = sampleChat()
        val (stats, watchLog) = sampleStats()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gateway = makeGateway(streams, games)
        val account = TwitchAccountState(scope, gateway, "galleryclient123")
        account.wantChatWrite = true
        account.signIn()

        val avatars = Avatars(scope, { names -> names.associateWith { "gallery://stream/${(it.hashCode() and 0xFFFF) % 6}" } }, loader::load)
        runBlocking { for (name in streams.map { it.login } + "reader") avatars.load(name) }

        val manifestEntries = mutableListOf<CaptureSpec>()
        var measuredVideoRatio = 0.0

        fun capture(spec: CaptureSpec, content: @Composable () -> Unit) {
            val scene = ImageComposeScene((spec.width * spec.scale).toInt(), (spec.height * spec.scale).toInt(), Density(spec.scale))
            try {
                scene.setContent {
                    CompositionLocalProvider(
                        LocalThumbnailLoader provides loader,
                        LocalAvatars provides avatars,
                        LocalClockMillis provides { fixedNow },
                    ) {
                        ThystTheme(spec.theme) { content() }
                    }
                }
                scene.render(0L).close()
                scene.render(16_000_000L).use { image ->
                    val bytes = requireNotNull(image.encodeToData()).bytes
                    assertTrue(bytes.size > 4_000, "Expected non-empty render for ${spec.file}")
                    Files.write(dir.resolve(spec.file), bytes)
                }
                manifestEntries.add(spec)
            } finally {
                scene.close()
            }
        }

        try {
            // 1. Following (1160x750, Dark)
            account.load(CatalogPage(TwitchSection.Following))
            capture(CaptureSpec("01-following-1160-dark.png", "Following", "signed-in-live-grid", ThemeChoice.Dark, 1160, 750,
                description = "Primary Following browse view at default 1160x750 window in Dark theme with 6 live channels.")) {
                LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {})
            }

            // 2. Following Wide (1440x900, Dark)
            capture(CaptureSpec("02-following-1440-dark.png", "Following", "signed-in-live-grid-wide", ThemeChoice.Dark, 1440, 900,
                description = "Primary Following browse view at spacious 1440x900 desktop window in Dark theme.")) {
                LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {})
            }

            // Favorites: one row of large ones, and the others first in the grid.
            val favorites = streams.filter { it.live }.takeLast(4)
            for (item in favorites) account.toggleFavorite(item)
            for (width in listOf(2560, 1920, 1160)) {
                capture(CaptureSpec("favorites-$width-dark.png", "Following", "four-favorites", ThemeChoice.Dark, width, 900,
                    description = "Following with four live favorites in a window $width wide.")) {
                    LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                        onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {})
                }
            }
            for (item in favorites) account.toggleFavorite(item)

            // 3. Following Compact (560x360, Dark)
            capture(CaptureSpec("03-following-560-dark.png", "Following", "compact-minimum-window", ThemeChoice.Dark, 560, 360,
                description = "Following browse view at 560x360 minimum supported window size in Dark theme.")) {
                LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {})
            }

            // 4. Following Light (1160x750, Light)
            capture(CaptureSpec("04-following-1160-light.png", "Following", "light-theme", ThemeChoice.Light, 1160, 750,
                description = "Following browse view at 1160x750 in Light theme.")) {
                LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {})
            }

            // 5. Games Directory (1160x750, Dark)
            account.load(CatalogPage(TwitchSection.Games))
            capture(CaptureSpec("05-games-1160-dark.png", "Games", "directory-grid", ThemeChoice.Dark, 1160, 750,
                description = "Games category directory at 1160x750 in Dark theme with portrait cover art.")) {
                LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {})
            }

            // 6. Spoiler Shield Active (1160x750, Dark)
            account.load(CatalogPage(TwitchSection.Following))
            capture(CaptureSpec("06-spoiler-shield-1160-dark.png", "Following", "spoiler-shield-on", ThemeChoice.Dark, 1160, 750,
                description = "Following browse view with global Spoiler Shield enabled hiding previews and titles.")) {
                LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    spoilerShield = true, settings = DesktopSettings(spoilerShield = true),
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {})
            }

            // 7. Live Player + Chat (1160x712, Dark)
            val livePlay = TwitchPlay(streams.first())
            val liveMedia = TwitchMedia(livePlay).apply {
                window = LiveWindow(0L, 600_000L, 585_000L)
                captioned = true
            }
            capture(CaptureSpec("07-player-live-1160-dark.png", "Player (Live)", "live-stream-with-chat", ThemeChoice.Dark, 1160, 712,
                description = "Native mpv live stream player at 1160x712 with controls, live rewind bar, and chat.")) {
                SpikeUi(
                    status = "NamiDraws · Cozy evening illustration & color studies",
                    playing = true, muted = false, fullscreen = false,
                    onPlayPause = {}, onMute = {}, onFullscreen = {}, onRestart = {}, onBack = {},
                    rewind = { LiveRewind(liveMedia) {} },
                    sourceLabel = "Auto · 1080p60", volume = 85, onVolume = {},
                    channelLogin = "namidraws", onInfo = {}, backdrop = makeStreamThumb(0),
                    playbackMode = "Video", onPlaybackMode = {},
                    showSleepTimer = true, onSleepTimer = {},
                    localFile = true, sourceName = "LIVE",
                    channelName = "NamiDraws",
                    mediaTitle = "Cozy evening illustration & color studies — Q&A open!",
                    mediaMeta = "Art · 3,420 viewers · 2 h 14 min",
                    isLive = true,
                    liveChatTitle = "Live chat",
                    liveChat = { mod ->
                        TwitchChatContent(chatState, "namidraws", {}, {}, mod, DesktopSettings(), compact = true,
                            composer = { TwitchChatComposer("reader", true, emptyList(), chatState.lines) { ChatSendResult.Sent } })
                    },
                    headerActions = {
                        PlayerHeaderActions(account, livePlay, DesktopSettings(), onPage = {}, onTwitchChat = {}, onWatchBack = {}, onTwitchPlayer = {})
                    },
                    settingsMenu = { dismiss ->
                        TwitchSettingsMenuItems(liveMedia, {}, evenSound = true, onEvenSound = {}, captions = false, onCaptions = {}, dismiss = dismiss)
                    },
                    onMini = {},
                    defaultDocked = true,
                ) { mod ->
                    SampleVideoCanvas(mod.onGloballyPositioned { coords ->
                        val area = coords.size.width.toDouble() * coords.size.height.toDouble()
                        measuredVideoRatio = area / (1160.0 * 712.0)
                    })
                }
            }

            // 8. VOD Player (1160x712, Dark)
            val vodItem = HelixItem(HelixKind.VIDEO, "v1", "Tournament Grand Finals — Full Broadcast", "KiraCast · Esports",
                "105", "kiracast", 48_200, live = false, vodDurationMillis = 7_520_000L, gameName = "Esports")
            val vodPlay = TwitchPlay(vodItem)
            val vodMedia = TwitchMedia(vodPlay).apply {
                chapters = listOf(TwitchChapter("Pre-show", 0L), TwitchChapter("Game 1", 900_000L), TwitchChapter("Finals", 4_200_000L))
            }
            capture(CaptureSpec("08-player-vod-1160-dark.png", "Player (VOD)", "vod-seek-and-chat-replay", ThemeChoice.Dark, 1160, 712,
                description = "Native mpv VOD player at 1160x712 with seek bar, playback speed, chapters, and chat replay.")) {
                SpikeUi(
                    status = "Tournament Grand Finals — Full Broadcast",
                    playing = true, muted = false, fullscreen = false,
                    onPlayPause = {}, onMute = {}, onFullscreen = {}, onRestart = {}, onBack = {},
                    positionMillis = 2_845_000L, durationMillis = 7_520_000L, onSeek = {},
                    spoilerShield = false, onToggleSpoilers = {},
                    speed = 1.25f, onSpeed = {},
                    sourceLabel = "1080p60", volume = 85, onVolume = {},
                    playbackMode = "Video", onPlaybackMode = {},
                    showSleepTimer = true, sleepLabel = "30m", onSleepTimer = {},
                    localFile = true, sourceName = "VOD",
                    channelName = "KiraCast",
                    mediaTitle = "Tournament Grand Finals — Full Broadcast",
                    mediaMeta = "Esports · Streamed Dec 19 · 48.2K views",
                    isLive = false,
                    liveChatTitle = "Chat replay",
                    liveChat = { mod ->
                        TwitchChatContent(chatState.copy(status = "Chat replay"), "kiracast", {}, {}, mod, DesktopSettings(), compact = true)
                    },
                    headerActions = {
                        PlayerHeaderActions(account, vodPlay, DesktopSettings(), onPage = {}, onTwitchChat = {})
                    },
                    settingsMenu = { dismiss ->
                        TwitchSettingsMenuItems(vodMedia, {}, chapters = vodMedia.chapters, onChapter = {}, evenSound = false, onEvenSound = {}, dismiss = dismiss)
                    },
                    chatFooterText = "Chat replay · Synced to 47:25",
                    chapters = vodMedia.chapters.map { it.title to it.positionMillis },
                    onChapter = {},
                    onMini = {},
                    defaultDocked = true,
                ) { mod -> SampleVideoCanvas(mod) }
            }

            // 9. Settings: every group once, in different themes and widths
            for ((name, theme, group, width) in listOf(
                SettingsShot("09-settings-1160-dark.png", ThemeChoice.Dark, SettingsGroup.General, 1160),
                SettingsShot("09-settings-playback-light.png", ThemeChoice.Light, SettingsGroup.Playback, 1160),
                SettingsShot("09-settings-ads-dark.png", ThemeChoice.Dark, SettingsGroup.Ads, 1160),
                SettingsShot("09-settings-chat-black.png", ThemeChoice.Black, SettingsGroup.Chat, 1160),
                SettingsShot("09-settings-emotes-light.png", ThemeChoice.Light, SettingsGroup.Emotes, 1160),
                SettingsShot("09-settings-data-dark.png", ThemeChoice.Dark, SettingsGroup.Data, 1160),
                SettingsShot("09-settings-narrow-dark.png", ThemeChoice.Dark, SettingsGroup.General, 560),
            )) capture(CaptureSpec(name, "Settings", "settings-open", theme, width, 750, description = "Settings, ${group.label}, $width wide in $theme.")) {
                val samplePrefs = DesktopSettings(volume = 85, evenSound = true, liveNotices = true, theme = theme)
                LibraryUi(
                    DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    settings = samplePrefs,
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {},
                    activeShellView = ShellView.Settings,
                    onSelectShellView = {},
                    shellViewContent = {
                        DesktopSettingsView(samplePrefs, {}, group, ads = { AdBlockSection(PlaylistProxy(blockAds = true), { true }) {} }) {
                            BackupSection(null, {}, {})
                        }
                    },
                )
            }

            // 11. Fullscreen with the floating chat and the controls
            capture(CaptureSpec("11-fullscreen-1280-dark.png", "Player (Fullscreen)", "floating-chat", ThemeChoice.Dark, 1280, 720,
                description = "Fullscreen live player with chat floating over the picture.")) {
                SpikeUi(
                    status = "NamiDraws · Cozy evening illustration", playing = true, muted = false, fullscreen = true,
                    onPlayPause = {}, onMute = {}, onFullscreen = {}, onRestart = {}, onBack = {},
                    rewind = { LiveRewind(liveMedia) {} }, sourceLabel = "Auto · 1080p60", volume = 85, onVolume = {},
                    localFile = true, channelName = "NamiDraws", onInfo = {}, isLive = true, liveChatTitle = "Live chat",
                    liveChat = { mod -> TwitchChatContent(chatState, "namidraws", {}, {}, mod, DesktopSettings(), compact = true) },
                    settingsMenu = {}, onMini = {}, defaultDocked = true,
                ) { mod -> SampleVideoCanvas(mod) }
            }

            // 13. The floating chat on every background, with the message field at rest and without it
            for (style in listOf("Clear", "Shade", "Solid")) for (input in listOf(true, false)) capture(CaptureSpec("13-chat-${style.lowercase()}-${if (input) "input" else "read"}.png",
                "Player (Floating chat)", "floating-chat", ThemeChoice.Dark, 760, 520, description = "$style chat ${if (input) "with" else "without"} the message field.")) {
                SpikeUi(
                    status = "", playing = true, muted = false, fullscreen = true, initialChatMode = style,
                    onPlayPause = {}, onMute = {}, onFullscreen = {}, onRestart = {}, onBack = {},
                    localFile = true, channelName = "NamiDraws", isLive = true, liveChatTitle = "Live chat",
                    liveChat = { mod -> TwitchChatContent(chatState, "namidraws", {}, {}, mod, DesktopSettings(chatInput = input), compact = true,
                        composer = { TwitchChatComposer("reader", true, listOf(EmoteGroup("Channel", emptyMap())), chatState.lines, rules = listOf("Followers only", "Slow mode 30 s")) { ChatSendResult.Sent } }) },
                    defaultDocked = true,
                ) { mod -> Canvas(mod.fillMaxSize()) { drawRect(Brush.linearGradient(listOf(Color(0xFFF7F2D8), Color(0xFF6FB7D6), Color(0xFF24402B)))) } }
            }

            // 12. Channel information over the player
            capture(CaptureSpec("12-channel-info-1160-dark.png", "Channel info", "dialog", ThemeChoice.Dark, 1160, 750,
                description = "Channel description, links and panels opened from the player.")) {
                ChannelInfoDialog(streams.first(), "NamiDraws", "Cozy evening illustration & color studies — Q&A open!", "Art · 3,420 viewers · live for 2 h 14 min",
                    load = { ChannelAbout(streams.first(), "Illustrator from the coast. Calm drawing streams three evenings a week, with questions from chat.", 48_200,
                        Instant.parse("2019-03-04T00:00:00Z"), null, "Twitch Partner", listOf("Portfolio" to "https://portfolio.example", "Prints" to "https://prints.example"),
                        listOf(ChannelPanel("Schedule", "Monday, Wednesday and Friday at 20:00.", "", null), ChannelPanel("Tools", "A pen display and far too many brushes.", "", null)), null) },
                    openTeam = { _, _ -> }, onPage = {}, onDismiss = {})
            }

            // 10. Watch Stats View (1160x750, Dark)
            capture(CaptureSpec("10-stats-1160-dark.png", "Watch Stats", "populated-stats", ThemeChoice.Dark, 1160, 750,
                description = "Watch statistics view with 7-day watch history, streaks, and channel rankings at 1160x750.")) {
                LibraryUi(
                    DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                    onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = account, onOpenFile = {},
                    activeShellView = ShellView.Stats,
                    onSelectShellView = {},
                    shellViewContent = {
                        WatchStatsView(stats, watchLog, {}, today = fixedDate)
                    },
                )
            }

            // Neutral manifest.json for blind judges (no version, round, or branch clues)
            val manifest = buildJsonObject {
                put("product", "ThystTV Desktop")
                put("language", "en")
                put("captures", buildJsonArray {
                    for (entry in manifestEntries) {
                        add(buildJsonObject {
                            put("file", entry.file)
                            put("screen", entry.screen)
                            put("state", entry.state)
                            put("theme", entry.theme.name)
                            put("viewport", "${entry.width}x${entry.height}")
                            put("scale", entry.scale)
                            put("description", entry.description)
                        })
                    }
                })
            }
            Files.writeString(dir.resolve("manifest.json"), manifest.toString())

            // Objective quantitative metrics (stored outside the blind folder if requested)
            val metricsPath = System.getenv("THYSTTV_GALLERY_METRICS")?.takeIf { it.isNotBlank() }?.let(Path::of)
            if (metricsPath != null) {
                val srcRoot = Path.of("src/main/kotlin/thysttv")
                var rawFontSize = 0
                var rawCorner = 0
                var rawColor = 0
                var libraryActions = 0
                var choices = 0
                if (Files.isDirectory(srcRoot)) {
                    Files.list(srcRoot).use { files ->
                        files.filter { it.fileName.toString().endsWith(".kt") && it.fileName.toString() != "Look.kt" }.forEach { f ->
                            val text = Files.readString(f)
                            rawFontSize += Regex("""fontSize\s*=\s*\d+(?:\.\d+)?\.sp""").findAll(text).count()
                            rawCorner += Regex("""RoundedCornerShape\(\s*\d+(?:\.\d+)?\.dp\s*\)""").findAll(text).count()
                            rawColor += Regex("""Color\(0x[0-9A-Fa-f]{6,8}\)""").findAll(text).count()
                            libraryActions += Regex("""\bLibraryAction\(""").findAll(text).count()
                            choices += Regex("""\bChoice\(""").findAll(text).count()
                        }
                    }
                }
                val metrics = buildJsonObject {
                    put("playerVideoAreaRatio1160", (measuredVideoRatio * 1000).toInt() / 1000.0)
                    put("rawFontSizeOutsideLook", rawFontSize)
                    put("rawCornerRadiusOutsideLook", rawCorner)
                    put("rawColorHexOutsideLook", rawColor)
                    put("libraryActionUsages", libraryActions)
                    put("choiceUsages", choices)
                }
                metricsPath.parent?.let(Files::createDirectories)
                Files.writeString(metricsPath, metrics.toString())
            }
        } finally {
            scope.cancel()
        }
    }
}
