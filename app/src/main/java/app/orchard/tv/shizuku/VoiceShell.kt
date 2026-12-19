package app.orchard.tv.shizuku

import android.util.Log
import androidx.annotation.Keep

/**
 * The half of voice control that runs as shell (uid 2000), started by Shizuku.
 *
 * Everything here is a call a normal app cannot make: reading the assistant's log, and reaching
 * its services without going through `am`. The reason is Android 13's logd: it hands every client
 * that holds READ_LOGS to LogcatManagerService, which approves only a process whose state is TOP
 * and declines everyone else, so an app sees zero lines however it is granted (logd/LogReader.cpp,
 * the AddPendingThread branch). A uid below AID_APP_START is exempt, and this process has one.
 *
 * It is a long-lived process on purpose. Starting one costs 120-200 ms here, which is more than
 * the assistant's own sentence takes to begin (130 ms), so anything that had to start a process
 * per instruction would always be late. Being a bound service, it is started once and then each
 * call is a binder transaction of about a millisecond.
 *
 * No `Context` is used: the documentation is explicit that a user service is not a valid
 * application process and most of `Context` does not work in it. Everything goes through `sh`,
 * which is what has the identity anyway.
 */
/*
 * Kept from R8 by name: Shizuku's server loads this class out of the APK with reflection, in a
 * process this app does not own, so nothing in the code refers to it in a way R8 can see. The
 * rule is in proguard-rules.pro; the annotation is the reminder that it must stay.
 */
@Keep
class VoiceShell : IVoiceShell.Stub() {

    /**
     * The assistant's newest lines, kept in memory by a logcat that never stops following.
     *
     * Following is what makes this cheap: one logcat started when the service starts, blocked on
     * the socket when nothing is happening, costing nothing while the TV is idle. The alternative
     * -- running `logcat -d` per call -- was measured at 2200 ms a call on this TV, because each
     * one walks the whole ring buffer, which is ten times the cost of the `am` calls this was
     * meant to replace.
     *
     * Only the two lines that carry something are kept: an instruction, and the sentence the
     * viewer said. One conversation produces about seven under these tags; the rest are counters.
     */
    private val recent = ArrayDeque<String>()

    /**
     * Whether a logcat is following the log right now.
     *
     * Guarded by [recent] so a poll never sees a half-restarted reader. This is the one thing
     * that has to be watched: logcat exits on its own -- logd restarts, the buffer is reset, the
     * process is reaped -- and when it does, [forEachLine] simply returns and the thread ends.
     * The service stays bound and every [linesSince] call answers instantly with nothing, which
     * is indistinguishable from a quiet TV. That is exactly how six bound services were found
     * alive on one TV with no logcat among them, all of them returning empty forever.
     */
    private var readerAlive = false

    /** Set by [destroy]; stops the supervisor so a discarded service does not keep respawning. */
    @Volatile
    private var stopped = false

    /** The logcat being followed, so [restartReader] and [destroy] can end it. */
    @Volatile
    private var current: Process? = null

    /**
     * When this service was last asked anything, so an abandoned one can end itself.
     *
     * Shizuku starts a new process per bind and was observed leaving the previous one behind:
     * six of them were found alive on this TV after six Aerial restarts, each with no logcat and
     * no thread of its own, each still holding a binder. Nothing talks to an orphan, and a live
     * service is polled every 50 ms, so silence for [IDLE_EXIT_MS] means abandoned. Ending here
     * costs nothing and is the difference between one process per Aerial restart forever and
     * exactly one.
     */
    @Volatile
    private var lastCall = System.currentTimeMillis()

    init {
        Thread({ supervise() }, "AerialVoiceReader").apply { isDaemon = true }.start()
        Thread({ reap() }, "AerialVoiceReaper").apply { isDaemon = true }.start()
    }

    /** Ends a service nobody is using; see [lastCall]. */
    private fun reap() {
        while (!stopped) {
            runCatching { Thread.sleep(REAP_EVERY_MS) }
            if (stopped) break
            val idle = System.currentTimeMillis() - lastCall
            if (idle > IDLE_EXIT_MS) {
                log("no call for ${idle / 1000} s; ending")
                destroy()
                return
            }
        }
    }

