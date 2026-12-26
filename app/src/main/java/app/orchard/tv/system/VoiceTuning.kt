package app.orchard.tv.system

import android.content.Context

/**
 * The timings [VoiceRemote] runs on, adjustable over ADB while it is running.
 *
 * Speech is over in under a second and the numbers that matter are tens of milliseconds apart, so
 * finding the right ones is a matter of trying them on the TV and listening. Rebuilding Aerial to
 * change one number took four minutes a try, which made that loop impractical. These are kept in
 * preferences instead and read on every use:
 *
 * ```
 * adb shell am broadcast -a app.orchard.tv.CONFIG -n app.orchard.tv/.guard.ConfigReceiver \
 *     --ei voice_reply_delay 250 --ei voice_poll_ms 50
 * ```
 *
 * Nothing is saved to a file that survives a reinstall; the defaults below are what ships, and
 * the values set this way last until the next reinstall or until they are set again.
 */
object VoiceTuning {
    private const val PREFS = "voice_tuning"

    /**
     * The application context, for the settings sheet.
     *
     * The sheet has no reason to thread one through; the two places that read these values
     * (VoiceRemote and Diagnostics) already have one and keep using it. This is only so the
     * switch in Control Center can read and write without a Context parameter everywhere.
     */
    @Volatile
    private var app: Context? = null

    /** Called once from AerialSettings.init, next to where the other settings take their context. */
    fun attach(context: Context) {
        app = context.applicationContext
    }

    /** The delay before the reply is asked for, after the assistant has been stopped. */
    const val REPLY_DELAY = "voice_reply_delay"
    /** How often the file the shell reader writes is looked at. */
    const val POLL_MS = "voice_poll_ms"

    /**
     * What starts the cut: the instruction the assistant resolved, or the words it recognised.
     *
     * Measured over 24 real sentences, relative to the moment the assistant writes the words:
     *
     * ```
     * startCollect, query:暂停                       +0 ms    the words
     * receive nlp instruction PlaybackController.Pause   +84 ms   the instruction
     * handleOperate, opt: PAUSE_PLAYING              +138 ms   (what used to trigger)
     * the assistant's first audio                    +172 ms
     * ```
     *
     * [TRIGGER_WORDS] starts 84 ms earlier, which matters in the slow cases: the instruction line
     * ranged 47-228 ms in that sample, so occasionally the assistant has already spoken by the
     * time it arrives. The price is having to read the Chinese itself, and a misheard sentence
     * ("暂停一下我想想") can then cut on a word that was not an instruction.
     *
     * [TRIGGER_INSTRUCTION] never guesses: it waits for the assistant's own parse. That is 84 ms
     * later and occasionally late, but it cannot cut the wrong thing.
     *
     * The words still come from the words line either way -- this only decides which line is
     * allowed to act.
     */
    const val TRIGGER = "voice_trigger"

    /** Act on the instruction the assistant resolved. The default: it cannot be wrong. */
    const val TRIGGER_INSTRUCTION = 0L

    /** Act on the words, 84 ms earlier, at the risk of acting on a misheard sentence. */
    const val TRIGGER_WORDS = 1L

    /**
     * Whether music sentences are forwarded straight to the QQMusic simulator
     * (`com.tencent.qqmusictv`) instead of being left to the assistant's own search. Default on;
     * setting it to 0 restores the assistant's own music point/play behaviour.
     */
    const val MUSIC_FORWARD = "voice_music_forward"

    const val MUSIC_FORWARD_ON = 1L
    const val MUSIC_FORWARD_OFF = 0L

    /**
     * Below this the shell reader has not written the line yet at all, and above it the assistant
     * has finished saying what should have been cut off.
     */
    val defaults: Map<String, Long> = mapOf(
        // 250, not the 3 ms that a reply sent straight after the stop had: the shell version of
        // this used `sleep 0.25` between the two and its reply was heard, while the immediate one
        // was not -- the assistant's own stream has to end and release the audio before another
        // can take it.
        REPLY_DELAY to 250L,
        POLL_MS to 50L,
        TRIGGER to TRIGGER_INSTRUCTION,
    )

    /** Whether music sentences go to the simulator; true by default. */
    fun musicForward(context: Context?): Boolean {
        if (context == null) return true
        val stored = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(MUSIC_FORWARD, MUSIC_FORWARD_ON)
        }.getOrDefault(MUSIC_FORWARD_ON)
        return stored == MUSIC_FORWARD_ON
    }

    /** The music forwarding choice now, for the settings sheet. */
    fun musicForward(): Boolean = musicForward(app)

    /** Records the music forwarding choice, and says whether it changed. */
    fun chooseMusicForward(enabled: Boolean): Boolean {
        val context = app ?: return false
        val wanted = if (enabled) MUSIC_FORWARD_ON else MUSIC_FORWARD_OFF
        if (musicForward(context) == enabled) return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(MUSIC_FORWARD, wanted).apply()
        DiagLog.i("voice tuning: $MUSIC_FORWARD = $wanted (${if (enabled) "simulator" else "assistant"})")
        return true
    }

    /**
     * The trigger to run on.
     *
     * Kept out of [get] because that clamps 10..1200, which is right for the two timings and
     * meaningless for a choice between two values.
     */
    fun trigger(context: Context?): Long {
        if (context == null) return TRIGGER_INSTRUCTION
        val stored = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(TRIGGER, TRIGGER_INSTRUCTION)
        }.getOrDefault(TRIGGER_INSTRUCTION)
        return if (stored == TRIGGER_WORDS) TRIGGER_WORDS else TRIGGER_INSTRUCTION
    }

    /** The trigger that is set now, for the settings sheet. */
    fun trigger(): Long = trigger(app)

    /**
     * Records the trigger, and says whether it changed.
     *
     * Separate from [set] on purpose: [set] bounds the value to 10..1200, which is right for the
     * two timings and would turn a choice of 1 into 10.
     */
    fun chooseTrigger(words: Boolean): Boolean {
        val context = app ?: return false
        val wanted = if (words) TRIGGER_WORDS else TRIGGER_INSTRUCTION
        if (trigger(context) == wanted) return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(TRIGGER, wanted).apply()
        DiagLog.i("voice tuning: $TRIGGER = $wanted (${if (words) "words" else "instruction"})")
        return true
    }

    /** The value to run on, or the default when nothing has been set. */
    fun get(context: Context?, key: String): Long {
        val fallback = defaults[key] ?: 0L
        if (context == null) return fallback
        val stored = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(key, fallback)
        }.getOrDefault(fallback)
        // Nothing useful is outside this: a poll slower than a second cannot catch a sentence, and
        // a reply delayed by over a second has already been overtaken by the assistant's own.
        return stored.coerceIn(10L, 1_200L)
    }

    /** Records one value; the next use picks it up without a restart. */
    fun set(context: Context, key: String, value: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(key, value).apply()
        // The value that was written, not what get() clamps it to: get() bounds 10..1200 for the
        // two timings, and TRIGGER is a choice between two values (0 and 1) that would otherwise
        // read back as 10 and look like the write failed.
        DiagLog.i("voice tuning: $key = $value")
    }
}
