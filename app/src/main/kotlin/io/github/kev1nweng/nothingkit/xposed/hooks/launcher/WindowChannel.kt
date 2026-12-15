package io.github.kev1nweng.nothingkit.xposed.hooks.launcher

import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.SurfaceControl
import android.view.View
import io.github.kev1nweng.nothingkit.xposed.HookContext

/**
 * The one ordered way onto the surfaces the launcher animates (app windows, their leashes, our
 * icon layers); docs/window-ownership.md.
 *
 * The host's writes (`SurfaceTransactionApplier.scheduleApply`) go out with the launcher's next
 * RenderThread frame (`registerRtFrameCallback` → `mergeWithNextTransaction`), and
 * BLASTBufferQueue keeps those in frame order even while a frame is held in a sync group (a
 * transition's start): a later frame's transaction carries a barrier on the earlier one. A
 * transaction applied directly has no such barrier. Ours used to be applied directly (a cut
 * close's hide, a leftover genie's clear, an icon layer's hide / release, a flying icon's
 * frames): written after the host's last frame, they reached SurfaceFlinger before it, and that
 * frame then landed on top for good — the hidden window back at its last genie over the next
 * app, a released icon layer shown again, an icon without its mask.
 *
 * So everything of ours goes through [apply]: it joins the same frame queue, after whatever was
 * scheduled before it, and is applied with it in that order. What is on screen is then the last
 * write in program order, whatever the timing. While no frame can carry a write (the window
 * stopped, [LauncherKeepSurface] keeping its surface; or no frame for [STALL_MS], until one comes
 * again) the queue is applied directly, oldest first, and writes after it too.
 *
 * Trace flag `8` turns it off (ours applied directly, the host's waiting for a frame).
 */
internal object WindowChannel {
    private lateinit var ctx: HookContext
    private var on = false

    private class Entry(val transaction: SurfaceControl.Transaction, val applier: Any?, val seq: Int) {
        /** Taken by its frame (RenderThread) or by a flush (main); guarded by the entry. */
        var taken = false
        val nanos = System.nanoTime()

        /** The blur's own re-apply: flushing it calls for no other ([LauncherBlurGate.reassert]). */
        val echo = LauncherBlurGate.reasserting
    }

    /** Scheduled and maybe not yet taken by a frame, oldest first. Main thread. */
    private val queue = ArrayList<Entry>()

    /** The host's entries by transaction, for its frame callback (RenderThread). */
    private val hostEntries: MutableMap<SurfaceControl.Transaction, Entry> =
        java.util.Collections.synchronizedMap(java.util.IdentityHashMap())

    /**
     * Frames stopped coming though the window is not stopped (covered by an app): set by the
     * watchdog, cleared by the next frame that takes a write (RenderThread). Meanwhile ours are
     * applied directly, as while stopped.
     */
    @Volatile
    private var stalled = false

