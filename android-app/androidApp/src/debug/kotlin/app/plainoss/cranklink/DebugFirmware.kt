package app.plainoss.cranklink

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.plainoss.cranklink.shared.MotorIdentity
import java.math.BigDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val DEBUG_FIRMWARE_ENABLED = true

private val PineColor = Color(0xFF1A3A2A)
private val PaperColor = Color(0xFFF6F7F2)
private val MutedColor = Color(0xFF6B746E)

private data class DumpEntry(
    val file: String,
    val version: String,
    val compatibility: String,
    val board: Int?,
    val series: Int,
    val size: Int,
    val sha256: String,
    val matchState: String,
    val profileId: String?,
    val currentSpeedRaw: Int?,
    val physicallyTested: Boolean,
)

private data class StagedFile(
    val file: String,
    val kind: String,
    val version: String,
    val compatibility: String,
    val board: Int?,
    val series: Int,
    val sha256: String,
    val speedState: String?,
    val currentSpeedRaw: Int?,
)

private sealed interface ConfirmAction {
    data class PatchFlash(val dump: DumpEntry, val speedRaw: Int?, val restoreStock: Boolean) : ConfirmAction
    data class FileFlash(val dcas: StagedFile, val rx: StagedFile?) : ConfirmAction
}

@Composable
internal fun DebugFirmwareNavRow(enabled: Boolean, demo: Boolean, usb: Boolean = false, onOpen: () -> Unit) {
    val active = enabled && !demo && !usb
    Card(shape = RoundedCornerShape(20.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = active, onClick = onOpen)
                .padding(horizontal = 18.dp, vertical = 14.dp)
                .alpha(if (active) 1f else 0.5f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFFDF0DF)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Memory, null, tint = Color(0xFF8A5410), modifier = Modifier.size(21.dp))
            }
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text("Firmware (Debug)", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Text(
                    when {
                        demo -> "Connect a real bike for firmware tools"
                        usb -> "Firmware tools require Bluetooth LE"
                        else -> "Read, patch & flash over BLE"
                    },
                    fontSize = 12.sp,
                    color = MutedColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (active) Icon(Icons.Default.ChevronRight, null, tint = MutedColor)
        }
    }
}

