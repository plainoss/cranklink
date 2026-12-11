package app.plainoss.cranklink

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import app.plainoss.cranklink.shared.*

private val Pine = Color(0xFF153D31)
private val Lime = Color(0xFFC8F27D)
private val Paper = Color(0xFFF6F5F0)
private val Ink = Color(0xFF1E2925)
private val Muted = Color(0xFF69756D)

/** The web sidebar's Tuning group, in its order and with its names. */
internal class TuneSection(val id: String, val title: String, val subtitle: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

internal val TuneSections = listOf(
    TuneSection("geometry", "Bike & Geometry", "Speed, wheel, lights, mounting", Icons.Default.Explore),
    TuneSection("profiles", "Assist Profiles", "Torque and response per mode", Icons.Default.Tune),
    TuneSection("maintenance", "Service & Maintenance", "Service reminders", Icons.Default.Build),
    TuneSection("oem", "OEM Factory Bounds", "Factory limits · change with care", Icons.Default.VerifiedUser),
)

private const val Home = "home"
private const val Backup = "backup"

class MainActivity : ComponentActivity() {
    private var onUsbIntent: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CranklinkTheme {
                val vm: AppViewModel = viewModel()
                DisposableEffect(vm) {
                    onUsbIntent = vm::refreshUsbAdapters
                    onDispose { onUsbIntent = null }
                }
                val state by vm.controller.state.collectAsStateWithLifecycle()
                val writing = state.phase == AppPhase.Saving || state.phase == AppPhase.Restoring
                DisposableEffect(writing) {
                    if (writing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                }
                CranklinkApp(vm, state)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        onUsbIntent?.invoke()
    }
}

@Composable
internal fun CranklinkTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Pine, onPrimary = Color.White, secondary = Pine,
            tertiary = Color(0xFF637B43), background = Paper, surface = Color.White,
            onBackground = Ink, onSurface = Ink, surfaceVariant = Color(0xFFEBEEE7),
            // Cards default to this container; white keeps them off Material's lavender.
            surfaceContainerHighest = Color.White,
        ),
        content = content,
    )
}