    /**
     * Keeps a logcat running for the life of the service.
     *
     * The follow itself is one process, blocked on its socket and costing nothing while the TV is
     * idle -- which is why it is used instead of `logcat -d` per call (2200 ms a call here, since
     * each one walks the whole ring buffer). The loop is what was missing: `forEachLine` returns
     * when logcat exits, and without a supervisor the service went quietly blind.
     *
     * A short pause between attempts: if logd is restarting, respawning in a tight loop would
     * only fail repeatedly. Half a second is short enough that a sentence said in the gap is
     * still in the buffer when the new logcat starts, because `-T 1` replays what it has not
     * printed yet.
     */
    private fun supervise() {
        while (!stopped) {
            try {
                follow()
                log("logcat ended; starting it again")
            } catch (t: Throwable) {
                log("logcat failed (${t.javaClass.simpleName}); starting it again")
            } finally {
                synchronized(recent) { readerAlive = false }
            }
            if (stopped) break
            runCatching { Thread.sleep(RESTART_DELAY_MS) }
        }
    }

    /** One logcat, followed until it exits; keeps the two line kinds it carries. */
    private fun follow() {
        val logcat = ProcessBuilder(
            "/system/bin/logcat", "-T", "1", "-v", "time",
            "-s", "=vc=cp=nlp=:I", "=vc=app=proc=:D", "=vc=nlp=stats=util=:D",
            "=vc=um=:I", "=vc=en=impl=:I", "*:S",
        ).redirectErrorStream(true).start()
        synchronized(recent) { readerAlive = true }
        current = logcat
        logcat.inputStream.bufferedReader().forEachLine { line ->
            when {
                line.contains("receive nlp instruction PlaybackController.") -> keep(line)
                line.contains("handleOperate, opt:") -> keep(line)
                // The foreground app Xiaomi itself sees. Kept so the caller can hand a sentence
                // back to the assistant when a player it controls natively (QQ music, etc.) is in
                // front instead of driving it through the log fallback.
                line.contains("handleOperate|top{") -> keep(line)
                line.contains("statistics | report, map:") && line.contains("query=") ->
                    keep(line)
                // The words themselves, 84 ms before the instruction and 172 ms before the
                // assistant speaks (measured over 24 sentences). Only usable when the viewer
                // has chosen the words trigger, but it is kept either way -- the line is cheap
                // and a switch that needed the service rebound would be no switch at all.
                line.contains("startCollect, query:") -> keep(line)
                // The follow-up. The assistant answers a sentence it could not carry out by
                // asking a question of its own -- "请问你想播放什么？" -- which is a new
                // dialogue, not part of the sentence that was cut. Both of these lines start it.
                line.contains("showToastCard:") -> keep(line)
                line.contains("startTts ") -> keep(line)
            }
        }
    }

    /** Remembers one line, dropping the oldest so a long session cannot grow without bound. */
    private fun keep(line: String) {
        synchronized(recent) {
            recent.addLast(line)
            while (recent.size > KEEP_LINES) recent.removeFirst()
        }
    }

    /** Lines printed after [after], as logcat's own time stamps; every line when it is null. */
    override fun linesSince(after: String?, max: Int): String = synchronized(recent) {
        lastCall = System.currentTimeMillis()
        val wanted = recent.asSequence()
            .filter { after == null || it.take(STAMP_LEN) > after }
            .toList()
            .takeLast(max)
        wanted.joinToString("\n")
    }

    /** How many lines are being held, for the diagnostics. */
    override fun bufferedLines(): Int = synchronized(recent) {
        lastCall = System.currentTimeMillis()
        recent.size
    }

    /** Whether the logcat is running; see [readerAlive]. */
    override fun healthy(): Boolean = synchronized(recent) {
        lastCall = System.currentTimeMillis()
        readerAlive
    }

    /**
     * Ends the current logcat, so the supervisor starts a new one.
     *
     * Used when a poll finds the service alive but blind: killing logcat is cheaper than binding
     * a new service, and it is the supervisor -- not the caller -- that brings it back.
     */
    override fun restartReader() {
        current?.let { runCatching { it.destroy() } }
    }

    override fun run(command: String): String = shell(command)

    override fun mediaKey(keyCode: Int) {
        // `input keyevent` sends the press and the release itself; a second call for the release
        // is not a thing it understands and would only add 120 ms to a path that has to be fast.
        exec("/system/bin/input", "keyevent", keyCode.toString())
    }

    /**
     * Cuts the assistant off.
     *
     * Split from [answer] on purpose: the cut is the part that has to be early -- it is timed
     * against a voice that has already started -- while the reply only has to sound natural
     * after it. Sending them as one call made the caller wait for the reply's 250 ms gap and for
     * a second service start before its media key went out at all, which is the difference
     * between cutting the first syllable and cutting none of it.
     */
    override fun stopSpeech() {
        startServiceFast(VOICE_SERVICE, STOP_SPEAKING)
    }

