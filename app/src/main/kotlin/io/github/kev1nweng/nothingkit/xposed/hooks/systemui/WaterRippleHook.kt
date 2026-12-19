package io.github.kev1nweng.nothingkit.xposed.hooks.systemui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.GlassOptions
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.WaterSurface
import io.github.kev1nweng.nothingkit.xposed.Hook
import io.github.kev1nweng.nothingkit.xposed.HookContext
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.function.ObjIntConsumer
import kotlin.math.max

/**
 * A water ripple on unlock and when charging starts: a wave spreads from the fingerprint sensor (or
 * the last touch, or the charger port) and bends the screen under it like the surface of water.
 *
 * Copied from GlassLayer's unlock and charging ripple (GPL-3.0, github.com/Mahmud0808/GlassLayer): the
 * overlay window, the wave simulation ([WaterSurface]) and the shader are its. The screen is captured
 * through the window manager (System UI may), every frame, into a small bitmap the shader refracts.
 * The stock auth ripple and the light reveal scrim are muted while it plays.
 *
 * Unlock is detected where this firmware makes it visible: a keyguard transition to GONE.
 */
object WaterRippleHook : Hook {
    override val feature = Features.WATER_RIPPLE

    private const val TAG = "NothingKit.Ripple"
    private const val SYSTEM_UI = "com.android.systemui"
    private val LOCKED = setOf("LOCKSCREEN", "AOD", "DOZING", "PRIMARY_BOUNCER", "ALTERNATE_BOUNCER")
    private const val RECENT_MS = 3000L
    private const val STOCK_MUTE_MS = 2500L
    private const val DEDUPE_MS = 800L

