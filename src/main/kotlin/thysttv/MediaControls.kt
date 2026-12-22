package thysttv

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid.GUID
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary.StdCallCallback
import java.net.URI
import java.util.concurrent.Executors

/** What Windows shows next to its volume control and on the lock screen. */
internal data class NowPlaying(
    val title: String, val channel: String, val playing: Boolean,
    /** Address of a picture. Blank shows none. */
    val picture: String = "",
    /** Whether the buttons for the next and the previous track skip ten seconds. */
    val skips: Boolean = false,
)

/** Media keys and the buttons Windows shows for what is playing. The numbers are Windows's. */
internal enum class MediaButton(val code: Int) { Play(0), Pause(1), Stop(2), Next(6), Previous(7) }

/**
 * Windows's media controls (System Media Transport Controls). Java has no way to them, so this calls their COM
 * interfaces by position. The positions and IDs are those in Windows.Media.winmd, which never change.
 */
internal object MediaControls {
    @Suppress("FunctionName")
    private interface Combase : Library {
        fun RoInitialize(type: Int): Int
        fun RoGetActivationFactory(name: Pointer?, iid: Pointer, found: PointerByReference): Int
        fun WindowsCreateString(text: WString, length: Int, made: PointerByReference): Int
        fun WindowsDeleteString(text: Pointer): Int
    }

