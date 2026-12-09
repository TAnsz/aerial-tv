package app.orchard.tv.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Looper
import android.os.Handler
import app.orchard.tv.system.DiagLog
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Voice control through Shizuku, when the TV has it.
 *
 * Shizuku runs a service as shell (uid 2000), and binding to it gives this app the two abilities
 * it cannot have on its own: reading the assistant's log, and reaching the assistant's services
 * without spawning `am` (a process start, 120-200 ms here, which is slower than the 130 ms the
 * assistant takes to begin talking).
 *
 * The order of the checks follows Shizuku's own demo, because each one exists for a reason that
 * is not obvious from the API:
 *
 *  - the binder arrives late. Shizuku's server is started by `adb shell`, possibly after Aerial
 *    is already running, so `pingBinder()` is false until it does. `addBinderReceivedListenerSticky`
 *    reports it whenever it happens, which is what turns the channel on without a restart.
 *  - the permission is a normal Android runtime permission that Shizuku's own service reads back,
 *    and the request result arrives as a callback, not a return value. Without
 *    `addRequestPermissionResultListener` the grant is never noticed and the bind is never
 *    retried, which looks exactly like a broken integration.
 *  - the request has to be made where a dialog can be shown. Aerial is a launcher with no
 *    settings screen of its own, and a call from a background thread has no activity to attach to.
 *
 * Everything here is optional. Without Shizuku -- no binder, no grant, nobody started it since
 * the last boot -- every call reports failure and VoiceRemote falls back to the file a shell
 * reader leaves, exactly as before.
 *
 * Aerial never installs, launches or advertises Shizuku: if it is running and has granted this
 * app, it is used.
 */
object ShizukuChannel {
    /** Lowest Shizuku that has bindUserService and the callback shape used below. */
    private const val MIN_VERSION = 11

    private const val REQUEST_CODE = 4001

    /** How often to ask again while there is no grant. */
    private const val ASK_EVERY_MS = 3 * 60_000L

    /**
     * The user-service version, bumped with every AIDL change.
     *
     * 1 was the first interface. 2 adds `healthy` and `restartReader`, which shifted every
     * transaction number after `bufferedLines` -- calling a 1-interface service with the
     * 2-interface stub would send the wrong method id, not fail cleanly.
     */
    private const val SERVICE_VERSION = 2

    private val bound = AtomicBoolean(false)
    /** When the grant was last asked for, so a restart can be noticed without nagging. */
    @Volatile
    private var askedAt = 0L
    private val listening = AtomicBoolean(false)

    @Volatile
    private var shell: IVoiceShell? = null

    @Volatile
    private var unavailable: String? = null

    @Volatile
    private var appContext: Context? = null

    /**
     * What to start, named with this build's own package id.
     *
     * Built per call rather than kept as a constant: this variant renames the applicationId
     * (com.ts.launcher here, app.orchard.tv upstream) and Shizuku checks that the service class
     * belongs to the caller. A hard-coded package that does not match throws SecurityException
     * on every bind, which is what it did while everything else looked wired up.
     */
    private fun args(context: Context) = Shizuku.UserServiceArgs(
        android.content.ComponentName(context.packageName, VoiceShell::class.java.name),
    )
        .daemon(false)
        .processNameSuffix("voice")
        // Not debuggable: the service is loaded from the release APK, and asking for a debug
        // process there only makes Shizuku refuse it.
        .debuggable(false)
        // Bumped whenever the AIDL changes. A service process started by an older build keeps
        // the old interface, and its transaction numbers no longer line up with the new one --
        // so a call meant for `healthy()` would land on a different method. Shizuku starts a
        // fresh process when this differs from the running one.
        .version(SERVICE_VERSION)

