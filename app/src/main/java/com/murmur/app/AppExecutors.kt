package com.murmur.app

import android.os.Process
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * Process-wide background executors decoupled from [DictationService] so [MurmurApp.onCreate],
 * [MurmurKeyboard], and [SnapBridge] never trigger [DictationService] `<clinit>` on the main
 * thread, and latency-sensitive warm-ups/haptics never queue behind heavy disk I/O.
 */
internal object AppExecutors {
    /** Default-priority pool for Prefs/Keystore warm-up, LiveAlerts badge, audio focus, and haptics. */
    val fastWarmPool: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
            r.run()
        }, "murmur-fast-warm").apply { isDaemon = true }
    }

    /** Background-priority serial queue for disk reads/writes (History, PersonalMemory, SnapTrace, TileService). */
    val bgDiskPool: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "murmur-bg-disk").apply { isDaemon = true }
    }

    /** Shared network pool for concurrent cloud warm-ups, progressive chunks, and Gemini setup overlap. */
    val netPool: ExecutorService = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "murmur-net").apply { isDaemon = true }
    }

    /** Daemon scheduler for cancellable idle timers (such as the 75 s NPU idle unload). */
    val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "murmur-sched").apply { isDaemon = true }
    }
}
