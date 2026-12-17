package com.wifiradar.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wifiradar.app.ui.BentoScreen
import com.wifiradar.app.ui.WifiRadarTheme
import com.wifiradar.app.usb.UsbLink

class MainActivity : ComponentActivity() {

    private lateinit var link: UsbLink

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        link = UsbLink(applicationContext)
        setContent {
            WifiRadarTheme {
                val state by link.state.collectAsStateWithLifecycle()
                val status by link.status.collectAsStateWithLifecycle()
                val events by link.events.collectAsStateWithLifecycle()
                val ratioHistory by link.ratioHistory.collectAsStateWithLifecycle()
                val demo by link.demo.collectAsStateWithLifecycle()

                BentoScreen(
                    state = state,
                    status = status,
                    events = events,
                    ratioHistory = ratioHistory,
                    demo = demo,
                    onConnect = { link.connect() },
                    onRescan = { link.send("rescan") },
                    onRecal = { link.send("recal") },
                    onDemoChange = { link.setDemo(it) },
                    onTtest = { link.send("ttest") },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        link.start()
    }

    override fun onStop() {
        link.stop()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // USB_DEVICE_ATTACHED arrives here while the activity is already running.
        link.connect()
    }
}
