package com.vantagecontrol.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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

private enum class Tab(val label: String) { Lights("Lights"), Blinds("Blinds"), Climate("Climate"), Scenes("Scenes"), Console("Console") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: VantageViewModel = viewModel()) {
    val ready by vm.ready.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val devices by vm.devices.collectAsStateWithLifecycle()
    val route by vm.route.collectAsStateWithLifecycle()
    val hasPins by vm.hasPins.collectAsStateWithLifecycle()
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableStateOf(Tab.Lights) }
    var query by rememberSaveable { mutableStateOf("") }
    val snackbar = remember { SnackbarHostState() }
    val connected = state == ConnState.Connected

    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it, withDismissAction = true) } }

    // Saved settings load off the main thread; this takes a moment only on the first frame.
    if (!ready) {
        Surface(Modifier.fillMaxSize()) {}
        return
    }

    if (showSettings || settings == null) {
        if (settings != null) BackHandler { showSettings = false }
        SettingsScreen(
            settings, snackbar, hasPins, onForget = { vm.forgetCertificates() },
            draftPassword = vm.draftPassword, onDraftPassword = { vm.draftPassword = it },
            onCancel = if (settings != null) ({ vm.draftPassword = null; showSettings = false }) else null,
        ) {
            vm.draftPassword = null; vm.save(it); showSettings = false
        }
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.app_title))
                        Text(
                            when (val s = state) {
                                ConnState.Idle -> "Paused"
                                is ConnState.Connecting -> s.step
                                ConnState.Connected -> route.let { r ->
                                    when {
                                        r == null -> "Connected"
                                        !BuildConfig.REMOTE -> "Connected · ${r.host}"
                                        else -> "Connected ${if (r.away) "remotely" else "at home"} · ${r.host}" +
                                            if (r.equinox) " · Equinox port" else if (r.away && !r.tls) " · unencrypted" else ""
                                    }
                                }
                                is ConnState.Error -> if (s.retrying) "Offline · retrying" else "Offline"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { vm.connect(force = true) }) { Icon(Icons.Default.Refresh, "Reconnect") }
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
                                    Tab.Climate -> Icons.Default.Thermostat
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
        Column(Modifier.padding(pad).consumeWindowInsets(pad).fillMaxSize()) {
            if (state is ConnState.Connecting) LinearProgressIndicator(Modifier.fillMaxWidth())
            (state as? ConnState.Error ?: (state as? ConnState.Connecting)?.lastError?.let { ConnState.Error(it, retrying = true) })
                ?.let { ErrorBanner(it, onRetry = { vm.connect(force = true) }, onSettings = { showSettings = true }) }
            if (tab == Tab.Console) {
                ConsoleScreen(vm, connected)
            } else {
                OutlinedTextField(
                    query, { query = it }, Modifier.fillMaxWidth().padding(12.dp, 8.dp),
                    placeholder = { Text("Search name or area") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Clear, "Clear") }
                    },
                )
                val kind = when (tab) { Tab.Lights -> Kind.LIGHT; Tab.Blinds -> Kind.BLIND; Tab.Climate -> Kind.CLIMATE; else -> Kind.SCENE }
                val list = remember(devices, kind, query) {
                    devices.values.filter {
                        it.kind == kind && (query.isBlank() || it.name.contains(query, true) || it.area.contains(query, true))
                    }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, Device::area).thenBy(String.CASE_INSENSITIVE_ORDER, Device::name))
                }
                if (list.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            when {
                                query.isNotBlank() -> "No matches"
                                state is ConnState.Connecting -> "Loading…"
                                state !is ConnState.Connected -> "Not connected"
                                kind == Kind.CLIMATE -> "No thermostats in the controller's configuration"
                                else -> "Nothing here"
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(contentPadding = PaddingValues(12.dp, 4.dp)) {
                        list.groupBy { it.area }.forEach { (area, items) ->
                            item(key = "h-$area") {
                                Text(area, style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                            }
                            items(items, key = { it.vid }) { d ->
                                when (d.kind) {
                                    Kind.LIGHT -> LightCard(d, connected, vm)
                                    Kind.BLIND -> BlindCard(d, connected, vm)
                                    Kind.SCENE -> SceneCard(d, connected, vm)
                                    Kind.CLIMATE -> ClimateCard(d, connected, vm)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorBanner(e: ConnState.Error, onRetry: () -> Unit, onSettings: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(e.message, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onRetry) { Text(if (e.retrying) "Retry now" else "Retry") }
                TextButton(onClick = onSettings) { Text("Settings") }
            }
        }
    }
}

@Composable
private fun LightCard(d: Device, enabled: Boolean, vm: VantageViewModel) {
    val level = d.level ?: 0f
    var dragging by remember(d.vid) { mutableStateOf<Float?>(null) }
    LaunchedEffect(enabled) { if (!enabled) dragging = null } // a drag cut off by a disconnect
    val isLoad = d.type == "Load"
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        when {
                            !isLoad -> "Group"
                            d.level == null -> "—"
                            else -> "${(dragging ?: level).toInt()}%"
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (isLoad) {
                    Switch(checked = level > 0f, enabled = enabled,
                        modifier = Modifier.semantics { contentDescription = d.name },
                        onCheckedChange = { vm.setLoad(d.vid, if (it) 100f else 0f) })
                } else {
                    TextButton(enabled = enabled, onClick = { vm.setLoad(d.vid, 0f) },
                        modifier = Modifier.semantics { contentDescription = "${d.name} off" }) { Text("Off") }
                    FilledTonalButton(enabled = enabled, onClick = { vm.setLoad(d.vid, 100f) },
                        modifier = Modifier.semantics { contentDescription = "${d.name} on" }) { Text("On") }
                }
            }
            if (!d.isRelay && isLoad) {
                Slider(
                    value = dragging ?: level, valueRange = 0f..100f, enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = "${d.name} brightness" },
                    onValueChange = { dragging = it },
                    onValueChangeFinished = { dragging?.let { vm.setLoad(d.vid, it) }; dragging = null },
                )
            }
        }
    }
}

@Composable
private fun BlindCard(d: Device, enabled: Boolean, vm: VantageViewModel) {
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(d.name, style = MaterialTheme.typography.bodyLarge)
                Text(d.level?.let { "${it.toInt()}% open" } ?: d.type, style = MaterialTheme.typography.labelSmall)
            }
            IconButton(enabled = enabled, onClick = { vm.blind(d.vid, "Open") }) { Icon(Icons.Default.KeyboardArrowUp, "Open ${d.name}") }
            IconButton(enabled = enabled, onClick = { vm.blind(d.vid, "Stop") }) { Icon(Icons.Default.Stop, "Stop ${d.name}") }
            IconButton(enabled = enabled, onClick = { vm.blind(d.vid, "Close") }) { Icon(Icons.Default.KeyboardArrowDown, "Close ${d.name}") }
        }
    }
}

