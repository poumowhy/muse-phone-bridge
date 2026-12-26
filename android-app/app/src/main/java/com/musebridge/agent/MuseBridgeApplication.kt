package com.musebridge.agent

import android.app.Application
import com.musebridge.agent.service.MuseBridgeAppContainer

/**
 * Application entry point initializing the process-wide [MuseBridgeAppContainer] so
 * UI components and background services share identical safety, audit, and link state.
 */
class MuseBridgeApplication : Application() {

    lateinit var container: MuseBridgeAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = MuseBridgeAppContainer.getInstance(this)
    }
}