@Composable
private fun CranklinkApp(vm: AppViewModel, state: AppState) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val openRepo: () -> Unit = { runCatching { uriHandler.openUri(REPO_MORE_OPTIONS_URL) } }
    val preferences = remember { context.getSharedPreferences("safety", android.content.Context.MODE_PRIVATE) }
    var riskAccepted by remember { mutableStateOf(preferences.getBoolean("risk_accepted", false)) }
    if (!riskAccepted) {
        AlertDialog(
            onDismissRequest = {},
            icon = { Icon(Icons.Default.Warning, null, tint = Pine) },
            title = { Text("Before you start") },
            text = { Text("Changing bike settings may void your warranty or damage components. Proceed at your own risk.") },
            confirmButton = {
                TextButton(onClick = {
                    preferences.edit().putBoolean("risk_accepted", true).apply()
                    riskAccepted = true
                }) { Text("I understand") }
            },
        )
        return
    }
    val demo by vm.demo.collectAsStateWithLifecycle()
    val nearby by vm.nearby.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val usbAdapters by vm.usbAdapters.collectAsStateWithLifecycle()
    val activeIsUsb by vm.activeIsUsb.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    val failedMasterBike by vm.lastFailedMasterBike.collectAsStateWithLifecycle()
    val backups by vm.backupFiles.collectAsStateWithLifecycle()
    val backupInfo by vm.backupInfo.collectAsStateWithLifecycle()
    // One navigation: Overview is home and every other screen opens from it.
    var screen by rememberSaveable { mutableStateOf(Home) }
    var showScan by remember { mutableStateOf(false) }
    var showUsb by remember { mutableStateOf(false) }
    var selectedBike by remember { mutableStateOf<NearbyBike?>(null) }
    var selectedNormalRouting by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var disconnect by remember { mutableStateOf(false) }
    var disconnectAfterSave by remember { mutableStateOf(false) }
    var restoreFile by remember { mutableStateOf<String?>(null) }
    var exportFile by remember { mutableStateOf<String?>(null) }
    val busy = state.phase !in listOf(AppPhase.Ready, AppPhase.Disconnected)
    val connected = state.identity != null
    // A session can end on any screen; only Backup & Restore works without a bike.
    LaunchedEffect(connected) {
        if (!connected) {
            if (screen != Backup) screen = Home
            review = false
            discard = false
            disconnect = false
            disconnectAfterSave = false
            restoreFile = null
        }
    }
    BackHandler(enabled = connected || busy || screen != Home) {
        when {
            screen != Home -> screen = Home
            state.phase == AppPhase.Saving || state.phase == AppPhase.Restoring || state.phase == AppPhase.Disconnecting ->
                vm.showNotice("Wait for the current operation to finish before disconnecting.")
            state.phase == AppPhase.Connecting || state.phase == AppPhase.Reading -> vm.cancelConnection()
            connected -> disconnect = true
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) vm.stopScan()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
    ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) vm.scan()
        else vm.showNotice("Allow Nearby devices access in Android settings to find your bike.")
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importBackup)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val file = exportFile
        if (uri != null && file != null) vm.exportBackup(file, uri)
        exportFile = null
    }
    fun scan() {
        showScan = true
        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) vm.scan()
        else permissionLauncher.launch(permissions)
    }

    Scaffold(
        containerColor = Paper,
        topBar = {
            val title = when (screen) {
                Backup -> "Backup & Restore"
                else -> TuneSections.find { it.id == screen }?.title
            }
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = if (title != null) 8.dp else 24.dp, end = 24.dp, top = 17.dp, bottom = 17.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (title != null) {
                    IconButton(onClick = { screen = Home }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Pine) }
                    Text(title, Modifier.weight(1f), fontSize = 21.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Box(Modifier.size(35.dp).clip(RoundedCornerShape(11.dp)).background(Pine), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Bolt, null, tint = Lime, modifier = Modifier.size(24.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text("cranklink", fontSize = 23.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.7).sp)
                    Spacer(Modifier.weight(1f))
                }
                if (connected) {
                    val linkPillLabel = when {
                        demo -> "DEMO"
                        state.identity?.isUsb == true -> "USB"
                        else -> "BLE"
                    }
                    val linkPillColor = when {
                        demo -> Color(0xFFF1E6C5)
                        state.identity?.isUsb == true -> Color(0xFFD6ECE3)
                        else -> Lime
                    }
                    StatusPill(linkPillLabel, linkPillColor)
                    IconButton(onClick = { disconnect = true }, enabled = !busy) {
                        Icon(Icons.Default.PowerSettingsNew, "Disconnect bike", tint = Pine)
                    }
                } else Text("STEPS", color = Muted, fontSize = 12.sp)
            }
        },
        bottomBar = {
            if (connected && state.staged.isNotEmpty()) Row(
                Modifier.fillMaxWidth().background(Pine).navigationBarsPadding().padding(horizontal = 22.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("${state.staged.size} pending ${if (state.staged.size == 1) "change" else "changes"}", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Review before saving", color = Color(0xFFB7C8BE), fontSize = 12.sp)
                }
                IconButton(onClick = { discard = true }, enabled = !busy) {
                    Icon(Icons.AutoMirrored.Filled.Undo, "Discard staged changes", tint = Color.White)
                }
                Button(onClick = { review = true }, enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Lime, contentColor = Pine)) {
                    Text("Review"); Spacer(Modifier.width(7.dp)); Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(17.dp))
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Pine, trackColor = Lime)
                Row(Modifier.padding(horizontal = 24.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(state.status, Modifier.weight(1f), color = Muted, fontSize = 13.sp)
                    if (state.phase == AppPhase.Connecting) TextButton(onClick = vm::cancelConnection) { Text("Cancel") }
                }
            }
            val isUsbError = state.identity?.isUsb == true || activeIsUsb
            val message = state.error?.let { userFacingError(it, isUsb = isUsbError) } ?: notice
            if (message != null) Card(
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp).fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFF8E8DE)),
            ) {
                Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(message, color = Color(0xFF78452A), fontSize = 13.sp)
                        if (state.error != null && state.phase == AppPhase.Disconnected)
                            Text(state.status, color = Color(0xFF78452A), fontSize = 12.sp)
                        if (state.error != null) {
                            RepoLink("More options on GitHub", color = Color(0xFF78452A), onClick = openRepo)
                        }
                        if (!connected && !busy && state.error != null && failedMasterBike != null) {
                            TextButton(
                                onClick = {
                                    val bike = failedMasterBike
                                    vm.clearFailedMasterBike()
                                    vm.controller.dismissError()
                                    selectedNormalRouting = true
                                    selectedBike = bike
                                },
                                contentPadding = PaddingValues(0.dp),
                            ) { Text("Retry with normal Bluetooth routing") }
                        }
                    }
                    IconButton(onClick = { vm.controller.dismissError(); vm.showNotice(null); vm.clearFailedMasterBike() }) { Icon(Icons.Default.Close, "Dismiss message") }
                }
            }
            // Above every page: a session can end while Backups is open.
            if (!connected && state.restartBike) Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                RestartBikeCard(vm.controller::acknowledgeRestart)
            }
            when {
                screen == Backup -> BackupsScreen(backups, backupInfo, state.identity, connected && !busy && state.staged.isEmpty(), canExport = !demo,
                    onImport = { importLauncher.launch(arrayOf("application/json", "text/plain")) },
                    onExport = { file -> exportFile = file; exportLauncher.launch(file) },
                    onRestore = { restoreFile = it }, settings = state.settings,
                    restoreHint = when {
                        !connected -> "Connect your bike to restore a backup."
                        state.staged.isNotEmpty() -> "Save or discard staged changes before restoring a backup."
                        demo -> "Demo backups stay in memory and disappear when you leave the demo."
                        else -> null
                    })
                !connected -> WelcomeScreen(
                    busy = busy,
                    usbCount = usbAdapters.size,
                    onScan = { scan() },
                    onConnectUsb = {
                        vm.refreshUsbAdapters()
                        val adapters = vm.usbAdapters.value
                        if (adapters.size == 1) {
                            screen = Home
                            vm.connectUsb(adapters.single())
                        } else {
                            showUsb = true
                        }
                    },
                    onDemo = { screen = Home; vm.startDemo() },
                    onBackups = { screen = Backup },
                    onOpenRepo = openRepo,
                )
                screen == Home -> OverviewScreen(state, demo, !busy, onOpen = { screen = it }, onRefresh = vm::refresh, onStage = vm.controller::stage, onPreview = vm.controller::preview, onOpenRepo = openRepo)
                else -> TuneScreen(TuneSections.firstOrNull { it.id == screen } ?: TuneSections.first(), state, enabled = !busy, onStage = vm.controller::stage, onPreview = vm.controller::preview, onOpenRepo = openRepo)
            }
        }
    }

    if (showScan) AlertDialog(
        onDismissRequest = { showScan = false; vm.stopScan() },
        icon = { Icon(Icons.AutoMirrored.Filled.BluetoothSearching, null, tint = Pine) },
        title = { Text("Scan for STEPS bikes") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Power on the bike and activate Bluetooth connection mode on the display. Close other bike apps.")
                if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (nearby.isEmpty()) Text(if (scanning) "Looking for E-TUBE gateways…" else "No gateways found. Activate connection mode and scan again.", color = Muted)
                nearby.forEach { bike ->
                    OutlinedCard(onClick = { vm.stopScan(); showScan = false; selectedNormalRouting = false; selectedBike = bike }, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.ElectricBike, null, tint = Pine)
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(bike.name, fontWeight = FontWeight.SemiBold)
                                Text("${bike.rssi} dBm  ·  ${bike.address}", fontSize = 11.sp, color = Muted)
                            }
                            Icon(Icons.Default.ChevronRight, "Connect")
                        }
                    }
                }
                notice?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            }
        },
        confirmButton = { TextButton(onClick = { scan() }, enabled = !scanning) { Text("Scan again") } },
        dismissButton = { TextButton(onClick = { showScan = false; vm.stopScan() }) { Text("Close") } },
    )
    if (showUsb) AlertDialog(
        onDismissRequest = { showUsb = false },
        icon = { Icon(Icons.Default.Usb, null, tint = Pine) },
        title = { Text("Connect via SM-PCE02 USB") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Connect an SM-PCE02 PC linkage device to this phone using a USB-C OTG adapter, then connect it to the bike’s E-TUBE port.")
                if (usbAdapters.isEmpty()) {
                    Text("No SM-PCE02 USB adapter detected yet.", color = Muted, fontSize = 13.sp)
                } else {
                    usbAdapters.forEach { adapter ->
                        OutlinedCard(
                            onClick = { showUsb = false; screen = Home; vm.connectUsb(adapter) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Usb, null, tint = Pine)
                                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                    Text(adapter.productName ?: "SM-PCE02 USB Adapter", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        listOfNotNull(adapter.serial?.let { "SN $it" }, adapter.deviceName).joinToString(" · "),
                                        fontSize = 11.sp,
                                        color = Muted,
                                    )
                                }
                                Icon(Icons.Default.ChevronRight, "Connect USB")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.refreshUsbAdapters() }) { Text("Check USB again") } },
        dismissButton = { TextButton(onClick = { showUsb = false }) { Text("Close") } },
    )
    selectedBike?.let { bike ->
        PasskeyDialog(
            name = bike.name,
            initialNormalRouting = selectedNormalRouting,
            onDismiss = { selectedBike = null; selectedNormalRouting = false },
        ) { pin, master ->
            selectedBike = null
            selectedNormalRouting = false
            screen = Home
            vm.connect(bike, pin, master = master)
        }
    }
    // Undoing the last change from the review leaves nothing to save.
    LaunchedEffect(review, state.staged.isEmpty(), busy) {
        if (review && state.staged.isEmpty() && !busy) review = false
    }
    LaunchedEffect(review) { if (!review) disconnectAfterSave = false }
    if (review) AlertDialog(
        onDismissRequest = { if (!busy) review = false },
        title = { Text(if (demo) "Review demo changes" else "Save to your bike?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(if (demo) "These changes affect the demo bike only." else "Each change is backed up, written in order, and checked by reading it back. Keep the bike powered and nearby.")
                state.staged.forEach { (name, value) ->
                    val setting = state.settings.find { it.name == name }
                    val label = setting?.label ?: settingPresentation(name).label
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (setting?.oem == true || setting?.section == "oem")
                                    Icon(Icons.Default.Warning, "Factory setting", tint = MaterialTheme.colorScheme.error, modifier = Modifier.padding(end = 5.dp).size(15.dp))
                                Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Text("${formatSettingValue(name, state.values[name] ?: "—", state.identity?.modelSlug)}  →  ${formatSettingValue(name, value, state.identity?.modelSlug)}", color = Pine, fontFamily = FontFamily.Monospace)
                        }
                        TextButton(onClick = { vm.controller.stage(name, state.values[name] ?: "") }, enabled = !busy) { Text("Undo") }
                    }
                }
                if (state.staged.keys.any { name -> state.settings.find { it.name == name }?.let { it.oem || it.section == "oem" } == true })
                    Text("Factory settings are limits set by the bike manufacturer. Raising them can exceed what the drivetrain or frame was approved for.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                // A backup of a value cranklink cannot write is not a way back.
                val unwritable = state.staged.keys.mapNotNull { name ->
                    val setting = state.settings.find { it.name == name } ?: return@mapNotNull null
                    val live = state.values[name] ?: return@mapNotNull null
                    if (setting.canWriteBack(live)) null else "${setting.label} (${formatSettingValue(name, live, state.identity?.modelSlug)})"
                }
                if (!demo && unwritable.isNotEmpty()) Text(
                    "cranklink cannot write back the current ${listText(unwritable)}, so restoring a backup cannot undo ${if (unwritable.size == 1) "that change" else "those changes"}.",
                    fontSize = 12.sp, fontWeight = FontWeight.Medium,
                )
                if (state.staged.keys.any { it == "destination" || it == "speed-limit" })
                    Text("Choose settings that comply with the rules where you ride.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                if (!demo) Text("A failed save can leave earlier changes applied. Reconnect and read the bike before restoring a backup.", fontSize = 12.sp, color = Muted)
            }
        },
        confirmButton = {
            Button(onClick = { val thenDisconnect = disconnectAfterSave; review = false; vm.commit(disconnectAfterwards = thenDisconnect) },
                enabled = !busy && state.staged.isNotEmpty()) {
                Text(if (disconnectAfterSave) "Save & disconnect" else if (demo) "Apply in demo" else "Back up & save")
            }
        },
        dismissButton = { TextButton(onClick = { review = false }) { Text("Keep editing") } },
    )
    if (disconnect) AlertDialog(
        onDismissRequest = { disconnect = false }, title = { Text("Disconnect bike?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (state.staged.isEmpty()) "Saved settings remain on the bike." else "${state.staged.size} pending ${if (state.staged.size == 1) "change will" else "changes will"} be discarded.")
                if (state.identity?.let { !it.isUsb && it.masterRouting } == true) Text("Afterwards, turn the bike off and on again to return to riding mode.")
            }
        },
        confirmButton = { TextButton(onClick = { disconnect = false; vm.controller.discard(); vm.disconnect(); screen = Home }) { Text("Disconnect") } },
        dismissButton = {
            Row {
                TextButton(onClick = { disconnect = false }) { Text("Cancel") }
                // As in the web app, unsaved edits can be saved on the way out.
                if (state.staged.isNotEmpty()) TextButton(onClick = { disconnect = false; disconnectAfterSave = true; review = true }) { Text("Save first") }
            }
        },
    )
    if (discard) AlertDialog(
        onDismissRequest = { discard = false }, title = { Text("Discard staged changes?") },
        text = { Text("Pending edits will be cleared. Saved bike settings are unaffected.") },
        confirmButton = { TextButton(onClick = { discard = false; vm.controller.discard() }) { Text("Discard") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("Keep editing") } },
    )
    restoreFile?.let { file -> AlertDialog(
        onDismissRequest = { restoreFile = null }, title = { Text("Restore this setting?") },
        text = {
            val info = backupInfo[file]
            val setting = info?.let { backup -> state.settings.find { it.name == backup.setting } }
            val live = setting?.let { state.values[it.name] }
            // Undoing the restore would write the current value back.
            val undo = if (setting != null && live != null && !setting.canWriteBack(live))
                "The current value is backed up first, but cranklink cannot write back the current ${formatSettingValue(setting.name, live, info?.model)}, so this cannot be undone."
                else "The current value is backed up before restore and verified afterward, so this can be undone."
            Text("${info?.let { settingPresentation(it.setting, it.model).label } ?: file}\nRestore value: ${info?.let { formatSettingValue(it.setting, it.before, it.model) } ?: "Unknown"}\nMotor: ${info?.model ?: "Unknown"}\nSerial: ${info?.serial ?: "Unknown"}\n\n$undo")
        },
        confirmButton = { Button(onClick = { restoreFile = null; vm.restore(file) },
            enabled = !busy && state.staged.isEmpty() && backupInfo[file]?.let { it.matches(state.identity) && it.writable(state.settings) } == true) { Text("Restore & verify") } },
        dismissButton = { TextButton(onClick = { restoreFile = null }) { Text("Cancel") } },
    ) }
}