private fun fmtTemp(v: Float?) = v?.let { String.format(java.util.Locale.US, "%.1f°", it) } ?: "—"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClimateCard(d: Device, enabled: Boolean, vm: VantageViewModel) {
    val c = d.climate ?: Climate()
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        when (c.status) { 1 -> "Cooling"; 2 -> "Heating"; 3 -> "Thermostat offline"; 0 -> "Idle"; else -> "Room temperature" },
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Text(c.indoor?.let { String.format(java.util.Locale.US, "%.1f°C", it) } ?: "—",
                    style = MaterialTheme.typography.headlineMedium)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MODE_NAMES.forEachIndexed { i, name ->
                    FilterChip(selected = c.mode == i, enabled = enabled, onClick = { vm.setClimateMode(d.vid, i) },
                        label = { Text(name) })
                }
            }
            // A heating-only (or cooling-only) unit reports just one set point; hide the other once we know.
            if (c.heat != null || c.cool == null) SetPointRow("Heat to", c.heat, enabled) { vm.setSetPoint(d.vid, heat = true, celsius = it) }
            if (c.cool != null || c.heat == null) SetPointRow("Cool to", c.cool, enabled) { vm.setSetPoint(d.vid, heat = false, celsius = it) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Fan", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                FilterChip(selected = c.fan == 0, enabled = enabled, onClick = { vm.setFan(d.vid, on = false) }, label = { Text("Auto") })
                FilterChip(selected = c.fan == 1, enabled = enabled, onClick = { vm.setFan(d.vid, on = true) }, label = { Text("On") })
            }
        }
    }
}

