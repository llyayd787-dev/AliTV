package com.flashingmotion.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Accent = Color(0xFFB15CFF)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent, onPrimary = Color.White,
                    background = Color.Black, surface = Color(0xFF121216), surfaceVariant = Color(0xFF1C1C22)
                )
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(Modifier.fillMaxSize(), color = Color.Black) { App() }
                }
            }
        }
    }
}

@Composable
private fun App() {
    val context = LocalContext.current
    val store = remember { Store(context) }
    val settings = remember { AppSettings(context) }
    var openId by remember { mutableStateOf<String?>(null) }
    var welcome by remember { mutableStateOf(!settings.welcomed) }

    val open = openId?.let { id -> remember(id) { store.list().firstOrNull { it.id == id } } }
    if (open != null) {
        Editor(open, store, settings, onClose = { openId = null })
    } else {
        Home(store, settings, onOpen = { openId = it })
    }

    if (welcome) {
        SettingsDialog(settings, title = "أهلاً بك — اختر أيقونتك") {
            settings.welcomed = true
            welcome = false
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun Home(store: Store, settings: AppSettings, onOpen: (String) -> Unit) {
    var projects by remember { mutableStateOf(store.list()) }
    var showSettings by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Project?>(null) }
    var darkIcon by remember { mutableStateOf(settings.darkIcon) }

    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(
                    painterResource(if (darkIcon) R.drawable.logo_dark else R.drawable.logo_light), null,
                    Modifier.size(40.dp).clip(RoundedCornerShape(11.dp))
                )
                Text("Flashing Motion", Modifier.padding(horizontal = 12.dp).weight(1f), fontSize = 20.sp, fontWeight = FontWeight.Black)
                IconButton({ showSettings = true }) { Icon(Icons.Filled.Settings, "الإعدادات") }
            }
            if (projects.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("لا توجد مشاريع بعد\nاضغط + لتبدأ أول فيديو", color = Color.Gray, lineHeight = 26.sp)
                }
            } else {
                Text("مسوداتك", Modifier.padding(horizontal = 18.dp, vertical = 4.dp), color = Color.Gray)
                LazyVerticalGrid(
                    GridCells.Fixed(2),
                    contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 96.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(projects, key = { it.id }) { p ->
                        Column(
                            Modifier.clip(RoundedCornerShape(18.dp))
                                .background(MaterialTheme.colorScheme.surface)
                                .combinedClickable(onClick = { onOpen(p.id) }, onLongClick = { selected = p })
                        ) {
                            Thumbnail(p.clips.firstOrNull()?.uri, p.clips.firstOrNull()?.startMs ?: 0L, Modifier.fillMaxWidth().aspectRatio(1f))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(10.dp)) {
                                    Text(p.name, fontWeight = FontWeight.Bold, maxLines = 1)
                                    Text("${formatTime(p.durationMs)} • ${p.ratio.label}", color = Color.Gray, fontSize = 12.sp)
                                }
                                IconButton({ selected = p }) { Icon(Icons.Filled.MoreVert, "خيارات") }
                            }
                        }
                    }
                }
            }
        }
        FloatingActionButton(
            onClick = {
                val p = Project(name = "مشروع ${projects.size + 1}")
                store.save(p)
                onOpen(p.id)
            },
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
            containerColor = Accent
        ) { Icon(Icons.Filled.Add, "مشروع جديد") }
    }

    if (showSettings) {
        SettingsDialog(settings, title = "الإعدادات") {
            darkIcon = settings.darkIcon
            showSettings = false
        }
    }

    selected?.let { p ->
        var name by remember(p.id) { mutableStateOf(p.name) }
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("المشروع") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("الاسم") }) },
            confirmButton = {
                TextButton({
                    store.save(p.copy(name = name.ifBlank { p.name }))
                    projects = store.list()
                    selected = null
                }) { Text("حفظ") }
            },
            dismissButton = {
                Row {
                    TextButton({
                        store.duplicate(p)
                        projects = store.list()
                        selected = null
                    }) { Text("نسخ") }
                    TextButton({
                        store.delete(p)
                        projects = store.list()
                        selected = null
                    }) { Text("حذف", color = Color(0xFFFF6B6B)) }
                }
            }
        )
    }
}

@Composable
private fun SettingsDialog(settings: AppSettings, title: String, onDone: () -> Unit) {
    var dark by remember { mutableStateOf(settings.darkIcon) }
    var signature by remember { mutableStateOf(settings.signature) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(title) },
        text = {
            Column {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    listOf(false to R.drawable.logo_light, true to R.drawable.logo_dark).forEach { (isDark, res) ->
                        Image(
                            painterResource(res), if (isDark) "الأيقونة السوداء" else "الأيقونة البيضاء",
                            Modifier.size(96.dp)
                                .border(3.dp, if (dark == isDark) Accent else Color.Transparent, RoundedCornerShape(24.dp))
                                .padding(6.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .clickable {
                                    dark = isDark
                                    settings.darkIcon = isDark
                                }
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("توقيع Flashing Motion على الفيديو", Modifier.weight(1f))
                    Switch(signature, {
                        signature = it
                        settings.signature = it
                    })
                }
            }
        },
        confirmButton = { TextButton(onDone) { Text("تم") } }
    )
}