@Composable
private fun WelcomeScreen(
    busy: Boolean,
    usbCount: Int,
    onScan: () -> Unit,
    onConnectUsb: () -> Unit,
    onDemo: () -> Unit,
    onBackups: () -> Unit,
    onOpenRepo: () -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
        PageTitle("Connect to a bike", "Read and change Shimano STEPS drive-unit settings over Bluetooth LE or wired SM-PCE02 USB.")
        Text("Use Bluetooth LE from the bike display, or plug in an SM-PCE02 adapter via USB-C OTG to unlock region, wheel circumference, and lighting settings.", color = Muted, fontSize = 14.sp, lineHeight = 22.sp)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onScan, enabled = !busy, modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(16.dp)) {
                Icon(Icons.AutoMirrored.Filled.BluetoothSearching, null); Spacer(Modifier.width(10.dp)); Text("Scan for Bluetooth bikes", fontSize = 16.sp)
            }
            OutlinedButton(onClick = onConnectUsb, enabled = !busy, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) {
                Icon(Icons.Default.Usb, null); Spacer(Modifier.width(10.dp))
                Text(if (usbCount > 0) "Connect via USB ($usbCount SM-PCE02 ready)" else "Connect via USB (SM-PCE02)", fontSize = 15.sp)
            }
            OutlinedButton(onClick = onDemo, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp)) {
                Text("Open demo")
            }
        }
        Text("The demo uses sample settings and does not connect to a bike.", color = Muted, fontSize = 13.sp, lineHeight = 20.sp)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.Center,
        ) {
            TextButton(onClick = onBackups) { Text("View backups") }
            TextButton(onClick = onOpenRepo) {
                Text("More options on GitHub")
                Spacer(Modifier.width(5.dp))
                Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(14.dp))
            }
        }
        Text("Experimental software. Changing settings can damage components or void warranties. Available settings depend on the motor model, firmware, and connection.", color = Muted, fontSize = 12.sp, lineHeight = 18.sp)
    }
}

