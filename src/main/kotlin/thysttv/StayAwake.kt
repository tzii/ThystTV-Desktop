package thysttv

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import java.util.concurrent.Executors

/** Keeps Windows from turning off the screen during a video, and from sleeping during a download. */
internal object StayAwake {
    // Windows ties the request to the thread that made it, and drops it when that thread ends.
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "stay-awake").apply { isDaemon = true } }
    private var wanted = 0

    @Synchronized
    fun request(screen: Boolean, computer: Boolean) {
        if (!Platform.isWindows()) return
        val flags = (if (screen) WinBase.ES_DISPLAY_REQUIRED else 0) or (if (screen || computer) WinBase.ES_SYSTEM_REQUIRED else 0)
        if (flags == wanted) return
        wanted = flags
        thread.execute { runCatching { Kernel32.INSTANCE.SetThreadExecutionState(WinBase.ES_CONTINUOUS or flags) } }
    }
}
