package com.phoneuse.mdidi.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.phoneuse.mdidi.data.AppDatabase
import org.json.JSONObject

// ─── Data classes (parsed from JSON in remember, NOT in Composable tree) ─────

private data class SettingsItemData(
    val label: String,
    val value: String = "",
    val type: String,       // info, toggle, action, select, link, text_page
    val dbKey: String = "",
    val toast: String = "",
    val route: String = "",
    val contentKey: String = "",
    val options: List<String> = emptyList(),
    val default: String = "",
    val iconColor: String = "#666666"
)

private data class SettingsSectionData(
    val title: String,
    val items: List<SettingsItemData>
)

private data class SettingsData(
    val appName: String,
    val appVersion: String,
    val sections: List<SettingsSectionData>,
    val textPages: Map<String, String>
)

// ─── JSON → Data class parser (called in remember, never in Composable) ──────

private fun parseSettingsFromSeed(jsonStr: String): SettingsData? {
    return try {
        val root = JSONObject(jsonStr)
        val cfg = root.optJSONObject("settings") ?: return null
        val appName = cfg.optString("app_name", "App")
        val appVersion = cfg.optString("app_version", "1.0.0")

        val sectionsArr = cfg.optJSONArray("sections")
        val sections = mutableListOf<SettingsSectionData>()
        if (sectionsArr != null) {
            for (i in 0 until sectionsArr.length()) {
                val sec = sectionsArr.getJSONObject(i)
                val title = sec.optString("title", "")
                val itemsArr = sec.optJSONArray("items") ?: continue
                val items = mutableListOf<SettingsItemData>()
                for (j in 0 until itemsArr.length()) {
                    val it = itemsArr.getJSONObject(j)
                    val opts = mutableListOf<String>()
                    val optsArr = it.optJSONArray("options")
                    if (optsArr != null) {
                        for (k in 0 until optsArr.length()) opts.add(optsArr.getString(k))
                    }
                    items.add(SettingsItemData(
                        label = it.optString("label", ""),
                        value = it.optString("value", ""),
                        type = it.optString("type", "info"),
                        dbKey = it.optString("dbKey", ""),
                        toast = it.optString("toast", ""),
                        route = it.optString("route", ""),
                        contentKey = it.optString("contentKey", ""),
                        options = opts,
                        default = it.optString("default", ""),
                        iconColor = it.optString("iconColor", "#666666")
                    ))
                }
                sections.add(SettingsSectionData(title, items))
            }
        }

        val textPagesObj = cfg.optJSONObject("text_pages")
        val textPages = mutableMapOf<String, String>()
        if (textPagesObj != null) {
            for (key in textPagesObj.keys()) {
                textPages[key] = textPagesObj.optString(key, "")
            }
        }

        SettingsData(appName, appVersion, sections, textPages)
    } catch (e: Exception) {
        null
    }
}

