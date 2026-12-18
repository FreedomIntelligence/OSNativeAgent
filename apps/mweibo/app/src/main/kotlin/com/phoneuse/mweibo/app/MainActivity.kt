package com.phoneuse.mweibo.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.phoneuse.mweibo.ui.theme.WeiboTheme
import com.phoneuse.mweibo.data.WeiboDatabase
import com.phoneuse.mweibo.ui.navigation.AppNavGraph

class MainActivity : ComponentActivity() {
    private val notificationIntent = androidx.compose.runtime.mutableStateOf<android.content.Intent?>(null)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notificationIntent.value = intent
        WeiboDatabase(this).initPresetData()
        setContent {
            WeiboTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppNavGraph(notificationIntent.value)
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
