package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.WaterSurface
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** The floating bar's looks, edited on the app's settings page. */
data class BarStyle(
    /** Frost blur radius, dp. */
    val blur: Float = 16f,
    /** How much of the surface color covers the frost. */
    val tint: Float = 0.45f,
    /** The lens while it is held: magnification in the middle, extra bending at the rim, color fringe. */
    val magnify: Float = 0.12f,
    val bend: Float = 0.35f,
    val fringe: Float = 0.5f,
    /** How strongly the lens ripples, like water, as it is dragged. */
    val wave: Float = 0.6f,
    val size: Float = 1f,
    /** The thin line around the bar and the lens. */
    val outline: Boolean = true,
) {
    fun save(prefs: SharedPreferences) {
        prefs.edit()
            .putFloat("bar_blur", blur).putFloat("bar_tint", tint)
            .putFloat("bar_magnify", magnify).putFloat("bar_bend", bend).putFloat("bar_fringe", fringe)
            .putFloat("bar_wave", wave).putFloat("bar_size", size).putBoolean("bar_outline", outline)
            .apply()
    }

    companion object {
        fun load(prefs: SharedPreferences): BarStyle {
            val d = BarStyle()
            return BarStyle(
                prefs.getFloat("bar_blur", d.blur), prefs.getFloat("bar_tint", d.tint),
                prefs.getFloat("bar_magnify", d.magnify), prefs.getFloat("bar_bend", d.bend),
                prefs.getFloat("bar_fringe", d.fringe), prefs.getFloat("bar_wave", d.wave),
                prefs.getFloat("bar_size", d.size), prefs.getBoolean("bar_outline", d.outline),
            )
        }
    }
}

/**
 * A pill-shaped glass lens (AGSL): magnifies its middle and bends what is near its rim, splitting the
 * colors a little there, on top of a water surface (`field`: the wave slope at each point, from
 * [WaterSurface]) that wobbles all of it. All uniforms at 0 leaves the input as it is.
 */
private const val LENS = """
uniform shader content;
uniform shader field;
uniform float2 size;
uniform float2 fieldOrigin;
uniform float magnify;
uniform float bend;
uniform float fringe;
uniform float shine;
uniform float veil;
uniform float ripple;

half4 main(float2 xy) {
    float2 center = size * 0.5;
    float2 slope = float4(field.eval(xy + fieldOrigin)).rg;
    float2 p = xy - center + slope * ripple;
    float r = center.y;
    float2 q = float2(max(abs(p.x) - (center.x - r), 0.0), p.y);
    float depth = clamp((r - length(q)) / r, 0.0, 1.0);
    float rim = (1.0 - depth) * (1.0 - depth);
    float k = magnify + bend * rim;
    float split = fringe * rim;
    half4 color = content.eval(center + p * (1.0 - k));
    color.r = content.eval(center + p * (1.0 - k * (1.0 + split))).r;
    color.b = content.eval(center + p * (1.0 - k * (1.0 - split))).b;
    float glint = clamp(length(slope) * 4.0, 0.0, 1.0) * min(ripple, 1.0);
    color.rgb += half3(shine * rim * rim + veil + 0.3 * glint);
    return color;
}
"""

private val TABS = listOf(
    R.drawable.ic_home to R.string.nav_home,
    R.drawable.ic_settings to R.string.app_settings_title,
)

private val SPRING = spring<Float>(dampingRatio = 0.65f, stiffness = 380f)

/**
 * [content] with the floating bar over it. The bar stays where it is and draws the content a second
 * time from a recorded layer, blurred (frosted glass). A glass lens sits on the selected tab: hold it
 * and drag it along the bar and it turns into liquid glass that bends and ripples what is under it
 * (the bar's own icons too); let go and it settles on the nearest tab, which opens that menu.
 */
@Composable
fun GlassHost(style: BarStyle, tab: Int, onTab: (Int) -> Unit, content: @Composable () -> Unit) {
    val backdrop = rememberGraphicsLayer()
    var hostOrigin by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { hostOrigin = it.positionInRoot() }) {
        Box(
            Modifier.fillMaxSize().drawWithContent {
                backdrop.record { this@drawWithContent.drawContent() }
                drawLayer(backdrop)
            },
        ) { content() }
        Box(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp)) {
            LensBar(backdrop, { hostOrigin }, style, tab, onTab)
        }
    }
}