/** −/+ in 0.5° steps. Taps are collected for a moment and sent as one change. */
@Composable
private fun SetPointRow(label: String, value: Float?, enabled: Boolean, onSet: (Float) -> Unit) {
    var pending by remember { mutableStateOf<Float?>(null) }
    val latestOnSet by rememberUpdatedState(onSet)
    LaunchedEffect(pending) { pending?.let { delay(700); latestOnSet(it); pending = null } }
    // Leaving the screen (other tab, scrolled away, rotation) mid-wait must not lose the change.
    DisposableEffect(Unit) { onDispose { pending?.let { latestOnSet(it) } } }
    val shown = pending ?: value
    fun step(by: Float) {
        val base = shown ?: return
        pending = (Math.round((base + by) * 2) / 2f).coerceIn(VantageViewModel.MIN_TEMP, VantageViewModel.MAX_TEMP)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        IconButton(enabled = enabled && shown != null, onClick = { step(-0.5f) }) { Icon(Icons.Default.Remove, "Lower $label") }
        Text(fmtTemp(shown), style = MaterialTheme.typography.titleMedium, modifier = Modifier.widthIn(min = 56.dp))
        IconButton(enabled = enabled && shown != null, onClick = { step(0.5f) }) { Icon(Icons.Default.Add, "Raise $label") }
    }
}

@Composable
private fun SceneCard(d: Device, enabled: Boolean, vm: VantageViewModel) {
    // Brief cool-down so a double tap doesn't run a scene twice.
    var cooling by remember(d.vid) { mutableStateOf(false) }
    LaunchedEffect(cooling) { if (cooling) { delay(1_000); cooling = false } }
    ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(d.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            FilledTonalButton(enabled = enabled && !cooling, onClick = { cooling = true; vm.runScene(d.vid) },
                modifier = Modifier.semantics { contentDescription = "Run ${d.name}" }) { Text("Run") }
        }
    }
}

@Composable
private fun ConsoleScreen(vm: VantageViewModel, enabled: Boolean) {
    val log by vm.log.collectAsStateWithLifecycle()
    var line by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    // Follow new lines only when already at the bottom, so reading older lines isn't interrupted.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState.canScrollForward, listState.isScrollInProgress) {
        if (listState.isScrollInProgress) follow = !listState.canScrollForward
    }
    LaunchedEffect(log) { if (log.isNotEmpty() && follow) listState.scrollToItem(log.size - 1) }
    val submit = { if (enabled && line.isNotBlank()) { vm.raw(line); line = "" } }
    Column(Modifier.fillMaxSize().imePadding().padding(12.dp)) {
        LazyColumn(Modifier.weight(1f), state = listState) {
            items(log) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(line, { line = it }, Modifier.weight(1f), singleLine = true,
                placeholder = { Text("e.g. GETLOAD 123") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }))
            IconButton(enabled = enabled, onClick = submit) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
        }
    }
}