// ─── Main SettingsScreen ─────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(navController: NavController) {
    val context = LocalContext.current

    // All JSON parsing happens here in remember — no JSONObject in Composable tree
    val settingsData = remember {
        try {
            val json = context.assets.open("seed.json").bufferedReader().readText()
            parseSettingsFromSeed(json)
        } catch (e: Exception) { null }
    }

    if (settingsData == null) {
        BasicSettingsScreen(navController)
        return
    }

    val prefs = remember { context.getSharedPreferences("app_settings", 0) }
    val db = remember { AppDatabase(context) }
    val toggleStates = remember { mutableStateMapOf<String, Boolean>() }
    val selectStates = remember { mutableStateMapOf<String, String>() }

    // Init states from DB (which is reset between benchmark runs), sync prefs
    LaunchedEffect(Unit) {
        settingsData.sections.forEach { section ->
            section.items.forEach { item ->
                if (item.type == "toggle" && item.dbKey.isNotEmpty()) {
                    val dbVal = db.getSetting(item.label)
                    val value = if (dbVal != null) dbVal == "true" else item.default == "true"
                    toggleStates[item.dbKey] = value
                    prefs.edit().putBoolean(item.dbKey, value).apply()
                }
                if (item.type == "select" && item.dbKey.isNotEmpty()) {
                    val dbVal = db.getSetting(item.label)
                    val value = dbVal ?: item.default
                    selectStates[item.dbKey] = value
                    prefs.edit().putString(item.dbKey, value).apply()
                }
            }
        }
    }

    // Select dialog state: store index (sectionIdx, itemIdx) instead of JSONObject
    var selectDialogIdx by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .background(Color(0xFFF5F5F5))
        ) {
            settingsData.sections.forEachIndexed { sIdx, section ->
                // icon_grid section
                if (section.title == "icon_grid") {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.White)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        section.items.forEach { item ->
                            IconGridItem(
                                label = item.label,
                                iconColor = parseColor(item.iconColor),
                                onClick = {
                                    if (item.toast.isNotEmpty()) {
                                        Toast.makeText(context, "此功能暂不可用", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        }
                    }
                    Divider(color = Color(0xFFEEEEEE))
                    return@forEachIndexed
                }

                // Normal section
                if (section.title.isNotEmpty()) {
                    Text(
                        section.title,
                        fontSize = 13.sp,
                        color = Color.Gray,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp)
                    )
                }

                Column(Modifier.fillMaxWidth().background(Color.White)) {
                    section.items.forEachIndexed { iIdx, item ->
                        when (item.type) {
                            "info" -> SettingsRow(label = item.label, value = item.value)
                            // No preference consumer implements these seed-only controls yet.
                            // Keep them unavailable rather than claim privacy/theme/device changes.
                            "toggle", "select", "action" -> SettingsRow(
                                label = item.label, value = "暂不可用", showArrow = false)
                            "link" -> SettingsRow(label = item.label, value = item.value, showArrow = true, onClick = {
                                if (item.route.isNotEmpty()) navController.navigate(item.route)
                                else Toast.makeText(context, item.label, Toast.LENGTH_SHORT).show()
                            })
                            "text_page" -> SettingsRow(label = item.label, showArrow = true, onClick = {
                                navController.navigate("text_content/${item.contentKey}")
                            })
                        }
                        if (iIdx < section.items.size - 1) {
                            Divider(color = Color(0xFFEEEEEE), modifier = Modifier.padding(start = 16.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(32.dp))
            Button(
                onClick = { Toast.makeText(context, "暂不支持账号切换，尚未退出登录", Toast.LENGTH_SHORT).show() },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White),
                shape = RoundedCornerShape(0.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("退出登录", color = Color(0xFFE53935), fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.height(16.dp))
            Text(
                "当前版本 ${settingsData.appVersion}",
                fontSize = 12.sp, color = Color.Gray, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = 32.dp)
            )
        }
    }

    // Select Dialog — driven by index into parsed data, no JSONObject
    val dialogIdx = selectDialogIdx
    if (dialogIdx != null) {
        val item = settingsData.sections.getOrNull(dialogIdx.first)?.items?.getOrNull(dialogIdx.second)
        if (item != null && item.options.isNotEmpty()) {
            val currentVal = if (item.dbKey.isNotEmpty()) selectStates[item.dbKey] ?: item.default else item.default
            AlertDialog(
                onDismissRequest = { selectDialogIdx = null },
                title = { Text(item.label) },
                text = {
                    Column {
                        item.options.forEach { option ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (item.dbKey.isNotEmpty()) {
                                            selectStates[item.dbKey] = option
                                            prefs.edit().putString(item.dbKey, option).apply()
                                            db.saveSetting(item.label, option)
                                        }
                                        Toast.makeText(context, "已设置为 $option", Toast.LENGTH_SHORT).show()
                                        selectDialogIdx = null
                                    }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = option == currentVal, onClick = null)
                                Spacer(Modifier.width(12.dp))
                                Text(option, fontSize = 15.sp)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { selectDialogIdx = null }) { Text("取消") } }
            )
        } else {
            selectDialogIdx = null
        }
    }
}

// ─── Sub-components ──────────────────────────────────────────────────────────

@Composable
private fun SettingsRow(label: String, value: String = "", showArrow: Boolean = false, onClick: (() -> Unit)? = null) {
    val mod = if (onClick != null) Modifier.fillMaxWidth().clickable { onClick() }.padding(horizontal = 16.dp, vertical = 14.dp)
             else Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)
    Row(modifier = mod, verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 15.sp, color = Color(0xFF333333), modifier = Modifier.weight(1f))
        if (value.isNotEmpty()) {
            Text(value, fontSize = 14.sp, color = Color.Gray)
            Spacer(Modifier.width(4.dp))
        }
        if (showArrow || onClick != null) {
            Icon(Icons.Default.ChevronRight, null, tint = Color.Gray, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun SettingsToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 15.sp, color = Color(0xFF333333), modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange, colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Color(0xFF4CAF50)))
    }
}

@Composable
private fun IconGridItem(label: String, iconColor: Color, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Default.Circle, contentDescription = label, tint = iconColor, modifier = Modifier.size(28.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, fontSize = 11.sp, color = Color(0xFF333333))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BasicSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置", fontWeight = FontWeight.Bold) },
                navigationIcon = { IconButton(onClick = { navController.popBackStack() }) { Icon(Icons.Default.ArrowBack, contentDescription = "返回") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White)
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().background(Color(0xFFF5F5F5))) {
            Column(Modifier.fillMaxWidth().background(Color.White)) {
                listOf("账号与安全", "通知设置", "隐私设置", "通用", "清除缓存", "关于").forEach { label ->
                    SettingsRow(label, showArrow = true, onClick = { Toast.makeText(context, label, Toast.LENGTH_SHORT).show() })
                    Divider(color = Color(0xFFEEEEEE), modifier = Modifier.padding(start = 16.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { Toast.makeText(context, "暂不支持账号切换，尚未退出登录", Toast.LENGTH_SHORT).show() },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White),
                shape = RoundedCornerShape(0.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 32.dp)
            ) { Text("退出登录", color = Color(0xFFE53935), fontSize = 16.sp) }
        }
    }
}

private fun parseColor(hex: String): Color = try { Color(android.graphics.Color.parseColor(hex)) } catch (e: Exception) { Color.Gray }
