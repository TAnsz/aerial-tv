// Instructs the voice assistant as shell, which a normal app cannot do.
package app.orchard.tv.shizuku;

interface IVoiceShell {
    /** Runs a shell command as uid 2000 and returns its output. */
    String run(String command);

    /** Sends a media key to whatever is playing, without starting a process for it. */
    void mediaKey(int keyCode);

    /** Cuts the assistant off and speaks instead, in its own voice. */
    String answer(String action, String text);

    /**
     * The instruction and sentence lines seen after [after], newest last, at most [max] of them.
     * A logcat follows the log inside this service, so a call only reads memory -- running
     * `logcat -d` here instead was measured at 2200 ms a call.
     */
    String linesSince(String after, int max);

    /** How many lines are being held, for the diagnostics. */
    int bufferedLines();

    /**
     * Whether the logcat this service follows the log with is running right now.
     *
     * False means the service is up but blind: logcat exited (logd restarted, or the process was
     * reaped) and nothing is being kept. The service restarts it on its own, so this is only
     * needed to tell "restarting" from "the service itself is a zombie" -- the second is what
     * needs a fresh bind.
     */
    boolean healthy();

    /** Ends the current logcat so the supervisor starts a new one; a no-op when it is healthy. */
    void restartReader();

    /** Stops the assistant's speech only, used while tuning. */
    void stopSpeech();

    /** Ends the service; the next request starts a new one. */
    void destroy();
}