    private val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName?, service: IBinder?) {
            shell = IVoiceShell.Stub.asInterface(service)
            note("ready")
        }

        override fun onServiceDisconnected(name: android.content.ComponentName?) {
            shell = null
            bound.set(false)
            note("service disconnected")
        }

        override fun onBindingDied(name: android.content.ComponentName?) {
            // Shizuku's server was restarted or the service process went away without a clean
            // disconnect. The old binder answers nothing now, so it is dropped and the next poll
            // binds again -- otherwise every call keeps going to a dead object.
            shell = null
            bound.set(false)
            note("binding died")
        }
    }

    /** The server may only arrive later; this is what notices it. */
    private val binderReceived = Shizuku.OnBinderReceivedListener {
        DiagLog.i("shizuku: binder received")
        // The poll thread asks on its next round; nothing has to be started from here.
    }

    /**
     * The grant arrives as a callback rather than as the return value of requestPermission, and
     * the bind has to be made again once it does -- the earlier attempts were all refused.
     */
    private val permissionResult =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            // Only this app's own request matters; Shizuku reports every one it sees.
            if (requestCode == REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    DiagLog.i("shizuku: permission granted")
                    note("granted; binding")
                    // Every earlier bind was refused, so this one is made fresh.
                    bound.set(false)
                    appContext?.let { bind(it) }
                } else {
                    DiagLog.i("shizuku: permission denied")
                    note("permission denied")
                }
            }
        }

    /** The channel, binding when everything is in place. Null when Shizuku cannot be used. */
    fun shell(context: Context): IVoiceShell? {
        shell?.let { return it }
        appContext = context.applicationContext
        listen()

        if (!Shizuku.pingBinder()) {
            note("not running")
            return null
        }
        if (Shizuku.getVersion() < MIN_VERSION) {
            note("Shizuku ${Shizuku.getVersion()} is too old")
            return null
        }
        // A permission code, not a boolean: GRANTED is 0.
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            note("no permission")
            ask()
            return null
        }
        bind(context)
        return shell
    }

    private fun bind(context: Context) {
        if (!bound.compareAndSet(false, true)) return
        runCatching {
            Shizuku.bindUserService(args(context), connection)
            DiagLog.i("shizuku: binding the voice service")
        }.onFailure {
            // A bind can fail while the server is still coming up; the next poll tries again.
            bound.set(false)
            note("cannot bind (${it.javaClass.simpleName}: ${it.message})")
        }
    }

    /**
     * Asks for the grant, from the main thread, every few minutes at most.
     *
     * This is the fallback, not the way it is meant to be granted. Shizuku reads the ordinary
     * Android permission of the same name and `pm grant` sets that directly, so a TV whose owner
     * runs tools/install.sh has nothing to tap. Asking here covers the case where nobody did:
     * Aerial is new to this Shizuku, and the dialog is the only way in -- and it is only shown
     * once per refusal, so the retry exists to catch the grant table being rebuilt when Shizuku's
     * server restarts.
     */
    private fun ask() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - askedAt < ASK_EVERY_MS) return
        askedAt = now
        Handler(Looper.getMainLooper()).post {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }.onFailure {
                DiagLog.i("shizuku: cannot ask (${it.javaClass.simpleName})")
            }
        }
    }

    /** Registers the listeners once, on the main thread as the API requires. */
    private fun listen() {
        if (!listening.compareAndSet(false, true)) return
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceived)
            Shizuku.addRequestPermissionResultListener(permissionResult)
        }.onFailure {
            listening.set(false)
            DiagLog.i("shizuku: cannot listen (${it.javaClass.simpleName})")
        }
    }

    /** Records why the channel is not usable, once per change. */
    private fun note(reason: String) {
        if (unavailable == reason) return
        unavailable = reason
        DiagLog.i("shizuku: $reason")
    }

    /** Describes the current state, for the diagnostics. */
    fun status(context: Context): String =
        shell(context)?.let { "ready" } ?: (unavailable ?: "connecting")

    /**
     * Drops the current binder and binds again, because it answers but does nothing.
     *
     * The failure this exists for is subtle: the service process stays alive and its binder stays
     * valid, but the logcat inside it exited and the process went blind, so every call returns an
     * empty string instantly. That looks exactly like a quiet TV -- no error, no timeout, nothing
     * to retry -- and it is how six services were found alive on this TV with no reader among
     * them. The fix in VoiceShell makes that specific failure self-healing; this covers the rest:
     * a service that is unreachable rather than empty.
     */
    fun rebind(context: Context) {
        note("rebinding")
        shell = null
        bound.set(false)
        // The next poll binds again; nothing is started from here.
    }
}
