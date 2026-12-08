package com.opentalk.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import com.opentalk.android.ui.nav.OpenTalkNavHost

/** Launcher activity (Package 8). The P0 stub shows the app name. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OpenTalkTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Text("OpenTalk")
                    OpenTalkNavHost()
                }
            }
        }
    }
}
