package app.orchard.tv.system

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.content.edit

/**
 * The app the viewer was in when the screen went off, so the wake can put it back instead of
 * Aerial's Home.
 *
 * Xiaomi's firmware sends the TV to Home on every screen off and then force-stops what was in
 * front (`PowerManagerService.gotoSleepStayAliveProcess current:<pkg> not in whitelist` →
 * `gotoHomeLauncher` → `killAllThirdApp`). Only the packages in
 * `persist.sys.optimize.package.list3` are spared, and that property cannot be written without
 * root, so an app the viewer wants back cannot be whitelisted there. Home Guard brings Aerial back
 * on the wake, and this carries the app over: noted while it is in front, reopened once the screen
 * lights.
 *
 * What is in front at the screen-off broadcast is already Home, never the app, so the app is kept
 * as the last one in front. A Home press after it is the viewer leaving it and clears it
 * ([noteHomeKey]); the firmware's own jump to Home comes without a key, which is why the record
 * survives that.
 *
 * Only the packages listed in [packages] are carried, so the wake still lands on Aerial's Home for
 * everything else. Set them from a computer over ADB, as in ConfigReceiver:
 *   adb shell am broadcast -a app.orchard.tv.CONFIG -n app.orchard.tv/.guard.ConfigReceiver \
 *     --es last_apps 'com.github.tvbox.osc.jun,org.videolan.vlc'
 * `--es last_apps ''` carries nothing.
 */
object LastApp {
    private const val PREFS = "system"
    private const val APPS = "last_apps"
    private const val FRONT_PKG = "last_app_front_pkg"
    private const val FRONT_ELAPSED = "last_app_front_elapsed"
    private const val HOME_ELAPSED = "last_app_home_elapsed"
    private const val FRONT_BOOT = "last_app_front_boot"
    private const val FRONT_BOOT_ID = "last_app_front_boot_id"
    private const val OFF_ELAPSED = "last_app_off_elapsed"
    private const val OFF_BOOT = "last_app_off_boot"
    private const val OFF_BOOT_ID = "last_app_off_boot_id"
    private const val CARRIED_ELAPSED = "last_app_carried"
    private const val CARRIED_BOOT = "last_app_carried_boot"
    private const val CARRIED_BOOT_ID = "last_app_carried_boot_id"

    /** An app last in front this long before the screen off is stale; a day is plenty. */
    private const val FRONT_STALE_MS = 24 * 60 * 60 * 1000L

    /**
     * The firmware starts Home on its way into standby, a moment before the screen-off broadcast.
     * Aerial is this TV's Home, so that start reaches [noteFront] as Aerial itself; Home this close
     * to the screen off is that jump, not the viewer going back to Aerial.
     */
    private const val SLEEP_JUMP_MS = 3_000L

    private var cached: Set<String>? = null

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** What the viewer may have carried over a screen off; empty means Aerial's Home every time. */
    private fun packages(context: Context): Set<String> = cached ?: synchronized(this) {
        cached ?: (prefs(context).getString(APPS, null)
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()).also { cached = it }
    }

    /** Sets the packages to carry over a screen off; see the class comment for the broadcast. */
    fun setPackages(context: Context, csv: String?) {
        val set = csv?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        synchronized(this) { cached = set }
        prefs(context).edit { putString(APPS, set.joinToString(",")) }
    }

    /**
     * [pkg] came to the front. Only one of [packages] is kept: a Home screen or any other app says
     * nothing about what the viewer was watching, and the screen off itself always lands on Home.
     */
    fun noteFront(context: Context, pkg: String?) {
        if (pkg == null) return
        val p = prefs(context)
        // Home itself: kept apart, since the firmware starts it on the way into standby too. Only
        // one this long before the screen off means the viewer left the app (see noteScreenOff).
        if (pkg == context.packageName) {
            p.edit { putLong(HOME_ELAPSED, SystemClock.elapsedRealtime()) }
            return
        }
        if (pkg !in packages(context)) return
        if (p.getString(FRONT_PKG, null) == pkg) return
        p.edit {
            putString(FRONT_PKG, pkg).putLong(FRONT_ELAPSED, SystemClock.elapsedRealtime())
                .putLong(FRONT_BOOT, System.currentTimeMillis() - SystemClock.elapsedRealtime())
                .putString(FRONT_BOOT_ID, BootOpen.BOOT_ID)
        }
    }