@Composable
internal fun DebugFirmwareScreen(
    vm: AppViewModel,
    identity: MotorIdentity,
    busy: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onNotice: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val progress by vm.firmwareProgress.collectAsStateWithLifecycle()
    var localBusy by remember { mutableStateOf(false) }
    var dumps by remember { mutableStateOf<List<DumpEntry>>(emptyList()) }
    var selectedDump by remember { mutableStateOf<DumpEntry?>(null) }
    var speedText by remember { mutableStateOf("60") }
    var allowUnverified by remember { mutableStateOf(false) }
    var stagedD by remember { mutableStateOf<StagedFile?>(null) }
    var stagedM by remember { mutableStateOf<StagedFile?>(null) }
    var confirm by remember { mutableStateOf<ConfirmAction?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }

    val working = busy || localBusy
    BackHandler(enabled = localBusy) {
        onNotice("Wait for the active firmware operation to finish.")
    }

    fun refreshDumps() {
        scope.launch {
            runCatching {
                val res = vm.invokeFirmwareOp(buildJsonObject { put("op", "firmware_dumps") }, requiresBike = false)
                val parsed = res["dumps"]?.jsonArray?.mapNotNull { parseDumpEntry(it.jsonObject) }.orEmpty()
                dumps = parsed
                if (selectedDump == null || parsed.none { it.file == selectedDump?.file }) {
                    selectedDump = parsed.firstOrNull { it.series == identity.modelSeries } ?: parsed.firstOrNull()
                }
            }.onFailure { if (it !is CancellationException) localError = it.message }
        }
    }

    LaunchedEffect(identity.serial) {
        onBusyChange(false)
        refreshDumps()
    }

    fun runOp(action: suspend () -> Unit) {
        if (working) return
        localError = null
        localBusy = true
        onBusyChange(true)
        scope.launch {
            try {
                action()
            } catch (err: Exception) {
                if (err is CancellationException) throw err
                localError = err.message ?: "Firmware operation failed."
            } finally {
                localBusy = false
                onBusyChange(false)
            }
        }
    }

    fun inspectSelectedUri(uri: Uri, isCompanion: Boolean) {
        runOp {
            val stagedName = vm.stageFirmwareUri(uri, if (isCompanion) "rx" else "dcas")
            val res = vm.invokeFirmwareOp(
                buildJsonObject {
                    put("op", "firmware_inspect")
                    put("file", stagedName)
                    put("source", "staging")
                },
                requiresBike = false,
            )
            val parsed = parseStagedFile(stagedName, res)
            if (isCompanion) stagedM = parsed else stagedD = parsed
        }
    }

    val pickDLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { inspectSelectedUri(it, isCompanion = false) }
    }
    val pickMLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { inspectSelectedUri(it, isCompanion = true) }
    }

    val isE8000 = identity.modelSeries == 0x12
    val isEp800 = identity.modelSeries == 0x23
    val parsedSpeedRaw = parseSpeedRaw(speedText)

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // High-visibility warning banner
        Card(
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Color(0xFFE0B274)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF4E3)),
        ) {
            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.Warning, null, tint = Color(0xFF9C5100), modifier = Modifier.size(20.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("DEBUG BUILD ONLY · USE WITH CARE", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFF834200))
                    Text(
                        "Flashing over Bluetooth erases and reprograms motor memory. Keep the bike battery charged and the phone beside the bike. Interrupted writes require a wired SM-PCE02 recovery.",
                        fontSize = 12.sp,
                        color = Color(0xFF6B4212),
                        lineHeight = 18.sp,
                    )
                }
            }
        }

        if (localError != null) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFF8E8DE)),
            ) {
                Text(localError.orEmpty(), Modifier.padding(16.dp), color = Color(0xFF78452A), fontSize = 13.sp)
            }
        }

        if (localBusy) {
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val p = progress
                    val label = when (p?.stage) {
                        "read_flash" -> "Reading application flash (${p.done / 1024} / ${p.total / 1024} KB)…"
                        "flash_dcas" -> "Flashing application (${p.done} / ${p.total} bytes)…"
                        "flash_rx" -> "Flashing motor controller (${p.done} / ${p.total} bytes)…"
                        else -> "Working with motor…"
                    }
                    Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    if (p != null && p.total > 0) {
                        LinearProgressIndicator(
                            progress = { (p.done.toFloat() / p.total.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = PineColor,
                        )
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = PineColor)
                    }
                }
            }
        }

        // Motor eligibility card
        Card(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Connected motor", fontWeight = FontWeight.SemiBold)
                Text("${identity.model} · SN ${identity.serial}", fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                Text("Application ${identity.dcasVersion} · Controller ${identity.rxVersion}", fontSize = 12.sp, color = MutedColor)
                val eligibility = when {
                    isE8000 -> "DU-E8000 uses normal BLE routing and does not support 32/8C flash readback or BLE master flashing. Use a wired SM-PCE02."
                    !identity.masterRouting -> "Master routing is not active on this session, so BLE flashing is blocked."
                    isEp800 -> "DU-EP800 supports checksum-verified read → patch → write-back (D4.1.10 / 4.1.11 / 4.2.0; physical flash tested on D4.2.0.0)."
                    else -> "Non-EP800 models are protocol-verified only; enable 'Allow unverified model' below to authorize flashing."
                }
                Text(eligibility, fontSize = 12.sp, color = MutedColor, lineHeight = 18.sp)
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Allow unverified model", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("Required for E6100 / E5100 / EP600 / EP801 / EP500", fontSize = 11.sp, color = MutedColor)
                    }
                    Switch(checked = allowUnverified, onCheckedChange = { allowUnverified = it }, enabled = !working)
                }
            }
        }

        // Card 1: Read, Patch & Flash (No File Needed)
        Card(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Read, patch & flash (no file needed)", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(
                    "Reads the live DCASX application flash over 32/8C, verifies its SHA-256 against known stock or canonically patched profiles, patches the speed-limit ceiling in memory, and writes back.",
                    fontSize = 12.sp,
                    color = MutedColor,
                    lineHeight = 18.sp,
                )
                Button(
                    onClick = {
                        runOp {
                            val res = vm.invokeFirmwareOp(
                                buildJsonObject {
                                    put("op", "firmware_read_flash")
                                    put("serial", identity.serial)
                                },
                            )
                            val file = res["file"]?.jsonPrimitive?.content ?: "dump.bin"
                            onNotice("Saved flash dump $file")
                            refreshDumps()
                        }
                    },
                    enabled = !working && !isE8000,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Download, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Read firmware from bike")
                }

                if (dumps.isNotEmpty()) {
                    HorizontalDivider(color = PaperColor)
                    Text("Saved flash dumps (${dumps.size})", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MutedColor)
                    dumps.forEach { entry ->
                        val isSelected = selectedDump?.file == entry.file
                        val badge = when (entry.matchState) {
                            "stock" -> "Stock (${entry.profileId})"
                            "patched" -> "Patched ${entry.currentSpeedRaw?.let { String.format(Locale.US, "%.2f km/h", it / 100.0) } ?: ""}"
                            else -> "Unrecognized"
                        }
                        OutlinedCard(
                            onClick = { if (!working) selectedDump = entry },
                            border = BorderStroke(if (isSelected) 2.dp else 1.dp, if (isSelected) PineColor else Color(0xFFD6DCD3)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(entry.file, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                                Text("v${entry.version} · Board ${entry.board ?: "?"} · $badge", fontSize = 12.sp, color = PineColor)
                                Text("SHA-256 ${entry.sha256.take(16)}… · ${entry.size} B", fontSize = 11.sp, color = MutedColor, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    selectedDump?.let { dump ->
                        val patchable = dump.matchState in setOf("stock", "patched") && dump.series == identity.modelSeries
                        OutlinedTextField(
                            value = speedText,
                            onValueChange = { speedText = it },
                            label = { Text("Speed limit ceiling (15–99 km/h)") },
                            singleLine = true,
                            enabled = !working && patchable,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            supportingText = {
                                Text(
                                    if (!patchable) "Selected dump cannot be speed-patched for this motor."
                                    else if (parsedSpeedRaw == null) "Enter 15.00..99.00 km/h (max 2 decimals)"
                                    else "Raw value: $parsedSpeedRaw",
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    parsedSpeedRaw?.let { raw ->
                                        confirm = ConfirmAction.PatchFlash(dump, raw, restoreStock = false)
                                    }
                                },
                                enabled = !working && patchable && parsedSpeedRaw != null && identity.masterRouting && (isEp800 || allowUnverified),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Default.SystemUpdate, null, Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Patch & Flash")
                            }
                            OutlinedButton(
                                onClick = { confirm = ConfirmAction.PatchFlash(dump, null, restoreStock = true) },
                                enabled = !working && patchable && dump.matchState == "patched" && identity.masterRouting && (isEp800 || allowUnverified),
                            ) {
                                Icon(Icons.Default.Restore, null, Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Restore stock")
                            }
                        }
                    }
                }
            }
        }

        // Card 2: Flash Firmware File (.dat / .bin)
        Card(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Flash firmware file (.dat / .bin)", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(
                    "Stage an external Shimano .dat or raw .bin D application image (and optional M companion) from device storage.",
                    fontSize = 12.sp,
                    color = MutedColor,
                    lineHeight = 18.sp,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { pickDLauncher.launch(arrayOf("*/*")) },
                        enabled = !working,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.FileOpen, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pick D image")
                    }
                    OutlinedButton(
                        onClick = { pickMLauncher.launch(arrayOf("*/*")) },
                        enabled = !working,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.FileOpen, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pick M (opt.)")
                    }
                }
                stagedD?.let { d ->
                    Text(
                        "D: ${d.kind} v${d.version} (compat v${d.compatibility}, board ${d.board ?: "?"})\nSHA-256 ${d.sha256.take(16)}…",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                stagedM?.let { m ->
                    Text(
                        "M: ${m.kind} v${m.version}\nSHA-256 ${m.sha256.take(16)}…",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Button(
                    onClick = { stagedD?.let { confirm = ConfirmAction.FileFlash(it, stagedM) } },
                    enabled = !working && stagedD != null && identity.masterRouting && (isEp800 || allowUnverified),
                    colors = ButtonDefaults.buttonColors(containerColor = PineColor),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.SystemUpdate, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Flash selected file")
                }
            }
        }
    }

    confirm?.let { action ->
        val (title, summary) = when (action) {
            is ConfirmAction.PatchFlash -> if (action.restoreStock) {
                "Restore stock speed limit?" to
                    "Motor SN: ${identity.serial}\nDump: ${action.dump.file}\nRestores original preamble (stock SHA-256) and flashes D over BLE."
            } else {
                "Patch and flash motor?" to
                    String.format(
                        Locale.US,
                        "Motor SN: %s\nDump: %s\nNew ceiling: %.2f km/h (%d raw)\n\nDo not power off the bike or close the app during flashing.",
                        identity.serial,
                        action.dump.file,
                        (action.speedRaw ?: 0) / 100.0,
                        action.speedRaw ?: 0,
                    )
            }
            is ConfirmAction.FileFlash -> "Flash external firmware?" to
                "Motor SN: ${identity.serial}\nD: ${action.dcas.version} (${action.dcas.sha256.take(12)}…)\nM: ${action.rx?.version ?: "unchanged (must match ${action.dcas.compatibility})"}\n\nDo not power off the bike or close the app during flashing."
        }
        AlertDialog(
            onDismissRequest = { confirm = null },
            icon = { Icon(Icons.Default.Warning, null, tint = Color(0xFF9C5100)) },
            title = { Text(title) },
            text = { Text(summary, fontSize = 13.sp, lineHeight = 19.sp) },
            confirmButton = {
                Button(
                    onClick = {
                        confirm = null
                        when (action) {
                            is ConfirmAction.PatchFlash -> runOp {
                                val res = vm.invokeFirmwareOp(
                                    buildJsonObject {
                                        put("op", "firmware_patch_flash")
                                        put("serial", identity.serial)
                                        put("dump_file", action.dump.file)
                                        put("action", if (action.restoreStock) "restore_stock" else "speed_limit")
                                        action.speedRaw?.let { put("speed_limit_raw", it) }
                                        put("allow_unverified_model", allowUnverified)
                                    },
                                )
                                val ok = res["flashed"]?.jsonPrimitive?.booleanOrNull == true
                                onNotice(if (ok) "Firmware flashed. Turn the bike off and on again." else "Flash completed.")
                            }
                            is ConfirmAction.FileFlash -> runOp {
                                val res = vm.invokeFirmwareOp(
                                    buildJsonObject {
                                        put("op", "firmware_flash_file")
                                        put("serial", identity.serial)
                                        put("dcas_file", action.dcas.file)
                                        action.rx?.let { put("rx_file", it.file) }
                                        put("allow_unverified_model", allowUnverified)
                                    },
                                )
                                val ok = res["flashed"]?.jsonPrimitive?.booleanOrNull == true
                                onNotice(if (ok) "Firmware flashed. Turn the bike off and on again." else "Flash completed.")
                            }
                        }
                    },
                ) { Text("Flash now") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

private fun parseSpeedRaw(text: String): Int? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    val dec = runCatching { BigDecimal(trimmed) }.getOrNull() ?: return null
    if (dec.scale() > 2) return null
    val scaled = dec.movePointRight(2)
    val raw = runCatching { scaled.intValueExact() }.getOrNull() ?: return null
    return raw.takeIf { it in 1500..9900 }
}

private fun parseDumpEntry(obj: JsonObject): DumpEntry? {
    val file = obj["file"]?.jsonPrimitive?.content ?: return null
    val sp = obj["speed_patch"] as? JsonObject
    val match = sp?.get("image_match") as? JsonObject
    val matchState = match?.get("state")?.jsonPrimitive?.content ?: "unrecognized"
    return DumpEntry(
        file = file,
        version = obj["version"]?.jsonPrimitive?.content ?: "?",
        compatibility = obj["compatibility_version"]?.jsonPrimitive?.content ?: "?",
        board = obj["board"]?.jsonPrimitive?.intOrNull,
        series = obj["series"]?.jsonPrimitive?.intOrNull ?: 0,
        size = obj["size"]?.jsonPrimitive?.intOrNull ?: 0,
        sha256 = obj["decoded_sha256"]?.jsonPrimitive?.content ?: "",
        matchState = matchState,
        profileId = match?.get("profile_id")?.jsonPrimitive?.content,
        currentSpeedRaw = match?.get("current_speed_raw")?.jsonPrimitive?.intOrNull,
        physicallyTested = match?.get("physically_tested")?.jsonPrimitive?.booleanOrNull ?: false,
    )
}

private fun parseStagedFile(file: String, obj: JsonObject): StagedFile {
    val sp = obj["speed_patch"] as? JsonObject
    val match = sp?.get("image_match") as? JsonObject
    return StagedFile(
        file = file,
        kind = obj["kind"]?.jsonPrimitive?.content ?: "?",
        version = obj["version"]?.jsonPrimitive?.content ?: "?",
        compatibility = obj["compatibility_version"]?.jsonPrimitive?.content ?: "?",
        board = obj["board"]?.jsonPrimitive?.intOrNull,
        series = obj["series"]?.jsonPrimitive?.intOrNull ?: 0,
        sha256 = obj["decoded_sha256"]?.jsonPrimitive?.content ?: "",
        speedState = match?.get("state")?.jsonPrimitive?.content,
        currentSpeedRaw = match?.get("current_speed_raw")?.jsonPrimitive?.intOrNull,
    )
}
