package thysttv

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid.GUID
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.WTypes
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Frame
import java.io.IOException
import java.nio.file.Path

/** Windows' own windows for choosing a file or folder. They return null when cancelled, or if Windows can't show them. */
internal object FileWindows {
    private const val OVERWRITE_PROMPT = 0x2
    private const val KEEP_WORKING_FOLDER = 0x8
    private const val PICK_FOLDERS = 0x20
    private const val FILES_ONLY = 0x40
    private const val MUST_EXIST = 0x1800
    private const val CANCELLED = 0x800704C7.toInt()
    private const val FILE_PATH = 0x80058000.toInt()

    suspend fun open(title: String, what: String, vararg types: String): Path? = show(title, MUST_EXIST, what, types.asList())

    /** Windows adds the [type] when it is left out, and asks before a file is replaced. */
    suspend fun save(title: String, name: String, what: String, type: String): Path? = show(title, OVERWRITE_PROMPT, what, listOf(type), name, saving = true)

    suspend fun folder(title: String, current: Path?): Path? = show(title, PICK_FOLDERS or MUST_EXIST, folder = current)

    /** A COM object; its methods are called by their place in the interface. */
    private class Com(val self: Pointer) : AutoCloseable {
        fun tryCall(method: Int, vararg values: Any?): Int =
            Function.getFunction(self.getPointer(0).getPointer(method.toLong() * Native.POINTER_SIZE)).invokeInt(arrayOf(self, *values))
        fun call(method: Int, vararg values: Any?) = check(tryCall(method, *values))
        fun get(method: Int, vararg values: Any?): Pointer = PointerByReference().also { call(method, *values, it) }.value
        override fun close() { tryCall(2) }
    }

    private fun check(result: Int) { if (result < 0) throw IOException("0x${result.toUInt().toString(16)}") }

    /** Not on the AWT thread: the app keeps drawing while Windows blocks its window. */
    private suspend fun show(
        title: String, options: Int, what: String = "", types: List<String> = emptyList(), name: String = "", folder: Path? = null, saving: Boolean = false,
    ): Path? = withContext(Dispatchers.IO) {
        val owner = Frame.getFrames().firstOrNull { it.isShowing }?.let { Pointer(Native.getComponentID(it)) }
        val ready = Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED).toInt()
        try {
            val (kind, api) = if (saving) "{C0B4E2F3-BA21-4773-8DBA-335EC946EB8B}" to "{84BCCD23-5FDE-4CDB-AEA4-AF64B83D78AB}"
                else "{DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7}" to "{D57C7288-D4AD-4768-BE02-9D969532D960}"
            val created = PointerByReference()
            check(Ole32.INSTANCE.CoCreateInstance(GUID(kind), null, WTypes.CLSCTX_INPROC_SERVER, GUID(api), created).toInt())
            Com(created.value).use { window ->
                window.call(9, options or FILES_ONLY or KEEP_WORKING_FOLDER)
                window.call(17, WString(title))
                if (types.isNotEmpty()) {
                    val texts = listOf(what, types.joinToString(";") { "*.$it" }).map { text -> Memory((text.length + 1) * 2L).apply { setWideString(0, text) } }
                    window.call(4, 1, Memory(2L * Native.POINTER_SIZE).apply { texts.forEachIndexed { i, text -> setPointer(i.toLong() * Native.POINTER_SIZE, text) } })
                    window.call(22, WString(types.first()))
                }
                if (name.isNotEmpty()) window.call(15, WString(name))
                if (folder != null) shellItem(folder)?.use { window.call(12, it.self) }
                val answer = window.tryCall(3, owner)
                if (answer == CANCELLED) return@withContext null
                check(answer)
                Com(window.get(20)).use { item ->
                    val path = item.get(5, FILE_PATH)
                    try { Path.of(path.getWideString(0)) } finally { Ole32.INSTANCE.CoTaskMemFree(path) }
                }
            }
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        } finally {
            if (ready >= 0) Ole32.INSTANCE.CoUninitialize()
        }
    }

    private fun shellItem(folder: Path): Com? {
        val item = PointerByReference()
        val made = Function.getFunction("shell32", "SHCreateItemFromParsingName")
            .invokeInt(arrayOf(WString(folder.toString()), null, GUID.ByReference(GUID("{43826D1E-E718-42EE-BC55-A1E261C37BFE}")), item))
        return if (made < 0) null else Com(item.value)
    }
}
