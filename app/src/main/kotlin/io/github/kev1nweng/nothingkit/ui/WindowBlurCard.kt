package io.github.kev1nweng.nothingkit.ui

import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.kev1nweng.nothingkit.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.function.Consumer

// The property part of ksu-window-blur/: preserve WebUI options from an installed module.
private val INSTALL_MODULE = """
    d=/data/adb/modules/nothingkit_window_blur
    if [ ! -f ${'$'}d/module.prop ]; then
      mkdir -p ${'$'}d &&
      printf '%s\n' id=nothingkit_window_blur 'name=NothingKit WindowBlur' version=2.0 versionCode=2 author=NothingKitty 'description=Turns on system window blur (frosted glass)' > ${'$'}d/module.prop &&
      printf '%s\n' ro.surface_flinger.supports_background_blur=1 ro.sf.blurs_are_expensive=1 persist.sys.sf.disable_blurs=0 persist.sysui.disableBlur=false > ${'$'}d/system.prop
    fi &&
    rm -f ${'$'}d/disable ${'$'}d/remove
""".trimIndent()

/**
 * Shown while the system has window blur off, which leaves every frosted surface flat and
 * see-through. Phone (3a) ships it off in firmware; the button installs a root module that turns
 * it on from the next boot.
 */
@Composable
fun WindowBlurCard() {
    val context = LocalContext.current
    val windows = remember { context.getSystemService(WindowManager::class.java)!! }
    var enabled by remember { mutableStateOf(windows.isCrossWindowBlurEnabled) }
    DisposableEffect(windows) {
        val listener = Consumer<Boolean> { enabled = it }
        windows.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
        onDispose { windows.removeCrossWindowBlurEnabledListener(listener) }
    }
    if (enabled) return

    // Supported but off is temporary (battery saver, heat, developer option): nothing to install.
    val supported by produceState<Boolean?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                ProcessBuilder("getprop", "ro.surface_flinger.supports_background_blur").start()
                    .inputStream.bufferedReader().use { it.readText().trim() }
            }.getOrNull() == "1"
        }
    }
    var result by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.window_blur_off_title), style = MaterialTheme.typography.titleMedium)
            val summary = if (supported == true) R.string.window_blur_paused_summary else R.string.window_blur_off_summary
            Text(stringResource(result ?: summary), style = MaterialTheme.typography.bodyMedium)
            if (supported == false && result != R.string.window_blur_installed) {
                Button(onClick = {
                    scope.launch {
                        result = if (RootShell.run(INSTALL_MODULE)) R.string.window_blur_installed else R.string.window_blur_failed
                    }
                }) { Text(stringResource(R.string.window_blur_enable)) }
            }
        }
    }
}
