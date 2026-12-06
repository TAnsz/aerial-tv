package app.orchard.tv.system

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import app.orchard.tv.guard.RevivalListener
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
 * and `not hit app processor`. So the instruction is read from the log and the matching media key
 * is sent, which Android delivers to the media button session -- the player the viewer is watching.
 *
 * The assistant does not check that anything is playing before it says "好的"; a key sent with no
 * player would land nowhere, and one sent while another app plays music would stop that music.
 * So each instruction is first matched against the session that is actually active: nothing
 * playing means nothing is sent. See [target].
 *
 * Reading another app's log needs READ_LOGS, which no app can take for itself: tools/install.sh
 * grants it over ADB once. Without it the log cannot be opened, nothing here runs, and the TV
 * behaves exactly as it did before. Only lines carrying an `opt:` instruction are looked at.
 */
object VoiceRemote {
    private const val TAG = "AerialVoice"

    /**
     * The line that carries the instruction, and the one the viewer actually hears about.
     *
     * The assistant writes two: a long statistics report under `=vc=nlp=stats=util=` about a
     * second and a half later, and this short one first:
     *
     * ```
     * D/=vc=app=proc=( 2253): OpIoPool-thread-2 | handleOperate, opt: PAUSE_PLAYING, detail:
     * D/=vc=app=proc=( 2253): OpIoPool-thread-5 | handleOperate, opt: SEEK_TO_RELATIVE_POS,
     *                                          detail: |relativePostionInMillis|20000
     * ```
     *
     * The short one is used: it appears first, it carries the same instruction, and being short
     * it survives logcat's compact formats (the statistics line is ~900 bytes of JSON and a
     * compact format can cut it before the `opt:`).
     */
    private const val VOICE_LOG_MARK = "app=proc="

    /** The two logcat tags, as logcat's -s wants them (the equals signs are part of the tag). */
    private const val PROC_TAG = "=vc=app=proc="
    private const val STATS_TAG = "=vc=nlp=stats=util="

    /**
     * The second line, the one with what the viewer actually said: the statistics report ends in
     * `query=下一集`. It comes about 1.5 s after the instruction and is ~900 bytes of JSON, so it
     * is never used to trigger anything -- only to know the words.
     */
    private const val STATS_LOG_MARK = "nlp=stats=util"

    /** `query=` runs to the end of the report: `..., requestid=<id>, query=下一集}`. */
    private val QUERY = Regex("query=([^,}]+)")

    /** The assistant's package, and the two components this talks to. */
    private const val ASSISTANT_PACKAGE = "com.xiaomi.voicecontrol"
    private const val VOICE_SERVICE = "com.xiaomi.voicecontrol/.VoiceControlService"
    private const val TTS_SERVICE = "com.xiaomi.voicecontrol/.fullduplex.FullDuplexDebugService"

    private val OPT = Regex(
        "opt: (PAUSE_PLAYING|RESUME_PLAYING|NEXT_EPISODE|PREVIOUS_EPISODE|SEEK_TO_RELATIVE_POS" +
            "|SEEK_TO_POSITION|FAST_FORWARD|REWIND|STOP_PLAYING)\\b",
    )

    /** Kept only to reach the media session manager from the log thread's posted work. */
    @Volatile
    private var appContext: Context? = null

    private val running = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private var process: Process? = null

    /**
     * One sentence can produce the same instruction twice (the assistant logs it twice in the
     * same millisecond), and two sentences said back to back are seconds apart. Anything inside
     * this window with the same instruction is the same sentence.
     */
    private const val REPEAT_WINDOW_MS = 1_500L
    private var lastInstruction: Pair<String, Long>? = null

    /** Set by the one-off probe in [follow]; see there. */
    private var probed = false

    /**
     * What the viewer said, as the assistant heard it, kept for the instruction it belongs to.
     * The words arrive after the instruction, so the instruction is acted on first and the words
     * are attached for the log and for the spoken answer.
     */
    @Volatile
    private var lastSaid = ""

    /** The instruction whose sentence has not arrived yet, for the log line the words complete. */
    @Volatile
    private var pendingAction: String? = null

    /** True once the log was opened; false when READ_LOGS is missing, for the diagnostics report. */
    @Volatile
    var reading = false
        private set

