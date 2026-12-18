package com.phoneuse.mdidi.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import com.phoneuse.mdidi.ui.navigation.AppNavGraph
import com.phoneuse.mdidi.ui.theme.AppTheme

class MainActivity : ComponentActivity() {
    private val launchTarget = mutableStateOf(RideLaunchTarget.Home)
    private val launchGeneration = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchTarget.value = parseRideLaunchTarget(intent?.dataString)
        setContent {
            AppTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    // Recreate the small NavHost when a singleTop deep link arrives.
                    key(launchTarget.value, launchGeneration.value) {
                        AppNavGraph(launchTarget.value)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchTarget.value = parseRideLaunchTarget(intent.dataString)
        launchGeneration.value++
    }
}
