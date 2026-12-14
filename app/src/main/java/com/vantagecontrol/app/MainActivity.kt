package com.vantagecontrol.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                App()
            }
        }
    }
}

private enum class Tab(val label: String) { Lights("Lights"), Blinds("Blinds"), Scenes("Scenes"), Console("Console") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: VantageViewModel = viewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val devices by vm.devices.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(settings == null) }
    var tab by rememberSaveable { mutableStateOf(Tab.Lights) }
    var query by rememberSaveable { mutableStateOf("") }

    if (showSettings) {
        SettingsScreen(settings, onCancel = if (settings != null) ({ showSettings = false }) else null) {
            vm.save(it); showSettings = false
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Vantage")
                        Text(
                            when (val s = state) {
                                ConnState.Idle -> "Idle"
                                is ConnState.Connecting -> s.step
                                ConnState.Connected -> "Connected · ${settings?.host}"
                                is ConnState.Error -> "Error: ${s.message}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state is ConnState.Error) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { vm.connect() }) { Icon(Icons.Default.Refresh, "Reconnect") }
                    IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Settings") }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t, onClick = { tab = t }, label = { Text(t.label) },
                        icon = {
                            Icon(
                                when (t) {
                                    Tab.Lights -> Icons.Default.Lightbulb
                                    Tab.Blinds -> Icons.Default.Blinds
                                    Tab.Scenes -> Icons.Default.AutoAwesome
                                    Tab.Console -> Icons.Default.Terminal
                                }, null,
                            )
                        },
                    )
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (state is ConnState.Connecting) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (tab == Tab.Console) {
                ConsoleScreen(vm)
            } else {
                OutlinedTextField(
                    query, { query = it }, Modifier.fillMaxWidth().padding(12.dp, 8.dp),
                    placeholder = { Text("Search name or area") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                )
                val kind = when (tab) { Tab.Lights -> Kind.LIGHT; Tab.Blinds -> Kind.BLIND; else -> Kind.SCENE }
                val list = devices.values.filter {
                    it.kind == kind && (query.isBlank() || it.name.contains(query, true) || it.area.contains(query, true))
                }.sortedWith(compareBy({ it.area }, { it.name }))
                if (list.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Nothing here yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                LazyColumn(contentPadding = PaddingValues(12.dp, 4.dp)) {
                    list.groupBy { it.area }.forEach { (area, items) ->
                        item(key = "h-$area") {
                            Text(area, style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                        }
                        items(items, key = { it.vid }) { d ->
                            when (d.kind) {
                                Kind.LIGHT -> LightCard(d, vm)
                                Kind.BLIND -> BlindCard(d, vm)
                                Kind.SCENE -> SceneCard(d, vm)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LightCard(d: Device, vm: VantageViewModel) {
    val level = d.level ?: 0f
    var dragging by remember { mutableStateOf<Float?>(null) }
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = MaterialTheme.typography.bodyLarge)
                    Text(if (d.type != "Load") "Group" else if (d.level == null) "—" else "${(dragging ?: level).toInt()}%",
                        style = MaterialTheme.typography.labelSmall)
                }
                if (d.type == "Load") {
                    Switch(checked = level > 0f, onCheckedChange = { vm.setLoad(d.vid, if (it) 100f else 0f) })
                } else {
                    TextButton(onClick = { vm.setLoad(d.vid, 0f) }) { Text("Off") }
                    FilledTonalButton(onClick = { vm.setLoad(d.vid, 100f) }) { Text("On") }
                }
            }
            if (!d.isRelay && d.type == "Load") {
                Slider(
                    value = dragging ?: level, valueRange = 0f..100f,
                    onValueChange = { dragging = it },
                    onValueChangeFinished = { dragging?.let { vm.setLoad(d.vid, it) }; dragging = null },
                )
            }
        }
    }
}

@Composable
private fun BlindCard(d: Device, vm: VantageViewModel) {
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(d.name, style = MaterialTheme.typography.bodyLarge)
                Text(d.level?.let { "${it.toInt()}% open" } ?: d.type, style = MaterialTheme.typography.labelSmall)
            }
            IconButton(onClick = { vm.blind(d.vid, "OPEN") }) { Icon(Icons.Default.KeyboardArrowUp, "Open") }
            IconButton(onClick = { vm.blind(d.vid, "STOP") }) { Icon(Icons.Default.Stop, "Stop") }
            IconButton(onClick = { vm.blind(d.vid, "CLOSE") }) { Icon(Icons.Default.KeyboardArrowDown, "Close") }
        }
    }
}

@Composable
private fun SceneCard(d: Device, vm: VantageViewModel) {
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(d.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            FilledTonalButton(onClick = { vm.runScene(d.vid) }) { Text("Run") }
        }
    }
}

@Composable
private fun ConsoleScreen(vm: VantageViewModel) {
    val log by vm.log.collectAsStateWithLifecycle()
    var line by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(log) { if (log.isNotEmpty()) listState.animateScrollToItem(log.size - 1) }
    Column(Modifier.fillMaxSize().imePadding().padding(12.dp)) {
        LazyColumn(Modifier.weight(1f), state = listState) {
            items(log) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(line, { line = it }, Modifier.weight(1f), singleLine = true,
                placeholder = { Text("e.g. GETLOAD 123") })
            IconButton(onClick = { vm.raw(line); line = "" }) { Icon(Icons.Default.Send, "Send") }
        }
    }
}

@Composable
private fun SettingsScreen(
    current: ConnectionSettings?,
    onCancel: (() -> Unit)?,
    onSave: (ConnectionSettings) -> Unit,
) {
    var host by remember { mutableStateOf(current?.host ?: "") }
    var user by remember { mutableStateOf(current?.username ?: "") }
    var pass by remember { mutableStateOf(current?.password ?: "") }
    var tls by remember { mutableStateOf(current?.useTls ?: true) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.systemBarsPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Controller", style = MaterialTheme.typography.headlineSmall)
            Text("Your phone must be on the same network as the Vantage InFusion controller.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), label = { Text("IP address / hostname") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Username (if required)") }, singleLine = true)
            OutlinedTextField(pass, { pass = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Use TLS (ports 2010/3010)")
                    Text("Off = plain ports 2001/3001", style = MaterialTheme.typography.labelSmall)
                }
                Switch(tls, { tls = it })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = host.isNotBlank(), onClick = { onSave(ConnectionSettings(host, user, pass, tls)) }) {
                    Text("Save & connect")
                }
                if (onCancel != null) OutlinedButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    }
}