    @Volatile var strength = 1f
    @Volatile var durationMs = GlassOptions.DEFAULT_RIPPLE_DURATION.toLong()

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var fingerprintAt = 0L
    private var touchAt = 0L
    private val touch = PointF()
    private var startedAt = 0L
    private val wirelessLayouts = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    // The prefs object holds its listeners weakly: keep this one.
    private val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, _ -> read(prefs) }

    override fun install(ctx: HookContext) {
        runCatching { ctx.module.getRemotePreferences(ModulePrefs.GROUP) }.getOrNull()?.let {
            read(it)
            it.registerOnSharedPreferenceChangeListener(listener)
        }

        // Unlock: a transition from a locked state to GONE. Going back to a locked state ends it.
        val info = ctx.findClass("$SYSTEM_UI.keyguard.shared.model.TransitionInfo")
        val getFrom = info.getMethod("getFrom")
        val getTo = info.getMethod("getTo")
        var hooked = 0
        ctx.findClass("$SYSTEM_UI.keyguard.data.repository.KeyguardTransitionRepositoryImpl")
            .declaredMethods.filter { it.name == "startTransition" && it.parameterCount == 2 }
            .forEach { method ->
                hooked++
                ctx.module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val step = chain.getArg(0)
                    if (info.isInstance(step)) {
                        val from = getFrom.invoke(step)?.toString()
                        val to = getTo.invoke(step)?.toString()
                        if (to == "GONE" && from in LOCKED) main.post { start() }
                        else if (to in LOCKED) main.post { RippleOverlay.cancel() }
                    }
                    result
                }
            }
        check(hooked > 0) { "KeyguardTransitionRepositoryImpl.startTransition not found" }

        // Where it starts from: the finger on the sensor, else the last touch.
        runCatching {
            ctx.findClass("com.android.keyguard.KeyguardUpdateMonitor").declaredMethods
                .filter { it.name == "onFingerprintAuthenticated" }
                .forEach { m -> ctx.module.hook(m).intercept { chain -> fingerprintAt = SystemClock.uptimeMillis(); chain.proceed() } }
        }.onFailure { ctx.logError("Ripple: fingerprint events", it) }
        runCatching {
            ctx.findClass("$SYSTEM_UI.shade.NotificationShadeWindowView").declaredMethods
                .filter { it.name == "dispatchTouchEvent" }
                .forEach { m ->
                    ctx.module.hook(m).intercept { chain ->
                        val event = chain.getArg(0) as? MotionEvent
                        if (event != null && (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP)) {
                            touch.set(event.rawX, event.rawY)
                            touchAt = SystemClock.uptimeMillis()
                        }
                        chain.proceed()
                    }
                }
        }.onFailure { ctx.logError("Ripple: touch origin", it) }

        // The stock auth ripple and the light reveal scrim draw the same moment: mute them.
        for (name in listOf("$SYSTEM_UI.biometrics.AuthRippleView", "$SYSTEM_UI.statusbar.LightRevealScrim")) {
            runCatching {
                ctx.findClass(name).declaredMethods.filter { it.name == "onDraw" }.forEach { m ->
                    ctx.module.hook(m).intercept { chain -> if (mutesStock()) null else chain.proceed() }
                }
            }.onFailure { ctx.logError("Ripple: muting $name", it) }
        }

        // Charging: wired (from the port) and wireless (from the middle of the animation's layout).
        runCatching {
            ctx.findClass("$SYSTEM_UI.charging.WiredChargingRippleController").declaredMethods
                .filter { it.name == "startRipple" }.forEach { m ->
                    ctx.module.hook(m).intercept { chain ->
                        if (playWired(chain.thisObject)) null else chain.proceed()
                    }
                }
        }.onFailure { ctx.logError("Ripple: wired charging", it) }
        runCatching {
            ctx.findClass("$SYSTEM_UI.charging.WirelessChargingLayout").declaredMethods
                .filter { it.name == "onLayout" }.forEach { m ->
                    ctx.module.hook(m).intercept { chain ->
                        val result = chain.proceed()
                        (chain.thisObject as? View)?.let { layout -> if (wirelessLayouts.add(layout)) playWireless(layout) }
                        result
                    }
                }
        }.onFailure { ctx.logError("Ripple: wireless charging", it) }
        ctx.log("Ripple: ready (screen capture ${if (ScreenCapture.isAvailable) "available" else "NOT available"})")
    }

    private fun read(prefs: android.content.SharedPreferences) {
        strength = prefs.getInt(GlassOptions.RIPPLE_STRENGTH, GlassOptions.DEFAULT_RIPPLE_STRENGTH) / 100f
        durationMs = prefs.getInt(GlassOptions.RIPPLE_DURATION, GlassOptions.DEFAULT_RIPPLE_DURATION).toLong()
    }

    private fun context(): Context? = appContext ?: runCatching {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()?.also { appContext = it }

    private fun mutesStock(): Boolean {
        if (context()?.getSystemService(PowerManager::class.java)?.isInteractive == false) return false
        return RippleOverlay.isShowing || SystemClock.uptimeMillis() - fingerprintAt < STOCK_MUTE_MS
    }

    private fun start() {
        try {
            val context = context() ?: return
            val now = SystemClock.uptimeMillis()
            if (now - startedAt < DEDUPE_MS) return
            startedAt = now
            RippleOverlay.play(context, origin(context), 1f)
        } catch (t: Throwable) {
            Log.w(TAG, "start", t)
        }
    }

    private fun origin(context: Context): PointF {
        val now = SystemClock.uptimeMillis()
        if (now - fingerprintAt < RECENT_MS) FingerprintSensor.read(context)?.let { return it }
        if (now - touchAt < RECENT_MS) return PointF(touch.x, touch.y)
        return RippleOverlay.screenCenter(context)
    }

    private fun playWired(controller: Any?): Boolean {
        try {
            val context = context() ?: return false
            controller ?: return false
            fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(controller) as Float
            val center = RippleOverlay.screenCenter(context)
            RippleOverlay.play(context, PointF(field("normalizedPortPosX") * center.x * 2f, field("normalizedPortPosY") * center.y * 2f), 1.5f)
            return true
        } catch (t: Throwable) {
            return false
        }
    }

    private fun playWireless(layout: View) {
        try {
            val context = context() ?: return
            // The stock animation has its own ripple view: hide it.
            (layout.javaClass.getDeclaredField("mRippleView").apply { isAccessible = true }.get(layout) as? View)?.alpha = 0f
            val at = IntArray(2)
            layout.getLocationOnScreen(at)
            val origin = if (layout.width > 0) PointF(at[0] + layout.width / 2f, at[1] + layout.height / 2f) else RippleOverlay.screenCenter(context)
            RippleOverlay.play(context, origin, 1.5f)
        } catch (t: Throwable) {
            Log.w(TAG, "wireless", t)
        }
    }

    // ---- the overlay window ----

    private object RippleOverlay {
        private const val WINDOW_TITLE = "NothingKitWaterRipple"
        private const val TYPE_SECURE_SYSTEM_OVERLAY = 2015
        private const val GRACE_MS = 1000L
        private var current: RippleView? = null
        private var shownUntil = 0L

        val isShowing: Boolean
            get() {
                val view = current ?: return false
                if (SystemClock.uptimeMillis() <= shownUntil) return true
                view.finish()
                return false
            }

        fun play(context: Context, origin: PointF, durationScale: Float) {
            cancel()
            val view = RippleView(context, origin, (durationMs * durationScale).toLong(), strength) { finished -> remove(context, finished) }
            val manager = context.getSystemService(WindowManager::class.java) ?: return
            manager.addView(view, layoutParams())
            current = view
            shownUntil = SystemClock.uptimeMillis() + (durationMs * durationScale).toLong() + GRACE_MS
        }

        fun cancel() { current?.finish() }

        fun screenCenter(context: Context): PointF {
            val bounds = context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
            return PointF(bounds?.exactCenterX() ?: 0f, bounds?.exactCenterY() ?: 0f)
        }

        private fun remove(context: Context, view: RippleView) {
            if (current === view) current = null
            main.post {
                runCatching {
                    if (view.isAttachedToWindow) context.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
                }.onFailure { Log.w(TAG, "remove", it) }
            }
        }

        private fun layoutParams() = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            TYPE_SECURE_SYSTEM_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            title = WINDOW_TITLE
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
    }

    // ---- the view: a water surface, and the screen as it was a moment ago refracted through it ----

    @SuppressLint("ViewConstructor")
    private class RippleView(
        context: Context,
        private val origin: PointF,
        private val duration: Long,
        private val strength: Float,
        private val onFinished: (RippleView) -> Unit,
    ) : View(context), Choreographer.FrameCallback {
        private val shader = RuntimeShader(SOURCE)
        private val paint = Paint().apply { shader = this@RippleView.shader }
        private val empty = BitmapShader(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        private val surface = WaterSurface()
        private val backdropMatrix = Matrix()
        private val fieldMatrix = Matrix()
        private val screen = IntArray(2)
        private var frame: Bitmap? = null
        private var bound: Bitmap? = null
        private var capturing = false
        private var fieldReady = false
        private var startNanos = 0L
        private var lastNanos = 0L
        private var elapsed = 0f
        private var finished = false

        init {
            setWillNotDraw(false)
            shader.setInputShader("backdrop", empty)
            shader.setInputShader("field", empty)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            Choreographer.getInstance().postFrameCallback(this)
        }

        override fun onDetachedFromWindow() {
            Choreographer.getInstance().removeFrameCallback(this)
            frame = null
            bound = null
            surface.release()
            super.onDetachedFromWindow()
        }

        override fun doFrame(frameTimeNanos: Long) {
            runCatching {
                if (finished) return
                if (!fieldReady && width > 0 && height > 0) prepareField()
                if (startNanos == 0L) { startNanos = frameTimeNanos; lastNanos = frameTimeNanos }
                val total = max(duration, 1L).toFloat()
                elapsed = (frameTimeNanos - startNanos) / NANOS
                if (elapsed * 1000f >= total) { finish(); return }
                if (fieldReady) {
                    surface.advance((frameTimeNanos - lastNanos) / NANOS, REFERENCE_MS / total)
                    surface.upload()
                }
                lastNanos = frameTimeNanos
                capture()
                invalidate()
                Choreographer.getInstance().postFrameCallback(this)
            }.onFailure { Log.w(TAG, "frame", it); finish() }
        }

        fun finish() {
            if (finished) return
            finished = true
            Choreographer.getInstance().removeFrameCallback(this)
            onFinished(this)
        }

        private fun prepareField() {
            getLocationOnScreen(screen)
            surface.reset(width, height)
            surface.impulse(origin.x - screen[0], origin.y - screen[1])
            surface.upload()
            val bitmap = surface.bitmap ?: return
            surface.fieldMatrix(fieldMatrix)
            shader.setInputShader("field", BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                filterMode = BitmapShader.FILTER_MODE_LINEAR
                setLocalMatrix(fieldMatrix)
            })
            fieldReady = true
        }

        /** One screenshot at a time, at 40% scale, without this window in it. */
        private fun capture() {
            if (capturing || !isAttachedToWindow) return
            val own = runCatching {
                val root = View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }.invoke(this)
                root?.javaClass?.getMethod("getSurfaceControl")?.invoke(root) as? SurfaceControl
            }.getOrNull()
            val exclude = if (own != null && own.isValid) arrayOf(own) else emptyArray()
            capturing = true
            val sent = ScreenCapture.capture(display?.displayId ?: 0, Rect(0, 0, rootView.width, rootView.height), CAPTURE_SCALE, exclude) { bitmap ->
                post {
                    capturing = false
                    if (!finished && bitmap != null) { frame = bitmap; invalidate() }
                }
            }
            if (!sent) capturing = false
        }

        override fun onDraw(canvas: Canvas) {
            runCatching {
                if (!fieldReady || width <= 0 || height <= 0) return
                val current = frame ?: return
                if (current !== bound) {
                    val backdrop = BitmapShader(current, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                        filterMode = BitmapShader.FILTER_MODE_LINEAR
                    }
                    backdropMatrix.setScale(1f / CAPTURE_SCALE, 1f / CAPTURE_SCALE)
                    backdropMatrix.postTranslate(-screen[0].toFloat(), -screen[1].toFloat())
                    backdrop.setLocalMatrix(backdropMatrix)
                    shader.setInputShader("backdrop", backdrop)
                    bound = current
                }
                val total = max(duration, 1L).toFloat() / 1000f
                shader.setFloatUniform("progress", (elapsed / total).coerceIn(0f, 1f))
                shader.setFloatUniform("refraction", REFRACTION_DP * resources.displayMetrics.density * strength)
                shader.setFloatUniform("hasBackdrop", 1f)
                shader.setFloatUniform("overlay", 1f)
                shader.setFloatUniform("resolution", width.toFloat(), height.toFloat())
                canvas.drawPaint(paint)
            }.onFailure { Log.w(TAG, "draw", it) }
        }
    }

    // ---- the fingerprint sensor's place on screen ----

    private object FingerprintSensor {
        fun read(context: Context): PointF? {
            try {
                val display = context.display ?: return null
                if (display.rotation != Surface.ROTATION_0) return null
                val manager = context.getSystemService("fingerprint") ?: return null
                val sensors = manager.javaClass.getMethod("getSensorPropertiesInternal").invoke(manager) as? List<*> ?: return null
                fun Any.flag(name: String) = javaClass.getMethod(name).invoke(this) == true
                val sensor = sensors.filterNotNull().firstOrNull { it.flag("isAnyUdfpsType") || it.flag("isAnySidefpsType") } ?: return null
                val bounds = context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds ?: return null
                val natural = display.supportedModes.maxOfOrNull { minOf(it.physicalWidth, it.physicalHeight) } ?: return null
                if (natural <= 0) return null
                val scale = minOf(bounds.width(), bounds.height()).toFloat() / natural
                val point = reported(sensor)?.let { PointF(it.x * scale, it.y * scale) }
                    ?: (if (sensor.flag("isAnySidefpsType")) sideSensor(context, bounds.width().toFloat()) else null)
                    ?: return null
                return PointF(point.x.coerceIn(0f, bounds.width().toFloat()), point.y.coerceIn(0f, bounds.height().toFloat()))
            } catch (t: Throwable) {
                return null
            }
        }

        private fun reported(sensor: Any): PointF? {
            val location = sensor.javaClass.getMethod("getLocation").invoke(sensor) ?: return null
            val x = (location.javaClass.getField("sensorLocationX").get(location) as? Int)?.toFloat() ?: return null
            val y = (location.javaClass.getField("sensorLocationY").get(location) as? Int)?.toFloat() ?: return null
            return if (x <= 0f && y <= 0f) null else PointF(x, y)
        }

        /** A side sensor reports no place: the power button's height from System UI's own resources. */
        private fun sideSensor(context: Context, width: Float): PointF? {
            val y = dimension(context, "physical_fingerprint_sensor_center_screen_location_y")
                ?: dimension(context, "physical_power_button_center_screen_location_y") ?: return null
            return PointF(dimension(context, "physical_fingerprint_sensor_center_screen_location_x") ?: width, y)
        }

        private fun dimension(context: Context, name: String): Float? {
            val id = context.resources.getIdentifier(name, "dimen", context.packageName)
            if (id == 0) return null
            return runCatching { context.resources.getDimension(id) }.getOrNull()?.takeIf { it > 0f }
        }
    }

    // ---- screen capture through the window manager (hidden API; System UI may) ----

    private object ScreenCapture {
        private val prefixes = listOf("android.window.ScreenCaptureInternal", "android.window.ScreenCapture")
        private fun first(suffix: String): Class<*>? = prefixes.firstNotNullOfOrNull { runCatching { Class.forName(it + suffix) }.getOrNull() }

        private val builderClass by lazy { first("\$CaptureArgs\$Builder") }
        private val listenerConstructor by lazy {
            first("\$ScreenCaptureListener")?.declaredConstructors
                ?.firstOrNull { it.parameterTypes.singleOrNull() == ObjIntConsumer::class.java }?.apply { isAccessible = true }
        }
        private val windowManager: Any? by lazy {
            runCatching { Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null) }.getOrNull()
        }
        private val captureDisplay: Method? by lazy {
            windowManager?.javaClass?.methods?.firstOrNull { it.name == "captureDisplay" && it.parameterTypes.size == 3 }
        }

        val isAvailable: Boolean get() = builderClass != null && listenerConstructor != null && captureDisplay != null

        private fun Any.call(name: String, vararg args: Any?): Any? {
            val method = javaClass.methods.first { m ->
                m.name == name && m.parameterTypes.size == args.size && m.parameterTypes.zip(args).all { (type, arg) ->
                    arg == null || wrap(type).isInstance(arg)
                }
            }
            return method.invoke(this, *args)
        }

        private fun wrap(type: Class<*>): Class<*> = when (type) {
            java.lang.Float.TYPE -> java.lang.Float::class.java
            java.lang.Integer.TYPE -> java.lang.Integer::class.java
            java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
            else -> type
        }

        fun capture(displayId: Int, crop: Rect, scale: Float, exclude: Array<SurfaceControl>, onResult: (Bitmap?) -> Unit): Boolean {
            val builderClass = builderClass ?: return false
            val listenerConstructor = listenerConstructor ?: return false
            val captureDisplay = captureDisplay ?: return false
            return runCatching {
                val consumer = ObjIntConsumer<Any?> { buffer, _ ->
                    onResult(runCatching {
                        val bitmap = buffer?.call("asBitmap") as? Bitmap
                        (buffer?.call("getHardwareBuffer") as? HardwareBuffer)?.close()
                        bitmap
                    }.getOrNull())
                }
                val builder = builderClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                builder.call("setSourceCrop", crop)
                builder.call("setFrameScale", scale)
                if (exclude.isNotEmpty()) builder.call("setExcludeLayers", exclude)
                captureDisplay.invoke(windowManager, displayId, builder.call("build"), listenerConstructor.newInstance(consumer))
                true
            }.onFailure { Log.w(TAG, "capture", it) }.getOrDefault(false)
        }
    }

    private const val NANOS = 1_000_000_000f
    private const val REFERENCE_MS = 800f
    private const val REFRACTION_DP = 80f
    private const val CAPTURE_SCALE = 0.4f

    private val SOURCE = """
        uniform shader backdrop;
        uniform shader field;
        uniform float progress;
        uniform float refraction;
        uniform float hasBackdrop;
        uniform float overlay;
        uniform float2 resolution;

        float2 inside(float2 q) {
            return clamp(q, float2(0.5), resolution - 0.5);
        }

        float3 matcap(float3 n) {
            float up = clamp(-n.y * 0.5 + 0.5, 0.0, 1.0);
            float3 sky = mix(float3(0.16, 0.17, 0.2), float3(0.82, 0.88, 0.96), smoothstep(0.15, 0.95, up));
            float edge = smoothstep(0.55, 0.98, length(n.xy));
            float3 rim = float3(0.98, 0.8, 0.52);
            float side = clamp(n.x * 0.5 + 0.5, 0.0, 1.0);
            float3 ground = mix(float3(0.4, 0.38, 0.32), float3(0.5, 0.45, 0.36), side);
            float3 body = mix(ground, sky, smoothstep(0.3, 0.7, up));
            return mix(body, rim, edge * 0.7);
        }

        half4 main(float2 p) {
            float4 f = float4(field.eval(p));
            float2 g = f.rg;
            float slope = length(g);
            float3 n = normalize(float3(-g * 1.35 * 6.0, 1.0));

            float3 ray = refract(float3(0.0, 0.0, -1.0), n, 1.0 / 1.5);
            float2 offset = ray.xy * refraction;

            float3 capture = float3(0.0);
            float3 bent = float3(0.0);
            if (hasBackdrop > 0.5) {
                capture = float3(backdrop.eval(p).rgb);
                bent = float3(
                    backdrop.eval(inside(p + offset * 1.02)).r,
                    backdrop.eval(inside(p + offset)).g,
                    backdrop.eval(inside(p + offset * 0.98)).b
                );
            }

            float3 light = normalize(float3(-0.42, -0.7, 0.58));
            float shoulder = clamp(dot(n.xy, -light.xy) * 2.5, -1.0, 1.0) * 0.26;
            float3 color = bent * (1.0 + shoulder);

            float fresnel = 0.02 + 0.98 * pow(1.0 - clamp(n.z, 0.0, 1.0), 5.0);
            color = mix(color, mix(bent, matcap(n), 0.55), clamp(fresnel * 0.6, 0.0, 1.0));

            float3 mirrored = reflect(-light, n);
            float glint = pow(max(mirrored.z, 0.0), 420.0);
            color += float3(glint);

            float coverage = smoothstep(0.012, 0.09, slope * 3.0);
            color = clamp(color, 0.0, 1.0);

            float fade = progress < 0.7 ? 1.0 : clamp((1.0 - progress) / 0.3, 0.0, 1.0);
            float3 target = mix(capture, color, coverage);

            if (overlay < 0.5) {
                return half4(half3(mix(capture, target, fade)), 1.0);
            }
            if (hasBackdrop < 0.5) {
                return half4(0.0);
            }

            float alpha = 0.0;
            for (int c = 0; c < 3; c++) {
                float t = target[c];
                float d = capture[c];
                float need = t > d ? (t - d) / max(1.0 - d, 0.0001) : (d - t) / max(d, 0.0001);
                alpha = max(alpha, need);
            }
            alpha = clamp(alpha, 0.0, 1.0);
            float3 premultiplied = clamp(target - capture * (1.0 - alpha), 0.0, 1.0);
            return half4(half3(premultiplied * fade), half(alpha * fade));
        }
    """.trimIndent()
}