    /**
     * Speaks after the cut, once the assistant has released the audio.
     *
     * Measured on the TV: a reply asked for three milliseconds after the stop never plays while
     * the assistant is talking, and the same reply plays at once when it is silent. So the gap
     * is not optional, but it belongs to the reply alone -- [stopSpeech] is what the fast path
     * calls, and this is what the caller may run after it.
     */
    override fun answer(action: String, text: String): String {
        // `action` is only here because the caller has it; the text is what gets spoken.
        val started = System.currentTimeMillis()
        startService(VOICE_SERVICE, STOP_SPEAKING)
        runCatching { Thread.sleep(REPLY_DELAY_MS) }
        startService(TTS_SERVICE, PLAY_TTS, "--es", "text", text)
        startService(VOICE_SERVICE, HIDE_WINDOW)
        val took = System.currentTimeMillis() - started
        log("answered in $took ms")
        return "answered in $took ms"
    }

    override fun destroy() {
        stopped = true
        current?.let { runCatching { it.destroy() } }
        System.exit(0)
    }

    /** Its own line in logcat, for the diagnostics report. */
    private fun log(message: String) = Log.i("AerialVoiceShell", message)

    /** Runs one command and returns everything it printed. */
    private fun shell(command: String): String = runCatching {
        val process = ProcessBuilder("/system/bin/sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        process.waitFor()
        output
    }.getOrElse { "failed: ${it.javaClass.simpleName}" }

    /**
     * Runs one binary directly, with no `sh` in between.
     *
     * The shell wrapper costs a process start of its own: measured here at 65 ms for
     * `sh -c "cmd activity start-service ..."` against 43 ms for the same `cmd` run directly.
     * On the path that decides whether the first syllable gets cut, 22 ms is worth not having.
     */
    private fun exec(vararg argv: String): String = runCatching {
        val process = ProcessBuilder(*argv).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        process.waitFor()
        output
    }.getOrElse { "failed: ${it.javaClass.simpleName}" }

    /** `cmd activity start-service -n <service> -a <action> [extra...]`, run without a shell. */
    private fun startService(service: String, action: String, vararg extra: String): String {
        val argv = arrayOf(
            "/system/bin/cmd", "activity", "start-service", "-n", service, "-a", action,
        ) + extra
        return exec(*argv)
    }

    /**
     * `startService`, by calling the activity manager over binder instead of starting a process.
     *
     * This is the whole remaining cost of the cut. `/system/bin/cmd` is an `app_process`
     * launcher: measured on this TV at 43 ms, against a budget of 48 ms between the assistant
     * announcing its instruction and the first audio. That 43 ms is almost all ART starting up,
     * which is why it is skipped here -- this process is already running, so a binder transaction
     * into the activity manager costs about a millisecond.
     *
     * Nothing here is an app-facing API: `IActivityManager` is reached by reflection, which a
     * uid-2000 process is allowed (it is the hidden-API restriction that only applies to apps).
     * Every step can fail on another Android version, so [startServiceFast] falls back to
     * `/system/bin/cmd` -- the slow path is always correct, this one is only faster.
     */
    private fun binderStartService(service: String, action: String): Boolean = runCatching {
        val component = android.content.ComponentName.unflattenFromString(service)
            ?: return@runCatching false
        val intent = android.content.Intent(action).setComponent(component)
        val manager = activityManager() ?: return@runCatching false
        val method = startServiceMethod() ?: return@runCatching false
        // The arguments follow the shape that was found: the older ones take one fewer String.
        val args: Array<Any?> = when (method.parameterTypes.size) {
            7 -> arrayOf(null, intent, null, false, SHELL_PACKAGE, null, 0)
            6 -> arrayOf(null, intent, null, false, SHELL_PACKAGE, 0)
            else -> return@runCatching false
        }
        method.invoke(manager, *args)
        true
    }.getOrElse {
        // Said out loud rather than swallowed: the whole point of this path is that it is fast,
        // so a silent fall back to `cmd` looks exactly like this having worked.
        log("binder start failed (${it.javaClass.simpleName}: ${it.message}); using cmd")
        false
    }

    /** The activity manager singleton, reflected once; null when this build hides it. */
    @Volatile
    private var activityManager: Any? = null
    @Volatile
    private var managerChecked = false

    private fun activityManager(): Any? {
        if (managerChecked) return activityManager
        managerChecked = true
        activityManager = runCatching {
            val cls = Class.forName("android.app.ActivityManager")
            val getService = cls.getDeclaredMethod("getService")
            getService.isAccessible = true
            getService.invoke(null)
        }.getOrElse {
            log("no activity manager (${it.javaClass.simpleName}); using cmd")
            null
        }
        return activityManager
    }

    /** `IActivityManager.startService`, looked up once by name and parameter type. */
    @Volatile
    private var startServiceMethod: java.lang.reflect.Method? = null
    @Volatile
    private var methodChecked = false

    private fun startServiceMethod(): java.lang.reflect.Method? {
        if (methodChecked) return startServiceMethod
        methodChecked = true
        startServiceMethod = runCatching {
            val manager = activityManager() ?: return@runCatching null
            // Looked up on the interface, not on the proxy class: `ActivityManager.getService()`
            // returns IActivityManager$Stub$Proxy, and a proxy's declared methods are the AIDL
            // transaction wrappers, whose signatures do not match the interface's by name.
            val iface = Class.forName("android.app.IActivityManager")
            val callerType = Class.forName("android.app.IApplicationThread")
            // Try the shapes Android has used, newest first; the first that resolves is used.
            val wanted = listOf(
                arrayOf(
                    callerType, android.content.Intent::class.java, String::class.java,
                    Boolean::class.javaPrimitiveType, String::class.java, String::class.java,
                    Integer.TYPE,
                ),
                arrayOf(
                    callerType, android.content.Intent::class.java, String::class.java,
                    Boolean::class.javaPrimitiveType, String::class.java, Integer.TYPE,
                ),
                arrayOf(
                    callerType, android.content.Intent::class.java, String::class.java,
                    String::class.java, String::class.java, Integer.TYPE,
                ),
            )
            for (params in wanted) {
                val found = runCatching { iface.getMethod("startService", *params) }.getOrNull()
                if (found != null) {
                    log("found startService/${params.size} on IActivityManager")
                    return@runCatching found
                }
            }
            null
        }.getOrElse {
            log("no startService method (${it.javaClass.simpleName}); using cmd")
            null
        }
        return startServiceMethod
    }

    /**
     * Starts a service by the fastest route that works, reporting which one it took.
     *
     * The timing is logged because this is the number the cut is judged by: a print out of
     * "cut in 2 ms (binder)" against "cut in 44 ms (cmd)" is the whole difference between
     * cutting the first syllable and not.
     */
    private fun startServiceFast(service: String, action: String) {
        val started = System.currentTimeMillis()
        if (binderStartService(service, action)) {
            log("$action started in ${System.currentTimeMillis() - started} ms (binder)")
            return
        }
        startService(service, action)
        log("$action started in ${System.currentTimeMillis() - started} ms (cmd)")
    }

    companion object {
        /** Where the service lives, as `cmd activity start-service` wants it. */
        private const val VOICE_SERVICE = "com.xiaomi.voicecontrol/.VoiceControlService"
        private const val TTS_SERVICE =
            "com.xiaomi.voicecontrol/.fullduplex.FullDuplexDebugService"

        private const val STOP_SPEAKING = "com.xiaomi.mitv.voice.STOPSPEAKING"
        private const val HIDE_WINDOW = "com.xiaomi.mitv.voice.HIDE_SEARCH_WINDOW"
        private const val PLAY_TTS = "com.xiaomi.voicecontrol.PLAY_TTS"

        /** How long the stop gets before the reply is asked for; see [answer]. */
        private const val REPLY_DELAY_MS = 250L

        /** How long before a dead logcat is started again; see [supervise]. */
        private const val RESTART_DELAY_MS = 500L

        /**
         * How long a service may go unused before it ends itself, and how often to look.
         *
         * Ten minutes is far longer than the poll interval (50 ms) and far shorter than the gap
         * between Aerial restarts, so a bound service is never mistaken for an abandoned one.
         */
        private const val IDLE_EXIT_MS = 10 * 60_000L
        private const val REAP_EVERY_MS = 60_000L

        /** Plenty for a conversation; the file version kept a few hundred for the same reason. */
        private const val KEEP_LINES = 200

        /** logcat's -v time stamp, and how many characters of a line it occupies. */
        private const val STAMP_LEN = 18

        /** The caller `startService` is attributed to; shell, since that is what this process is. */
        private const val SHELL_PACKAGE = "com.android.shell"
    }
}