    /**
     * The viewer pressed Home, which leaves whatever was in front: nothing is carried over the next
     * screen off. Not called for the firmware's own move to Home on the way into standby.
     */
    fun noteHomeKey(context: Context) {
        prefs(context).edit(commit = true) {
            remove(FRONT_PKG).remove(FRONT_ELAPSED).putLong(HOME_ELAPSED, SystemClock.elapsedRealtime())
        }
    }

    /** The screen went off: the record from [noteFront] is what the wake may carry over. */
    fun noteScreenOff(context: Context) {
        val p = prefs(context)
        val pkg = p.getString(FRONT_PKG, null)?.takeIf { it in packages(context) }
        val at = p.getLong(FRONT_ELAPSED, -1L)
        val now = SystemClock.elapsedRealtime()
        val fresh = pkg != null && at >= 0 && now - at < FRONT_STALE_MS &&
            thisBoot(at, p.getLong(FRONT_BOOT, 0L), p.getString(FRONT_BOOT_ID, null))
        // Back on Aerial well before the screen off: the viewer left the app, so the wake shows
        // Aerial's Home. Home within SLEEP_JUMP_MS is the firmware's own start on the way down.
        val homeAt = p.getLong(HOME_ELAPSED, -1L)
        val leftApp = fresh && homeAt >= at && now - homeAt > SLEEP_JUMP_MS
        val carry = fresh && !leftApp
        if (fresh && leftApp) {
            p.edit(commit = true) { remove(FRONT_PKG).remove(FRONT_ELAPSED) }
        }
        DiagLog.i(
            when {
                carry -> "guard: screen off with $pkg last in front; carrying it over the wake"
                fresh -> "guard: screen off after Home; not carrying $pkg over the wake"
                else -> "guard: screen off with nothing to carry over it"
            }
        )
        p.edit(commit = true) {
            putLong(OFF_ELAPSED, SystemClock.elapsedRealtime())
                .putLong(OFF_BOOT, System.currentTimeMillis() - SystemClock.elapsedRealtime())
                .putString(OFF_BOOT_ID, BootOpen.BOOT_ID)
        }
    }

    /**
     * The package to open on the wake after this screen off, or null for Aerial's Home. Once only:
     * the caller reports it opened through [noteCarried], so a second wake without a screen off
     * between them opens nothing.
     */
    fun due(context: Context): String? {
        if (packages(context).isEmpty()) return null
        val p = prefs(context)
        val pkg = p.getString(FRONT_PKG, null)?.takeIf { it in packages(context) } ?: return null
        val at = p.getLong(FRONT_ELAPSED, -1L)
        if (at < 0 || SystemClock.elapsedRealtime() - at >= FRONT_STALE_MS) return null
        if (!thisBoot(at, p.getLong(FRONT_BOOT, 0L), p.getString(FRONT_BOOT_ID, null))) return null
        // Opened already since that screen off: not again, whatever brought Aerial back.
        val off = p.getLong(OFF_ELAPSED, -1L)
        val carried = p.getLong(CARRIED_ELAPSED, -1L)
        if (carried >= 0 && carried >= off &&
            thisBoot(carried, p.getLong(CARRIED_BOOT, 0L), p.getString(CARRIED_BOOT_ID, null))
        ) return null
        return pkg
    }

    /** The app was opened on the wake after the screen off; it is not due again. */
    fun noteCarried(context: Context) {
        prefs(context).edit(commit = true) {
            putLong(CARRIED_ELAPSED, SystemClock.elapsedRealtime())
                .putLong(CARRIED_BOOT, System.currentTimeMillis() - SystemClock.elapsedRealtime())
                .putString(CARRIED_BOOT_ID, BootOpen.BOOT_ID)
        }
    }

    /** Whether a time saved as [elapsed] was in this boot; as in BootOpen.thisBoot. */
    private fun thisBoot(elapsed: Long, stamp: Long, bootId: String?): Boolean {
        val now = BootOpen.BOOT_ID
        if (bootId != null && now != null) return bootId == now
        if (elapsed !in 0..SystemClock.elapsedRealtime()) return false
        if (stamp <= 0) return false
        val thisBootStamp = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return kotlin.math.abs(stamp - thisBootStamp) < 2 * 60 * 1000L
    }
}