@Composable
private fun OverviewScreen(state: AppState, demo: Boolean, enabled: Boolean, onOpen: (String) -> Unit, onRefresh: () -> Unit, onStage: (String, String) -> Unit,
                           onPreview: (String, String) -> Result<String?>, onOpenRepo: () -> Unit) {
    val identity = state.identity ?: return
    var editing by remember { mutableStateOf<TuningSetting?>(null) }
    fun editable(name: String) = state.settings.find { it.name == name }
        ?.takeIf { enabled && it.writable && name in state.values && name !in state.unavailable }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Kept short so the Tuning list starts on the first screen.
        Card(colors = CardDefaults.cardColors(containerColor = Pine), shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(listOfNotNull("SHIMANO STEPS", componentType(identity.model)?.uppercase()).joinToString(" · "), color = Color(0xFFADC3B4), letterSpacing = 2.sp, fontSize = 10.sp, modifier = Modifier.weight(1f))
                    if (demo) Text("Demo · changes stay in memory", Modifier.clip(RoundedCornerShape(40.dp)).background(Color(0xFFF1E6C5))
                        .padding(horizontal = 8.dp, vertical = 3.dp), fontSize = 10.sp, color = Color(0xFF735E27), maxLines = 1)
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(identity.model, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    Text("SN ${identity.serial}", Modifier.padding(start = 10.dp, bottom = 3.dp), color = Color(0xFFADC3B4), fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(Triple("Assist cut-off", "speed-limit", "km/h"), Triple("Wheel rollout", "tire-circumference", "mm")).forEach { (label, name, unit) ->
                        val setting = editable(name)
                        MetricChip(label, "${(state.staged[name] ?: state.values[name] ?: "—").removeSuffix(".0")} $unit", Modifier.weight(1f),
                            onClick = setting?.let { { editing = it } })
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("TUNING", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.5.sp)
            Card(shape = RoundedCornerShape(20.dp)) {
                TuneSections.forEachIndexed { index, section ->
                    if (index > 0) HorizontalDivider(color = Paper)
                    // A section the motor does not expose stays listed, as on the web, but cannot be opened.
                    val available = state.settings.any { it.section == section.id }
                    val pending = state.staged.keys.count { name -> state.settings.find { it.name == name }?.section == section.id }
                    NavRow(section.title, when {
                        !available -> if (demo) "Not available in the demo" else "Not available on this bike"
                        pending > 0 -> "$pending ${if (pending == 1) "change" else "changes"} staged"
                        else -> section.subtitle
                    }, section.icon, enabled = available, highlight = pending > 0) { onOpen(section.id) }
                }
            }
        }
        Card(shape = RoundedCornerShape(20.dp)) {
            NavRow("Backup & Restore", "Values saved before each write", Icons.Default.Archive) { onOpen(Backup) }
        }
        Card(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Drive unit details", fontWeight = FontWeight.SemiBold)
                DetailRow("Link", when {
                    demo -> "Demo"
                    identity.isUsb -> "USB (SM-PCE02)"
                    identity.masterRouting -> "Bluetooth LE (master)"
                    else -> "Bluetooth LE (normal)"
                })
                DetailRow("Settings read", "${state.values.size} (${state.unavailable.size} unavailable)")
                DetailRow("Application version", identity.dcasVersion)
                DetailRow("Motor controller version", identity.rxVersion)
                DetailRow("Bus slot", identity.slot.toString())
            }
        }
        OutlinedButton(onClick = onRefresh, enabled = enabled && state.staged.isEmpty(), modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Read settings again")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(state.status, color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
            RepoLink("More options on GitHub", onClick = onOpenRepo)
        }
    }
    editing?.let { SettingEditor(it, state, onStage, onPreview, onOpenRepo) { editing = null } }
}

@Composable
private fun NavRow(title: String, subtitle: String, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean = true,
                   highlight: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 18.dp, vertical = 14.dp)
        .alpha(if (enabled) 1f else 0.5f), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFFEEF3E8)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Pine, modifier = Modifier.size(21.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 12.sp, color = if (highlight) Pine else Muted, fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (enabled) Icon(Icons.Default.ChevronRight, null, tint = Muted)
    }
}