    /** The last instruction that was carried out, and the last one that was dropped and why. */
    @Volatile
    var lastSent = ""
        private set
    @Volatile
    var lastDropped = ""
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
            // Same shape as the channel assistant that works on Xiaomi TVs: an explicit tag
            // filter (-s) and -T 1, which starts from the newest line and then follows.
            //
            // The filter is what makes it work. Without it the child sat with utime 0 on
            // MiTV-ASSU0 and read not one byte, while the identical command in a shell read
            // thousands of lines in the same seconds; nothing else about the call differed.
            //
            // -v brief keeps the whole line: measured 1222 bytes for the statistics report
            // against 1241 in -v time, the difference being the timestamp's own width.
            val builder = ProcessBuilder(
                "/system/bin/logcat", "-T", "1", "-v", "brief",
                "-s", "$STATS_TAG:D", "$PROC_TAG:D", "AerialDiag:I", "*:S",
            )
            builder.redirectErrorStream(true)
            val p = builder.start()
            process = p
            reading = true
            DiagLog.i("voice: watching the assistant's log")
            BufferedReader(InputStreamReader(p.inputStream)).use { input ->
                var seen = 0
                while (true) {
                    val line = input.readLine() ?: break
                    // Counted so the diagnostics can tell "the log was never readable" from
                    // "readable but this sentence was not in it".
                    if (++seen % 500 == 0) DiagLog.i("voice: $seen log lines read so far")
                    // Two lines matter, and they arrive in this order:
                    //   =vc=app=proc=       short, the instruction and its amount -- acts at once
                    //   =vc=nlp=stats=util= long JSON, and the only one with what was said
                    // Reading both is what makes the log line "voice: NEXT_EPISODE (下一集)".
                    if (line.contains(VOICE_LOG_MARK) && line.contains("opt:")) {
                        handle(line)
                    } else if (line.contains(STATS_LOG_MARK) && line.contains("query=")) {
                        rememberQuery(line)
                    } else if (line.contains("AerialDiag") && !probed) {
                        // Probe: proves the child reads at all. Once only -- the line this writes
                        // is itself AerialDiag, and reading that again would loop for ever.
                        probed = true
                        DiagLog.i("voice: probe read a line")
                    }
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
        // The assistant logs the same instruction twice in the same millisecond (measured: two
        // identical lines at 22:59:26.203 for one "下一集"). Without this, one sentence would
        // skip two episodes.
        val now = SystemClock.elapsedRealtime()
        val last = lastInstruction
        if (last != null && last.first == action && now - last.second < REPEAT_WINDOW_MS) return
        lastInstruction = action to now
        // The words come with the statistics line, 1.5 s after this one, so the key goes out at
        // once and the sentence is recorded when it arrives. Waiting for it would put 1.5 s
        // between "快进" and the picture moving, which is worse than a log line that reads
        // "NEXT_EPISODE (下一集)" a moment later.
        pendingAction = action
        handler.post { send(action) }
    }

    /**
     * Keeps the words of the sentence just recognised. Recorded and spoken back, never acted on:
     * the instruction is what decides what happens, and the assistant has already turned "下一期"
     * and "下一集" into the same NEXT_EPISODE.
     */
    private fun rememberQuery(line: String) {
        val said = QUERY.find(line)?.groupValues?.get(1)?.trim().orEmpty()
        if (said.isEmpty()) return
        lastSaid = said
        val action = pendingAction
        pendingAction = null
        DiagLog.i(if (action == null) "voice: heard \"$said\"" else "voice: $action (\"$said\")")
    }

    /** Sends the media key for one instruction, on the main thread, once a player is known. */
    private fun send(action: String) {
        val keyCode = keyFor(action) ?: return
        val target = target(action)
        if (target == null) {
            lastDropped = "$action: no player"
            Log.i(TAG, "voice: $action, nothing playing; no key sent")
            DiagLog.i("voice: $action, nothing playing; no key sent")
            return
        }
        lastSent = action
        Log.i(TAG, "voice: $action -> $keyCode for ${target.packageName}")
        DiagLog.i("voice: $action -> key $keyCode for ${target.packageName}")
        key(keyCode)
        // The assistant's own reply is about to say it cannot do this, which is no longer true.
        // Silence it and answer in its voice instead, once the key has been taken.
        handler.postDelayed({ takeOverSpeech(action) }, 350)
    }

    /**
     * Replaces the assistant's "暂时不支持" with the answer that matches what was done.
     *
     * It starts speaking its refusal about a second after the instruction, so the line it is
     * saying has to be cut first: STOPSPEAKING reaches the service's StopSpeakingHandler, which
     * stops the TTS stream outright (measured on MiTV-ASSU0: "stopTts ... stopDirectly: true").
     * HIDE_SEARCH_WINDOW takes the card down with it.
     *
     * Then the same service speaks our line through PLAY_TTS, whose extra is `text`. That is the
     * assistant's own voice, so the viewer hears one answer rather than two.
     */
    private fun takeOverSpeech(action: String) {
        val context = appContext ?: return
        val reply = replyFor(action) ?: return
        sendToAssistant(context, "com.xiaomi.mitv.voice.STOPSPEAKING", null, VOICE_SERVICE)
        sendToAssistant(context, "com.xiaomi.mitv.voice.HIDE_SEARCH_WINDOW", null, VOICE_SERVICE)
        // A moment after the stop, or the two race and the refusal is spoken over the reply.
        handler.postDelayed({
            sendToAssistant(context, "com.xiaomi.voicecontrol.PLAY_TTS", reply, TTS_SERVICE)
        }, 250)
    }

    /**
     * What to say back, or null to leave the assistant's own reply alone.
     *
     * Short and fixed on purpose: a reply that repeats what was said ("已为您快进") is longer than
     * the moment it describes, and the viewer is looking at the picture, not listening to prose.
     */
    private fun replyFor(action: String): String? = when (action) {
        "PAUSE_PLAYING" -> "已暂停"
        "RESUME_PLAYING" -> "继续播放"
        "NEXT_EPISODE" -> "下一集"
        "PREVIOUS_EPISODE" -> "上一集"
        "SEEK_TO_RELATIVE_POS", "FAST_FORWARD", "SEEK_TO_POSITION" -> "已快进"
        "REWIND" -> "已快退"
        "STOP_PLAYING" -> "已停止"
        else -> null
    }

    private fun sendToAssistant(context: Context, action: String, text: String?, component: String) {
        val intent = android.content.Intent(action)
            .setComponent(ComponentName(ASSISTANT_PACKAGE, component))
        if (text != null) intent.putExtra("text", text)
        // startService first: both of these services already run, so this only hands them an
        // instruction. startForegroundService would demand startForeground() within five seconds
        // from a service that may not call it, which is a crash rather than a fallback. It is
        // also Android 8 (API 26), and Aerial runs on 5.0.
        runCatching { context.startService(intent) }.onFailure {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { context.startForegroundService(intent) }.onFailure { t ->
                    Log.i(TAG, "voice: could not reach the assistant (${t.javaClass.simpleName})")
                }
            }
        }
    }

