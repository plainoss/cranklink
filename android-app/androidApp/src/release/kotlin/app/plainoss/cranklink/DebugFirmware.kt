package app.plainoss.cranklink

import androidx.compose.runtime.Composable
import app.plainoss.cranklink.shared.MotorIdentity

internal const val DEBUG_FIRMWARE_ENABLED = false

@Composable
internal fun DebugFirmwareNavRow(enabled: Boolean, demo: Boolean, usb: Boolean = false, onOpen: () -> Unit) = Unit

@Composable
internal fun DebugFirmwareScreen(
    vm: AppViewModel,
    identity: MotorIdentity,
    busy: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onNotice: (String) -> Unit,
) = Unit
