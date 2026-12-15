package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceControl
import io.github.kev1nweng.nothingkit.shared.StatusBarCoverContract
import java.util.WeakHashMap

/**
 * Whether an app window the launcher moves covers the status bar, from every layer write
 * ([LaunchHandoff]'s record of `setMatrix` × `setWindowCrop`: the gesture's, the flights', the
 * seams'), sent to SystemUI only when it changes ([StatusBarCoverContract]): a few broadcasts per
 * transition, none per frame. Covering = an app layer's top within [COVER_TOP] of the bar's
 * height and at least [COVER_WIDTH] of the screen wide. The plan ends ([rest]) when the director
 * idles (every gesture / launch / close record closed: a held swipe writes no frames but is not
 * over), or without the director [QUIET_MS] after the last layer write; WindowManager's
 * appearance then rules again.
 */
internal object StatusBarCover {
    private const val COVER_TOP = 0.6f
    private const val COVER_WIDTH = 0.85f
    private const val QUIET_MS = 400L

    private val app = WeakHashMap<SurfaceControl, Boolean>()
    /** Each app layer's last write: covering, and when (uptime ms). */
    private val covering = WeakHashMap<SurfaceControl, Pair<Boolean, Long>>()

    /** A layer not written for this long no longer counts: the window moved to another surface. */
    private const val STALE_MS = 40L
    private var sent: Boolean? = null
    private var barPx = -1f
    private var screenW = 0f
    private val main = Handler(Looper.getMainLooper())
    private val end = Runnable { send(sent ?: return@Runnable, true) }

    private val context by lazy {
        runCatching {
            Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as Context
        }.getOrNull()
    }

    /** One layer's write (its undeformed translation [ty] and scale [s], [crop] in its own px); any thread. */
    fun onLayer(sc: SurfaceControl, ty: Float, s: Float, crop: Rect) {
        val isApp = synchronized(app) {
            app.getOrPut(sc) { sc.toString().let { "Task=" in it && "Decor" !in it && "InputSink" !in it && "Caption" !in it } }
        }
        if (!isApp) return
        if (barPx < 0f) {
            val res = android.content.res.Resources.getSystem()
            val id = res.getIdentifier("status_bar_height", "dimen", "android")
            barPx = if (id != 0) res.getDimension(id) else 0f
            screenW = res.displayMetrics.widthPixels.toFloat()
        }
        val top = ty + crop.top * s
        val width = crop.width() * s
        val cover = top <= barPx * COVER_TOP && width >= screenW * COVER_WIDTH
        val now = SystemClock.uptimeMillis()
        // Only layers written in the last frames: an interrupted launch hands its window from
        // the launch's leash to the task's surface and the gesture's leash, and the launch's last
        // write (covering, just as it reached the bar) outvoted the gesture's until rest.
        val any = synchronized(covering) {
            covering[sc] = cover to now
            covering.values.any { it.first && now - it.second <= STALE_MS }
        }
        if (!DirectorDrive.isOn()) {
            main.removeCallbacks(end)
            main.postDelayed(end, QUIET_MS)
        }
        if (any != sent) {
            sent = any
            send(any, false)
        }
    }

    /** The director idled: the launcher's windows are at rest. Main thread. */
    fun rest() {
        sent?.let { send(it, true) }
    }

    private fun send(cover: Boolean, ending: Boolean) {
        if (ending) synchronized(covering) { covering.clear() }
        val ctx = context ?: return
        LauncherTrace.log { "SB cover=$cover end=$ending" }
        runCatching {
            val intent = Intent(StatusBarCoverContract.ACTION_COVER).setPackage("com.android.systemui")
                .putExtra(StatusBarCoverContract.EXTRA_COVER, cover)
                .putExtra(StatusBarCoverContract.EXTRA_AT, SystemClock.uptimeMillis())
                .putExtra(StatusBarCoverContract.EXTRA_END, ending)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            val options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true)
            ctx.sendBroadcast(intent, null, options.toBundle())
        }
        if (ending) sent = null
    }
}