@Composable
private fun SettingsScreen(
    current: SavedSettings?,
    snackbar: SnackbarHostState,
    hasPins: Boolean,
    onForget: () -> Unit,
    draftPassword: String?,
    onDraftPassword: (String) -> Unit,
    onCancel: (() -> Unit)?,
    onSave: (SavedSettings) -> Unit,
) {
    var host by rememberSaveable { mutableStateOf(current?.host ?: "") }
    var remoteHost by rememberSaveable { mutableStateOf(current?.remoteHost ?: "") }
    var user by rememberSaveable { mutableStateOf(current?.username ?: "") }
    // Not rememberSaveable (Bundles aren't encrypted): the draft lives in the ViewModel, so a rotation keeps it.
    var pass by remember { mutableStateOf(draftPassword ?: current?.password ?: "") }
    // Like the password: not in a saved-state Bundle.
    var eqPass by remember { mutableStateOf(current?.equinoxPasscode ?: "") }
    var showEqPass by remember { mutableStateOf(false) }
    var tls by rememberSaveable { mutableStateOf(current?.tlsMode ?: TlsMode.AUTO) }
    var showPass by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    val found = remember { mutableStateListOf<FoundController>() }
    val ctx = LocalContext.current

    val scope = rememberCoroutineScope()
    val scan = {
        scanning = true
        found.clear()
        scope.launch {
            kotlinx.coroutines.withTimeoutOrNull(10_000) {
                discoverControllers(ctx.applicationContext).collect { f ->
                    val i = found.indexOfFirst { it.host == f.host }
                    // A controller advertising both services is a TLS controller.
                    if (i < 0) found += f else if (f.tls && !found[i].tls) found[i] = f
                }
            }
            scanning = false
            if (found.isEmpty()) snackbar.showSnackbar("No controllers found. Enter the IP address instead.")
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
        Column(
            Modifier.padding(pad).consumeWindowInsets(pad).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.app_title), style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary)
            Text("Controller", style = MaterialTheme.typography.headlineSmall)
            Text(
                if (BuildConfig.REMOTE) "At home (on Wi-Fi) the app connects to the home address directly. " +
                    "Away, or if the home address doesn't answer, it uses the remote address over the internet. " +
                    "Your router must forward the controller's ports to it."
                else "Your phone must be on the same network as the Vantage InFusion controller. " +
                    "A fixed IP (DHCP reservation) for the controller is recommended.",
                style = MaterialTheme.typography.bodySmall,
            )

            OutlinedButton(onClick = { scan() }, enabled = !scanning) {
                if (scanning) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Searching…")
                } else {
                    Icon(Icons.Default.Search, null); Spacer(Modifier.width(8.dp)); Text("Find controllers")
                }
            }
            found.forEach { f ->
                ListItem(
                    headlineContent = { Text(f.name) },
                    supportingContent = { Text("${f.host} · ${if (f.tls) "TLS" else "plain"}") },
                    trailingContent = {
                        TextButton(onClick = { host = f.host; tls = if (f.tls) TlsMode.ON else TlsMode.AUTO }) { Text("Use") }
                    },
                )
            }

            OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(),
                label = { Text(if (BuildConfig.REMOTE) "Home address (optional)" else "IP address / hostname") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next))
            if (BuildConfig.REMOTE) {
                OutlinedTextField(remoteHost, { remoteHost = it }, Modifier.fillMaxWidth(),
                    label = { Text("Remote address (public IP or name)") },
                    supportingText = { Text("Your home's internet address. Entered once and stored encrypted on this phone.") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next))
            }
            OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Username (if required)") },
                singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
            OutlinedTextField(pass, { pass = it; onDraftPassword(it) }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true,
                visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { showPass = !showPass }) {
                        Icon(if (showPass) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (showPass) "Hide password" else "Show password")
                    }
                })
            Text("A non-admin user needs Read State, Write State and Read Config permissions in Design Center.",
                style = MaterialTheme.typography.labelSmall)
            if (BuildConfig.REMOTE) {
                Text("Equinox port", style = MaterialTheme.typography.titleSmall)
                Text("If your router forwards only the Equinox app's port (41101), control goes through it. " +
                    "Enter the passcode you use in the Equinox app. The controller treats this phone as one more " +
                    "Equinox device, so it needs a free Equinox license.", style = MaterialTheme.typography.labelSmall)
                OutlinedTextField(eqPass, { eqPass = it }, Modifier.fillMaxWidth(), label = { Text("Equinox passcode") },
                    singleLine = true,
                    visualTransformation = if (showEqPass) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { showEqPass = !showEqPass }) {
                            Icon(if (showEqPass) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                if (showEqPass) "Hide passcode" else "Show passcode")
                        }
                    })
            }

            Text("Encryption", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TlsMode.entries.forEach { m ->
                    FilterChip(selected = tls == m, onClick = { tls = m }, label = {
                        Text(when (m) { TlsMode.AUTO -> "Auto"; TlsMode.ON -> "TLS"; TlsMode.OFF -> "Plain" })
                    })
                }
            }
            Text(
                when (tls) {
                    TlsMode.AUTO -> "Tries TLS (ports 2010/3010) first, then plain (2001/3001)."
                    TlsMode.ON -> "Always TLS: ports 2010/3010."
                    TlsMode.OFF -> "Unencrypted: ports 2001/3001."
                },
                style = MaterialTheme.typography.labelSmall,
            )

            if (hasPins) {
                Text("Security certificate", style = MaterialTheme.typography.titleSmall)
                Text("The controller's certificate is remembered, and a different one is refused. " +
                    "Forget it only if the controller was replaced or reset.", style = MaterialTheme.typography.labelSmall)
                var confirm by remember { mutableStateOf(false) }
                OutlinedButton(onClick = { confirm = true }) { Text("Forget certificates") }
                if (confirm) AlertDialog(
                    onDismissRequest = { confirm = false },
                    title = { Text("Forget certificates?") },
                    text = { Text("The next certificate the app sees will be trusted. Do this only if the controller was " +
                        "replaced or reset, and preferably while on your home Wi-Fi.") },
                    confirmButton = { TextButton(onClick = { confirm = false; onForget() }) { Text("Forget") } },
                    dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val remote = if (BuildConfig.REMOTE) remoteHost else ""
                Button(
                    // RemoteVantage needs the remote address; the home address is optional.
                    enabled = if (BuildConfig.REMOTE) normalizeHost(remote).isNotEmpty() else normalizeHost(host).isNotEmpty(),
                    onClick = { onSave(SavedSettings(host, user, pass, tls, remote, if (BuildConfig.REMOTE) eqPass else "")) },
                ) {
                    Text("Save & connect")
                }
                if (onCancel != null) OutlinedButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    }
}
