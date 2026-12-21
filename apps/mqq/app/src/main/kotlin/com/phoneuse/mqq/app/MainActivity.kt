package com.phoneuse.mqq.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.phoneuse.mqq.ui.theme.AppTheme
import com.phoneuse.mqq.ui.navigation.QQNavGraph

class MainActivity : ComponentActivity() {
    private val notificationIntent = androidx.compose.runtime.mutableStateOf<android.content.Intent?>(null)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notificationIntent.value = intent
        setContent {
            AppTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    QQNavGraph(notificationIntent.value)
                }
            }
        }
    }
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        notificationIntent.value = intent
    }
}
