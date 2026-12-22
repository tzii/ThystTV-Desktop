package thysttv

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Fullscreen as browsers do it: the ordinary window without its frame, as large as its monitor. AWT's own fullscreen is
 * exclusive, and Windows shrinks such a window when another one is brought to the front with Alt+Tab.
 */
internal class FullscreenWindow {
    private class Before(val style: Int, val place: WinUser.WINDOWPLACEMENT)

    private val changing = Mutex()
    @Volatile private var before: Before? = null
    /** The latest wish, so that one that is still waiting for its turn doesn't undo a newer one. */
    @Volatile private var wanted = false
    /** False once someone left without going back to a maximized window, whichever of several calls gets its turn first. */
    @Volatile private var maximizeAgain = true
    /** Whether leaving goes back to a maximized window. */
    val wasMaximized: Boolean get() = before?.place?.showCmd == WinUser.SW_SHOWMAXIMIZED

    suspend fun enter(handle: Long) { wanted = true; maximizeAgain = true; change {
        if (!wanted || before != null) return@change
        val window = HWND(Pointer(handle))
        val place = WinUser.WINDOWPLACEMENT()
        if (!User32.INSTANCE.GetWindowPlacement(window, place).booleanValue()) return@change
        val style = User32.INSTANCE.GetWindowLong(window, WinUser.GWL_STYLE)
        val screen = WinUser.MONITORINFO()
        val monitor = User32.INSTANCE.MonitorFromWindow(window, WinUser.MONITOR_DEFAULTTONEAREST)
        if (!User32.INSTANCE.GetMonitorInfo(monitor, screen).booleanValue()) return@change
        before = Before(style, place)
        // Windows keeps the taskbar in front of a window that still counts as maximized.
        User32.INSTANCE.SetWindowLong(window, WinUser.GWL_STYLE, style and (FRAME or WinUser.WS_MAXIMIZE).inv())
        val area = screen.rcMonitor
        User32.INSTANCE.SetWindowPos(window, null, area.left, area.top, area.right - area.left, area.bottom - area.top, FLAGS)
    } }

    /** Back to where the window was, or to its size before it was maximized if not [maximize]. */
    suspend fun leave(handle: Long, maximize: Boolean = true) { wanted = false; if (!maximize) maximizeAgain = false; change {
        val old = before ?: return@change
        val window = HWND(Pointer(handle))
        val shown = User32.INSTANCE.GetWindowLong(window, WinUser.GWL_STYLE)
        // Only the frame: whether the window is minimized or visible can have changed meanwhile.
        User32.INSTANCE.SetWindowLong(window, WinUser.GWL_STYLE, shown or (old.style and FRAME))
        old.place.showCmd = if (maximize && maximizeAgain && old.place.showCmd == WinUser.SW_SHOWMAXIMIZED) WinUser.SW_SHOWMAXIMIZED else WinUser.SW_SHOWNORMAL
        User32.INSTANCE.SetWindowPlacement(window, old.place)
        User32.INSTANCE.SetWindowPos(window, null, 0, 0, 0, 0, FLAGS or WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE)
        before = null
    } }

    /** Its window is gone. */
    suspend fun forget() { wanted = false; change { before = null } }

    /** Away from the UI thread, which the window's own thread may be waiting for. Never left half done. */
    private suspend fun change(work: () -> Unit) = withContext(NonCancellable + Dispatchers.IO) {
        changing.withLock { runCatching(work).onFailure { System.err.println("[thysttv] Could not change fullscreen: ${it.javaClass.simpleName}") } }
        Unit
    }

    companion object {
        private const val FRAME = WinUser.WS_CAPTION or WinUser.WS_THICKFRAME
        private const val FLAGS = WinUser.SWP_NOZORDER or WinUser.SWP_NOACTIVATE or WinUser.SWP_FRAMECHANGED or WinUser.SWP_NOOWNERZORDER
        val supported = System.getProperty("os.name").startsWith("Windows")
    }
}