@Composable
private fun LensBar(
    backdrop: GraphicsLayer,
    hostOrigin: () -> Offset,
    style: BarStyle,
    tab: Int,
    onTab: (Int) -> Unit,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val last = TABS.lastIndex
    val barW = 144.dp * style.size
    val barH = 64.dp * style.size
    val pad = 6.dp * style.size
    val padPx = with(density) { pad.toPx() }
    val cellW = with(density) { ((barW - pad * 2) / TABS.size).toPx() }
    val barWPx = with(density) { barW.toPx() }
    val barHPx = with(density) { barH.toPx() }

    // The lens's place in tabs (0 = the first tab's cell), and the finger's while it is held.
    val pos = remember { Animatable(tab.toFloat()) }
    var dragPos by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    val lift by animateFloatAsState(if (pressed || dragging) 1f else 0f, spring(0.6f, 400f), label = "lift")
    LaunchedEffect(tab) { if (!dragging) pos.animateTo(tab.toFloat(), SPRING) }
    val shown = if (dragging) dragPos else pos.value
    val active = shown.roundToInt().coerceIn(0, last)
    val onTabNow by rememberUpdatedState(onTab)

    // The water the lens floats on: dragging stirs it, and it settles by itself a moment later.
    val water = remember(barWPx, barHPx) { WaterSurface().apply { reset(barWPx.roundToInt(), barHPx.roundToInt()); upload() } }
    DisposableEffect(water) { onDispose { water.release() } }
    val fieldShader = remember(water) {
        BitmapShader(water.bitmap!!, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            filterMode = BitmapShader.FILTER_MODE_LINEAR
            setLocalMatrix(Matrix().also(water::fieldMatrix))
        }
    }
    var rippleKey by remember { mutableIntStateOf(0) }
    var frameTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(rippleKey) {
        if (rippleKey == 0) return@LaunchedEffect
        var before = androidx.compose.runtime.withFrameNanos { it }
        val until = before + 1_800_000_000L
        while (true) {
            val now = androidx.compose.runtime.withFrameNanos { it }
            water.advance((now - before) / 1_000_000_000f, 1f)
            before = now
            water.upload()
            frameTick++
            if (now > until) break
        }
    }
    fun stir(at: Float) {
        water.impulse(padPx + (at + 0.5f) * cellW, barHPx / 2f)
        rippleKey++
    }

    val frost = rememberGraphicsLayer()
    val barLayer = rememberGraphicsLayer()
    val lensLayer = rememberGraphicsLayer()
    val shader = remember { RuntimeShader(LENS) }
    var barOrigin by remember { mutableStateOf(Offset.Zero) }
    var lensOrigin by remember { mutableStateOf(Offset.Zero) }
    val surface = MaterialTheme.colorScheme.surfaceContainerHigh
    val accent = MaterialTheme.colorScheme.primary

    fun pill(w: Float, h: Float) = Path().apply { addRoundRect(RoundRect(0f, 0f, w, h, CornerRadius(h / 2))) }

    Box(
        Modifier
            .size(barW, barH)
            .pointerInput(cellW, padPx) {
                detectTapGestures(
                    onPress = { pressed = true; tryAwaitRelease(); pressed = false },
                    onTap = { at ->
                        val i = ((at.x - padPx) / cellW).toInt().coerceIn(0, last)
                        scope.launch { pos.animateTo(i.toFloat(), SPRING) }
                        stir(i.toFloat())
                        onTabNow(i)
                    },
                )
            }
            .pointerInput(cellW, padPx) {
                var stirredAt = 0f
                detectHorizontalDragGestures(
                    onDragStart = { at ->
                        // Grabbing the lens moves it by the finger's travel; anywhere else on the bar
                        // puts it under the finger.
                        val centre = padPx + (pos.value + 0.5f) * cellW
                        dragPos = if (abs(at.x - centre) <= cellW * 0.75f) pos.value
                        else ((at.x - padPx) / cellW - 0.5f).coerceIn(0f, last.toFloat())
                        stirredAt = dragPos
                        dragging = true
                        stir(dragPos)
                    },
                    onDragEnd = {
                        val target = dragPos.roundToInt().coerceIn(0, last)
                        scope.launch {
                            pos.snapTo(dragPos)
                            dragging = false
                            onTabNow(target)
                            pos.animateTo(target.toFloat(), SPRING)
                        }
                        stir(target.toFloat())
                    },
                    onDragCancel = { scope.launch { pos.snapTo(dragPos); dragging = false; pos.animateTo(tab.toFloat(), SPRING) } },
                ) { change, dx ->
                    change.consume()
                    dragPos = (dragPos + dx / cellW).coerceIn(0f, last.toFloat())
                    // A wake behind the lens: a drop every so often along its path.
                    if (abs(dragPos - stirredAt) * cellW > 14f) { stirredAt = dragPos; stir(dragPos) }
                }
            },
    ) {
        // The bar: the content behind it, blurred, under a tint, with the icons on top. It is
        // recorded as a layer so the lens can bend all of it.
        Row(
            Modifier
                .size(barW, barH)
                .shadow(12.dp, CircleShape)
                .clip(CircleShape)
                .onGloballyPositioned { barOrigin = it.positionInRoot() - hostOrigin() }
                .drawWithContent {
                    val radius = style.blur.dp.toPx().coerceAtLeast(0.1f)
                    frost.renderEffect = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP).asComposeRenderEffect()
                    val at = barOrigin
                    frost.record { translate(-at.x, -at.y) { drawLayer(backdrop) } }
                    barLayer.record {
                        clipPath(pill(size.width, size.height)) {
                            drawLayer(frost)
                            drawRect(surface.copy(alpha = style.tint))
                            this@drawWithContent.drawContent()
                        }
                        if (style.outline) {
                            drawRoundRect(Color.White.copy(alpha = 0.2f), cornerRadius = CornerRadius(size.height / 2), style = Stroke(1.dp.toPx()))
                        }
                    }
                    drawLayer(barLayer)
                }
                .padding(pad),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TABS.forEachIndexed { index, (icon, label) ->
                val selected = tab == index
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .semantics(mergeDescendants = true) {
                            role = Role.Tab
                            this.selected = selected
                            onClick { onTabNow(index); true }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(icon),
                        contentDescription = stringResource(label),
                        tint = if (index == active) accent else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        // The lens: glass on the selected tab, liquid glass while it is held. It is the bar and the
        // content behind it seen through the shader, so it magnifies the icons under it too.
        val lensW = cellW * (1f + 0.22f * lift)
        val lensH = (barHPx - padPx * 2) * (1f + 0.28f * lift)
        val lensLeft = padPx + (shown + 0.5f) * cellW - lensW / 2
        val lensTop = (barHPx - lensH) / 2
        Box(
            Modifier
                .offset { IntOffset(lensLeft.roundToInt(), lensTop.roundToInt()) }
                .size(with(density) { lensW.toDp() }, with(density) { lensH.toDp() })
                .shadow((2 + 8 * lift.coerceIn(0f, 1f)).dp, CircleShape, clip = false)
                .onGloballyPositioned { lensOrigin = it.positionInRoot() - hostOrigin() }
                .drawWithContent {
                    frameTick // redraw with every step of the water
                    val t = lift.coerceIn(0f, 1f)
                    shader.setInputShader("field", fieldShader)
                    shader.setFloatUniform("size", size.width, size.height)
                    shader.setFloatUniform("fieldOrigin", lensLeft, lensTop)
                    shader.setFloatUniform("magnify", style.magnify * lerp(0.3f, 1f, t))
                    shader.setFloatUniform("bend", style.bend * lerp(0.4f, 1f, t))
                    shader.setFloatUniform("fringe", style.fringe * 0.15f * lerp(0.5f, 1f, t))
                    shader.setFloatUniform("shine", lerp(0.10f, 0.25f, t))
                    shader.setFloatUniform("veil", lerp(0.05f, 0f, t))
                    shader.setFloatUniform("ripple", style.wave * 1000f * t)
                    val radius = lerp(0.1f, 1f, t).dp.toPx()
                    lensLayer.renderEffect = RenderEffect.createChainEffect(
                        RenderEffect.createRuntimeShaderEffect(shader, "content"),
                        RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
                    ).asComposeRenderEffect()
                    val lens = lensOrigin
                    val bar = barOrigin
                    lensLayer.record {
                        clipPath(pill(size.width, size.height)) {
                            translate(-lens.x, -lens.y) {
                                drawLayer(backdrop)
                                translate(bar.x, bar.y) { drawLayer(barLayer) }
                            }
                        }
                    }
                    drawLayer(lensLayer)
                    if (style.outline) {
                        drawRoundRect(
                            Color.White.copy(alpha = lerp(0.30f, 0.45f, t)),
                            cornerRadius = CornerRadius(size.height / 2),
                            style = Stroke(lerp(1.25f, 1.5f, t).dp.toPx()),
                        )
                    }
                },
        )
    }
}