@Composable
private fun MetricChip(label: String, value: String, modifier: Modifier, onClick: (() -> Unit)? = null) {
    Row(modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.09f))
        .clickable(enabled = onClick != null, onClickLabel = "Edit $label") { onClick?.invoke() }
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Color(0xFFADC3B4), fontSize = 11.sp)
            Text(value, color = Lime, fontSize = 16.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
        if (onClick != null) Icon(Icons.Default.ChevronRight, null, tint = Color(0xFFADC3B4), modifier = Modifier.size(17.dp))
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Muted, fontSize = 12.sp)
        Text(value, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
internal fun TuneScreen(tuneSection: TuneSection, state: AppState, enabled: Boolean, onStage: (String, String) -> Unit,
                       onPreview: (String, String) -> Result<String?>, onOpenRepo: () -> Unit) {
    val section = tuneSection.id
    var profile by rememberSaveable { mutableIntStateOf(1) }
    var editing by remember { mutableStateOf<TuningSetting?>(null) }
    val undo = { spec: TuningSetting -> onStage(spec.name, state.values[spec.name] ?: "") }
    val filtered = state.settings.filter {
        it.section == section && (section != "profiles" || !it.name.startsWith("profile") || it.name.startsWith("profile$profile."))
            && !(section == "maintenance" && state.settings.any { spec -> spec.name == "maintenance-date" }
                && it.name in setOf("maintenance-year", "maintenance-month", "maintenance-day"))
    }
    LazyColumn(contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { Text(tuneSection.subtitle, fontSize = 14.sp, color = Muted) }
        if (section == "profiles" && state.settings.any { it.name.startsWith("profile") }) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..2).forEach { number ->
                        FilterChip(selected = profile == number, onClick = { profile = number }, label = { Text("Profile $number") },
                            leadingIcon = { Icon(Icons.Default.Landscape, null, Modifier.size(17.dp)) })
                    }
                }
            }
        }
        val usbLocked = if (state.identity?.isUsb == false) {
            filtered.filter { !it.writable && state.bluetoothLockReason(it.name) != null }.map { it.label }
        } else emptyList()
        val e8000Note = if (section == "geometry") state.identity?.let(::e8000BluetoothSupportNote) else null
        if (e8000Note != null) item {
            NoticeCard(
                "Available E8000 / E8080 settings",
                e8000Note,
                actionLabel = if (usbLocked.isEmpty()) "More options on GitHub" else null,
                onAction = if (usbLocked.isEmpty()) onOpenRepo else null,
            )
        }
        // The caution only makes sense above settings it applies to.
        if (section == "oem" && filtered.isNotEmpty()) item {
            CautionCard("Installation settings and factory limits affect motor operation. Only change values you understand.")
        }
        if (usbLocked.isNotEmpty()) item {
            NoticeCard(
                "SM-PCE02 USB required for locked settings",
                "${listText(usbLocked)} can't be changed over this Bluetooth route. Connect an SM-PCE02 via USB-C OTG to edit ${if (usbLocked.size == 1) "it" else "them"} here.",
                actionLabel = "More options on GitHub",
                onAction = onOpenRepo,
            )
        }
        if (filtered.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(tuneSection.icon, null, tint = Muted, modifier = Modifier.size(40.dp))
                Text("Nothing to adjust here", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                Text("This motor or firmware does not expose these settings.", color = Muted, fontSize = 13.sp)
            }
        }
        if (section == "profiles") {
            listOf("eco" to "Eco", "trail" to "Trail", "boost" to "Boost").forEach { (mode, title) ->
                val modeSettings = filtered.filter { it.name.startsWith("profile$profile.$mode.") }
                if (modeSettings.isNotEmpty()) item {
                    Card(shape = RoundedCornerShape(22.dp)) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(
                                    when (mode) { "eco" -> Color(0xFFE6F0DB); "trail" -> Color(0xFFE6EEDC); else -> Color(0xFFF4E9D4) }), contentAlignment = Alignment.Center) {
                                    Icon(if (mode == "eco") Icons.Default.Eco else if (mode == "trail") Icons.Default.Landscape else Icons.Default.Bolt, null, tint = Pine, modifier = Modifier.size(21.dp))
                                }
                                Text(title, Modifier.padding(start = 12.dp), fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                            }
                            modeSettings.forEach { spec ->
                                SettingRow(spec, state, enabled, compact = true, onClick = { editing = spec }, onUndo = { undo(spec) })
                            }
                        }
                    }
                }
            }
            items(filtered.filter { !it.name.matches(Regex("profile[12]\\.(eco|trail|boost)\\..*")) }, key = { it.name }) { spec ->
                SettingCard(spec, state, enabled, onUndo = { undo(spec) }) { editing = spec }
            }
        } else items(filtered, key = { it.name }) { spec -> SettingCard(spec, state, enabled, onUndo = { undo(spec) }) { editing = spec } }
        item { Text("Edits are staged until you review and save them.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp)) }
    }
    editing?.let { SettingEditor(it, state, onStage, onPreview, onOpenRepo) { editing = null } }
}