    private interface Query : StdCallCallback { fun callback(self: Pointer, iid: Pointer, found: Pointer): Int }
    private interface Count : StdCallCallback { fun callback(self: Pointer): Int }
    private interface Pressed : StdCallCallback { fun callback(self: Pointer, sender: Pointer?, event: Pointer?): Int }

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "media-controls").apply { isDaemon = true } }
    private val lib by lazy { Native.load("combase", Combase::class.java) }
    private var controls: Pointer? = null
    private var owner = 0L
    private var shown: NowPlaying? = null
    private var kept: List<Any> = emptyList()
    @Volatile private var press: (MediaButton) -> Unit = {}

    /** [window] is the handle of the app's window. Null takes the controls away. [onPress] is called on a thread of Windows. */
    fun show(window: Long, now: NowPlaying?, onPress: (MediaButton) -> Unit) {
        press = onPress
        if (!Platform.isWindows()) return
        thread.execute {
            try {
                // They belong to one window, and there is a new one each time ThystTV comes back from the clock.
                if (now != null && owner != window) {
                    controls?.let(::release)
                    owner = window
                    controls = null
                    shown = null
                    controls = open(window)
                }
                controls?.let { if (now != shown) update(it, now) }
                shown = now
            } catch (e: Throwable) {
                // The app works without them.
                System.err.println("[thysttv] Windows media controls unavailable: ${e.message ?: e.javaClass.simpleName}")
                controls = null
            }
        }
    }

    private fun open(window: Long): Pointer {
        lib.RoInitialize(1)
        val interop = factory("Windows.Media.SystemMediaTransportControls", "{ddb0472d-c911-4a1f-86d9-dc3d71a95f5a}")
        val found = PointerByReference()
        try { interop.call(6, Pointer(window), iid("{99fa3ff4-1742-42a6-902e-087d41f965ec}"), found) } finally { release(interop) }
        val opened = found.value
        opened.call(32, handler(), LongByReference())
        for (button in listOf(13, 15, 17)) opened.call(button, 1)
        return opened
    }

    private fun update(controls: Pointer, now: NowPlaying?) {
        if (now == null) {
            controls.call(7, CLOSED)
            controls.call(11, 0)
            return
        }
        controls.call(11, 1)
        for (button in listOf(25, 27)) controls.call(button, if (now.skips) 1 else 0)
        val before = shown
        if (before == null || before.copy(playing = now.playing, skips = now.skips) != now) controls.with(8) { display ->
            display.call(16)
            display.call(7, VIDEO)
            display.with(13) { video ->
                text(now.title) { video.call(7, it) }
                text(now.channel) { video.call(9, it) }
            }
            if (now.picture.isNotEmpty() && runCatching { isThumbnailUri(URI(now.picture)) }.getOrDefault(false)) picture(now.picture) { display.call(11, it) }
            display.call(17)
        }
        controls.call(7, if (now.playing) PLAYING else PAUSED)
    }

    /** Windows loads it by itself when it shows the controls. */
    private fun picture(address: String, use: (Pointer) -> Unit) {
        val uris = factory("Windows.Foundation.Uri", "{44a9796f-723e-4fdf-a218-033e75b0c084}")
        try {
            val uri = PointerByReference()
            text(address) { uris.call(6, it, uri) }
            try {
                val streams = factory("Windows.Storage.Streams.RandomAccessStreamReference", "{857309dc-3fbf-4e7d-986f-ef3b1a07a964}")
                try {
                    val stream = PointerByReference()
                    streams.call(7, uri.value, stream)
                    try { use(stream.value) } finally { release(stream.value) }
                } finally { release(streams) }
            } finally { release(uri.value) }
        } finally { release(uris) }
    }

    /** An object that Windows calls when a button is pressed. It lives as long as the app does, so nothing is counted. */
    private fun handler(): Pointer {
        val own = listOf(IUNKNOWN, IAGILE, BUTTON_HANDLER).map(::GUID)
        val query = object : Query {
            override fun callback(self: Pointer, iid: Pointer, found: Pointer): Int {
                val known = GUID(iid) in own
                found.setPointer(0, if (known) self else null)
                return if (known) 0 else E_NOINTERFACE
            }
        }
        val count = object : Count { override fun callback(self: Pointer) = 1 }
        val pressed = object : Pressed {
            override fun callback(self: Pointer, sender: Pointer?, event: Pointer?): Int {
                val code = IntByReference(-1)
                runCatching { event?.call(6, code) }
                MediaButton.entries.firstOrNull { it.code == code.value }?.let { press(it) }
                return 0
            }
        }
        val table = Memory(4L * Native.POINTER_SIZE)
        listOf(query, count, count, pressed).forEachIndexed { index, method ->
            table.setPointer(index.toLong() * Native.POINTER_SIZE, com.sun.jna.CallbackReference.getFunctionPointer(method))
        }
        val made = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, table) }
        kept = listOf(query, count, pressed, table, made)
        return made
    }

    private fun factory(name: String, iid: String): Pointer {
        val found = PointerByReference()
        text(name) { check(lib.RoGetActivationFactory(it, iid(iid), found), name) }
        return found.value
    }

    private fun text(value: String, use: (Pointer?) -> Unit) {
        // Windows's own empty string is a null.
        if (value.isEmpty()) return use(null)
        val made = PointerByReference()
        check(lib.WindowsCreateString(WString(value), value.length, made), "text")
        try { use(made.value) } finally { lib.WindowsDeleteString(made.value) }
    }

    private fun iid(value: String): Pointer = GUID(value).apply { write() }.pointer
    private fun check(result: Int, what: String) { if (result < 0) throw IllegalStateException("$what failed with ${Integer.toHexString(result)}") }

    /** Calls the method at [index] of a COM object. */
    private fun Pointer.call(index: Int, vararg values: Any?) {
        val method = Function.getFunction(getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
        check(method.invokeInt(arrayOf(this, *values)), "call $index")
    }

    /** Uses the object that the method at [index] returns. */
    private fun Pointer.with(index: Int, use: (Pointer) -> Unit) {
        val found = PointerByReference()
        call(index, found)
        try { use(found.value) } finally { release(found.value) }
    }

    private fun release(target: Pointer) {
        Function.getFunction(target.getPointer(0).getPointer(2L * Native.POINTER_SIZE), Function.ALT_CONVENTION).invokeInt(arrayOf(target))
    }

    private const val CLOSED = 0
    private const val PLAYING = 3
    private const val PAUSED = 4
    private const val VIDEO = 2
    private const val E_NOINTERFACE = 0x80004002.toInt()
    private const val IUNKNOWN = "{00000000-0000-0000-C000-000000000046}"
    private const val IAGILE = "{94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90}"
    /** TypedEventHandler of these controls and their button event. */
    private const val BUTTON_HANDLER = "{0557e996-7b23-5bae-aa81-ea0d671143a4}"
}