    /** The key one instruction means, or null for an instruction this does not handle. */
    private fun keyFor(action: String): Int? = when (action) {
        "PAUSE_PLAYING", "STOP_PLAYING" -> KeyEvent.KEYCODE_MEDIA_PAUSE
        "RESUME_PLAYING" -> KeyEvent.KEYCODE_MEDIA_PLAY
        "NEXT_EPISODE" -> KeyEvent.KEYCODE_MEDIA_NEXT
        "PREVIOUS_EPISODE" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        // The player decides what a forward/back key means: TVBox moves by its own step (20 s),
        // and a player without that command ignores it rather than breaking.
        "SEEK_TO_RELATIVE_POS", "FAST_FORWARD", "SEEK_TO_POSITION" ->
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
        "REWIND" -> KeyEvent.KEYCODE_MEDIA_REWIND
        else -> null
    }

    /**
     * The session this instruction may drive, or null when there is none.
     *
     * Only a session that is playing (or paused mid-film) counts: a stopped one means the viewer
     * is on a Home screen, where "下一集" has nothing to act on. A session that does not claim the
     * command is skipped too -- Android drops such a key, and sending it would only risk reaching
     * a different app's music. This is what keeps "暂停" from stopping music the viewer did not
     * ask about, and "快进" from doing nothing quietly.
     */
    private fun target(action: String): MediaController? {
        val context = appContext ?: return null
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return null
        // getActiveSessions needs a notification listener, which Aerial already has for revival.
        val sessions = runCatching {
            manager.getActiveSessions(ComponentName(context, RevivalListener::class.java))
        }.getOrElse { t ->
            Log.i(TAG, "voice: cannot list sessions (${t.javaClass.simpleName})")
            return null
        }
        val wanted = actionToPlaybackAction(action)
        val playing = sessions.filter { controller ->
            val state = controller.playbackState ?: return@filter false
            if (state.state != PlaybackState.STATE_PLAYING &&
                state.state != PlaybackState.STATE_PAUSED &&
                state.state != PlaybackState.STATE_BUFFERING
            ) {
                return@filter false
            }
            wanted == 0L || (state.actions and wanted) != 0L
        }
        if (playing.isEmpty() && sessions.isNotEmpty()) {
            // Worth a line: it is what a player that does not claim the command looks like, and
            // what "the key did nothing" is reported as (TVBox before it advertised FAST_FORWARD).
            DiagLog.i("voice: no session claims $action (${sessions.joinToString { it.packageName }})")
        }
        return playing.firstOrNull()
    }

    /** The PlaybackState action a media key turns into, or 0 when any active session will do. */
    private fun actionToPlaybackAction(action: String): Long = when (action) {
        "PAUSE_PLAYING", "STOP_PLAYING" -> PlaybackState.ACTION_PAUSE
        "RESUME_PLAYING" -> PlaybackState.ACTION_PLAY
        "NEXT_EPISODE" -> PlaybackState.ACTION_SKIP_TO_NEXT
        "PREVIOUS_EPISODE" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
        "SEEK_TO_RELATIVE_POS", "FAST_FORWARD", "SEEK_TO_POSITION" ->
            PlaybackState.ACTION_FAST_FORWARD
        "REWIND" -> PlaybackState.ACTION_REWIND
        else -> 0L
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