@Composable
private fun SettingEditor(setting: TuningSetting, state: AppState, onStage: (String, String) -> Unit,
                          onPreview: (String, String) -> Result<String?>, onOpenRepo: () -> Unit, onDone: () -> Unit) {
    // Assist speed can only go as high as a region this connection may select.
    val sliderMax = if (setting.name == "speed-limit") state.reachableSpeedMax()?.coerceIn(setting.displayMin, setting.displayMax) else null
    val destinationUsbHint = if (setting.name == "speed-limit") state.bluetoothLockReason("destination") else null
    EditSettingDialog(setting, state.staged[setting.name] ?: state.values[setting.name] ?: "", state.identity?.modelSlug,
        sliderMax = sliderMax, destinationUsbHint = destinationUsbHint, onOpenRepo = onOpenRepo, preview = { value -> onPreview(setting.name, value) },
        onDismiss = onDone, onStage = { value -> onStage(setting.name, value); onDone() },
        onUndo = if (setting.name in state.staged) { { onStage(setting.name, state.values[setting.name] ?: ""); onDone() } } else null)
}

@Composable
private fun SettingCard(setting: TuningSetting, state: AppState, enabled: Boolean, onUndo: () -> Unit, onClick: () -> Unit) {
    Card(shape = RoundedCornerShape(18.dp)) { Box(Modifier.padding(horizontal = 18.dp, vertical = 3.dp)) { SettingRow(setting, state, enabled, false, onClick, onUndo) } }
}

