package app.plainoss.cranklink

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import app.plainoss.cranklink.shared.AppBackend
import app.plainoss.cranklink.shared.AppPhase
import app.plainoss.cranklink.shared.DemoBackup
import app.plainoss.cranklink.shared.DemoBike
import app.plainoss.cranklink.shared.SessionController

/** JNI sessions are thread-local: every native call stays on this one worker. */
object NativeCore {
    private var loaded = false
    fun ensureLoaded() {
        if (!loaded) {
            System.loadLibrary("cranklink_android")
            loaded = true
        }
    }
    external fun invoke(transport: Any, request: String, backupDir: String): String
}

/** [savedAt] is when the file was stored on this phone (written, or imported). */
data class BackupInfo(val setting: String, val before: String, val serial: String, val model: String, val savedAt: Long = 0)
data class FirmwareProgress(val stage: String, val done: Int, val total: Int)

private const val ACTION_USB_PERMISSION = "app.plainoss.cranklink.USB_PERMISSION"

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private sealed interface ActiveTransport {
        val instance: Any
        val isUsb: Boolean
        fun open()
        fun close()
    }

    private class BleTransport(val gatt: AndroidGatt) : ActiveTransport {
        override val instance: Any get() = gatt
        override val isUsb: Boolean get() = false
        override fun open() = gatt.open()
        override fun close() = gatt.close()
    }

    private class UsbTransport(val usb: AndroidUsb) : ActiveTransport {
        override val instance: Any get() = usb
        override val isUsb: Boolean get() = true
        override fun open() = usb.open()
        override fun close() = usb.close()
    }

    private val nativeDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val backupDir = File(application.filesDir, "backups").apply { mkdirs() }
    @Volatile private var activeTransport: ActiveTransport? = null
    private val _activeIsUsb = MutableStateFlow(false)
    val activeIsUsb = _activeIsUsb.asStateFlow()
    private val _usbAdapters = MutableStateFlow<List<UsbAdapter>>(emptyList())
    val usbAdapters = _usbAdapters.asStateFlow()
    /** A separate in-memory bike: demo operations can never reach JNI or Bluetooth. */
    private var demoBike = DemoBike(System::currentTimeMillis)
    private val demoBackups = MutableStateFlow<List<DemoBackup>>(emptyList())
    private val _demo = MutableStateFlow(false)
    val demo = _demo.asStateFlow()
    private val _nearby = MutableStateFlow<List<NearbyBike>>(emptyList())
    val nearby = _nearby.asStateFlow()
    private val _scanning = MutableStateFlow(false)
    val scanning = _scanning.asStateFlow()
    private val _notice = MutableStateFlow<String?>(null)
    val notice = _notice.asStateFlow()
    private val _firmwareProgress = MutableStateFlow<FirmwareProgress?>(null)
    val firmwareProgress = _firmwareProgress.asStateFlow()
    private val _backupFiles = MutableStateFlow<List<String>>(emptyList())
    private val _backupInfo = MutableStateFlow<Map<String, BackupInfo>>(emptyMap())
    /** The demo lists only its own in-memory backups, so they can be restored like a real bike's. */
    val backupFiles = combine(_backupFiles, demoBackups, _demo) { files, demoFiles, demo ->
        if (demo) demoFiles.map { it.file } else files
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val backupInfo = combine(_backupInfo, demoBackups, _demo) { info, demoFiles, demo ->
        if (demo) demoFiles.associate { it.file to BackupInfo(it.setting, it.before, DemoBike.SERIAL, "ep800-crg", it.savedAt) } else info
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    private val backupUpdates = Mutex()
    private data class CachedBackup(val modified: Long, val size: Long, val info: BackupInfo)
    private val backupCache = mutableMapOf<String, CachedBackup>()
    private var scanner: BleScanner? = null
    private var scanJob: Job? = null
    private var sessionJob: Job? = null
    private var disconnectQueued = false
    private var permissionReceiver: BroadcastReceiver? = null
    private val usbEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshUsbAdapters()
        }
    }

    private val backend = object : AppBackend {
        override suspend fun execute(request: JsonObject): JsonObject = withContext(nativeDispatcher) {
            val operation = request["op"]?.jsonPrimitive?.content
            // Backups remain available while disconnected, including APKs without native libraries.
            if (operation == "backups") {
                updateBackups()
                return@withContext buildJsonObject {
                    putJsonArray("backups") {
                        if (_demo.value) demoBike.backups.forEach { add(it.file) } else _backupFiles.value.forEach { add(it) }
                    }
                }
            }
            if (_demo.value) {
                val reply = demoBike.execute(request)
                demoBackups.value = demoBike.backups
                // Leaving the demo hands the session back the phone's real backup list.
                return@withContext if (operation == "disconnect") buildJsonObject {
                    put("disconnected", true)
                    putJsonArray("backups") { _backupFiles.value.forEach { add(it) } }
                } else reply
            }
            val transport = activeTransport
            if (transport == null && operation == "disconnect") {
                return@withContext buildJsonObject {
                    put("disconnected", true)
                    putJsonArray("backups") { _backupFiles.value.forEach { add(it) } }
                }
            }
            try {
                NativeCore.ensureLoaded()
                checkNotNull(transport) { "Choose a bike before connecting." }
                if (operation == "connect") transport.open()
                val reply = Json.parseToJsonElement(
                    NativeCore.invoke(transport.instance, request.toString(), backupDir.absolutePath),
                ).jsonObject
                reply["error"]?.let { error(it.jsonPrimitive.content) }
                reply["result"]?.jsonObject ?: error("The motor returned an empty result.")
            } catch (error: Throwable) {
                // Release any retained session before closing a healthy link.
                // Native failures may already have performed this cleanup.
                if (error !is LinkageError && transport != null) {
                    runCatching { NativeCore.invoke(transport.instance, "{\"op\":\"disconnect\"}", backupDir.absolutePath) }
                }
                transport?.close()
                if (error is LinkageError) throw IllegalStateException(
                    "This app build is missing native support. Install a complete APK for this device.", error,
                )
                throw error
            } finally {
                if (operation == "disconnect") {
                    transport?.close()
                    if (activeTransport === transport) {
                        activeTransport = null
                        _activeIsUsb.value = false
                    }
                }
                updateBackups()
            }
        }
    }
    val controller = SessionController(backend)

    init {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(getApplication(), usbEventsReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        refreshUsbAdapters()
        viewModelScope.launch { updateBackups() }
    }

    fun refreshUsbAdapters() {
        _usbAdapters.value = listSmPce02Adapters(getApplication())
    }

    fun scan() {
        stopScan()
        _notice.value = null
        _nearby.value = emptyList()
        scanner = BleScanner(getApplication(), { _nearby.value = it }, {
            _notice.value = it
            _scanning.value = false
        })
        _scanning.value = true
        try {
            scanner?.start()
            scanJob = viewModelScope.launch {
                delay(10_100)
                _scanning.value = false
            }
        } catch (error: Exception) {
            _scanning.value = false
            _notice.value = error.message ?: "Bluetooth scan failed."
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        scanner?.stop()
        scanner = null
        _scanning.value = false
    }

    fun connect(bike: NearbyBike, pin: String) {
        if (!canConnect()) return
        stopScan()
        _demo.value = false
        _activeIsUsb.value = false
        lateinit var transport: BleTransport
        val androidGatt = AndroidGatt(
            getApplication(),
            bike.address,
            pin,
            onProgressUpdate = { stage, done, total -> _firmwareProgress.value = FirmwareProgress(stage, done, total) },
            onDisconnected = { message -> transportLost(transport, message) },
        )
        transport = BleTransport(androidGatt)
        activeTransport = transport
        run { controller.connect() }
    }

    fun connectUsb(adapter: UsbAdapter) {
        if (!canConnect()) return
        val app = getApplication<Application>()
        val usbManager = app.getSystemService(UsbManager::class.java)
        if (usbManager == null) {
            _notice.value = "Android USB Host service is unavailable on this device."
            return
        }
        val device = usbManager.deviceList.values.firstOrNull { it.deviceId == adapter.deviceId && it.isSmPce02() }
        if (device == null) {
            refreshUsbAdapters()
            _notice.value = "SM-PCE02 adapter was not found. Check your USB-C OTG cable and try again."
            return
        }
        if (usbManager.hasPermission(device)) {
            startUsbSession(device)
            return
        }
        clearPermissionReceiver()
        val targetDeviceId = device.deviceId
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_USB_PERMISSION) return
                val grantedDevice = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (grantedDevice != null && grantedDevice.deviceId != targetDeviceId) return
                clearPermissionReceiver()
                refreshUsbAdapters()
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val target = grantedDevice ?: usbManager.deviceList.values.firstOrNull { it.deviceId == targetDeviceId && it.isSmPce02() }
                if (granted && target != null) {
                    startUsbSession(target)
                } else {
                    _notice.value = "Allow USB access to connect to the SM-PCE02 adapter."
                }
            }
        }
        permissionReceiver = receiver
        ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(
            app,
            targetDeviceId,
            Intent(ACTION_USB_PERMISSION).setPackage(app.packageName),
            flags,
        )
        usbManager.requestPermission(device, pending)
    }

    private fun startUsbSession(device: UsbDevice) {
        stopScan()
        _demo.value = false
        _notice.value = null
        _activeIsUsb.value = true
        lateinit var transport: UsbTransport
        val androidUsb = AndroidUsb(getApplication(), device) { message ->
            transportLost(transport, message)
        }
        transport = UsbTransport(androidUsb)
        activeTransport = transport
        run { controller.connect(master = false, transport = "usb") }
    }

    private fun clearPermissionReceiver() {
        val existing = permissionReceiver ?: return
        permissionReceiver = null
        runCatching { getApplication<Application>().unregisterReceiver(existing) }
    }

    fun startDemo() {
        if (!canConnect()) return
        stopScan()
        activeTransport?.close()
        activeTransport = null
        _activeIsUsb.value = false
        demoBike = DemoBike(System::currentTimeMillis)
        demoBackups.value = emptyList()
        _demo.value = true
        run { controller.connect() }
    }

    fun refresh() = run { controller.refresh() }
    /** With [disconnectAfterwards], disconnect only once every change is saved and verified. */
    fun commit(disconnectAfterwards: Boolean = false) = run {
        controller.commit()
        val saved = controller.state.value
        if (disconnectAfterwards && saved.phase == AppPhase.Ready && saved.staged.isEmpty() && saved.error == null) releaseSession()
    }
    fun restore(file: String) = run { controller.restore(file) }
    fun disconnect() = run { releaseSession() }

    /** Finish the bounded read/connect, then release master routing before closing GATT. */
    fun cancelConnection() {
        if (disconnectQueued || controller.state.value.phase !in setOf(AppPhase.Connecting, AppPhase.Reading)) return
        disconnectQueued = true
        val message = "Finishing the current operation before disconnecting…"
        _notice.value = message
        sessionJob = viewModelScope.launch {
            try {
                releaseSession()
            } finally {
                disconnectQueued = false
                if (_notice.value == message) _notice.value = null
            }
        }
    }
    fun showNotice(message: String?) { _notice.value = message }

    /** Debug-only firmware bridge helper; release APKs compile without debug-firmware JNI ops. */
    internal suspend fun invokeFirmwareOp(request: JsonObject, requiresBike: Boolean = true): JsonObject {
        var resetSession = false
        try {
            val result = withContext(nativeDispatcher) {
                NativeCore.ensureLoaded()
                val existing = activeTransport
                if (requiresBike) {
                    checkNotNull(existing) { "Connect a real bike before running firmware operations." }
                    check(!existing.isUsb) { "Firmware tools require a Bluetooth LE connection." }
                }
                val transportInstance = existing?.instance
                    ?: AndroidGatt(getApplication(), "00:00:00:00:00:00", "000000")
                try {
                    val reply = Json.parseToJsonElement(
                        NativeCore.invoke(transportInstance, request.toString(), backupDir.absolutePath),
                    ).jsonObject
                    reply["error"]?.let {
                        if (requiresBike) resetSession = true
                        error(it.jsonPrimitive.content)
                    }
                    val res = reply["result"]?.jsonObject ?: error("The motor returned an empty result.")
                    if (res["restart_bike"]?.jsonPrimitive?.booleanOrNull == true) {
                        resetSession = true
                    }
                    res
                } finally {
                    if (existing == null && transportInstance is AndroidGatt) transportInstance.close()
                }
            }
            return result
        } finally {
            _firmwareProgress.value = null
            if (resetSession) {
                runCatching { releaseSession() }
            }
            updateBackups()
        }
    }

    internal suspend fun stageFirmwareUri(uri: Uri, prefix: String): String = withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        val displayName = resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        val ext = if (displayName?.lowercase()?.endsWith(".dat") == true) ".dat" else ".bin"
        val bytes = resolver.openInputStream(uri)?.use {
            readBoundedBytes(it, 16 * 1024 * 1024, "Firmware file exceeds the 16 MiB limit.")
        } ?: error("Cannot open the selected firmware file.")
        val stagingDir = File(backupDir, "firmware-staging").apply { mkdirs() }
        val temporary = File.createTempFile("$prefix-", ".tmp", stagingDir)
        try {
            java.io.FileOutputStream(temporary).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            val file = File(stagingDir, "${temporary.name.removeSuffix(".tmp")}$ext")
            check(temporary.renameTo(file)) { "Could not stage firmware file." }
            file.name
        } finally {
            temporary.delete()
        }
    }

    private fun run(action: suspend () -> Unit) {
        if (sessionJob?.isActive == true) return
        sessionJob = viewModelScope.launch { action() }
    }

    private fun canConnect(): Boolean {
        if (sessionJob?.isActive == true || controller.state.value.phase != AppPhase.Disconnected) {
            _notice.value = "Disconnect the current session before choosing another bike."
            return false
        }
        return true
    }

    private suspend fun releaseSession() {
        val transport = activeTransport
        val demo = _demo.value
        try {
            controller.disconnect()
            // The demo bike has no logo screen to power-cycle out of.
            if (demo) controller.acknowledgeRestart()
        } finally {
            transport?.close()
            if (activeTransport === transport) {
                activeTransport = null
                _activeIsUsb.value = false
            }
            _demo.value = false
        }
    }

    private fun transportLost(transport: ActiveTransport, message: String) {
        viewModelScope.launch {
            // A busy operation handles its own uncertain result. Waiting also covers a loss
            // racing the last successful readback before that operation publishes Ready.
            sessionJob?.join()
            if (activeTransport !== transport || _demo.value || controller.state.value.phase != AppPhase.Ready) return@launch
            releaseSession()
            controller.dismissError() // A missing remote link can make protocol cleanup unconfirmable.
            _notice.value = if (transport.isUsb) {
                "SM-PCE02 USB connection lost. Reconnect to read your bike again. $message"
            } else {
                "Bluetooth link lost. Reconnect to read your bike again. $message"
            }
        }
    }

    private suspend fun updateBackups() = withContext(Dispatchers.IO) {
        backupUpdates.withLock {
            val files = backupDir.listFiles().orEmpty()
                .filter { it.isFile && validBackupName(it.name) }
                .sortedByDescending { it.lastModified() }
            val names = files.map { it.name }
            backupCache.keys.retainAll(names.toSet())
            val metadata = buildMap {
                files.forEach { file ->
                    val modified = file.lastModified()
                    val size = file.length()
                    val cached = backupCache[file.name]?.takeIf { it.modified == modified && it.size == size }
                    val info = cached?.info ?: readBackupInfo(file, size)?.copy(savedAt = modified)
                    if (info != null) {
                        backupCache[file.name] = CachedBackup(modified, size, info)
                        put(file.name, info)
                    } else backupCache.remove(file.name)
                }
            }
            // An unreadable file remains visible/exportable; only restore metadata is omitted.
            _backupFiles.value = names
            _backupInfo.value = metadata
        }
    }

    private fun readBackupInfo(file: File, size: Long): BackupInfo? {
        if (size !in 1..64 * 1024L) return null
        return runCatching {
            val bytes = file.inputStream().use { readBoundedBackup(it, 64 * 1024) }
            val json = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
            fun text(key: String): String {
                val value = json[key] as? JsonPrimitive ?: error("Missing backup metadata")
                require(value.isString && value.content.isNotBlank() && value.content.length <= 256)
                return value.content
            }
            require(text("format") in setOf("cranklink-setting-backup-v1", "esteps-setting-backup-v1"))
            val before = json["before"] as? JsonPrimitive ?: error("Missing original value")
            BackupInfo(
                setting = text("setting"),
                before = if (before is JsonNull) "unset" else before.content.also { require(it.length <= 256) },
                serial = text("serial"),
                model = text("settings_model"),
            )
        }.getOrNull()
    }

    fun importBackup(uri: Uri) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                val bytes = getApplication<Application>().contentResolver.openInputStream(uri)?.use {
                    readBoundedBackup(it)
                } ?: error("Cannot open the selected file.")
                Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
                val temporary = File.createTempFile("import-", ".tmp", backupDir)
                try {
                    java.io.FileOutputStream(temporary).use { stream ->
                        stream.write(bytes)
                        stream.fd.sync()
                    }
                    val file = File(backupDir, "${temporary.name.removeSuffix(".tmp")}.backup.json")
                    check(temporary.renameTo(file)) { "Could not store the imported backup." }
                } finally {
                    temporary.delete()
                }
            }
            updateBackups()
            controller.refreshBackups()
            _notice.value = "Backup imported. Its model and serial will be checked before restore."
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            _notice.value = error.message ?: "Could not import backup."
        }
    }

    fun exportBackup(file: String, uri: Uri) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) {
                require(!_demo.value) { "Demo backups stay in memory and can't be exported. Connect a real bike to export its backups." }
                require(file in _backupFiles.value) { "Unknown backup." }
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { output ->
                    File(backupDir, file).inputStream().use { it.copyTo(output) }
                } ?: error("Cannot write to the selected destination.")
            }
            _notice.value = "Backup exported."
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            _notice.value = error.message ?: "Could not export backup."
        }
    }

    override fun onCleared() {
        stopScan()
        clearPermissionReceiver()
        runCatching { getApplication<Application>().unregisterReceiver(usbEventsReceiver) }
        // Let any bounded native operation finish before closing a healthy
        // link: master routing / PC-link stop must be restored through that connection.
        // Outlive viewModelScope cancellation and wait for the controller's
        // operation lock before releasing master routing on its JNI worker.
        CoroutineScope(SupervisorJob() + nativeDispatcher).launch {
            try {
                releaseSession()
            } finally {
                nativeDispatcher.close()
            }
        }
    }

    private fun validBackupName(name: String): Boolean = name.length <= 240 &&
        name.endsWith(".backup.json") && !name.startsWith('.') &&
        name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-_" }

    /** InputStream.readNBytes is unavailable on Android 8; read at most one byte past the limit. */
    private fun readBoundedBackup(input: InputStream, limit: Int = 1024 * 1024): ByteArray =
        readBoundedBytes(
            input,
            limit,
            if (limit == 1024 * 1024) "Backup exceeds the 1 MiB limit." else "Backup metadata exceeds 64 KiB.",
        )

    private fun readBoundedBytes(input: InputStream, limit: Int, overflowMessage: String): ByteArray {
        val bytes = ByteArray(limit + 1)
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            if (count == 0) {
                val byte = input.read()
                if (byte < 0) break
                bytes[size++] = byte.toByte()
            } else size += count
        }
        require(size <= limit) { overflowMessage }
        return bytes.copyOf(size)
    }
}
