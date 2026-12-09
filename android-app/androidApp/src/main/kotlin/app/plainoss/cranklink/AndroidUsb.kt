package app.plainoss.cranklink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.plainoss.cranklink.shared.stripFtdiStatus
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

internal const val SM_PCE02_VID = 0x1E44
internal const val SM_PCE02_PID = 0x7151

data class UsbAdapter(
    val deviceId: Int,
    val deviceName: String,
    val productName: String?,
    val serial: String?,
    val hasPermission: Boolean,
)

internal fun UsbDevice.isSmPce02(): Boolean = vendorId == SM_PCE02_VID && productId == SM_PCE02_PID

internal fun listSmPce02Adapters(context: Context): List<UsbAdapter> {
    val manager = context.getSystemService(UsbManager::class.java) ?: return emptyList()
    return manager.deviceList.values
        .filter { it.isSmPce02() }
        .sortedBy { it.deviceId }
        .map { device ->
            val granted = manager.hasPermission(device)
            // On Android 10+, reading serialNumber without USB permission throws SecurityException.
            val serial = if (granted) runCatching { device.serialNumber }.getOrNull() else null
            val product = if (Build.VERSION.SDK_INT >= 21) runCatching { device.productName }.getOrNull() else null
            UsbAdapter(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                productName = product,
                serial = serial,
                hasPermission = granted,
            )
        }
}

/**
 * Synchronous FTDI USB bulk transport for SM-PCE02 over Android USB Host (OTG).
 * Matches `src/native_usb.rs` control sequence, endpoint validation, and error fencing.
 */
