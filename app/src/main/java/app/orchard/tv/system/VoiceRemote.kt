package app.orchard.tv.system

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lets Xiaomi's voice assistant control whatever player is in front.
 *
 * The assistant (com.xiaomi.voicecontrol) recognises the sentence and resolves it to a playback
 * instruction, then looks for an app it knows how to drive. TVBox and every other third-party
 * player are not on that list, so it logs `=vc=app=proc=:not hit app processor` and does nothing.
 * But the same line of its log carries the instruction it resolved to, already parsed -- no
 * Chinese to interpret here:
 *
 * ```
 * =vc=aam=, opt: PAUSE_PLAYING
 * =vc=aam=, opt: RESUME_PLAYING
 * =vc=aam=, opt: NEXT_EPISODE
 * =vc=aam=, opt: PREVIOUS_EPISODE
 * =vc=aam=, opt: SEEK_TO_RELATIVE_POS  detail: |relativePostionInMillis|20000
 * ```
 *
 * Verified on a Redmi A Pro 75 2026 (MiTV-ASSU0, Android 14, HyperOS TV OS3.0.116.0): saying
 * 暂停 / 继续播放 / 快进 / 下一集 produced exactly those lines, each followed by `RESULT_FAIL`
 * and `not hit app processor`. This reads that line and sends the matching media key, which
 * Android delivers to the media button session -- the player the viewer is watching.
 *
 * Reading another app's log needs READ_LOGS, which no app can take for itself: tools/install.sh
 * grants it over ADB once. Without it the log cannot be opened, nothing here runs, and the TV
 * behaves exactly as it did before. Only lines carrying an `opt:` instruction are looked at.
 */
object VoiceRemote {
    private const val TAG = "AerialVoice"

    /** The assistant's tag for the line that carries the resolved instruction. */
    private const val VOICE_LOG_MARK = "nlp=stats=util"

    private val OPT = Regex(
        "opt: (PAUSE_PLAYING|RESUME_PLAYING|NEXT_EPISODE|PREVIOUS_EPISODE|SEEK_TO_RELATIVE_POS" +
            "|SEEK_TO_POSITION|FAST_FORWARD|REWIND|STOP_PLAYING)\\b",
    )

    /** Kept only to reach AudioManager from the log thread's posted work. */
    @Volatile
    private var appContext: Context? = null

    private val running = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private var process: Process? = null

    /** True once the log was opened; false when READ_LOGS is missing, for the diagnostics report. */
    @Volatile
    var reading = false
        private set

    /**
     * Starts following the assistant's log once, for the life of the process. Safe to call from
     * anywhere and more than once; only the first call starts it.
     */
    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        val t = Thread({ follow(app) }, "AerialVoice")
        t.isDaemon = true
        t.start()
    }

    private fun follow(context: Context) {
        try {
            // The buffer already holds lines from before this started, and a stale "next episode"
            // would change what the viewer is watching. -T with a wall-clock time keeps only what
            // comes after it; logcat stamps lines with this TV's clock.
            val since = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            val builder = ProcessBuilder("/system/bin/logcat", "-T", since, "-v", "brief")
            builder.redirectErrorStream(true)
            val p = builder.start()
            process = p
            reading = true
            DiagLog.i("voice: watching the assistant's log")
            BufferedReader(InputStreamReader(p.inputStream)).use { input ->
                while (true) {
                    val line = input.readLine() ?: break
                    // Cheap reject first: only the instruction line carries both.
                    if (line.contains(VOICE_LOG_MARK) && line.contains("opt:")) handle(line)
                }
            }
        } catch (t: Throwable) {
            // No READ_LOGS, or no logcat on this firmware: the TV works as it always did.
            reading = false
            Log.i(TAG, "the assistant's log is not readable (${t.javaClass.simpleName}); voice control off")
            DiagLog.i("voice: the assistant's log is not readable (${t.javaClass.simpleName})")
        } finally {
            running.set(false)
            reading = false
            process?.destroy()
            process = null
        }
    }

    private fun handle(line: String) {
        val opt = OPT.find(line) ?: return
        val action = opt.groupValues[1]
        Log.i(TAG, "voice: $action")
        DiagLog.i("voice: $action")
        handler.post { send(action) }
    }

    /** Sends the media key for one instruction, on the main thread. */
    private fun send(action: String) {
        when (action) {
            "PAUSE_PLAYING", "STOP_PLAYING" -> key(KeyEvent.KEYCODE_MEDIA_PAUSE)
            "RESUME_PLAYING" -> key(KeyEvent.KEYCODE_MEDIA_PLAY)
            "NEXT_EPISODE" -> key(KeyEvent.KEYCODE_MEDIA_NEXT)
            "PREVIOUS_EPISODE" -> key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            // The player decides what a forward/back key means: TVBox moves by its own step
            // (20 s), and a player without that command ignores it rather than breaking.
            "SEEK_TO_RELATIVE_POS", "FAST_FORWARD", "SEEK_TO_POSITION" ->
                key(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            "REWIND" -> key(KeyEvent.KEYCODE_MEDIA_REWIND)
        }
    }

    private fun key(keyCode: Int) {
        val audio = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        // Both events: Android reads a lone ACTION_DOWN as a key held down.
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }.onFailure { Log.w(TAG, "could not send key $keyCode", it) }
    }
}
