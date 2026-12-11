package app.plainoss.cranklink

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import app.plainoss.cranklink.shared.settingPresentation
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AppSmokeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    /** The demo opens on Overview; settings live one tap away in its Tuning list. */
    private fun openDemoSection(title: String) {
        if (ui.onAllNodesWithText("I understand").fetchSemanticsNodes().isNotEmpty()) {
            ui.onNodeWithText("I understand").performClick()
        }
        ui.onNodeWithText("Open demo").performScrollTo().performClick()
        // A row stays disabled until the demo's settings are read.
        val row = hasText(title) and isEnabled()
        ui.waitUntil(5_000) { ui.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(row).performScrollTo().performClick()
    }

    @Test fun startupWarningRequiresAcknowledgmentAndRemembersIt() {
        val preferences = InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("safety", android.content.Context.MODE_PRIVATE)
        assertTrue(preferences.edit().clear().commit())
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("Changing bike settings may void your warranty or damage components. Proceed at your own risk.")
            .assertIsDisplayed()
        ui.onNodeWithText("Open demo").assertDoesNotExist()
        ui.onNodeWithText("I understand").assertIsDisplayed().performClick()
        ui.onNodeWithText("Open demo").assertExists()
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("Before you start").assertDoesNotExist()
        ui.onNodeWithText("Open demo").assertExists()
    }

    @Test fun systemBackConfirmsDisconnectWithoutLosingPendingEdits() {
        openDemoSection("Assist Profiles")
        ui.onAllNodesWithText("Peak torque").onFirst().performClick()
        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.onNode(hasSetTextAction()).performTextInput("55")
        ui.onNodeWithText("Stage change").performClick()
        // Back first leaves the section for Overview, keeping the staged edit.
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("1 change staged").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("1 pending change").assertIsDisplayed()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Disconnect bike?").assertIsDisplayed()
        ui.onNodeWithText("1 pending change will be discarded.").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("1 pending change").assertIsDisplayed()
        assertFalse(ui.activity.isFinishing)
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Disconnect", useUnmergedTree = true).performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("Open demo").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(ui.activity.isFinishing)
    }

    @Test fun explicitlyClosedGattCannotBeRevivedByAQueuedConnect() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val gatt = AndroidGatt(context, "00:00:00:00:00:00", "000000")
        gatt.close()
        val worker = Executors.newSingleThreadExecutor()
        try {
            for (operation in listOf({ gatt.open() }, { gatt.reopen() })) {
                val failure = worker.submit<Throwable?> { runCatching(operation).exceptionOrNull() }
                    .get(2, TimeUnit.SECONDS)
                assertTrue("An explicit close must fence queued connects before Bluetooth lookup", failure is IllegalStateException)
                assertTrue(failure?.message.orEmpty().contains("closed"))
            }
        } finally {
            worker.shutdownNow()
            gatt.close()
        }
    }

    @Test fun demoStagesReviewsAndAppliesWithoutBluetoothPermission() {
        openDemoSection("Assist Profiles")
        ui.onAllNodesWithText("Peak torque").onFirst().performClick()
        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.onNode(hasSetTextAction()).performTextInput("55")
        ui.onNodeWithText("Stage change").performClick()
        ui.onNodeWithText("1 pending change").assertIsDisplayed()
        ui.onNodeWithText("Review").performClick()
        ui.onNodeWithText("Review demo changes").assertIsDisplayed()
        ui.onNodeWithText("Apply in demo").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("1 pending change").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText("55 Nm").assertIsDisplayed()
        ui.onNodeWithText("DEMO").assertIsDisplayed()
    }

    @Test fun demoChangesRegionAndRaisesAssistSpeedOverBluetooth() {
        openDemoSection("Bike & Geometry")
        ui.waitUntil(5_000) { ui.onAllNodesWithText("Europe · max 25 km/h").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("25 km/h").performClick()
        ui.onNodeWithText("Range 15–32 km/h · increments of 1 km/h").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.onNode(hasSetTextAction()).performTextInput("32")
        // The editor names the region change before anything is staged.
        ui.onNodeWithText("Market region changes to United States · max 32 km/h to allow 32 km/h.").assertIsDisplayed()
        ui.onNodeWithText("Stage change").performClick()
        ui.onNodeWithText("2 pending changes").assertIsDisplayed()
        ui.onNodeWithText("Review").performClick()
        ui.onNodeWithText("Apply in demo").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("2 pending changes").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText("United States · max 32 km/h").assertIsDisplayed()
        ui.onNodeWithText("32 km/h").assertIsDisplayed()
    }

    @Test fun demoEditsPhysicalWattsAndKeepsUnitsThroughReviewAndReadback() {
        openDemoSection("Bike & Geometry")
        ui.waitUntil(5_000) { ui.onAllNodesWithText("Market region").fetchSemanticsNodes().isNotEmpty() }

        // The demo stores calibration as 15 tenths of a percent. Its card must
        // show the physical percentage, not the canonical backend number.
        ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("1.5%"))
        ui.onNodeWithText("1.5%").assertIsDisplayed()
        ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("13.5 W"))
        ui.onNodeWithText("13.5 W").assertIsDisplayed()
        val description = settingPresentation("light-output").description
        assertTrue("Light power needs an operator-facing description", description.isNotBlank())
        ui.onNodeWithText(description).assertIsDisplayed()
        ui.onNodeWithText("13.5 W").performClick()

        // Canonical 1350 must become an editable 13.5 W. A fractional-watt
        // change exercises conversion back to the integer backend encoding.
        ui.onNode(hasSetTextAction()).assertTextContains("13.5")
        ui.onNodeWithText("Range 1.35–27 W · increments of 0.01 W").assertIsDisplayed()
        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.onNode(hasSetTextAction()).performTextInput("13.75")
        ui.onNodeWithText("Stage change").performClick()
        ui.onNodeWithText("1 pending change").assertIsDisplayed()
        ui.onNodeWithText("13.75 W").assertIsDisplayed()
        ui.onNodeWithText("Review").performClick()
        ui.onNodeWithText("Review demo changes").assertIsDisplayed()
        ui.onNodeWithText("13.5 W  →  13.75 W").assertIsDisplayed()
        ui.onNodeWithText("Apply in demo").performClick()

        ui.waitUntil(5_000) { ui.onAllNodesWithText("1 pending change").fetchSemanticsNodes().isEmpty() }
        ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("13.75 W"))
        ui.onNodeWithText("13.75 W").assertIsDisplayed().performClick()
        // Reopening after applying reads the saved demo snapshot. This catches
        // double scaling and accidental storage of the display number itself.
        ui.onNode(hasSetTextAction()).assertTextContains("13.75")
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("DEMO").assertIsDisplayed()
    }

    @Test fun packagedNativeCoreLoadsAndRejectsOutOfScopeOperations() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.io.File(context.cacheDir, "jni-smoke-backups").apply { mkdirs() }
        val gatt = AndroidGatt(context, "00:00:00:00:00:00", "000000")
        NativeCore.ensureLoaded()
        val backups = Json.parseToJsonElement(NativeCore.invoke(gatt, "{\"op\":\"backups\"}", directory.absolutePath)).jsonObject
        assertTrue(backups.containsKey("result"))
        for (request in listOf("{\"op\":\"firmware\"}", "{\"op\":\"connect\",\"component\":\"RD-R8150\"}")) {
            val rejected = Json.parseToJsonElement(NativeCore.invoke(gatt, request, directory.absolutePath)).jsonObject
            assertTrue(rejected.containsKey("error"))
        }
        val disconnected = NativeCore.invoke(gatt, "{\"op\":\"connect\"}", directory.absolutePath)
        assertTrue(disconnected, Json.parseToJsonElement(disconnected).jsonObject.containsKey("error"))
        assertFalse(disconnected, disconnected.contains("NoSuchMethod"))
        gatt.close()
    }

    @Test fun welcomeAndErrorBannerOfferGitHubOptionsLink() {
        if (ui.onAllNodesWithText("I understand").fetchSemanticsNodes().isNotEmpty()) {
            ui.onNodeWithText("I understand").performClick()
        }
        ui.onNodeWithText("More options on GitHub").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Open demo").performScrollTo().performClick()
        val row = hasText("Bike & Geometry") and isEnabled()
        ui.waitUntil(5_000) { ui.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(row).performScrollTo().performClick()
        ui.runOnIdle {
            val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[AppViewModel::class.java]
            vm.controller.stage("destination", "99")
        }
        ui.onNodeWithText("More options on GitHub").assertIsDisplayed()
    }
}
