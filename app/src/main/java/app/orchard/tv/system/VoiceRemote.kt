package app.orchard.tv.system

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import app.orchard.tv.guard.RevivalListener
import app.orchard.tv.shizuku.ShizukuChannel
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
 * handleOperate, opt: PAUSE_PLAYING, detail:
 * handleOperate, opt: NEXT_EPISODE, detail:
 * handleOperate, opt: SEEK_TO_RELATIVE_POS, detail: |relativePostionInMillis|20000
 * ```
 *
 * Verified on a Redmi A Pro 75 2026 (MiTV-ASSU0, Android 14, HyperOS TV OS3.0.116.0): saying
 * 暂停 / 继续播放 / 快进 / 下一集 produced exactly those lines. So the instruction is read from
 * the log and the matching media key is sent, which Android delivers to the media button session
 * -- the player the viewer is watching.
 *
 * The assistant does not check that anything is playing before it says "好的"; a key sent with no
 * player would land nowhere, and one sent while another app plays music would stop that music.
 * So each instruction is first matched against the session that is actually active: nothing
 * playing means nothing is sent. See [target].
 *
 * Reading another app's log is not something an app can do here, whatever it is granted: on
 * Android 13 and later logd hands every client that holds READ_LOGS to LogcatManagerService,
 * which approves only a process that is TOP and declines the rest outright. Aerial is never TOP
 * while the viewer is in TVBox. A uid below AID_APP_START is exempt instead, so tools/install.sh
 * leaves a small shell reader following the log and Aerial reads the file it writes. Without it
 * nothing here runs and the TV behaves exactly as it did before. Only lines carrying an `opt:`
 * instruction are looked at.
 *
 * "第三集" is the exception that is not a playback instruction at all: it resolves to
 * `opt: INDEX, detail: |index|3`, a row to pick in the list on screen, which no media key can
 * carry. That one is handed to TVBox, which owns the list. See [selectEpisode].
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
     * The short one is used: it appears first and carries the same instruction, so a key goes out
     * at once rather than 1.5 s later.
     */
    private const val VOICE_LOG_MARK = "app=proc="

    /**
     * The second line, the one with what the viewer actually said: the statistics report ends in
     * `query=下一集`. It comes about 1.5 s after the instruction and is ~900 bytes of JSON, so it
     * is never used to trigger anything -- only to know the words.
     */
    private const val STATS_LOG_MARK = "nlp=stats=util"

    /** logcat's -v time stamp, and how many characters of a line it occupies. */
    private val STAMP = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
    private const val STAMP_LEN = 18

    /** The two logcat tags, as logcat's -s wants them (the equals signs are part of the tag). */
    private const val PROC_TAG = "=vc=app=proc="
    private const val STATS_TAG = "=vc=nlp=stats=util="

    /**
     * The earliest line that names the instruction, and what makes the cut possible at all.
     *
     * The assistant resolves the sentence and then announces the result, one line per instruction
     * it received, *before* it starts its own voice:
     *
     * ```
     * 20:24:14.778 I/=vc=cp=nlp=: FAR_FIELD_callback | receive nlp instruction PlaybackController.Pause
     * 20:24:14.826 D/=vc=cp=tts=: FAR_FIELD_callback | =vc=cp=tts= msg: onPcmData: 0 94
     * 20:24:14.849 D/=vc=app=proc=: OpIoPool-thread-4 | handleOperate, opt: PAUSE_PLAYING, detail:
     * ```
     *
     * Measured on this TV: this line is 48 ms before the first audio and 71 ms before the
     * `handleOperate` line that used to be watched, which arrives 23 ms after the voice has
     * already begun. Watching the later line could never cut the first syllable: a 50 ms poll
     * plus two process starts always lost the race. This one starts the race early instead.
     */
    private const val EARLY_TAG = "=vc=cp=nlp="

    /**
     * The two lines that start a follow-up question, and the words it will say.
     *
     * When the assistant cannot carry an instruction out it does not just give up: it opens a
     * new dialogue and asks. "继续播放" on a player it does not recognise produced exactly this:
     *
     * ```
     * 21:30:23.330 handleOperate, opt: RESUME_PLAYING, state: CONDITION_NOT_SATISFIED
     * 21:30:23.334 PlaybackController.ContinuePlaying -> STATE_FAIL (24000)
     * 21:30:23.331 showToastCard: 请问你想播放什么？
     * 21:30:23.332 startTts 请问你想播放什么？
     * ```
     *
     * The cut only ended the first reply, so the question was heard in full -- and the assistant
     * then waits for an answer nobody is going to give. This is a separate sentence, so it is cut
     * separately.
     */
    private const val TOAST_TAG = "=vc=um="
    private const val TTS_TAG = "=vc=en=impl="

    /** `showToastCard: 请问你想播放什么？, rid: ..., isBubble: false` */
    private val TOAST = Regex("showToastCard: ([^,]+)")

    /** `startTts 请问你想播放什么？` -- no punctuation after the text, it runs to the end. */
    private val TTS = Regex("startTts (.+)$")

    /** `query=` runs to the end of the report: `..., requestid=<id>, query=下一集}`. */
    private val QUERY = Regex("query=([^,}]+)")

    private const val QQSIM_PACKAGE = "com.tencent.qqmusictv"
    private const val MEDIA_PLAY_FROM_SEARCH = "android.media.action.MEDIA_PLAY_FROM_SEARCH"
    private const val EXTRA_QUERY = "query"

    /** Control words understood by the QQMusic-simulator build (`operate` extra). */
    private val MUSIC_PAUSE = Regex("暂停|停一下")
    private val MUSIC_RESUME = Regex("继续播放|继续|恢复播放")
    private val MUSIC_NEXT = Regex("下一首|切歌")
    private val MUSIC_PREV = Regex("上一首")

    /** A play/search request must contain one of these; plain pauses never reach here. */
    private val MUSIC_SEARCH_TRIGGER =
        Regex("播放|放一首|放歌|来一首|我想听|想听|听一下|点歌")
    private val MUSIC_WAKE_PREFIX = Regex("^小爱同学[，,]?\\s*")
    private val MUSIC_PLAY_PREFIX =
        Regex("^(帮我|给我)?(播放|放一首|放歌|来一首|我想听|想听|听一下|点歌)[:：]?\\s*")

    private val OPT = Regex(
        "opt: (PAUSE_PLAYING|RESUME_PLAYING|NEXT_EPISODE|PREVIOUS_EPISODE|SEEK_TO_RELATIVE_POS" +
            "|SEEK_TO_POSITION|FAST_FORWARD|REWIND|STOP_PLAYING|INDEX)\\b",
    )

    /**
     * The same instructions as [OPT], as the early line spells them.
     *
     * Only `PlaybackController.` is matched: the same callback reports `Template.Toast`,
     * `SpeechSynthesizer.Speak` and `Nlp.FinishAnswer` for every sentence, and acting on those
     * would fire on every remark the viewer makes.
     */
    private val EARLY = Regex(
        "receive nlp instruction PlaybackController\\.(Pause|Play|Next|Prev|Seek|FastForward" +
            "|Rewind|Stop|StartOver|SkipStart|SkipEnd|StopAfter|CancelStopAfter" +
            "|ContinuePlaying)\\b",
    )

    /** The action name the early instruction means, in the vocabulary [keyFor] speaks. */
    private fun actionFor(instr: String): String? = when (instr) {
        "Pause" -> "PAUSE_PLAYING"
        "Play", "ContinuePlaying" -> "RESUME_PLAYING"
        "Next", "SkipEnd" -> "NEXT_EPISODE"
        "Prev", "SkipStart" -> "PREVIOUS_EPISODE"
        "Seek" -> "SEEK_TO_RELATIVE_POS"
        "FastForward" -> "FAST_FORWARD"
        "Rewind" -> "REWIND"
        "Stop", "StopAfter" -> "STOP_PLAYING"
        else -> null
    }

    /**
     * The words line, which carries the sentence itself: `startCollect, query:暂停, rid:...`.
     *
     * This is the earliest of the three lines, by a measured 84 ms over the instruction and
     * 172 ms over the first audio (24 sentences). It is only used to *start the cut*, never to
     * send a key -- see [cutOnWords].
     */
    private val WORDS = Regex("startCollect, query:([^,]+)")

    /**
     * What a sentence means, read from the Chinese.
     *
     * Ordered, because the first match wins and the words overlap: "继续播放" contains "播放",
     * "快进" is a prefix of nothing but "后退" would match a bare "退". Only the plain forms are
     * here -- the assistant's own parse ([actionFor]) stays the authority for what happens; this
     * decides only whether the sentence is worth cutting the assistant off for.
     */
    private val WORD_ACTIONS: List<Pair<Regex, String>> = listOf(
        Regex("暂停|停一下|别播了|停下") to "PAUSE_PLAYING",
        Regex("继续|接着播|恢复播放") to "RESUME_PLAYING",
        Regex("下一集|下集|下一个") to "NEXT_EPISODE",
        Regex("上一集|上集|上一个") to "PREVIOUS_EPISODE",
        Regex("快进|快退|后退|往前|往后") to "SEEK_TO_RELATIVE_POS",
        Regex("停止|结束播放|关掉") to "STOP_PLAYING",
    )

    /**
     * The action a sentence means, or null when it is not a playback instruction at all.
     *
     * Null is the common case and the important one: "今天天气怎么样" must not cut anything, and
     * neither must a sentence that merely contains a word that looks like one.
     */
    private fun actionForWords(said: String): String? =
        WORD_ACTIONS.firstOrNull { it.first.containsMatchIn(said) }?.second

    /**
     * The assistant tells us which app is in front on every instruction:
     *
     * ```
     * handleOperate|top{com.tencent.qqmusictv | com.tencent.qqmusictv.app.activity.PlayerActivity}
     * ```
     *
     * This is the same field Xiaomi uses to decide whether it can drive the app itself. When it
     * names one of [NATIVE_APPS], the assistant already knows how to pause/next/seek that player
     * on its own, so our log-driven fallback must leave it alone -- cutting, keying and replying
     * would double-control the player and talk over the assistant's own reply.
     */
    internal val TOP = Regex("handleOperate\\|top\\{([^\\s|}]+)")

    /**
     * Apps Xiaomi's assistant controls natively. When one of these is in front we do nothing at
     * all: no cut, no media key, no spoken reply. The assistant handles the sentence itself.
     *
     * The list comes from the processor classes in com.xiaomi.voicecontrol (its audio/video app
     * processors) and the packages it ships intents for. TVBox deliberately is not here: it was
     * the reason for this whole fallback.
     */
    internal val NATIVE_APPS: Set<String> = setOf(
        "com.tencent.qqmusictv",            // QQ音乐 TV
        "com.tencent.qqmusictvforthird",
        "com.mitv.mivideoplayer",           // 小米视频播放器
        "com.xiaomi.mitv.mediaexplorer",    // 小米媒体中心 / 本地播放
        "com.mgtv.tv.vod",                  // 芒果TV
        "com.hunantv",                      // 芒果TV (older id)
        "com.gala.video",                   // 爱奇艺
        "com.qiyi.video",
        "com.ktcp.video",                   // 腾讯视频
        "com.sohuott.tv.vod",               // 搜狐视频
        "com.cibn.tv",                      // CIBN
        "com.dangbei.dbmusic",              // 当贝音乐
        "com.kugou.android.tv",             // 酷狗 TV
        "com.netease.cloudmusic",           // 网易云音乐
        "com.moretv.android",               // 芒果 TV (旧)
        "com.duokan.duokantv",              // 小米电视原始视频
        "com.mitv.tvhome",                  // 小米 PatchWall 自带播放
    )

    /** `opt: INDEX, detail: |index|3` -- the episode number, in the detail field. */
    private val INDEX_DETAIL = Regex("\\|index\\|(\\d+)")

    /** Where the episode request goes: TVBox listens, and no other player has a list to pick from. */
    private const val TVBOX_PACKAGE = "com.github.tvbox.osc.jun"
    private const val EPISODE_ACTION = "com.github.tvbox.osc.jun.action.SELECT_EPISODE"

    /** Kept only to reach the media session manager from the log thread's posted work. */
    @Volatile
    private var appContext: Context? = null

    /** Set once, so repeated start() calls do not register the receiver twice. */
    private val started = AtomicBoolean(false)

    /**
     * One sentence can produce the same instruction twice (the assistant logs it twice in the
     * same millisecond), and two sentences said back to back are seconds apart. Anything inside
     * this window with the same instruction is the same sentence.
     */
    private const val REPEAT_WINDOW_MS = 1_500L

    /**
     * How often to look again when there is no channel at all. There is nothing to read, so this
     * only needs to notice Shizuku appearing or being granted; a quarter of a second would be
     * twenty pointless binder calls a second.
     */
    private const val NO_CHANNEL_POLL_MS = 2_000L

    /**
     * How often the service is asked whether its logcat is still running.
     *
     * At 50 ms a poll this is once every five seconds: often enough to recover from a logd
     * restart almost at once, rare enough that the extra binder call is nothing.
     */
    private const val HEALTH_EVERY_POLLS = 100

    // Both timings below are adjustable over ADB while Aerial is running, because they are tens
    // of milliseconds apart and can only be judged by ear. See VoiceTuning:
    //   adb shell am broadcast -a app.orchard.tv.CONFIG -n app.orchard.tv/.guard.ConfigReceiver \
    //       --ei voice_reply_delay 250 --ei voice_poll_ms 50

    private var lastInstruction: Pair<String, Long>? = null

    /**
     * The instruction whose sentence has not arrived yet. The words come with the statistics line
     * 1.5 s later, so the key goes out first and this records what completes the log line.
     */
    @Volatile
    private var pendingAction: String? = null

    /** Whether a polling thread is running, so a second wake does not start another. */
    private val polling = AtomicBoolean(false)

    /**
     * When this app last asked the assistant to speak, so its own reply is not cut.
     *
     * The reply goes through the same `startTts` line the follow-up question uses -- "已暂停" and
     * "请问你想播放什么？" look identical in the log, only the words differ. Cutting on that line
     * without this window would silence the reply we just asked for, and the viewer would get a
     * cut and then nothing at all.
     */
    @Volatile
    private var spokeAt = 0L

    /** How long after our own reply a `startTts` is still ours; see [spokeAt]. */
    private const val OWN_SPEECH_WINDOW_MS = 5_000L

    /** When a follow-up was last cut, so one question is not cut twice. */
    private var followUpCutAt = 0L

    /**
     * When the words trigger last cut, kept apart from [followUpCutAt] on purpose.
     *
     * They are two different events in one sentence: the words line starts the cut, and the
     * assistant's follow-up question may come later. Sharing one timestamp would let the first
     * suppress the second, which is exactly the case worth cutting.
     */
    private var wordsCutAt = 0L

    /** Long enough to cover one question, short enough for the next sentence to get through. */
    private const val FOLLOW_UP_WINDOW_MS = 3_000L

    /**
     * The package the assistant last named as being in front, from its `handleOperate|top{}` line.
     *
     * That line arrives 79-465 ms after the words and 47-228 ms after the instruction line (measured
     * over 15 sentences), so it cannot decide the *first* cut of a sentence. It is still the most
     * faithful signal we have of what the assistant itself sees, and it is cached between sentences:
     * when the viewer has been listening to QQ music for a while, this already says QQ music before
     * they say "pause". See [isNativeApp] for the two other signals used with it.
     */
    @Volatile
    private var topPackage: String? = null

    /** When [topPackage] was last set, to expire it when the foreground changes without a voice. */
    @Volatile
    private var topPackageAt = 0L

    /** Last music sentence forwarded to the QQMusic simulator, and when; dedups repeated reports. */
    private var lastMusicForward: Pair<String, Long>? = null

    private const val MUSIC_FORWARD_WINDOW_MS = 1_000L

    /** A cached top package older than this is not trusted; the foreground may have moved on. */
    private const val TOP_STALE_MS = 60_000L

    /**
     * Whether a sentence should be left entirely to the assistant because an app it controls
     * natively is in front.
     *
     * Three signals, in order of trust:
     *  1. [topPackage] -- what the assistant itself named as the foreground app, cached.
     *  2. [sessionPackage] -- the owner of the active media session, passed in by callers that
     *     already have one ([send]); this is the earliest reliable signal within one sentence.
     *  3. nothing -- assume our fallback is needed, as before.
     *
     * Only a *fresh* cached top package is trusted: a minute after the last instruction the viewer
     * may have switched to TVBox without saying anything, and a stale "QQ music" would make us
     * ignore a real pause.
     */
    private fun isNativeApp(sessionPackage: String? = null): Boolean {
        val cached = topPackage
        // A fresh top is authoritative: the viewer said "front", and a background player owning
        // a session (music playing under TVBox) must not be mistaken for the front app.
        if (cached != null && SystemClock.elapsedRealtime() - topPackageAt < TOP_STALE_MS) {
            return isNative(cached)
        }
        // No fresh top (no voice for a while): the session owner is the only signal left.
        return sessionPackage != null && isNative(sessionPackage)
    }

    /** Pure membership test, kept separate so it can be checked without a clock or a binder. */
    internal fun isNative(packageName: String): Boolean = packageName in NATIVE_APPS

    /** Records the foreground package from the assistant's `top{}` line. */
    private fun rememberTop(line: String) {
        val pkg = TOP.find(line)?.groupValues?.get(1) ?: return
        if (pkg.isEmpty()) return
        topPackage = pkg
        topPackageAt = SystemClock.elapsedRealtime()
        DiagLog.i("voice: assistant sees top=$pkg${if (pkg in NATIVE_APPS) " (native; hands off)" else ""}")
    }

    /**
     * The wake signal. The assistant's own UI broadcasts (com.xiaomi.voicecontrol.floatui and
     * .ttsState) are guarded by com.xiaomi.voicecontrol.permission.XIAO_AI_BROADCAST, which is
     * signature level -- an app cannot hold it, so those never arrive here.
     *
     * This one does: the assistant sends com.xiaomi.mitv.player.control with
     * "cause=voicecontrol operate=pause" the moment its bar comes up, before it has heard
     * anything, and it carries no permission (measured: a shell can send it, and a receiver here
     * gets it). It is also sent as its bar goes away, which only reopens the same window.
     */
    private const val WAKE_ACTION = "com.xiaomi.mitv.player.control"

    /** Wakes the watcher; the assistant sends these as its bar appears and as it speaks. */
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The broadcast carries the instruction itself: "cause=voicecontrol operate=pause".
            // Dump every key so the whole vocabulary can be read off one conversation.
            val extras = intent.extras?.keySet()?.joinToString("; ") { k ->
                "$k=${intent.extras?.get(k)}"
            } ?: "none"
            DiagLog.i("voice: ${intent.action} [$extras]")
            DiagLog.i("voice: raw=${intent.toUri(Intent.URI_INTENT_SCHEME)}")
            watch(context)
        }
    }

    /** The stamp of the newest line handled, so the next poll starts after it. */
    @Volatile
    private var lastStamp: String? = null

    /**
     * Starts watching for the assistant, once, for the life of the process. Safe to call from
     * anywhere and more than once; only the first call registers.
     *
     * The watch runs for as long as the process lives; a poll is a binder call into the service
     * Shizuku runs for us, and costs nothing while the TV is idle because that service's logcat
     * is simply blocked on its socket.
     */
    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        // Kept for the diagnostics line only: watching starts now and never stops, so nothing has
        // to wait for the assistant to announce itself.
        val filter = IntentFilter(WAKE_ACTION)
        runCatching {
            ContextCompat.registerReceiver(app, wakeReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            DiagLog.i("voice: wake broadcast registered (logged only; watching anyway)")
        }.onFailure {
            DiagLog.i("voice: cannot register (${it.javaClass.simpleName}); watching anyway")
        }
        watch(app)
    }

    /** Starts the watcher, once for the life of the process. */
    private fun watch(context: Context) {
        if (!polling.compareAndSet(false, true)) return
        val t = Thread({
            try {
                poll(context)
            } catch (t: Throwable) {
                DiagLog.i("voice: poll thread failed (${t.javaClass.simpleName})")
            } finally {
                polling.set(false)
            }
        }, "AerialVoice")
        t.isDaemon = true
        t.start()
    }

    /**
     * Reads the assistant's newest instruction lines through Shizuku, for as long as Aerial runs.
     *
     * There used to be a second path here, reading a file a shell script left behind. It works,
     * but it needs something outside the app to run -- a reader started over adb, and started
     * again after every reboot -- and this one does not: Shizuku binds a service as shell, that
     * service follows the log itself, and a poll is a binder call into it. The script version
     * lives in tools/fallback-shell for TVs without Shizuku.
     */
    private fun poll(context: Context) {
        var polls = 0
        // Runs for the life of the process: a sentence can come at any moment, and the wake
        // broadcast the assistant sends before it has heard anything is no help in starting the
        // watch. See VoiceTuning.POLL_MS.
        while (true) {
            polls++
            try {
                val shell = ShizukuChannel.shell(context)
                if (shell == null) {
                    // Nothing to read: Shizuku is absent, or has not granted this app. The
                    // fallback script in tools/ is the answer there, and it is a separate install.
                    Thread.sleep(NO_CHANNEL_POLL_MS)
                    continue
                }
                val lines = pollShizuku(shell, polls)
                if (lines == null) {
                    Thread.sleep(NO_CHANNEL_POLL_MS)
                    continue
                }
                checkHealth(shell, polls)
                var fresh = 0
                for (line in lines) {
                    if (line.length < STAMP_LEN) continue
                    // The assistant names the foreground app here. Remember it so the next
                    // sentence (and this one's key) can be handed off when a native app is in
                    // front. Checked before the instruction lines so the cache is current.
                    if (line.contains(VOICE_LOG_MARK) && line.contains("handleOperate|top{")) {
                        rememberTop(line)
                        continue
                    }
                    // Order matters. The statistics report quotes every earlier line verbatim
                    // inside its JSON -- `"msg":["=vc=aam=, opt: PAUSE_PLAYING, detail: ", ...]`
                    // -- so it matches the instruction patterns too and used to be handled as a
                    // second, separate instruction. That is what spoke "已暂停" twice: one
                    // sentence, three lines, more than one send. It is checked first precisely so
                    // it is only ever read for the words, never for an instruction.
                    if (line.contains(STATS_LOG_MARK) && line.contains("query=")) {
                        rememberQuery(line)
                    } else if (line.contains(STATS_LOG_MARK) && line.contains("startCollect, query:")) {
                        // Only when the viewer has chosen to act on the words. Keeping the branch
                        // here rather than in the reader means the two triggers share one log
                        // follow and the switch takes effect without rebinding the service.
                        if (VoiceTuning.trigger(context) == VoiceTuning.TRIGGER_WORDS) {
                            cutOnWords(line)
                        }
                    } else if (line.contains(TOAST_TAG) && line.contains("showToastCard:")) {
                        cutFollowUp(line)
                    } else if (line.contains(TTS_TAG) && line.contains("startTts ")) {
                        cutFollowUp(line)
                    } else if (line.contains(VOICE_LOG_MARK) && line.contains("opt:")) {
                        fresh++
                        handle(line)
                    } else if (line.contains(EARLY_TAG) && line.contains("PlaybackController.")) {
                        fresh++
                        handleEarly(line)
                    }
                }
                if (fresh > 0) DiagLog.i("voice: poll $polls: $fresh new line(s)")
            } catch (t: Throwable) {
                DiagLog.i("voice: poll failed (${t.javaClass.simpleName})")
            }
            Thread.sleep(VoiceTuning.get(context, VoiceTuning.POLL_MS))
        }
    }
    /**
     * The assistant's lines through Shizuku newer than the last one handled, or null when the
     * service is not answering.
     *
     * The service keeps a logcat following the log, so this only has to say where it got to and
     * read what came after -- no process, no ring buffer walk.
     */
    private fun pollShizuku(shell: app.orchard.tv.shizuku.IVoiceShell, polls: Int): List<String>? =
        runCatching {
            val lines = shell.linesSince(lastStamp, 20).lines().filter { it.isNotBlank() }
            // Whatever is already in the buffer when this starts is history: acting on it would
            // replay an instruction from the last session. The newest line is taken as handled.
            if (lastStamp == null) {
                lines.lastOrNull()?.take(STAMP_LEN)?.let { lastStamp = it }
                emptyList()
            } else {
                lines.lastOrNull()?.take(STAMP_LEN)?.let { lastStamp = it }
                lines
            }
        }
            .onFailure { DiagLog.i("voice: shizuku poll failed (${it.javaClass.simpleName})") }
            .getOrNull()

    /**
     * Whether the service behind the binder can still see the log.
     *
     * Asked rarely -- every [HEALTH_EVERY_POLLS] polls -- because it costs a binder call of its
     * own and the condition it detects takes minutes to develop. A service that reports itself
     * blind is not dropped here: VoiceShell restarts its own logcat, which is what actually went
     * wrong when the six services were found. Dropping and rebinding is only the answer when the
     * call itself does not come back.
     */
    private fun checkHealth(shell: app.orchard.tv.shizuku.IVoiceShell, polls: Int): Boolean {
        if (polls % HEALTH_EVERY_POLLS != 0) return true
        val healthy = runCatching { shell.healthy() }.getOrElse {
            DiagLog.i("voice: service unreachable (${it.javaClass.simpleName}); rebinding")
            appContext?.let { c -> ShizukuChannel.rebind(c) }
            return false
        }
        if (!healthy) {
            DiagLog.i("voice: service blind, asking it to restart its logcat")
            runCatching { shell.restartReader() }
        }
        return healthy
    }

    private fun handle(line: String) {
        val opt = OPT.find(line) ?: return
        val action = opt.groupValues[1]
        // "第三集" resolves to `opt: INDEX, detail: |index|3`, not to a playback instruction:
        // the assistant's Selector picks a row in the list that is on screen instead. That needs
        // the player itself, so the number is passed on rather than turned into a key.
        if (action == "INDEX") {
            val index = INDEX_DETAIL.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return
            // A native app in front owns its own selection UI; leave the whole sentence alone.
            if (isNativeApp()) {
                DiagLog.i("voice: INDEX -> native app in front; handing off completely")
                return
            }
            val context = appContext
            // Off the main thread: this is a binder call that can start a service process, and
            // the viewer's UI must not wait for it.
            thread("AerialVoiceIndex") {
                // The cut goes through Shizuku for the same reason as everywhere else: the
                // assistant's own service refuses an app, and it is already talking.
                val shell = if (context != null) ShizukuChannel.shell(context) else null
                if (shell != null) {
                    spokeAt = SystemClock.elapsedRealtime()
                    runCatching { shell.answer(action, "已切换") }
                        .onFailure { DiagLog.i("voice: shizuku call failed (${it.javaClass.simpleName})") }
                }
                selectEpisode(index)
            }
            return
        }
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
        act(action)
    }

    /**
     * Acts on the early line, which names the instruction before the assistant speaks.
     *
     * This is the same wording the late line carries, just spelled as the assistant's own
     * instruction name (`PlaybackController.Pause` rather than `opt: PAUSE_PLAYING`). It arrives
     * about 70 ms before that line and 48 ms before the first audio, so it is what makes an
     * early cut possible at all.
     *
     * [REPEAT_WINDOW_MS] is shared with [handle]: one sentence produces this line *and* the late
     * one for the same instruction, and without a shared window the key would be sent twice --
     * which for "下一集" means skipping two episodes.
     */
    private fun handleEarly(line: String) {
        val instr = EARLY.find(line)?.groupValues?.get(1)
        if (instr == null) {
            DiagLog.i("voice: early line not understood: ${line.takeLast(80)}")
            return
        }
        val action = actionFor(instr)
        if (action == null) {
            DiagLog.i("voice: early instruction $instr has no action")
            return
        }
        val now = SystemClock.elapsedRealtime()
        val last = lastInstruction
        if (last != null && last.first == action && now - last.second < REPEAT_WINDOW_MS) {
            DiagLog.i("voice: $action repeats within ${now - last.second} ms; ignored")
            return
        }
        lastInstruction = action to now
        pendingAction = action
        act(action)
    }

    /**
     * Acts on the sentence itself, 84 ms earlier than the instruction line.
     *
     * This is the VoiceTuning.TRIGGER_WORDS path. It does one thing only: when the words look
     * like a playback instruction, the assistant is cut. It does not send a key, and it does
     * not record the action as handled. The instruction line still arrives a measured 84 ms
     * later and carries the authoritative parse through handleEarly; the key goes out there.
     *
     * That split is what keeps this from acting twice. One sentence writes three lines -- the
     * words, the instruction, and a statistics report quoting both -- and handling each of them
     * as a fresh instruction was exactly the bug that spoke "already paused" twice. Here the
     * words can only ever cut, and a cut is idempotent: sending the stop twice inside a few
     * hundred milliseconds stops an assistant that is already stopped.
     *
     * The risk this path is chosen with open eyes: a sentence that merely contains one of these
     * words (a question that happens to say "pause") cuts the assistant and then does nothing,
     * because the instruction line for it is not a playback instruction. The default trigger
     * avoids that.
     */
    private fun cutOnWords(line: String) {
        val said = WORDS.find(line)?.groupValues?.get(1)?.trim().orEmpty()
        if (said.isEmpty()) return
        if (actionForWords(said) == null) return
        // A native app (e.g. QQ music) is in front: let the assistant control it end to end.
        // The cached top package is the only signal available this early in the sentence.
        if (isNativeApp()) {
            DiagLog.i("voice: words [$said] -> native app in front; leaving it to the assistant")
            return
        }
        val context = appContext ?: return
        val now = SystemClock.elapsedRealtime()
        // One sentence, one cut. The words are logged once; a repeated sentence a second later
        // is a new sentence and should cut again.
        if (now - wordsCutAt < WORDS_CUT_WINDOW_MS) return
        wordsCutAt = now
        DiagLog.i("voice: words [$said] -> cutting early")
        thread("AerialVoiceEarlyCut") {
            val shell = ShizukuChannel.shell(context)
            if (shell == null) return@thread
            runCatching { shell.stopSpeech() }
                .onFailure { DiagLog.i("voice: early cut failed (${it.javaClass.simpleName})") }
        }
    }

    /** Long enough to cover one sentence's lines, short enough for the next sentence. */
    private const val WORDS_CUT_WINDOW_MS = 800L
    /**
    * Cuts the assistant short when it starts a follow-up question of its own.
    *
    * See [TOAST_TAG] for why this exists. Two things make it safe to act on a line as generic as
     * `startTts`:
     *
     *  - our own reply is excluded. It is spoken through the same code path and appears as the
     *    same line, so anything within [OWN_SPEECH_WINDOW_MS] of asking for it is left alone.
     *  - the instruction is checked. A follow-up only follows an instruction that could not be
     *    carried out, and those already came through [handle] -- so what is worth cutting is
     *    exactly the case where the assistant is talking and we are not.
     *
     * The window stays off for a few seconds afterwards: the assistant asks once, and cutting
     * the same question twice would only add a second stop into its own audio.
     */
    private fun cutFollowUp(line: String) {
        val said = (TOAST.find(line) ?: TTS.find(line))?.groupValues?.get(1)?.trim()
        if (said.isNullOrEmpty()) return
        // A native app in front means the assistant is driving and speaking on its own; its
        // follow-up is part of its normal flow, not a failed instruction we need to cut.
        if (isNativeApp()) return
        val now = SystemClock.elapsedRealtime()
        if (now - spokeAt < OWN_SPEECH_WINDOW_MS) {
            DiagLog.i("voice: own reply \"$said\"; not cutting")
            return
        }
        val last = followUpCutAt
        if (now - last < FOLLOW_UP_WINDOW_MS) return
        followUpCutAt = now
        DiagLog.i("voice: follow-up \"$said\"; cutting it")
        val context = appContext ?: return
        thread("AerialVoiceFollowUp") {
            val shell = ShizukuChannel.shell(context)
            if (shell == null) {
                DiagLog.i("voice: follow-up needs Shizuku; see tools/fallback-shell")
                return@thread
            }
            runCatching { shell.stopSpeech() }
                .onFailure { DiagLog.i("voice: follow-up cut failed (${it.javaClass.simpleName})") }
        }
    }

    /**
     * Keeps the words of the sentence just recognised. Media keys are driven by the parsed
     * instruction, never by these words; music sentences are additionally handed straight to the
     * QQMusic simulator in [forwardMusicVoice] because the assistant itself fails them with 24000.
     */
    private fun rememberQuery(line: String) {
        val said = QUERY.find(line)?.groupValues?.get(1)?.trim().orEmpty()
        if (said.isEmpty()) return
        val action = pendingAction
        pendingAction = null
        DiagLog.i(if (action == null) "voice: heard \"$said\"" else "voice: $action (\"$said\")")
        forwardMusicVoice(said)
    }

    /**
     * Forwards music sentences straight to the QQMusic-simulator package (`com.tencent.qqmusictv`,
     * Vinylla's `qqsim` build). Xiaoai's own `handleByAgent` swallows these with error 24000
     * ("not hit app processor"), so waiting for it leaves the viewer with a failed card.
     *
     * Deliberately runs even when [isNativeApp] is true: the simulator is in [NATIVE_APPS] so the
     * assistant is left alone by [send], and that hand-off is exactly why this path exists.
     *
     * - Point/play requests launch `MEDIA_PLAY_FROM_SEARCH` with only the song/keyword in `query`
     *   (cold start works; the app shows its voice result page).
     * - Pause/resume/prev/next go as the `com.xiaomi.mitv.player.control` broadcast with
     *   `cause=voicecontrol` (works while the simulator process is alive).
     */
    private fun forwardMusicVoice(said: String) {
        val ctx = appContext ?: return
        val s = said.trim()
        if (s.isEmpty()) return
        val ctrl = musicControl(s)
        val query = if (ctrl == null) musicSearchQuery(s) else null
        if (ctrl == null && query == null) return

        // One sentence can write more than one statistics line; never forward it twice.
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            val last = lastMusicForward
            if (last != null && last.first == s && now - last.second < MUSIC_FORWARD_WINDOW_MS) {
                return
            }
            lastMusicForward = s to now
        }

        if (ctrl != null) {
            val i = Intent(WAKE_ACTION)
                .setPackage(QQSIM_PACKAGE)
                .putExtra("operate", ctrl)
                .putExtra("cause", "voicecontrol")
            DiagLog.i("voice: forward control $ctrl (\"$s\")")
            runCatching { ctx.sendBroadcast(i) }
                .onFailure { DiagLog.i("voice: control forward fail (${it.javaClass.simpleName})") }
            return
        }

        val i = Intent(MEDIA_PLAY_FROM_SEARCH)
            .setPackage(QQSIM_PACKAGE)
            .putExtra(EXTRA_QUERY, query)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        DiagLog.i("voice: forward search \"$query\" (from \"$s\")")
        runCatching { ctx.startActivity(i) }
            .onFailure { DiagLog.i("voice: search forward fail (${it.javaClass.simpleName})") }
    }

    /** Playback control verb for the simulator, or null when this is not a control sentence. */
    internal fun musicControl(said: String): String? = when {
        MUSIC_PAUSE.containsMatchIn(said) -> "pause"
        MUSIC_RESUME.containsMatchIn(said) -> "resume"
        MUSIC_NEXT.containsMatchIn(said) -> "next"
        MUSIC_PREV.containsMatchIn(said) -> "prev"
        else -> null
    }

    /**
     * Song or keyword for `MEDIA_PLAY_FROM_SEARCH`, stripped of wake word and play prefix, or
     * null when the sentence is not a play/search request. Checked only after [musicControl]
     * returns null so "继续播放" is never turned into a search for an empty string.
     */
    internal fun musicSearchQuery(said: String): String? {
        if (!MUSIC_SEARCH_TRIGGER.containsMatchIn(said)) return null
        val q = said.replace(MUSIC_WAKE_PREFIX, "")
            .replace(MUSIC_PLAY_PREFIX, "")
            .trim()
        return q.ifEmpty { null }
    }

    /**
     * Asks TVBox for one episode by number.
     *
     * Not a media key: the assistant's INDEX instruction means "pick row 3 of the list on
     * screen", and no key carries a number. TVBox owns both the list and the current season, so
     * it is handed the number and decides. One-based here, as the viewer says it; only TVBox
     * listens, so every other player simply has nothing to do with this sentence.
     */
    private fun selectEpisode(index: Int) {
        val context = appContext ?: return
        DiagLog.i("voice: episode $index")
        val intent = android.content.Intent(EPISODE_ACTION)
            .putExtra("index", index)
            .setPackage(TVBOX_PACKAGE)
        runCatching { context.sendBroadcast(intent) }.onFailure {
            DiagLog.i("voice: could not ask TVBox for episode $index (${it.javaClass.simpleName})")
        }
    }

    /**
     * Acts on one instruction, through Shizuku.
     *
     * Both the cut and the key are binder calls into a process that is already running, about a
     * millisecond each. That is the whole reason to go through Shizuku: `am` and `input` are
     * separate processes at 120-200 ms here, and the assistant starts talking 48 ms after the
     * line that triggers this, so anything slower than this is always late.
     *
     * The cut and the key go out **at the same time, on two threads**. They are independent --
     * one silences the assistant, the other moves the picture -- but they used to be one call
     * that also waited 250 ms for the reply and then started the text-to-speech service, so the
     * media key went out half a second after the sentence had already been spoken over. Running
     * them together is what turns "half a syllable gets through" into nothing getting through.
     *
     * There is no in-app fallback. Aerial calling the assistant's service itself does not work
     * at all -- `startService` returns null and the assistant is never cut -- which is why the
     * fallback for a TV without Shizuku is a separate script: tools/fallback-shell.
     */
    private fun act(action: String) {
        // Off the poll thread as well: `send` asks ShizukuChannel for the channel first, which is
        // itself a binder round trip, and the poll loop must not wait for it.
        thread("AerialVoiceSend") { send(action) }
    }

    private fun send(action: String) {
        val context = appContext ?: return
        val keyCode = keyFor(action) ?: return
        val shell = ShizukuChannel.shell(context)
        if (shell == null) {
            DiagLog.i("voice: $action needs Shizuku; see tools/fallback-shell")
            return
        }
        // Nothing is playing means nothing to drive. A media key sent on a Home screen reaches
        // no session, and on this TV the assistant reacts to a key it can no longer attribute by
        // handing the screen back to its own Home -- which is what "it jumps back to the launcher"
        // looked like. The check costs a binder call to the media session service, which is
        // cheap, and it is the guard `target()` was written for and then lost its caller for
        // when the shell fallback was removed.
        val session = target(action)
        if (session == null) {
            DiagLog.i("voice: $action needs a playing session; nothing to drive")
            // The assistant is still cut and answered: the viewer asked for something, and
            // hearing "已暂停" is less wrong than being talked over by a sentence that then does
            // nothing. Only the key is dropped, since it is the key that has nowhere to go.
            speechThread(action, shell, replyFor(action), SystemClock.elapsedRealtime())
            return
        }
        // The session owner is the earliest reliable signal within this sentence: a native app
        // that is playing owns the session. Hand the whole sentence to the assistant -- no cut,
        // no key, no reply. Its own processor drives the player and speaks the result.
        if (isNativeApp(session.packageName)) {
            DiagLog.i("voice: $action -> ${session.packageName} is a native app; handing off completely")
            return
        }
        val reply = replyFor(action)
        val started = SystemClock.elapsedRealtime()
        DiagLog.i("voice: $action -> ${session.packageName}")
        // The cut, on its own thread: it must not wait for the key, and the key must not wait
        // for the reply. Only the words are held back, by the service's own REPLY_DELAY_MS.
        speechThread(action, shell, reply, started)
        // The key, on this thread -- which is the poll thread, never the main one. Posting it to
        // the main thread instead is what made it late (measured +976 ms and an ANR): the binder
        // call sat behind the viewer's own drawing, and `mediaKey` starts a process.
        thread("AerialVoiceKey") {
            runCatching { shell.mediaKey(keyCode) }
                .onFailure { DiagLog.i("voice: shizuku call failed (${it.javaClass.simpleName})") }
            DiagLog.i(
                "voice: $action -> key $keyCode through shizuku " +
                    "(+${SystemClock.elapsedRealtime() - started} ms)",
            )
        }
    }

    /** Runs [body] on its own daemon thread; every binder call here has to stay off main. */
    private fun thread(name: String, body: () -> Unit) {
        val t = Thread(body, name)
        t.isDaemon = true
        t.start()
    }

    /** Runs the cut and the reply off the main thread, so neither delays the key. */
    private fun speechThread(
        action: String,
        shell: app.orchard.tv.shizuku.IVoiceShell,
        reply: String?,
        started: Long,
    ) {
        thread("AerialVoiceCut") {
            runCatching {
                // The stop, as early as it can be: measured 43 ms for the service start alone.
                shell.stopSpeech()
                DiagLog.i("voice: cut at +${SystemClock.elapsedRealtime() - started} ms")
                // Then the words, once the assistant has released the audio.
                if (reply != null) {
                    // Recorded before the call: the assistant logs `startTts <text>` while the
                    // text is playing, and that line must be recognised as ours, not as a
                    // follow-up question to cut. See [spokeAt].
                    spokeAt = SystemClock.elapsedRealtime()
                    shell.answer(action, reply)
                }
            }.onFailure {
                DiagLog.i("voice: cut failed (${it.javaClass.simpleName})")
            }
        }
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
        "INDEX" -> "已切换"
        else -> null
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
        if (playing.isEmpty()) {
            // Worth a line either way: no session at all means nothing is playing, and a session
            // that does not claim the command is what a player without it looks like (TVBox
            // before it advertised FAST_FORWARD).
            DiagLog.i(
                "voice: no session claims $action (${sessions.joinToString { it.packageName }.ifEmpty { "none" }})",
            )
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
