package com.phoneuse.mgaode.app

import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.phoneuse.mgaode.data.SeedLoader
import com.phoneuse.mgaode.ui.theme.GaodeTheme
import com.phoneuse.mgaode.ui.navigation.GaodeNavGraph

class MainActivity : ComponentActivity() {
    private var geoLaunchRequest by mutableStateOf<GeoLaunchRequest?>(null)
    private var nextGeoToken = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        acceptGeoIntent(intent)
        // DMW C1 adaptation (see ADAPTATION.md): persist the seed.json baseline
        // into sqlite at cold start (the home screen itself reads no seed data).
        Thread { SeedLoader.load(applicationContext) }.start()
        setContent {
            GaodeTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    GaodeNavGraph(
                        geoLaunchRequest = geoLaunchRequest,
                        onGeoLaunchConsumed = { token ->
                            if (geoLaunchRequest?.token == token) geoLaunchRequest = null
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptGeoIntent(intent)
    }

    private fun acceptGeoIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val target = GeoIntentParser.parse(intent.dataString) ?: return
        geoLaunchRequest = GeoLaunchRequest(token = ++nextGeoToken, target = target)
    }
}
