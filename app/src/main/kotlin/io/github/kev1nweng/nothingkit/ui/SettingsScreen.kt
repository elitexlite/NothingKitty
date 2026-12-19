package io.github.kev1nweng.nothingkit.ui

import android.content.SharedPreferences
import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import io.github.kev1nweng.nothingkit.shared.RefreshIdle
import kotlin.math.roundToInt
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kev1nweng.nothingkit.BuildConfig
import io.github.kev1nweng.nothingkit.R
import io.github.kev1nweng.nothingkit.shared.Category
import io.github.kev1nweng.nothingkit.shared.Feature
import io.github.kev1nweng.nothingkit.shared.Features
import io.github.kev1nweng.nothingkit.shared.GlassOptions
import io.github.kev1nweng.nothingkit.shared.IconGlass
import io.github.kev1nweng.nothingkit.shared.ModulePrefs
import io.github.kev1nweng.nothingkit.shared.Packages
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.launch

/**
 * Two-level settings, Android-Settings style, one activity per level so page transitions and
 * predictive back are the platform's own:
 * - home ([MainActivity]): framework status + one row per category (tap to open, trailing
 *   switch = master switch);
 * - category page ([CategoryActivity]): main switch on top, then that category's features.
 */
private val sections: Map<Category, List<Feature>> =
    Features.all.groupBy { it.category }.toSortedMap(compareBy { it.ordinal })

@Composable
fun HomeScreen(
    service: XposedService?,
    analysis: Pair<Int, Int>?,
    onAnalyze: () -> Unit,
    onOpen: (Category) -> Unit,
) {
    val store = rememberStore(service)
    HomePage(service, store, sections.keys.toList(), sections, analysis, onAnalyze, onOpen)
}

/** The gear tab: the floating bar's looks, the glass outline, and the way to the icon settings. */
@Composable
fun AppSettingsScreen(service: XposedService?, style: BarStyle, onStyle: (BarStyle) -> Unit) {
    val store = rememberStore(service)
    SettingsScaffold(title = stringResource(R.string.app_settings_title), onBack = null) {
        item {
            Text(
                stringResource(R.string.bar_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        segmented(barSettings) { setting, shape -> BarSlider(setting, style, onStyle, shape) }
        item { Box(Modifier.height(2.dp)) }
        item {
            SwitchRow(stringResource(R.string.bar_outline), style.outline, true, RoundedCornerShape(24.dp)) { onStyle(style.copy(outline = it)) }
        }
        item { SectionLabel(R.string.glass_section) }
        item {
            // The thin line around every glass surface, the bar's own included: one place to turn it off.
            FeatureRow(Features.GLASS_RIM, store, enabled = store.isOn(Category.WALLPAPER), shape = RoundedCornerShape(24.dp))
        }
        item { Box(Modifier.height(8.dp)) }
        item { IconGlassLink() }
        item { Box(Modifier.height(8.dp)) }
        item { LinkRow(R.string.nothing_features_title, R.string.nothing_features_summary, NothingFeaturesActivity::intent) }
        item {
            TextButton(onClick = { onStyle(BarStyle()) }, modifier = Modifier.padding(top = 8.dp)) {
                Text(stringResource(R.string.bar_reset))
            }
        }
    }
}

@Composable
private fun SectionLabel(@StringRes title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp),
    )
}

/** Switch Nothing's own feature bits (Nothing Tweaks' unlocks) with root. Takes effect after a reboot. */
@Composable
fun NothingFeaturesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<NothingFeatures.Result?>(null) }
    var busy by remember { mutableStateOf(false) }
    var changed by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { result = NothingFeatures.read(context) }
    SettingsScaffold(title = stringResource(R.string.nothing_features_title), onBack = onBack) {
        item {
            Text(
                stringResource(R.string.nothing_features_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        when (val r = result) {
            null -> item { Text(stringResource(R.string.nothing_features_loading), modifier = Modifier.padding(16.dp)) }
            NothingFeatures.Result.NoRoot -> item { Text(stringResource(R.string.nothing_features_no_root), modifier = Modifier.padding(16.dp)) }
            NothingFeatures.Result.NotNothing -> item { Text(stringResource(R.string.nothing_features_not_nothing), modifier = Modifier.padding(16.dp)) }
            is NothingFeatures.Result.Failed -> item { Text(r.message, modifier = Modifier.padding(16.dp)) }
            is NothingFeatures.Result.Ok -> {
                segmented(NothingFeatures.ALL) { feature, shape ->
                    SwitchRow(
                        stringResource(feature.title),
                        r.state.on(feature),
                        enabled = r.state.known(feature) && !busy,
                        shape = shape,
                        summary = stringResource(feature.summary),
                    ) { want ->
                        scope.launch {
                            busy = true
                            val ok = NothingFeatures.set(r.state, feature, want)
                            failed = !ok
                            changed = changed || ok
                            result = NothingFeatures.read(context)
                            busy = false
                        }
                    }
                }
                if (failed) item { Text(stringResource(R.string.nothing_features_failed), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
                item {
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (changed) TextButton(onClick = { scope.launch { NothingFeatures.reboot() } }) { Text(stringResource(R.string.nothing_features_reboot)) }
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    changed = NothingFeatures.revert(r.state) || changed
                                    result = NothingFeatures.read(context)
                                    busy = false
                                }
                            },
                        ) { Text(stringResource(R.string.nothing_features_revert)) }
                    }
                }
            }
        }
    }
}