    /** The view root the host's appliers merge into: ours join the same one. */
    private var root: Any? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private lateinit var targetRoot: java.lang.reflect.Field
    private lateinit var lastSeq: java.lang.reflect.Field
    private lateinit var applyHandler: java.lang.reflect.Field
    private lateinit var initialized: java.lang.reflect.Field
    private lateinit var getTransaction: java.lang.reflect.Method
    private val vriClass by lazy { Class.forName("android.view.ViewRootImpl") }
    private val stoppedField by lazy { vriClass.getDeclaredField("mStopped").apply { isAccessible = true } }
    private val addedField by lazy { vriClass.getDeclaredField("mAdded").apply { isAccessible = true } }
    private val getView by lazy { vriClass.getMethod("getView") }
    private val frameCallbackClass by lazy { Class.forName("android.graphics.HardwareRenderer\$FrameDrawingCallback") }
    private val registerRtFrame by lazy { vriClass.getDeclaredMethod("registerRtFrameCallback", frameCallbackClass).apply { isAccessible = true } }
    private val mergeWithNext by lazy {
        vriClass.getDeclaredMethod("mergeWithNextTransaction", SurfaceControl.Transaction::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
    }

    fun install(ctx: HookContext) {
        if (LauncherTrace.has('8')) return
        this.ctx = ctx
        val applier = ctx.findClass("com.android.quickstep.util.SurfaceTransactionApplier")
        targetRoot = applier.getDeclaredField("mTargetViewRootImpl").apply { isAccessible = true }
        lastSeq = applier.getDeclaredField("mLastSequenceNumber").apply { isAccessible = true }
        applyHandler = applier.getDeclaredField("mApplyHandler").apply { isAccessible = true }
        initialized = applier.getDeclaredField("mInitialized").apply { isAccessible = true }
        val surfaceTransaction = ctx.findClass("com.android.quickstep.util.SurfaceTransaction")
        getTransaction = surfaceTransaction.getMethod("getTransaction")
        val schedule = applier.getDeclaredMethod("scheduleApply", surfaceTransaction)
        // The frame callback's body: (transaction, sequence number, frame number).
        val onFrame = applier.declaredMethods.single {
            it.name.startsWith("lambda\$scheduleApply") && it.parameterTypes.firstOrNull() == SurfaceControl.Transaction::class.java
        }.apply { isAccessible = true }
        // Resolved now: a missing hidden member turns the channel off here, not in a frame.
        stoppedField; addedField; getView; registerRtFrame; mergeWithNext

        ctx.module.hook(schedule).intercept { chain ->
            val self = chain.thisObject
            if (Looper.myLooper() != Looper.getMainLooper()) return@intercept chain.proceed()
            val r = runCatching { if (initialized.getBoolean(self)) targetRoot.get(self) else null }.getOrNull()
            if (r == null || getView.invoke(r) == null) return@intercept chain.proceed()
            root = r
            val t = getTransaction.invoke(chain.getArg(0)) as SurfaceControl.Transaction
            if (stoppedField.getBoolean(r)) {
                // Stopped: no frame will take it.
                flush("before a write while stopped")
                val seq = lastSeq.getInt(self) + 1
                lastSeq.setInt(self, seq)
                t.apply()
                reportSeq(self, seq)
                LauncherBlurGate.reassert()
                return@intercept null
            }
            val result = chain.proceed()
            val e = Entry(t, self, lastSeq.getInt(self))
            hostEntries[t] = e
            enqueue(e)
            result
        }
        ctx.module.hook(onFrame).intercept { chain ->
            // RenderThread.
            val t = chain.getArg(0) as SurfaceControl.Transaction
            val e = hostEntries.remove(t) ?: return@intercept chain.proceed()
            val mine = synchronized(e) { if (e.taken) false else { e.taken = true; true } }
            if (mine) stalled = false
            if (!mine) {
                // A flush applied it: only the sequence number is reported.
                reportSeq(chain.thisObject, chain.getArg(1) as Int)
                return@intercept null
            }
            chain.proceed()
        }
        on = true
        ctx.log("Window channel: our surface writes join the launcher's frame queue")
    }

    /**
     * [t] applied after everything scheduled before it, in order with the launcher's frames. The
     * channel owns [t] from here (do not close or reuse it). Any thread; off the main thread it
     * is queued behind the main thread's earlier writes.
     */
    fun apply(t: SurfaceControl.Transaction) {
        if (!on) {
            t.apply()
            return
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { apply(t) }
            return
        }
        val r = if (stalled) null else frameRoot()
        if (r == null) {
            flush("a write no frame can carry")
            t.apply()
            return
        }
        val e = Entry(t, null, 0)
        val scheduled = runCatching {
            val callback = java.lang.reflect.Proxy.newProxyInstance(frameCallbackClass.classLoader, arrayOf(frameCallbackClass)) { proxy, m, args ->
                when (m.name) {
                    "onFrameDraw" -> {
                        // RenderThread.
                        val mine = synchronized(e) { if (e.taken) false else { e.taken = true; true } }
                        if (mine) {
                            stalled = false
                            mergeWithNext.invoke(r, t, args!!.last() as Long)
                        }
                        null
                    }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.get(0)
                    "toString" -> "NothingKit window channel"
                    else -> null
                }
            }
            registerRtFrame.invoke(r, callback)
            (getView.invoke(r) as View).invalidate()
        }.onFailure { ctx.logError("Window channel: no frame callback", it) }.isSuccess
        if (!scheduled) {
            flush("a write whose frame callback failed")
            synchronized(e) { if (!e.taken) { e.taken = true; t.apply() } }
            return
        }
        enqueue(e)
    }

    /** The view root while it draws frames, else null. */
    private fun frameRoot(): Any? {
        val r = root ?: return null
        return runCatching {
            val v = getView.invoke(r) as? View ?: return null
            if (!v.isAttachedToWindow || stoppedField.getBoolean(r) || !addedField.getBoolean(r)) null else r
        }.getOrNull()
    }

    private fun enqueue(e: Entry) {
        queue.add(e)
        if (queue.size > MAX_QUEUE) {
            queue.removeAll { it.taken }
            // Still that many waiting: frames stopped coming.
            if (queue.size > MAX_QUEUE) flush("$MAX_QUEUE writes waiting")
        }
        if (!watching) {
            watching = true
            main.postDelayed(watchdog, STALL_MS)
        }
    }

    private var watching = false
    private val watchdog = Runnable { watch() }

    private fun watch() {
        watching = false
        queue.removeAll { it.taken }
        val oldest = queue.firstOrNull() ?: return
        val waitedMs = (System.nanoTime() - oldest.nanos) / 1_000_000L
        if (waitedMs >= STALL_MS) {
            // Started but drawing nothing (covered by an app): the host would wait for a frame
            // that may be seconds away.
            stalled = true
            flush("no frame for ${waitedMs}ms")
        } else {
            watching = true
            main.postDelayed(watchdog, STALL_MS - waitedMs)
        }
    }

    /** Whatever waits for the launcher's next frame goes now, in order (the window stopped). */
    fun flush(reason: String) {
        if (!on) return
        var n = 0
        var echoes = 0
        val t = SurfaceControl.Transaction()
        for (e in queue) {
            val mine = synchronized(e) { if (e.taken) false else { e.taken = true; true } }
            if (!mine) continue
            t.merge(e.transaction)
            n++
            if (e.echo) echoes++
        }
        queue.clear()
        if (n > 0) {
            t.apply()
            LauncherTrace.write("W channel: $n queued writes applied ($reason)")
            // Applied ahead of any frame still on its way: the blur goes again in frame order.
            if (echoes < n) LauncherBlurGate.reassert()
        }
        t.close()
    }

    private fun reportSeq(applier: Any, seq: Int) {
        runCatching { Message.obtain(applyHandler.get(applier) as Handler, 0, seq, 0).sendToTarget() }
    }

    private const val MAX_QUEUE = 64

    /**
     * A write this old that no frame took is applied directly: a dozen frames, so a late frame is
     * not taken for none (its write, applied directly, could pass an earlier one still held in a
     * sync group), and short against what it guards (a window frozen mid-air until the next
     * return home).
     */
    private const val STALL_MS = 100L
}