class AndroidUsb(
    private val context: Context,
    private val device: UsbDevice,
    private val onDisconnected: (String) -> Unit = {},
) {
    private val manager = context.getSystemService(UsbManager::class.java)
        ?: error("Android USB Host service is unavailable.")
    private val lock = Object()
    private val rxQueue = ArrayDeque<Byte>()
    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var inEndpoint: UsbEndpoint? = null
    private var outEndpoint: UsbEndpoint? = null
    private var receiverRegistered = false
    private var pumpThread: Thread? = null
    private var rxRequest: UsbRequest? = null
    private var closed = false
    private var detached = false
    private var fatalError: String? = null

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            val removed = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            if (removed?.deviceId == device.deviceId) {
                Log.w("Cranklink", "USB detach broadcast for ${device.deviceName}")
                failPump("SM-PCE02 USB adapter was disconnected (unplugged or lost USB power).", notifyCallback = true)
            }
        }
    }

    fun open() {
        require(device.isSmPce02()) { "Only SM-PCE02 1E44:7151 is supported." }
        require(manager.hasPermission(device)) { "USB permission required for SM-PCE02." }
        if (device.interfaceCount != 1) {
            error("Only single-interface FTDI adapters are supported.")
        }
        val iface = device.getInterface(0)
        if (iface.id != 0 || iface.alternateSetting != 0 || iface.interfaceClass != 255) {
            error("SM-PCE02 lacks the supported vendor interface 0/alternate 0.")
        }
        var bulkIn: UsbEndpoint? = null
        var bulkOut: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK || ep.maxPacketSize != PACKET_SIZE) {
                continue
            }
            if (ep.address == 0x81 && ep.direction == UsbConstants.USB_DIR_IN) {
                bulkIn = ep
            } else if (ep.address == 0x02 && ep.direction == UsbConstants.USB_DIR_OUT) {
                bulkOut = ep
            }
        }
        if (bulkIn == null || bulkOut == null) {
            error("SM-PCE02 lacks audited bulk endpoints 0x81/0x02 with 64-byte packets.")
        }

        val conn = manager.openDevice(device)
            ?: error("Could not open SM-PCE02 USB device. Unplug and reconnect it.")
        try {
            val raw = conn.rawDescriptors
            if (raw == null || raw.size < 14) {
                error("Could not read SM-PCE02 USB descriptor.")
            }
            val bcdDevice = ((raw[13].toInt() and 0xFF) shl 8) or (raw[12].toInt() and 0xFF)
            if (bcdDevice !in SUPPORTED_REVISIONS) {
                val rev = bcdDevice.toString(16).uppercase().padStart(4, '0')
                error("Unsupported FTDI revision $rev; no motor command sent.")
            }
            if (!conn.claimInterface(iface, true)) {
                error("Could not claim SM-PCE02 USB interface. Close other apps using the adapter.")
            }
            // Same reset/purge, 8N1, no flow control, 2 Mbaud, RTS, latency sequence as native_usb.rs.
            for ((request, value) in CONTROLS) {
                val rc = conn.controlTransfer(
                    UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT,
                    request,
                    value,
                    0,
                    null,
                    0,
                    CONTROL_TIMEOUT_MS,
                )
                if (rc < 0) {
                    val reqHex = request.toString(16).uppercase().padStart(2, '0')
                    val valHex = value.toString(16).uppercase().padStart(4, '0')
                    error("FTDI UART setup request $reqHex/$valHex failed ($rc).")
                }
            }
            if (synchronized(lock) { closed }) {
                runCatching { conn.releaseInterface(iface) }
                runCatching { conn.close() }
                return
            }
            ContextCompat.registerReceiver(
                context,
                detachReceiver,
                IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            val alreadyClosed = synchronized(lock) {
                receiverRegistered = true
                if (closed) {
                    true
                } else {
                    connection = conn
                    usbInterface = iface
                    inEndpoint = bulkIn
                    outEndpoint = bulkOut
                    false
                }
            }
            if (alreadyClosed) {
                unregisterReceiver()
                runCatching { conn.releaseInterface(iface) }
                runCatching { conn.close() }
                return
            }
            val thread = Thread({ runReceivePump(conn, bulkIn) }, "SM-PCE02 USB receive").apply {
                isDaemon = true
            }
            val shouldStart = synchronized(lock) {
                if (closed) {
                    false
                } else {
                    pumpThread = thread
                    true
                }
            }
            if (shouldStart) {
                Log.i("Cranklink", "Opened SM-PCE02 on ${device.deviceName}")
                thread.start()
            }
        } catch (t: Throwable) {
            runCatching { conn.releaseInterface(iface) }
            runCatching { conn.close() }
            unregisterReceiver()
            throw t
        }
    }

    private fun runReceivePump(conn: UsbDeviceConnection, ep: UsbEndpoint) {
        val req = UsbRequest()
        if (!req.initialize(conn, ep)) {
            runCatching { req.close() }
            failPump("Could not initialize SM-PCE02 USB receive request.", notifyCallback = true)
            return
        }
        val shouldRun = synchronized(lock) {
            if (closed || detached || fatalError != null) {
                false
            } else {
                rxRequest = req
                true
            }
        }
        if (!shouldRun) {
            runCatching { req.close() }
            return
        }
        val buffer = ByteBuffer.allocateDirect(TRANSFER_SIZE)
        val copy = ByteArray(TRANSFER_SIZE)
        var pending = false
        try {
            while (true) {
                synchronized(lock) {
                    if (closed || detached || fatalError != null) return
                }
                if (!pending) {
                    buffer.clear()
                    val queued = try {
                        req.queue(buffer)
                    } catch (t: Throwable) {
                        failPump("USB receive queue failed: ${t.message ?: "error"}", notifyCallback = true)
                        return
                    }
                    if (!queued) {
                        if (synchronized(lock) { closed || detached || fatalError != null }) return
                        failPump(classifyPumpFailure("queue"), notifyCallback = true)
                        return
                    }
                    pending = true
                }
                val completed = try {
                    conn.requestWait(PUMP_TIMEOUT_MS.toLong())
                } catch (_: TimeoutException) {
                    val stillAttached = manager.deviceList.containsKey(device.deviceName)
                    if (!stillAttached) {
                        failPump("SM-PCE02 USB adapter was disconnected (unplugged or lost USB power).", notifyCallback = true)
                        return
                    }
                    continue
                } catch (t: Throwable) {
                    failPump("USB receive failed: ${t.message ?: "error"}", notifyCallback = true)
                    return
                }
                if (completed == null) {
                    if (synchronized(lock) { closed || detached || fatalError != null }) return
                    failPump(classifyPumpFailure("wait"), notifyCallback = true)
                    return
                }
                if (completed !== req) continue
                pending = false
                synchronized(lock) {
                    if (closed || detached || fatalError != null) return
                }
                val count = buffer.position()
                if (count > 0) {
                    buffer.flip()
                    buffer.get(copy, 0, count)
                    val stripped = try {
                        stripFtdiStatus(copy, count)
                    } catch (t: Throwable) {
                        failPump(t.message ?: "FTDI UART line error", notifyCallback = true)
                        return
                    }
                    if (stripped.isEmpty()) continue
                    synchronized(lock) {
                        if (closed || fatalError != null) return
                        if (stripped.size > RECEIVE_LIMIT - rxQueue.size) {
                            fatalError = "USB receive queue exceeded 1 MiB; session stopped."
                            lock.notifyAll()
                            return
                        }
                        for (b in stripped) rxQueue.addLast(b)
                        lock.notifyAll()
                    }
                }
            }
        } finally {
            synchronized(lock) {
                if (rxRequest === req) rxRequest = null
            }
            if (pending) runCatching { req.cancel() }
            runCatching { req.close() }
        }
    }

    private fun classifyPumpFailure(stage: String): String {
        if (synchronized(lock) { closed || detached || fatalError != null }) {
            return "SM-PCE02 USB adapter was disconnected (unplugged or lost USB power)."
        }
        // Brief pause lets UsbHostManager process the kernel uevent before we check deviceList.
        runCatching { Thread.sleep(DISCONNECT_CHECK_MS) }
        val stillAttached = !synchronized(lock) { detached } && manager.deviceList.containsKey(device.deviceName)
        Log.w("Cranklink", "USB receive $stage failed on ${device.deviceName} (stillAttached=$stillAttached)")
        return if (stillAttached) {
            "SM-PCE02 USB connection was lost; check the USB-C OTG cable and phone battery."
        } else {
            "SM-PCE02 USB adapter was disconnected (unplugged or lost USB power)."
        }
    }

    private fun failPump(message: String, notifyCallback: Boolean) {
        val shouldNotify: Boolean
        synchronized(lock) {
            detached = true
            shouldNotify = notifyCallback && !closed && fatalError == null
            if (fatalError == null) fatalError = message
            lock.notifyAll()
        }
        if (shouldNotify) {
            onDisconnected(message)
        }
    }

    @Throws(IOException::class)
    fun read(maxLen: Int, timeoutMs: Int): ByteArray {
        val limit = maxLen.coerceAtLeast(0)
        if (limit == 0) return ByteArray(0)
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(1).toLong() * 1_000_000L
        synchronized(lock) {
            while (true) {
                fatalError?.let { throw IOException(it) }
                if (closed) throw IOException("SM-PCE02 USB adapter is closed.")
                if (rxQueue.isNotEmpty()) {
                    val take = minOf(limit, rxQueue.size)
                    val out = ByteArray(take)
                    for (i in 0 until take) {
                        out[i] = rxQueue.removeFirst()
                    }
                    return out
                }
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) return ByteArray(0)
                val waitMs = (remainingNs / 1_000_000L).coerceAtLeast(1L)
                runCatching { lock.wait(waitMs) }
            }
        }
    }

    @Throws(IOException::class)
    fun write(data: ByteArray, timeoutMs: Int): Int {
        if (data.isEmpty()) return 0
        val conn: UsbDeviceConnection
        val ep: UsbEndpoint
        synchronized(lock) {
            fatalError?.let { throw IOException(it) }
            if (closed) throw IOException("SM-PCE02 USB adapter is closed.")
            conn = connection ?: throw IOException("SM-PCE02 USB adapter is not open.")
            ep = outEndpoint ?: throw IOException("SM-PCE02 USB OUT endpoint is missing.")
        }
        val written = try {
            conn.bulkTransfer(ep, data, data.size, timeoutMs.coerceAtLeast(1))
        } catch (t: Throwable) {
            val reason = "USB write outcome uncertain: ${t.message ?: "bulkTransfer failed"}"
            synchronized(lock) {
                if (fatalError == null) fatalError = reason
                lock.notifyAll()
            }
            throw IOException(reason, t)
        }
        if (written != data.size) {
            val reason = "USB write outcome uncertain: wrote $written/${data.size} bytes"
            synchronized(lock) {
                if (fatalError == null) fatalError = reason
                lock.notifyAll()
            }
            throw IOException(reason)
        }
        return written
    }

    fun close() {
        val conn: UsbDeviceConnection?
        val iface: UsbInterface?
        val thread: Thread?
        val req: UsbRequest?
        synchronized(lock) {
            if (closed) return
            closed = true
            conn = connection
            iface = usbInterface
            thread = pumpThread
            req = rxRequest
            connection = null
            usbInterface = null
            inEndpoint = null
            outEndpoint = null
            pumpThread = null
            rxRequest = null
            rxQueue.clear()
            lock.notifyAll()
        }
        unregisterReceiver()
        runCatching { req?.cancel() }
        thread?.let { runCatching { it.join(250) } }
        if (conn != null && iface != null) {
            runCatching { conn.releaseInterface(iface) }
        }
        runCatching { conn?.close() }
    }

    private fun unregisterReceiver() {
        val shouldUnregister: Boolean
        synchronized(lock) {
            shouldUnregister = receiverRegistered
            receiverRegistered = false
        }
        if (shouldUnregister) {
            runCatching { context.unregisterReceiver(detachReceiver) }
        }
    }

    private companion object {
        const val PACKET_SIZE = 64
        const val TRANSFER_SIZE = PACKET_SIZE * 64
        const val RECEIVE_LIMIT = 1024 * 1024
        const val CONTROL_TIMEOUT_MS = 500
        const val PUMP_TIMEOUT_MS = 50
        const val DISCONNECT_CHECK_MS = 50L
        val SUPPORTED_REVISIONS = setOf(0x0400, 0x0600, 0x0A00, 0x1000)
        val CONTROLS = listOf(
            0 to 0,
            0 to 1,
            0 to 2,
            4 to 8,
            2 to 0,
            3 to 1,
            1 to 0x0202,
            9 to 2,
        )
    }
}
