package com.musebridge.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.musebridge.agent.service.MuseBridgeAppContainer
import com.musebridge.agent.ui.MuseBridgeApp
import com.musebridge.agent.ui.MuseBridgeTheme

/**
 * Single-activity host for the MuseBridge Jetpack Compose control console.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = MuseBridgeAppContainer.getInstance(applicationContext)
        setContent {
            MuseBridgeTheme {
                MuseBridgeApp(container = container)
            }
        }
    }
}
