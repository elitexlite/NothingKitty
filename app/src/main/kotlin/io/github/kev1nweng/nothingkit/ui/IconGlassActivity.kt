package io.github.kev1nweng.nothingkit.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kev1nweng.nothingkit.ui.theme.NothingKitTheme

/** The icon glass settings, as their own activity like a category's page. */
class IconGlassActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NothingKitTheme {
                val service by FrameworkState.service.collectAsStateWithLifecycle()
                IconGlassScreen(service) { finish() }
            }
        }
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, IconGlassActivity::class.java)
    }
}