@Composable
private fun SettingRow(setting: TuningSetting, state: AppState, enabled: Boolean, compact: Boolean, onClick: () -> Unit, onUndo: () -> Unit) {
    val available = setting.name in state.values && setting.name !in state.unavailable
    val changed = setting.name in state.staged
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .clickable(enabled = enabled && available && setting.writable, onClick = onClick).padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            val label = if (compact) when { setting.name.endsWith(".torque") -> "Peak torque"; setting.name.endsWith(".character") -> "Assist character"; else -> "Start response" } else setting.label
            Text(label, fontSize = 14.sp, fontWeight = if (compact) FontWeight.Normal else FontWeight.Medium)
            if (setting.description.isNotBlank()) Text(setting.description, color = Muted, fontSize = 12.sp,
                lineHeight = 17.sp, modifier = Modifier.padding(top = 4.dp))
            if (!available) Text(state.unavailable[setting.name]?.let { "Not available on this unit: $it" } ?: "Not available on this unit",
                color = Color(0xFF8A5A14), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            else if (changed) Text("Bike: ${displayValue(setting, state.values[setting.name] ?: "—", state.identity?.modelSlug)}", color = Muted, fontSize = 11.sp)
            else if (!setting.writable) {
                val reason = setting.readOnlyReason ?: state.bluetoothLockReason(setting.name)
                Text(
                    reason ?: "Read only",
                    color = if (reason != null) Color(0xFF8A5A14) else Muted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        val value = state.staged[setting.name] ?: state.values[setting.name] ?: "—"
        Text(displayValue(setting, value, state.identity?.modelSlug), fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = if (changed) Color(0xFF47761C) else Pine)
        if (changed) Icon(Icons.Default.Circle, "Staged", tint = Color(0xFF73A93F), modifier = Modifier.padding(start = 7.dp).size(6.dp))
        // Every staged row offers its own undo, as in the web app.
        if (changed) IconButton(onClick = onUndo, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(Icons.AutoMirrored.Filled.Undo, "Undo change to ${setting.label}", tint = Muted, modifier = Modifier.size(18.dp))
        }
        if (setting.writable && available) Icon(Icons.Default.ChevronRight, "Edit ${setting.label}", tint = Muted, modifier = Modifier.padding(start = 7.dp).size(19.dp))
    }
}

private fun displayValue(setting: TuningSetting, value: String, model: String?): String =
    formatSettingValue(setting.name, value, model)

@Composable
private fun EditSettingDialog(setting: TuningSetting, current: String, model: String?, sliderMax: Double? = null,
                              destinationUsbHint: String? = null,
                              onOpenRepo: () -> Unit = {},
                              preview: (String) -> Result<String?> = { Result.success(null) },
                              onDismiss: () -> Unit, onStage: (String) -> Unit, onUndo: (() -> Unit)?) {
    var value by remember(setting.name) { mutableStateOf(setting.inputText(current)) }
    var edited by remember(setting.name) { mutableStateOf(false) }
    // Check while typing, as the web controls do, instead of only after Stage is pressed.
    // Linked rules (a faster speed needs another market region) are checked here too,
    // so their effect or refusal shows next to the control rather than after it closes.
    val validation = remember(setting, value) {
        runCatching { setting.backendInput(value) }.mapCatching { input -> input to preview(input).getOrThrow() }
    }
    val effect = validation.getOrNull()?.second?.takeIf { edited }
    val inputError = if (edited) validation.exceptionOrNull()?.let { it.message ?: "Enter a supported value." } else null
    val stage = { validation.getOrNull()?.first?.let(onStage) }
    val currentNumber = if (setting.valueType == "number") setting.inputText(current).toDoubleOrNull() else null
    val outside = currentNumber != null && (currentNumber < setting.displayMin || currentNumber > setting.displayMax)
    AlertDialog(onDismissRequest = onDismiss, title = { Text(setting.label) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (setting.description.isNotBlank()) Text(setting.description, fontSize = 14.sp, lineHeight = 21.sp)
            // Enumerations, such as mode names or assist patterns, get named buttons instead of a number and slider.
            val choices = remember(setting, model) { setting.editChoices(model) }
            if (choices.isNotEmpty()) {
                choices.forEach { choice ->
                    OutlinedButton(onClick = { value = setting.inputText(choice); edited = true }, modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(containerColor = if (value == setting.inputText(choice)) Lime else Color.Transparent)) {
                        Text(displayValue(setting, choice, model))
                    }
                }
                if (inputError != null) Text(inputError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            } else {
                OutlinedTextField(value = value, onValueChange = { value = it; edited = true }, label = { Text(if (setting.unit.isBlank()) "Value" else "Value · ${setting.unit}") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    isError = inputError != null,
                    supportingText = if (inputError != null) { { Text(inputError) } } else null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (setting.valueType == "number" && setting.displayMin >= 0) KeyboardType.Decimal else KeyboardType.Text,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { edited = true; stage() }))
                if (setting.valueType == "number") {
                    val suffix = if (setting.unit.isBlank()) "" else if (setting.unit in listOf("%", "°")) setting.unit else " ${setting.unit}"
                    val top = sliderMax ?: setting.displayMax
                    Text("Range ${formatInput(setting.displayMin)}–${formatInput(top)}$suffix · increments of ${formatInput(setting.displayStep)}$suffix", fontSize = 12.sp, color = Muted)
                    if (top > setting.displayMin && value.toFloatOrNull() != null) Slider(
                        value = value.toFloat().coerceIn(setting.displayMin.toFloat(), top.toFloat()),
                        onValueChange = { next ->
                            val steps = kotlin.math.round((next - setting.displayMin) / setting.displayStep)
                            value = formatInput((setting.displayMin + steps * setting.displayStep).coerceIn(setting.displayMin, top))
                            edited = true
                        }, valueRange = setting.displayMin.toFloat()..top.toFloat())
                    // Keep the bike's actual reading visible when the slider has to stop at its bounds.
                    if (outside) Text("The current value, ${displayValue(setting, current, model)}, is outside the range cranklink can write, so the slider stops at its end.",
                        fontSize = 12.sp, color = Color(0xFF8A5A14))
                }
                if (setting.name == "tire-circumference") TirePresets(setting, value) { value = it; edited = true }
            }
            if (effect != null) Text(effect, color = Pine, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (setting.name == "speed-limit") {
                if (destinationUsbHint != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Market region is locked over Bluetooth. Connect an SM-PCE02 via USB-C OTG to unlock higher speeds.",
                            color = Color(0xFF8A5A14),
                            fontSize = 12.sp,
                        )
                        RepoLink("More options on GitHub", color = Color(0xFF8A5A14), onClick = onOpenRepo)
                    }
                } else {
                    Text("If your market region doesn't allow this speed, the region switches to one that does. You'll see both changes in the review before saving.", color = Muted, fontSize = 12.sp)
                }
            }
            if (setting.name == "destination") Text("If your assist speed isn't allowed in this region, it changes to the closest speed that is. You'll see both changes in the review before saving.", color = Muted, fontSize = 12.sp)
            Text("This updates your staged changes. The bike is written only after review.", color = Muted, fontSize = 12.sp)
        }
    }, confirmButton = { Button(onClick = { edited = true; stage() }, enabled = validation.isSuccess) { Text("Stage change") } },
        dismissButton = { Row { if (onUndo != null) TextButton(onClick = onUndo) { Text("Undo") }; TextButton(onClick = onDismiss) { Text("Cancel") } } })
}

/** Common wheel sizes from the web app's chart, limited to values this motor accepts. */
private val TirePresetSizes = listOf(
    "29\" × 2.1\"" to 2288, "27.5\" × 2.25\"" to 2180, "26\" × 2.0\"" to 2055, "20\" Cargo × 2.15\"" to 1620,
)

@Composable
private fun TirePresets(setting: TuningSetting, value: String, onSelect: (String) -> Unit) {
    val presets = TirePresetSizes.filter { (_, mm) -> setting.canWriteBack(mm.toString()) }
    if (presets.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Common tire sizes", fontSize = 12.sp, color = Muted)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            presets.forEach { (label, mm) ->
                FilterChip(selected = value.toDoubleOrNull() == mm.toDouble(), onClick = { onSelect(mm.toString()) }, label = { Text("$label ($mm mm)") })
            }
        }
        Text("Chart sizes are estimates; a measured roll-out is most accurate.", fontSize = 11.sp, color = Muted)
    }
}

/** "A", "A and B", "A, B and C". */
private fun listText(items: List<String>): String =
    if (items.size < 2) items.joinToString("") else "${items.dropLast(1).joinToString(", ")} and ${items.last()}"

private fun formatInput(value: Double): String = if (value == value.toLong().toDouble()) value.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, value).trimEnd('0').trimEnd('.')

