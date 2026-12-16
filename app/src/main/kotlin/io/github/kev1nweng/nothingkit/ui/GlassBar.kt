package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import io.github.kev1nweng.nothingkit.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** The floating bar's looks and saved position. */
data class BarStyle(
    /** Frost blur radius, dp. */
    val blur: Float = 16f,
    /** How much of the surface color covers the frost. */
    val tint: Float = 0.45f,
    /** Lens: magnification in the middle, extra bending at the rim, color fringe. */
    val magnify: Float = 0.12f,
    val bend: Float = 0.35f,
    val fringe: Float = 0.5f,
    val size: Float = 1f,
    /** Place, as fractions of the free space. */
    val x: Float = 0.5f,
    val y: Float = 1f,
    /** The thin line around the bar and lens. */
    val outline: Boolean = true,
) {
    fun save(prefs: SharedPreferences) {
        prefs.edit()
            .putFloat("bar_blur", blur).putFloat("bar_tint", tint)
            .putFloat("bar_magnify", magnify).putFloat("bar_bend", bend).putFloat("bar_fringe", fringe)
            .putFloat("bar_size", size).putFloat("bar_x", x).putFloat("bar_y", y)
            .putBoolean("bar_outline", outline)
            .apply()
    }

    companion object {
        fun load(prefs: SharedPreferences): BarStyle {
            val d = BarStyle()
            return BarStyle(
                prefs.getFloat("bar_blur", d.blur), prefs.getFloat("bar_tint", d.tint),
                prefs.getFloat("bar_magnify", d.magnify), prefs.getFloat("bar_bend", d.bend),
                prefs.getFloat("bar_fringe", d.fringe), prefs.getFloat("bar_size", d.size),
                prefs.getFloat("bar_x", d.x), prefs.getFloat("bar_y", d.y),
                prefs.getBoolean("bar_outline", d.outline),
            )
        }
    }
}

/**
 * A pill-shaped lens (AGSL): magnifies its middle and bends what is near its rim, splitting the
 * colors a little there. All uniforms at 0 leaves the input as it is.
 */
private const val LENS = """
uniform shader content;
uniform float2 size;
uniform float magnify;
uniform float bend;
uniform float fringe;
uniform float shine;

half4 main(float2 xy) {
    float2 center = size * 0.5;
    float2 p = xy - center;
    float r = center.y;
    float2 q = float2(max(abs(p.x) - (center.x - r), 0.0), p.y);
    float depth = clamp((r - length(q)) / r, 0.0, 1.0);
    float rim = (1.0 - depth) * (1.0 - depth);
    float k = magnify + bend * rim;
    float split = fringe * rim;
    half4 color = content.eval(center + p * (1.0 - k));
    color.r = content.eval(center + p * (1.0 - k * (1.0 + split))).r;
    color.b = content.eval(center + p * (1.0 - k * (1.0 - split))).b;
    color.rgb += half3(shine * rim * rim);
    return color;
}
"""

/**
 * [content] with the floating bar over it. The bar draws the content a second time, from a
 * recorded layer: blurred (frosted glass) at rest, bent through [LENS] while it is dragged or
 * briefly after a menu changes.
 */
@Composable
fun GlassHost(
    style: BarStyle,
    tab: Int,
    onTab: (Int) -> Unit,
    content: @Composable () -> Unit,
) {
    val backdrop = rememberGraphicsLayer()
    var hostOrigin by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { hostOrigin = it.positionInRoot() }) {
        Box(
            Modifier.fillMaxSize().drawWithContent {
                backdrop.record { this@drawWithContent.drawContent() }
                drawLayer(backdrop)
            },
        ) { content() }

        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            val density = LocalDensity.current
            var dragging by remember { mutableStateOf(false) }
            var switching by remember { mutableStateOf(false) }
            var previousTab by remember { mutableIntStateOf(tab) }
            LaunchedEffect(tab) {
                if (previousTab != tab) {
                    previousTab = tab
                    switching = true
                    delay(400)
                    switching = false
                }
            }
            val lens by animateFloatAsState(
                if (dragging || switching) 1f else 0f,
                spring(dampingRatio = 0.6f, stiffness = 400f),
                label = "lens",
            )
            // The bar grows a little as it lifts into a lens, around its own center.
            val restWidth = 144.dp * style.size
            val restHeight = 64.dp * style.size
            val width = restWidth + 24.dp * lens
            val height = restHeight + 16.dp * lens
            val freeX = (constraints.maxWidth - with(density) { restWidth.toPx() }).coerceAtLeast(1f)
            val freeY = (constraints.maxHeight - with(density) { restHeight.toPx() }).coerceAtLeast(1f)
            var origin by remember { mutableStateOf(Offset.Zero) }
            val currentTab by rememberUpdatedState(tab)
            val selectTab by rememberUpdatedState(onTab)

            val layer = rememberGraphicsLayer()
            val shader = remember { RuntimeShader(LENS) }
            val surface = MaterialTheme.colorScheme.surfaceContainerHigh

            Row(
                Modifier
                    .offset {
                        IntOffset(
                            (style.x * freeX - (width - restWidth).toPx() / 2).roundToInt(),
                            (style.y * freeY - (height - restHeight).toPx() / 2).roundToInt(),
                        )
                    }
                    .size(width, height)
                    .shadow(12.dp, CircleShape)
                    .clip(CircleShape)
                    .onGloballyPositioned { origin = it.positionInRoot() - hostOrigin }
                    .drawWithContent {
                        val t = lens.coerceIn(0f, 1f)
                        shader.setFloatUniform("size", size.width, size.height)
                        shader.setFloatUniform("magnify", style.magnify * t)
                        shader.setFloatUniform("bend", style.bend * t)
                        shader.setFloatUniform("fringe", style.fringe * 0.15f * t)
                        shader.setFloatUniform("shine", 0.25f * t)
                        // Android rejects a radius of 0.
                        val radius = lerp(style.blur, 1f, t).dp.toPx().coerceAtLeast(0.1f)
                        layer.renderEffect = RenderEffect.createChainEffect(
                            RenderEffect.createRuntimeShaderEffect(shader, "content"),
                            RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
                        ).asComposeRenderEffect()
                        val at = origin
                        layer.record { translate(-at.x, -at.y) { drawLayer(backdrop) } }
                        drawLayer(layer)
                        drawRect(surface.copy(alpha = lerp(style.tint, 0.06f, t)))
                        drawContent()
                    }
                    .then(
                        if (style.outline) {
                            Modifier.border(1.dp, Color.White.copy(alpha = 0.18f + 0.3f * lens.coerceIn(0f, 1f)), CircleShape)
                        } else {
                            Modifier
                        },
                    )
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { dragging = true },
                            onDragCancel = { dragging = false },
                            onDragEnd = { dragging = false },
                        ) { change, _ ->
                            change.consume()
                            val selected = (change.position.x / size.width * 2f).toInt().coerceIn(0, 1)
                            if (selected != currentTab) selectTab(selected)
                        }
                    }
                    .padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(
                    R.drawable.ic_home to R.string.nav_home,
                    R.drawable.ic_settings to R.string.app_settings_title,
                ).forEachIndexed { index, (icon, label) ->
                    val selected = tab == index
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(
                                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else Color.Transparent,
                            )
                            .selectable(selected, role = Role.Tab) { onTab(index) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(icon),
                            contentDescription = stringResource(label),
                            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}
