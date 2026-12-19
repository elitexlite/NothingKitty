package io.github.kev1nweng.nothingkit.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.kev1nweng.nothingkit.ui.theme.NothingKitTheme

/** Nothing's own feature bits (Nothing Tweaks' unlocks), as their own activity. */
class NothingFeaturesActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { NothingKitTheme { NothingFeaturesScreen { finish() } } }
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, NothingFeaturesActivity::class.java)
    }
}