@Composable
private fun BackupsScreen(files: List<String>, metadata: Map<String, BackupInfo>, identity: MotorIdentity?, canRestore: Boolean, canExport: Boolean, onImport: () -> Unit, onExport: (String) -> Unit, onRestore: (String) -> Unit,
                          settings: List<TuningSetting>, restoreHint: String?) {
    val dates = remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT) }
    LazyColumn(contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Text("Restore previous setting values or export a copy.", fontSize = 14.sp, color = Muted) }
        item { NoticeCard("Before every write", "The original setting is stored on this phone, bound to the motor’s model and serial. Export backups to keep a separate copy.") }
        item { OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.FileDownload, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Import a backup") } }
        if (files.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(vertical = 34.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.History, null, tint = Muted, modifier = Modifier.size(44.dp))
                Text("No backups yet", fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                Text("A backup is created before each setting is saved.", color = Muted, fontSize = 13.sp)
            }
        }
        items(files, key = { it }) { file -> Card(shape = RoundedCornerShape(18.dp)) {
            val info = metadata[file]
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Description, null, tint = Pine)
                    Text(file, Modifier.padding(start = 10.dp), fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 3)
                }
                if (info != null) {
                    Text(settingPresentation(info.setting, info.model).label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("Original: ${formatSettingValue(info.setting, info.before, info.model)}\n${info.model} · ${info.serial}", color = Muted, fontSize = 12.sp)
                    if (info.savedAt > 0) Text("Stored ${dates.format(java.util.Date(info.savedAt))}", color = Muted, fontSize = 12.sp)
                    // Say why Restore is off for this file, as the web app labels each restore point.
                    val reason = when {
                        identity != null && !info.matches(identity) -> "For another drive unit. Connect ${info.model} with serial ${info.serial} to restore it."
                        !info.writable(settings) -> "cranklink cannot write this value, so it cannot be restored."
                        else -> null
                    }
                    reason?.let { Text(it, color = Color(0xFF8A5A14), fontSize = 12.sp) }
                } else Text("Backup details unavailable. Export to inspect the file.", color = Muted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canExport) TextButton(onClick = { onExport(file) }) { Icon(Icons.Default.FileUpload, null, Modifier.size(16.dp)); Spacer(Modifier.width(7.dp)); Text("Export") }
                    OutlinedButton(onClick = { onRestore(file) }, enabled = canRestore && info != null && info.matches(identity) && info.writable(settings)) { Text("Restore") }
                }
            }
        } }
        if (restoreHint != null && files.isNotEmpty()) item { Text(restoreHint, color = Muted, fontSize = 12.sp) }
    }
}

private fun BackupInfo.matches(identity: MotorIdentity?): Boolean = identity != null &&
    serial.equals(identity.serial, ignoreCase = true) && model == identity.modelSlug

/** Without the connected motor's schema there is nothing to judge, and the native restore checks again. */
private fun BackupInfo.writable(settings: List<TuningSetting>): Boolean {
    val setting = settings.find { it.name == this.setting } ?: return true
    return setting.canWriteBack(before)
}

@Composable
private fun PasskeyDialog(
    name: String,
    initialNormalRouting: Boolean = false,
    onDismiss: () -> Unit,
    onConnect: (String, Boolean) -> Unit,
) {
    var passkey by remember { mutableStateOf("") }
    var normalRouting by remember(name, initialNormalRouting) { mutableStateOf(initialNormalRouting) }
    val focus = remember { FocusRequester() }
    // Open the number pad straight away, as the web dialog focuses its field.
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val connect = { if (passkey.length == 6) { onConnect(passkey, !normalRouting); passkey = "" } }
    AlertDialog(onDismissRequest = onDismiss, icon = { Icon(Icons.Default.Lock, null, tint = Pine) }, title = { Text("Your bike’s passkey") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Enter the six-digit E-TUBE passkey for $name. It is used for this connection and isn’t saved.")
            OutlinedTextField(passkey, { passkey = it.filter { char -> char in '0'..'9' }.take(6) }, label = { Text("Six-digit passkey") }, singleLine = true,
                modifier = Modifier.focusRequester(focus),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { connect() }), visualTransformation = PasswordVisualTransformation())
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { normalRouting = !normalRouting }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Checkbox(checked = normalRouting, onCheckedChange = { normalRouting = it })
                Column(Modifier.weight(1f)) {
                    Text("Use normal Bluetooth routing", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("Fallback if your bike’s gateway rejects master routing. Region, wheel size, and lights may require a wired SM-PCE02 adapter.",
                        fontSize = 11.sp, color = Muted, lineHeight = 15.sp)
                }
            }
        } }, confirmButton = { Button(onClick = { connect() }, enabled = passkey.length == 6) { Text("Connect") } },
        dismissButton = { TextButton(onClick = { passkey = ""; onDismiss() }) { Text("Cancel") } })
}

@Composable
private fun PageTitle(title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, fontSize = 34.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1.2).sp)
        Text(subtitle, fontSize = 14.sp, color = Muted)
    }
}

/** After master routing ends, a STEPS bike can stay on its Shimano logo until it is power cycled. */
@Composable
private fun RestartBikeCard(onRestarted: () -> Unit) {
    Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = Lime)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.PowerSettingsNew, null, tint = Pine)
                Spacer(Modifier.width(8.dp))
                Text("Turn your bike off and on again", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Pine)
            }
            Text("To leave setup mode, switch the bike off with its power button, wait a few seconds, then switch it on again. Assist, display and buttons then work normally. Your saved settings are kept.",
                fontSize = 13.sp, color = Pine, lineHeight = 20.sp)
            TextButton(onClick = onRestarted, modifier = Modifier.align(Alignment.End)) { Text("Done", color = Pine) }
        }
    }
}

/** Set apart from neutral notices so a warning reads as one. */
@Composable
private fun CautionCard(message: String) {
    Card(shape = RoundedCornerShape(18.dp), border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFECD59A)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF6E0))) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Default.Warning, null, tint = Color(0xFF8A6A14), modifier = Modifier.size(20.dp))
            Text(message, fontSize = 13.sp, color = Color(0xFF6B5214), lineHeight = 19.sp)
        }
    }
}

@Composable
private fun RepoLink(label: String, color: Color = Pine, onClick: () -> Unit) {
    Row(
        Modifier.minimumInteractiveComponentSize().clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = color)
        Icon(Icons.AutoMirrored.Filled.OpenInNew, null, tint = color, modifier = Modifier.size(13.dp))
    }
}

@Composable
private fun NoticeCard(
    title: String,
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val hasAction = actionLabel != null && onAction != null
    Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFFE8EDDF))) {
        Column(
            Modifier.padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = if (hasAction) 6.dp else 18.dp),
            verticalArrangement = Arrangement.spacedBy(if (hasAction) 4.dp else 7.dp),
        ) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Pine)
            Text(message, fontSize = 12.sp, color = Muted, lineHeight = 18.sp)
            if (hasAction) {
                RepoLink(actionLabel!!, onClick = onAction!!)
            }
        }
    }
}

@Composable
private fun StatusPill(label: String, color: Color) {
    Row(Modifier.clip(RoundedCornerShape(40.dp)).background(color).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(5.dp).background(Pine, CircleShape))
        Text(label, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Pine, letterSpacing = 1.sp)
    }
}