/** A plain switch row, for options that are not features. */
@Composable
private fun SwitchRow(
    title: String,
    on: Boolean,
    enabled: Boolean,
    shape: RoundedCornerShape,
    summary: String? = null,
    onChange: (Boolean) -> Unit,
) {
    Surface(checked = on, onCheckedChange = onChange, enabled = enabled, shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = summary?.let { text -> { Text(text) } },
            trailingContent = { Switch(checked = on, enabled = enabled, onCheckedChange = null) },
            colors = ListItemDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                headlineColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            ),
        )
    }
}

/** A row that opens another screen of its own. */
@Composable
private fun LinkRow(@StringRes title: Int, @StringRes summary: Int, intent: (Context) -> Intent) {
    val context = LocalContext.current
    Surface(
        onClick = { context.startActivity(intent(context)) },
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        ListItem(
            headlineContent = { Text(stringResource(title)) },
            supportingContent = { Text(stringResource(summary)) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        )
    }
}

/** The way into [IconGlassScreen]. */
@Composable
private fun IconGlassLink() = LinkRow(R.string.icon_glass_title, R.string.icon_glass_summary, IconGlassActivity::intent)

// ---- Icon glass: the home screen and the app drawer each have their own ----

private sealed interface IconRow
private class IconSwitch(val key: String, @param:StringRes val label: Int) : IconRow
private class IconStyle(val key: String) : IconRow
private class IconSlider(
    val key: String,
    @param:StringRes val label: Int,
    val range: IntRange,
    val default: Int,
    val unit: String = "%",
) : IconRow

private val rippleRows = listOf(
    IconSlider(GlassOptions.RIPPLE_STRENGTH, R.string.ripple_strength, GlassOptions.RIPPLE_STRENGTH_RANGE, GlassOptions.DEFAULT_RIPPLE_STRENGTH),
    IconSlider(GlassOptions.RIPPLE_DURATION, R.string.ripple_duration, GlassOptions.RIPPLE_DURATION_RANGE, GlassOptions.DEFAULT_RIPPLE_DURATION, " ms"),
)

private val shadeRows = listOf(
    IconSlider(GlassOptions.SHADE_BLUR, R.string.shade_blur_strength, GlassOptions.SHADE_BLUR_RANGE, GlassOptions.DEFAULT_SHADE_BLUR),
    IconSlider(GlassOptions.SHADE_OPACITY, R.string.shade_opacity, GlassOptions.SHADE_OPACITY_RANGE, GlassOptions.DEFAULT_SHADE_OPACITY),
)

private val homeRows = listOf(
    IconSwitch(IconGlass.HOME_FROSTED, R.string.icon_glass_frosted),
    IconSwitch(IconGlass.HOME_FOLDERS, R.string.icon_glass_folders),
    IconSwitch(IconGlass.HOME_DRAG, R.string.icon_glass_drag),
    IconStyle(IconGlass.HOME_STYLE),
    IconSlider(IconGlass.HOME_SCALE, R.string.icon_glass_scale, IconGlass.SCALE_RANGE, IconGlass.DEFAULT_SCALE),
    IconSlider(IconGlass.HOME_CONTRAST, R.string.icon_glass_contrast, IconGlass.CONTRAST_RANGE, IconGlass.DEFAULT_CONTRAST),
)

private val drawerRows = listOf(
    IconSwitch(IconGlass.DRAWER_FROSTED, R.string.icon_glass_frosted),
    IconStyle(IconGlass.DRAWER_STYLE),
    IconSlider(IconGlass.DRAWER_SCALE, R.string.icon_glass_scale, IconGlass.SCALE_RANGE, IconGlass.DEFAULT_SCALE),
    IconSlider(IconGlass.DRAWER_CONTRAST, R.string.icon_glass_contrast, IconGlass.CONTRAST_RANGE, IconGlass.DEFAULT_CONTRAST),
)

/** Frosted glass icons, set separately for the home screen (with folders and dragging) and the app drawer. */
@Composable
fun IconGlassScreen(service: XposedService?, onBack: () -> Unit) {
    val store = rememberStore(service)
    val launcherOn = store.isOn(Category.LAUNCHER)
    val on = launcherOn && store.editable
    SettingsScaffold(title = stringResource(R.string.icon_glass_title), onBack = onBack) {
        item { FeatureRow(Features.ICON_BLUR, store, enabled = launcherOn, shape = RoundedCornerShape(24.dp)) }
        item { SectionLabel(R.string.icon_glass_home) }
        segmented(homeRows) { row, shape -> IconRowView(row, store, on && store.isOn(Features.ICON_BLUR), shape) }
        item { SectionLabel(R.string.icon_glass_drawer) }
        segmented(drawerRows) { row, shape -> IconRowView(row, store, on && store.isOn(Features.ICON_BLUR), shape) }
        item { Box(Modifier.height(16.dp)) }
        item { FeatureRow(Features.DRAWER_GLASS_EXTRAS, store, enabled = launcherOn, shape = RoundedCornerShape(24.dp)) }
        item { NamesField(store, IconGlass.DRAWER_NAMES, on && store.isOn(Features.DRAWER_GLASS_EXTRAS)) }
        item {
            Text(
                stringResource(R.string.category_restart_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun IconRowView(row: IconRow, store: SettingsStore, enabled: Boolean, shape: RoundedCornerShape) {
    when (row) {
        is IconSwitch -> {
            var on by remember { mutableStateOf(store.getBool(row.key, true)) }
            SwitchRow(stringResource(row.label), on, enabled, shape) { on = it; store.putBool(row.key, it) }
        }
        is IconStyle -> {
            var style by remember { mutableStateOf(store.getString(row.key, IconGlass.MONOCHROME)) }
            Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Text(stringResource(R.string.icon_glass_style), style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            IconGlass.MONOCHROME to R.string.icon_glass_style_monochrome,
                            IconGlass.COLOR_GLASS to R.string.icon_glass_style_color,
                            IconGlass.SYSTEM to R.string.icon_glass_style_system,
                        ).forEach { (value, label) ->
                            val selected = style == value
                            Surface(
                                onClick = { style = value; store.putString(row.key, value) },
                                enabled = enabled,
                                shape = CircleShape,
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    stringResource(label),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        is IconSlider -> {
            var value by remember { mutableFloatStateOf(store.getInt(row.key, row.default).coerceIn(row.range).toFloat()) }
            Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(row.label), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Text("${value.roundToInt()}${row.unit}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = value,
                        onValueChange = { value = it },
                        // The icons are regenerated on each change: commit when the finger lifts.
                        onValueChangeFinished = { store.putInt(row.key, value.roundToInt()) },
                        valueRange = row.range.first.toFloat()..row.range.last.toFloat(),
                        enabled = enabled,
                    )
                }
            }
        }
    }
}

/** Extra view names for a glass feature that finds its views by name: anything the defaults miss. */
@Composable
private fun NamesField(store: SettingsStore, key: String, enabled: Boolean) {
    var names by remember { mutableStateOf(store.getString(key, "")) }
    OutlinedTextField(
        value = names,
        onValueChange = { names = it; store.putString(key, it) },
        enabled = enabled,
        singleLine = true,
        label = { Text(stringResource(R.string.icon_glass_names)) },
        supportingText = { Text(stringResource(R.string.icon_glass_names_hint)) },
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
}

private class BarSetting(
    @param:StringRes val label: Int,
    val range: ClosedFloatingPointRange<Float>,
    val get: (BarStyle) -> Float,
    val set: (BarStyle, Float) -> BarStyle,
    val format: (Float) -> String = { "${(it * 100).roundToInt()}%" },
)

private val barSettings = listOf(
    BarSetting(R.string.bar_blur, 0f..40f, { it.blur }, { s, v -> s.copy(blur = v) }) { "${it.roundToInt()} dp" },
    BarSetting(R.string.bar_tint, 0f..1f, { it.tint }, { s, v -> s.copy(tint = v) }),
    BarSetting(R.string.bar_magnify, 0f..0.3f, { it.magnify }, { s, v -> s.copy(magnify = v) }),
    BarSetting(R.string.bar_bend, 0f..0.6f, { it.bend }, { s, v -> s.copy(bend = v) }),
    BarSetting(R.string.bar_fringe, 0f..1f, { it.fringe }, { s, v -> s.copy(fringe = v) }),
    BarSetting(R.string.bar_wave, 0f..1f, { it.wave }, { s, v -> s.copy(wave = v) }),
    BarSetting(R.string.bar_size, 0.8f..1.4f, { it.size }, { s, v -> s.copy(size = v) }),
)

@Composable
private fun BarSlider(setting: BarSetting, style: BarStyle, onStyle: (BarStyle) -> Unit, shape: RoundedCornerShape) {
    val value = setting.get(style)
    Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(setting.label), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(setting.format(value), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            Slider(value = value, onValueChange = { onStyle(setting.set(style, it)) }, valueRange = setting.range)
        }
    }
}

@Composable
fun CategoryScreen(service: XposedService?, category: Category, onBack: () -> Unit) {
    val store = rememberStore(service)
    CategoryPage(service, category, sections[category].orEmpty(), store, onBack)
}

@Composable
private fun rememberStore(service: XposedService?): SettingsStore {
    val prefs = remember(service) { service?.getRemotePreferences(ModulePrefs.GROUP) }
    return remember(prefs) { SettingsStore.of(prefs) }
}

/** Switch values backed by remote preferences, observable from both pages. */
private class SettingsStore private constructor(private val prefs: SharedPreferences?) {
    companion object {
        private var shared: SettingsStore? = null

        /** One store per preferences object, shared by both activities so counts stay current. */
        fun of(prefs: SharedPreferences?): SettingsStore =
            shared?.takeIf { it.prefs === prefs } ?: SettingsStore(prefs).also { if (prefs != null) shared = it }
    }

    private val values = mutableStateMapOf<String, Boolean>().apply {
        Category.entries.forEach { put(it.masterKey, prefs?.getBoolean(it.masterKey, it.masterDefault) ?: it.masterDefault) }
        Features.all.forEach { put(it.key, prefs?.getBoolean(it.key, it.defaultEnabled) ?: it.defaultEnabled) }
    }

    val editable: Boolean get() = prefs != null

    fun isOn(category: Category) = values[category.masterKey] == true
    fun isOn(feature: Feature) = values[feature.key] == true

    fun set(category: Category, on: Boolean) = write(category.masterKey, on)
    fun set(feature: Feature, on: Boolean) = write(feature.key, on)

    fun getInt(key: String, default: Int): Int = prefs?.getInt(key, default) ?: default
    fun putInt(key: String, value: Int) {
        prefs?.edit()?.putInt(key, value)?.apply()
    }

    fun getBool(key: String, default: Boolean): Boolean = prefs?.getBoolean(key, default) ?: default
    fun putBool(key: String, value: Boolean) {
        prefs?.edit()?.putBoolean(key, value)?.apply()
    }

    fun getString(key: String, default: String): String = prefs?.getString(key, default) ?: default
    fun putString(key: String, value: String) {
        prefs?.edit()?.putString(key, value)?.apply()
    }

    private fun write(key: String, on: Boolean) {
        values[key] = on
        prefs?.edit()?.putBoolean(key, on)?.apply()
    }
}

@DrawableRes
private fun Category.icon(): Int = when (this) {
    Category.LOCKSCREEN -> R.drawable.ic_category_lockscreen
    Category.BOUNCER -> R.drawable.ic_category_bouncer
    Category.NAVIGATION -> R.drawable.ic_category_navigation
    Category.SHADE -> R.drawable.ic_category_shade
    Category.LAUNCHER -> R.drawable.ic_category_launcher
    Category.WALLPAPER -> R.drawable.ic_category_wallpaper
    Category.DISPLAY -> R.drawable.ic_category_display
    Category.SOUND -> R.drawable.ic_category_sound
    Category.FONT -> R.drawable.ic_category_font
    Category.DEBUG -> R.drawable.ic_category_debug
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomePage(
    service: XposedService?,
    store: SettingsStore,
    categories: List<Category>,
    sections: Map<Category, List<Feature>>,
    analysis: Pair<Int, Int>?,
    onAnalyze: () -> Unit,
    onOpen: (Category) -> Unit,
) {
    SettingsScaffold(title = "NothingKit", onBack = null) {
        item { StatusCard(service) }
        item { WindowBlurCard() }
        item { Box(Modifier.height(8.dp)) }
        if (analysis != null) {
            item { AnalysisRow(analysis, onAnalyze) }
            item { Box(Modifier.height(8.dp)) }
        }
        item { LauncherHealthRow() }
        item { Box(Modifier.height(8.dp)) }
        segmented(categories) { category, shape ->
            CategoryRow(category, sections[category].orEmpty(), store, shape) { onOpen(category) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryPage(service: XposedService?, category: Category, features: List<Feature>, store: SettingsStore, onBack: () -> Unit) {
    val masterOn = store.isOn(category)
    SettingsScaffold(title = stringResource(category.title), onBack = onBack) {
        item {
            MainSwitch(stringResource(R.string.category_main_switch, stringResource(category.title)), masterOn, store.editable) { store.set(category, it) }
        }
        item { Box(Modifier.height(8.dp)) }
        segmented(features) { feature, shape ->
            FeatureRow(feature, store, enabled = masterOn, shape = shape)
        }
        if (category == Category.LAUNCHER) {
            item { Box(Modifier.height(8.dp)) }
            item { IconGlassLink() }
        }
        if (category == Category.SHADE) {
            item { Box(Modifier.height(8.dp)) }
            segmented(shadeRows) { row, shape ->
                IconRowView(row, store, masterOn && store.editable && store.isOn(Features.SHADE_BLUR), shape)
            }
        }
        if (category == Category.LOCKSCREEN) {
            item { Box(Modifier.height(8.dp)) }
            segmented(rippleRows) { row, shape ->
                IconRowView(row, store, masterOn && store.editable && store.isOn(Features.WATER_RIPPLE), shape)
            }
            item { NamesField(store, IconGlass.CLOCK_NAMES, masterOn && store.editable && store.isOn(Features.LOCKSCREEN_CLOCK_GLASS)) }
        }
        if (category == Category.WALLPAPER) {
            item { Box(Modifier.height(8.dp)) }
            item { DualWallpaperPicker(service, enabled = masterOn && store.isOn(Features.DUAL_WALLPAPER)) }
        }
        if (category == Category.DISPLAY) {
            item { Box(Modifier.height(8.dp)) }
            item { RefreshIdleSlider(store, enabled = masterOn && store.editable && store.isOn(Features.REFRESH_IDLE_TIMEOUT)) }
        }
        item {
            Text(
                stringResource(if (masterOn) R.string.category_restart_hint else R.string.category_off_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScaffold(title: String, onBack: (() -> Unit)?, content: LazyListScope.() -> Unit) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Top-level pages (no back arrow) have the floating bar over their bottom.
    val barSpace = if (onBack == null) 96.dp else 0.dp
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                        }
                    }
                },
                actions = {
                    TextButton(onClick = {
                        scope.launch {
                            val ok = RootShell.restart(Packages.APPS)
                            snackbar.showSnackbar(context.getString(if (ok) R.string.restart_scope_done else R.string.restart_scope_failed))
                        }
                    }) { Text(stringResource(R.string.restart_scope)) }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar, Modifier.padding(bottom = barSpace)) },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + 24.dp + barSpace,
            ),
            content = content,
        )
    }
}

/** A Material 3 segmented list: rounded outer corners, small inner corners, 2dp gaps. */
private fun <T> LazyListScope.segmented(items: List<T>, row: @Composable (T, RoundedCornerShape) -> Unit) {
    itemsIndexed(items) { index, item ->
        val outer = 24.dp
        val inner = 4.dp
        val shape = RoundedCornerShape(
            topStart = if (index == 0) outer else inner,
            topEnd = if (index == 0) outer else inner,
            bottomStart = if (index == items.lastIndex) outer else inner,
            bottomEnd = if (index == items.lastIndex) outer else inner,
        )
        Box(Modifier.padding(bottom = if (index == items.lastIndex) 0.dp else 2.dp)) { row(item, shape) }
    }
}

/**
 * Framework status: a header (state icon, title, module version) and, when active, tiles for the
 * framework, its API level and the module version.
 */
@Composable
private fun StatusCard(service: XposedService?) {
    val active = service != null
    val scheme = MaterialTheme.colorScheme
    val container = if (active) scheme.primaryContainer else scheme.errorContainer
    val content = if (active) scheme.onPrimaryContainer else scheme.onErrorContainer
    // The card's own colors inverted: always contrasted, even with monochrome dynamic palettes
    // where primary is close to primaryContainer.
    val badge = content
    val onBadge = container
    Surface(shape = RoundedCornerShape(28.dp), color = container, contentColor = content, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = badge, contentColor = onBadge, modifier = Modifier.size(48.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painterResource(if (active) R.drawable.ic_check else R.drawable.ic_priority_high),
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
                Column(Modifier.padding(start = 16.dp)) {
                    Text(
                        stringResource(if (active) R.string.status_active else R.string.status_inactive),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        stringResource(if (active) R.string.status_active_summary else R.string.status_inactive_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = content.copy(alpha = 0.8f),
                    )
                }
            }
            if (service != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // frameworkVersion is e.g. "2.2 (3080) 88f8e1fa-JingMatrix-Vector".
                    val version = service.frameworkVersion.substringBefore(' ')
                    StatusTile(stringResource(R.string.status_framework), "${service.frameworkName} $version", content, Modifier.weight(1.4f))
                    StatusTile(stringResource(R.string.status_api), service.apiVersion.toString(), content, Modifier.weight(1f))
                    StatusTile(stringResource(R.string.status_module), BuildConfig.VERSION_NAME, content, Modifier.weight(1f))
                }
            } else {
                Text(stringResource(R.string.status_module_version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun StatusTile(label: String, value: String, content: Color, modifier: Modifier) {
    Surface(shape = RoundedCornerShape(16.dp), color = content.copy(alpha = 0.08f), modifier = modifier) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = content.copy(alpha = 0.7f), maxLines = 1)
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Home row: tap opens the category; the switch behind the divider is its master switch. */
@Composable
private fun CategoryRow(
    category: Category,
    features: List<Feature>,
    store: SettingsStore,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
) {
    val on = store.isOn(category)
    val enabledCount = features.count { store.isOn(it) }
    val summary = when {
        !on -> stringResource(R.string.category_off)
        enabledCount == 0 -> stringResource(R.string.category_none)
        else -> stringResource(R.string.category_count, enabledCount, features.size)
    }
    Surface(onClick = onClick, shape = shape, color = MaterialTheme.colorScheme.surfaceContainer) {
        ListItem(
            leadingContent = {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Icon(
                        painterResource(category.icon()),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(8.dp).size(24.dp),
                    )
                }
            },
            headlineContent = { Text(stringResource(category.title)) },
            supportingContent = { Text(summary) },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    VerticalDivider(Modifier.height(32.dp).padding(end = 16.dp))
                    Switch(checked = on, enabled = store.editable, onCheckedChange = { store.set(category, it) })
                }
            },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        )
    }
}

/** Android-Settings main switch: a filled pill that turns primary when on. */
@Composable
private fun MainSwitch(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Surface(
        checked = checked,
        onCheckedChange = onChange,
        enabled = enabled,
        shape = RoundedCornerShape(28.dp),
        color = if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (checked) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(start = 24.dp, end = 16.dp, top = 20.dp, bottom = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Switch(checked = checked, enabled = enabled, onCheckedChange = null)
        }
    }
}

@Composable
private fun FeatureRow(feature: Feature, store: SettingsStore, enabled: Boolean, shape: RoundedCornerShape) {
    val on = store.isOn(feature)
    val canToggle = enabled && store.editable
    Surface(
        checked = on,
        onCheckedChange = { store.set(feature, it) },
        enabled = canToggle,
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        ListItem(
            headlineContent = { Text(stringResource(feature.title)) },
            supportingContent = { Text(stringResource(feature.summary)) },
            trailingContent = { Switch(checked = on, enabled = canToggle, onCheckedChange = null) },
            colors = ListItemDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                headlineColor = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                supportingColor = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
            ),
        )
    }
}

/** [Features.REFRESH_IDLE_TIMEOUT]'s timeout; system_server picks a change up at once. */
@Composable
private fun RefreshIdleSlider(store: SettingsStore, enabled: Boolean) {
    var ms by remember { mutableFloatStateOf(RefreshIdle.clamp(store.getInt(RefreshIdle.KEY_MS, RefreshIdle.DEFAULT_MS)).toFloat()) }
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.refresh_idle_timeout_label),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                )
                Text(
                    stringResource(R.string.refresh_idle_timeout_value, ms.roundToInt()),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f),
                )
            }
            Slider(
                value = ms,
                onValueChange = { ms = it },
                onValueChangeFinished = { store.putInt(RefreshIdle.KEY_MS, ms.roundToInt()) },
                valueRange = RefreshIdle.MIN_MS.toFloat()..RefreshIdle.MAX_MS.toFloat(),
                steps = (RefreshIdle.MAX_MS - RefreshIdle.MIN_MS) / RefreshIdle.STEP_MS - 1,
                enabled = enabled,
            )
            Text(
                stringResource(R.string.refresh_idle_timeout_hint, RefreshIdle.DEFAULT_MS),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
            )
        }
    }
}
