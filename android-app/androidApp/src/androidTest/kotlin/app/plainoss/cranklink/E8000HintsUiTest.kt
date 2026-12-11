package app.plainoss.cranklink

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.plainoss.cranklink.shared.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class E8000HintsUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun e8000BluetoothLockedSettingsShowSingleGitHubOptionsLink() {
        val identity = MotorIdentity(
            model = "DU-E8000",
            serial = "010203040506",
            slot = 13,
            dcasVersion = "4.10.0.0",
            rxVersion = "4.10.0.0",
            modelSlug = "e8000",
            modelSeries = 0x12,
            masterRouting = false,
            transport = "ble",
        )
        val settings = listOf(
            TuningSetting(
                name = "destination",
                label = "Region & assist speed",
                section = "geometry",
                min = 0.0,
                max = 1.0,
                step = 1.0,
                choices = listOf("0", "1"),
                unit = "",
                writable = false,
                description = "Region-based assist-speed selection.",
                readOnlyReason = "Locked over Bluetooth (4.9.0+). Use SM-PCE02 USB-C OTG, or check GitHub.",
            ),
            TuningSetting(
                name = "tire-circumference",
                label = "Wheel circumference",
                section = "geometry",
                min = 1300.0,
                max = 3000.0,
                step = 1.0,
                choices = emptyList(),
                unit = "mm",
                writable = false,
                description = "Distance traveled per wheel revolution.",
                readOnlyReason = "Locked over Bluetooth (4.9.0+). Use SM-PCE02 USB-C OTG, or check GitHub.",
            ),
            TuningSetting(
                name = "mounting-angle",
                label = "Motor mounting angle",
                section = "geometry",
                min = 0.0,
                max = 90.0,
                step = 1.0,
                choices = emptyList(),
                unit = "°",
                writable = true,
                description = "Installation angle of the motor in the frame.",
            ),
        )
        val state = AppState(
            phase = AppPhase.Ready,
            identity = identity,
            settings = settings,
            values = mapOf(
                "destination" to "0",
                "tire-circumference" to "2180",
                "mounting-angle" to "0",
            ),
        )
        ui.runOnUiThread {
            ui.activity.setContent {
                CranklinkTheme {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        TuneScreen(
                            tuneSection = TuneSections.first { it.id == "geometry" },
                            state = state,
                            enabled = true,
                            onStage = { _, _ -> },
                            onPreview = { _, _ -> Result.success(null) },
                            onOpenRepo = {},
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("Available E8000 / E8080 settings").assertIsDisplayed()
        ui.onNodeWithText("SM-PCE02 USB required for locked settings").assertIsDisplayed()
        ui.onAllNodesWithText("More options on GitHub").assertCountEquals(1)
    }
}
