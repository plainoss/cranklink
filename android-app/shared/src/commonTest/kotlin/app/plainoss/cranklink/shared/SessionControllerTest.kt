package app.plainoss.cranklink.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SessionControllerTest {
    @Test
    fun normalRoutingAllowsE8000RegionAndWheelAndRestrictsOtherWrites() = runTest {
        val snapshot = e600xFixture(0x12, "e8000", "4.8.0.0")
            .withIdentity("model_name", JsonPrimitive("DU-E8000"))
            .withIdentity("master_routing", JsonPrimitive(false))
        val backend = FakeBackend(snapshot)
        val controller = SessionController(backend)
        controller.connect(master = false)
        assertEquals("false", backend.requests.first().string("master"))
        controller.stage("lamp", "1")
        assertTrue(controller.state.value.staged.isEmpty())
        controller.stage("tire-circumference", "2300")
        controller.stage("mounting-angle", "10")
        assertEquals("2300", controller.state.value.staged["tire-circumference"])
        assertEquals("10", controller.state.value.staged["mounting-angle"])
        controller.commit()
        assertEquals("false", backend.requests.single { it.string("op") == "commit" }.string("master"))

        // e8000-pre41 also allows wheel circumference and mounting angle, but blocks lamp
        val pre41Snapshot = e600xFixture(0x12, "e8000-pre41", "4.0.1.0")
            .withIdentity("model_name", JsonPrimitive("DU-E8000"))
            .withIdentity("master_routing", JsonPrimitive(false))
        val pre41Controller = SessionController(FakeBackend(pre41Snapshot))
        pre41Controller.connect(master = false)
        pre41Controller.stage("tire-circumference", "2250")
        pre41Controller.stage("mounting-angle", "15")
        assertEquals("2250", pre41Controller.state.value.staged["tire-circumference"])
        assertEquals("15", pre41Controller.state.value.staged["mounting-angle"])
        pre41Controller.stage("lamp", "1")
        assertFalse(pre41Controller.state.value.staged.containsKey("lamp"))
    }

    @Test
    fun defaultConnectKeepsConservativeMasterRouting() = runTest {
        val backend = FakeBackend()
        SessionController(backend).connect()
        assertEquals("true", backend.requests.first().string("master"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellingQueuedDisconnectStillWaitsForTheSaveAndReleasesTheSession() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("lamp", "1")
        val saving = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        val cleanedUp = CompletableDeferred<Unit>()
        backend.handler = { request ->
            when (request.string("op")) {
                "commit" -> { saving.complete(Unit); finishSave.await(); null }
                "disconnect" -> { delay(1); cleanedUp.complete(Unit); null }
                else -> null
            }
        }
        val save = launch { controller.commit() }
        saving.await()
        val disconnect = launch { controller.disconnect() }
        runCurrent()
        disconnect.cancel()
        runCurrent()
        assertFalse(cleanedUp.isCompleted)
        assertEquals(AppPhase.Saving, controller.state.value.phase)
        finishSave.complete(Unit)
        save.join()
        disconnect.join()
        assertTrue(cleanedUp.isCompleted)
        assertEquals("1", backend.snapshot["snapshot"]!!.jsonObject["values"]!!.jsonObject["lamp"]!!.jsonObject.string("value"))
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        assertEquals(1, backend.requests.count { it.string("op") == "commit" })
        assertEquals(1, backend.requests.count { it.string("op") == "disconnect" })
    }

    @Test
    fun disconnectAfterMasterRoutingAsksForARestart() = runTest {
        val controller = SessionController(FakeBackend(fixture().withIdentity("master_routing", JsonPrimitive(true))))
        controller.connect()
        assertTrue(controller.state.value.identity!!.masterRouting)
        assertFalse(controller.state.value.restartBike)
        controller.disconnect()
        assertTrue(controller.state.value.restartBike)
        controller.acknowledgeRestart()
        assertFalse(controller.state.value.restartBike)
    }

    @Test
    fun failedOperationAfterMasterRoutingAsksForARestart() = runTest {
        val backend = FakeBackend(fixture().withIdentity("master_routing", JsonPrimitive(true)))
        val controller = SessionController(backend)
        controller.connect()
        backend.handler = { request -> if (request.string("op") == "read") error("timeout") else null }
        controller.refresh()
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        assertTrue(controller.state.value.restartBike)
        backend.handler = null
        controller.connect()
        assertFalse(controller.state.value.restartBike)
    }

    @Test
    fun disconnectWithoutMasterRoutingNeedsNoRestart() = runTest {
        val controller = SessionController(FakeBackend(fixture().withIdentity("master_routing", JsonPrimitive(false))))
        controller.connect(master = false)
        controller.disconnect()
        assertFalse(controller.state.value.restartBike)
    }

    @Test
    fun disconnectAfterAFailedConnectKeepsTheFailureReason() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        backend.handler = { request ->
            if (request.string("op") == "connect") error("this bike reports a Di2 shifting system") else null
        }
        controller.connect()
        controller.disconnect()
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        assertEquals("this bike reports a Di2 shifting system", controller.state.value.error)
        assertEquals(1, backend.requests.count { it.string("op") == "disconnect" })
    }

    @Test
    fun cancelledOperationsCompleteCleanupBeforeReturning() = runTest {
        for (operation in listOf("connect", "read", "commit", "restore")) {
            val backend = FakeBackend().apply { backups = listOf("test.backup.json") }
            val controller = SessionController(backend)
            if (operation != "connect") controller.connect()
            if (operation == "commit") controller.stage("lamp", "1")
            val entered = CompletableDeferred<Unit>()
            val cleanedUp = CompletableDeferred<Unit>()
            backend.handler = { request ->
                when (request.string("op")) {
                    operation -> {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    "disconnect" -> {
                        // Cleanup must finish even though its caller was cancelled.
                        delay(1)
                        cleanedUp.complete(Unit)
                        null
                    }
                    else -> null
                }
            }
            val job = launch {
                when (operation) {
                    "connect" -> controller.connect()
                    "read" -> controller.refresh()
                    "commit" -> controller.commit()
                    "restore" -> controller.restore("test.backup.json")
                }
            }
            entered.await()
            job.cancelAndJoin()
            assertTrue(job.isCancelled, operation)
            assertTrue(cleanedUp.isCompleted, "$operation left the native session open")
            assertEquals(1, backend.requests.count { it.string("op") == "disconnect" }, operation)
            assertEquals(AppPhase.Disconnected, controller.state.value.phase, operation)
            assertTrue(controller.state.value.staged.isEmpty(), operation)
            assertEquals(null, controller.state.value.identity, operation)
        }
    }

    @Test
    fun e8000RegionSelectionUsesItsOwnFirmwareBoundaryAndSpeedLabels() {
        for ((version, slug) in listOf("4.0.99.0" to "e8000-pre41", "4.1.0.0" to "e8000", "4.6.0.0" to "e8000")) {
            val identity = e600xFixture(0x12, slug, version)["identity"]!!.jsonObject
            assertEquals(slug, TuningRules.parseIdentity(identity).modelSlug)
            val specs = JsonArray(listOf(schema("destination", 0, 1, choices = listOf(0, 1))))
            if (slug == "e8000") {
                assertEquals(listOf("0", "1"), TuningRules.parseSchema(specs, slug).single().choices)
            } else assertFailsWith<IllegalArgumentException> { TuningRules.parseSchema(specs, slug) }
        }
        assertEquals("Europe · 25 km/h", formatSettingValue("destination", "0", "e8000"))
        assertEquals("United States · 32 km/h", formatSettingValue("destination", "1", "e8000"))
        assertEquals("Region & assist speed", settingPresentation("destination", "e8000").label)
    }

    @Test
    fun newE600xIdentitiesSelectTheirFirmwareBoundSchema() {
        for ((series, name, version, slug) in listOf(
            MotorCase(0x0a, "DU-E6001", "3.0.0.0", "e6001"),
            MotorCase(0x0c, "DU-E6050", "3.9.0.0", "e6001"),
            MotorCase(0x15, "DU-E6002", "3.2.99.0", "e6002-pre33"),
            MotorCase(0x15, "DU-E6012", "3.3.0.0", "e6002"),
            MotorCase(0x15, "DU-E6002", "3.10.0.0", "e6002"),
            MotorCase(0x15, "DU-E6002", "4.0.0.0", "e6002"),
        )) {
            val identity = e600xFixture(series, slug, version)
                .withIdentity("model_name", JsonPrimitive(name))["identity"]!!.jsonObject
            assertEquals(slug, TuningRules.parseIdentity(identity).modelSlug)
            assertEquals(name, TuningRules.parseIdentity(identity).model)
            assertFailsWith<IllegalArgumentException> {
                TuningRules.parseIdentity(JsonObject(identity + ("model_unit" to JsonPrimitive(1))))
            }
        }
        for ((version, slug) in listOf("3.2.0.0" to "e6002", "3.3.0.0" to "e6002-pre33")) {
            assertFailsWith<IllegalArgumentException> {
                TuningRules.parseIdentity(e600xFixture(0x15, slug, version)["identity"]!!.jsonObject)
            }
        }
        for (version in listOf("", "3.3", "+3.3.0.0", "3.3.0.x", "65536.0.0.0")) {
            assertFailsWith<IllegalArgumentException> {
                TuningRules.parseIdentity(e600xFixture(0x15, "e6002", version)["identity"]!!.jsonObject)
            }
        }
    }

    @Test
    fun e600xHardwareBoundsAndRegionOnlySavesStayWithinTheReportedSchema() = runTest {
        for ((series, slug, version) in listOf(
            Triple(0x0a, "e6001", "3.0.0.0"), Triple(0x0c, "e6001", "3.9.0.0"),
            Triple(0x15, "e6002-pre33", "3.2.0.0"), Triple(0x15, "e6002", "3.3.0.0"),
        )) {
            val backend = FakeBackend(e600xFixture(series, slug, version))
            val controller = SessionController(backend)
            controller.connect()
            assertEquals(AppPhase.Ready, controller.state.value.phase)
            assertTrue(backend.requests.single().bool("master"))
            val settings = controller.state.value.settings
            assertEquals(if (slug == "e6002") 4 else 3, settings.size)
            assertEquals(2000.0, settings.single { it.name == "tire-circumference" }.min)
            assertEquals(2400.0, settings.single { it.name == "tire-circumference" }.max)
            assertEquals(45.0, settings.single { it.name == "mounting-angle" }.max)
            assertEquals(listOf("0", "1"), settings.single { it.name == "lamp" }.choices)
            assertFalse(settings.any { it.name == "speed-limit" || it.name.startsWith("profile") })
            if (slug == "e6002") {
                controller.stage("destination", "3")
                assertTrue(controller.state.value.staged.isEmpty())
                controller.stage("destination", "4")
                assertEquals(mapOf("destination" to "4"), controller.state.value.staged)
                controller.commit()
                assertEquals("4", controller.state.value.values["destination"])
                assertEquals(setOf("destination"), backend.requests.single { it.string("op") == "commit" }["changes"]!!.jsonObject.keys)
            } else {
                assertFailsWith<IllegalArgumentException> {
                    TuningRules.parseSchema(JsonArray(listOf(schema("destination", 0, 4))), slug)
                }
            }
            assertEquals(null, TuningRules.speedRange(slug, 1))
        }
    }

    @Test
    fun marketPresentationUsesTheBackupOrLiveMotorModelWithoutInventingCutoffs() {
        assertEquals(listOf("Europe (EU)", "United States (US)", "Korea"),
            listOf("0", "1", "4").map { formatSettingValue("destination", it, "e6002") })
        assertFalse(settingPresentation("destination", "e6002").description.contains("speed", ignoreCase = true))
        assertEquals("Region 4 · max 25 km/h", formatSettingValue("destination", "4", "ep800-crg"))
        assertEquals("Europe · max 25 km/h", formatSettingValue("destination", "0", "ep800-crg"))
        assertEquals("United States · max 32 km/h", formatSettingValue("destination", "1", "ep800-crg"))
        assertEquals("Japan · max 24 km/h", formatSettingValue("destination", "2", "ep801"))
        assertEquals("US Class 3 · max 45 km/h", formatSettingValue("destination", "5", "ep801"))
        assertEquals("Region 4", formatSettingValue("destination", "4"))
    }

    @Test
    fun modernTorqueUsesOnlyVerifiedFactoryTablesAndModeSubsets() {
        val raw = JsonArray(listOf(
            schema("profile1.eco.torque", 20, 85),
            schema("profile1.trail.torque", 20, 85),
            schema("profile1.boost.torque", 20, 85),
        ))
        for ((maximum, eco, boost) in listOf(Triple(85, "70", "34"), Triple(50, "43", "27"))) {
            val bounds = buildJsonObject { put("torque_minimum", 20); put("torque_maximum", maximum) }
            val byName = TuningRules.parseSchema(raw, "ep801", bounds).associateBy { it.name }
            assertEquals(eco, TuningRules.validate(byName.getValue("profile1.eco.torque"), eco))
            assertEquals(boost, TuningRules.validate(byName.getValue("profile1.boost.torque"), boost))
            assertFailsWith<IllegalArgumentException> {
                TuningRules.validate(byName.getValue("profile1.eco.torque"), maximum.toString())
            }
            assertFailsWith<IllegalArgumentException> {
                TuningRules.validate(byName.getValue("profile1.boost.torque"), "20")
            }
        }
        for ((minimum, maximum) in listOf(25 to 80, 20 to 80, 20 to 100)) {
            val bounds = buildJsonObject { put("torque_minimum", minimum); put("torque_maximum", maximum) }
            val parsed = TuningRules.parseSchema(raw, "ep801", bounds)
            assertTrue(parsed.all { !it.writable && it.choices.isEmpty() })
        }
        val legacy = TuningRules.parseIdentity(fixture()["identity"]!!.jsonObject)
        TuningRules.validateCombination(legacy, mapOf("torque-minimum" to "25", "torque-maximum" to "80"),
            mapOf("profile1.trail.torque" to "49"))
    }

    @Test
    fun region3Enforces400WMaximumPowerLimitDuringStageAndPreview() = runTest {
        val backend = FakeBackend(fixture(
            extraSchema = listOf(
                schema("max-power.eco", 100, 600),
                schema("max-power.trail", 100, 600),
                schema("max-power.boost", 100, 600),
            ),
            extraValues = mapOf(
                "destination" to "0",
                "max-power.eco" to "250",
                "max-power.trail" to "400",
                "max-power.boost" to "500",
            ),
        ))
        val controller = SessionController(backend)
        controller.connect()

        // Choosing Region 3 while boost power is 500 W must fail in preview and stage.
        val previewError = controller.preview("destination", "3").exceptionOrNull()
        assertNotNull(previewError)
        assertTrue(previewError.message.orEmpty().contains("400 W"))
        controller.stage("destination", "3")
        assertTrue(controller.state.value.staged.isEmpty())
        assertTrue(controller.state.value.error.orEmpty().contains("400 W"))

        // Lowering boost power to 400 W allows staging Region 3.
        controller.stage("max-power.boost", "400")
        controller.stage("destination", "3")
        assertEquals(mapOf("max-power.boost" to "400", "destination" to "3"), controller.state.value.staged)
        assertEquals(null, controller.state.value.error)

        // Raising any max-power.* above 400 W while Region 3 is active is refused.
        controller.stage("max-power.trail", "450")
        assertFalse("max-power.trail" in controller.state.value.staged)
        assertTrue(controller.state.value.error.orEmpty().contains("400 W"))

        // Committing with max-power.boost = 400 W and destination = 3 succeeds.
        controller.commit()
        assertEquals("3", controller.state.value.values["destination"])
        assertEquals("400", controller.state.value.values["max-power.boost"])

        // When Region 3 is already live on the bike, raising max-power.eco above 400 W is rejected.
        controller.stage("max-power.eco", "450")
        assertTrue(controller.state.value.staged.isEmpty())
        assertTrue(controller.state.value.error.orEmpty().contains("400 W"))
    }

    @Test
    fun liveModernConstraintsProvideDiscreteChoicesWithoutExposingFactorySettings() = runTest {
        val raw = JsonArray(listOf(schema("profile1.eco.torque", 20, 85), schema("profile1.boost.torque", 20, 85),
            schema("profile1.trail.character", 0, 14)))
        val bounds = buildJsonObject { put("torque_minimum", 20); put("torque_maximum", 50) }
        val settings = TuningRules.parseSchema(raw, "ep801", bounds)
        assertEquals(listOf("20", "24", "27", "30", "33", "36", "40", "43"), settings[0].choices)
        assertEquals(listOf("27", "30", "33", "36", "40", "43", "46", "50"), settings[1].choices)
        assertTrue(settings.all { it.writable })
        assertFailsWith<IllegalArgumentException> { TuningRules.validate(settings[0], "50") }
        for (constraints in listOf(null, buildJsonObject { put("torque_minimum", 25); put("torque_maximum", 80) })) {
            val unsupported = TuningRules.parseSchema(raw, "ep801", constraints)
            assertFalse(unsupported[0].writable)
            assertFalse(unsupported[1].writable)
            assertTrue(unsupported[2].writable, "unknown torque limits must not disable other controls")
        }
        val base = fixture(extraSchema = listOf(schema("profile1.eco.torque", 20, 85)),
            extraValues = mapOf("profile1.eco.torque" to "20"))
            .withIdentity("model_series", JsonPrimitive(0x35)).withIdentity("settings_model", JsonPrimitive("ep801"))
        val controller = SessionController(FakeBackend(JsonObject(base + ("constraints" to bounds))))
        controller.connect()
        assertEquals(AppPhase.Ready, controller.state.value.phase)
        assertFalse(controller.state.value.settings.any { it.name.startsWith("torque-") })
        controller.stage("profile1.eco.torque", "50")
        assertTrue(controller.state.value.staged.isEmpty())
        controller.stage("profile1.eco.torque", "43")
        assertEquals(mapOf("profile1.eco.torque" to "43"), controller.state.value.staged)
    }

    @Test
    fun connectsOnlyToVerifiedMotorAndScalesWireSchema() = runTest {
        val controller = SessionController(FakeBackend())
        controller.connect()
        val state = controller.state.value
        assertEquals(AppPhase.Ready, state.phase)
        assertEquals("010203040506", state.identity?.serial)
        val speed = state.settings.single { it.name == "speed-limit" }
        assertEquals(15.0, speed.min)
        assertEquals(32.0, speed.max)
        assertEquals(1.0, speed.step)
        assertEquals("25", state.values["speed-limit"])
    }

    @Test
    fun componentIdentityAndUnknownSchemaAreRejected() = runTest {
        val component = fixture().withIdentity("model_unit", JsonPrimitive(1))
        val componentController = SessionController(FakeBackend(component))
        componentController.connect()
        assertEquals(AppPhase.Disconnected, componentController.state.value.phase)
        assertNotNull(componentController.state.value.error)

        val unknownSchema = fixture().withSchema(schema("derailleur-adjustment", -10, 10))
        val unknownController = SessionController(FakeBackend(unknownSchema))
        unknownController.connect()
        assertEquals(AppPhase.Disconnected, unknownController.state.value.phase)
        assertTrue(unknownController.state.value.values.isEmpty())
    }

    @Test
    fun incompleteSnapshotAndMismatchedSchemaCannotBecomeWritable() = runTest {
        val incomplete = fixture().withSnapshotValues(emptyMap())
        val controller = SessionController(FakeBackend(incomplete))
        controller.connect()
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        controller.stage("lamp", "1")
        assertTrue(controller.state.value.staged.isEmpty())

        val mismatched = SessionController(FakeBackend(fixture().withIdentity("settings_model", JsonPrimitive("ep801"))))
        mismatched.connect()
        assertEquals(AppPhase.Disconnected, mismatched.state.value.phase)
    }

    @Test
    fun stageRejectsOutOfScopeUnavailableReadonlyAndInvalidValues() = runTest {
        val backend = FakeBackend(fixture(extraSchema = listOf(
            schema("mounting-angle", 0, 60, readOnly = true),
            schema("lighting-time", 0, 180),
        ), extraValues = mapOf("mounting-angle" to "0"), unavailable = mapOf("lighting-time" to "unsupported")))
        val controller = SessionController(backend)
        controller.connect()
        for ((name, value) in listOf(
            "shifting-system" to "1", "firmware" to "1", "mounting-angle" to "2",
            "lighting-time" to "30", "lamp" to "7", "speed-limit" to "25.5", "speed-limit" to "NaN",
        )) {
            controller.stage(name, value)
            assertTrue(controller.state.value.staged.isEmpty(), "$name=$value must not be staged")
            assertNotNull(controller.state.value.error)
        }
        assertFalse(backend.requests.any { it.string("op") == "commit" })
    }

    @Test
    fun stagesOnlyChangesAndDiscardNeverWrites() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("lamp", "1.0")
        assertEquals(mapOf("lamp" to "1"), controller.state.value.staged)
        controller.stage("lamp", "0.0")
        assertTrue(controller.state.value.staged.isEmpty())
        controller.stage("lamp", "1")
        controller.discard()
        assertTrue(controller.state.value.staged.isEmpty())
        assertEquals(listOf("connect"), backend.requests.map { it.string("op") })
    }

    @Test
    fun speedUsesSelectedRegionAndCommitOrdersDestinationFirst() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("lamp", "1")
        controller.stage("destination", "1")
        controller.stage("speed-limit", "32")
        controller.commit()
        val request = backend.requests.single { it.string("op") == "commit" }
        assertEquals("010203040506", request.string("serial"))
        assertEquals("destination", (request["changes"] as JsonObject).keys.first())
        assertEquals("32", controller.state.value.values["speed-limit"])
        assertTrue(controller.state.value.staged.isEmpty())
        assertEquals(AppPhase.Ready, controller.state.value.phase)
    }

    @Test
    fun speedOutsideTheRegionStagesACompatibleRegionAndUndoRestoresIt() = runTest {
        val controller = SessionController(FakeBackend())
        controller.connect()
        controller.stage("speed-limit", "32")
        assertEquals(mapOf("speed-limit" to "32", "destination" to "1"), controller.state.value.staged)
        assertEquals(null, controller.state.value.error)
        assertTrue(controller.state.value.status.startsWith("Market region changes to United States"))
        // Undoing the speed also undoes the region change only it needed.
        controller.stage("speed-limit", "25")
        assertTrue(controller.state.value.staged.isEmpty())

        // A region the user chose stays, even when the speed later moves.
        controller.stage("destination", "0")
        controller.stage("speed-limit", "30")
        controller.stage("speed-limit", "20")
        assertEquals(mapOf("destination" to "0", "speed-limit" to "20"), controller.state.value.staged)
    }

    @Test
    fun aLockedRegionIsNeverStagedOnTheRidersBehalf() = runTest {
        // Without master routing the region can't be written, so a faster speed
        // must not pull in a region change that Save would then reject.
        val controller = SessionController(FakeBackend(fixture().withIdentity("master_routing", JsonPrimitive(false))))
        controller.connect(master = false)
        controller.stage("speed-limit", "32")
        assertTrue(controller.state.value.staged.isEmpty())
        assertEquals("Market region can't be changed over Bluetooth, so assist speed must stay within 15–25 km/h. Connect a wired SM-PCE02 USB adapter via USB-C OTG to change region.",
            controller.state.value.error)
        assertEquals(25.0, controller.state.value.reachableSpeedMax())
        controller.stage("speed-limit", "20")
        assertEquals(mapOf("speed-limit" to "20"), controller.state.value.staged)
        controller.stage("destination", "1")
        assertTrue(controller.state.value.error!!.startsWith("Market region can't be changed over this Bluetooth connection"))
    }

    @Test
    fun decimalStepsFormatWithoutFloatingPointTails() {
        assertEquals("33.38", formatNumber(15 + 1838 * 0.01))
        assertEquals("25", formatNumber(25.0))
        assertEquals("-5", formatNumber(-5.0))
        assertEquals("13.75", formatNumber(13.75))
    }

    @Test
    fun regionChangeFitsTheAssistSpeedIntoItsRange() = runTest {
        val controller = SessionController(FakeBackend())
        controller.connect()
        controller.stage("destination", "1")
        controller.stage("speed-limit", "32")
        controller.stage("destination", "0")
        assertEquals(mapOf("destination" to "0"), controller.state.value.staged)
        assertEquals(null, controller.state.value.error)
        controller.stage("destination", "1")
        controller.stage("speed-limit", "19")
        controller.stage("destination", "0")
        assertEquals(mapOf("destination" to "0", "speed-limit" to "19"), controller.state.value.staged)
        controller.stage("speed-limit", "15")
        controller.stage("destination", "1")
        assertEquals(mapOf("destination" to "1", "speed-limit" to "19"), controller.state.value.staged)
        assertTrue(controller.state.value.status.startsWith("Assist speed changes to 19 km/h"))
    }

    @Test
    fun commitFailureInvalidatesStaleStateAndFindsNewBackups() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("lamp", "1")
        backend.handler = { request ->
            if (request.string("op") == "commit") {
                backend.backups = listOf("tx.001.backup.json")
                error("batch stopped; one earlier operation remains applied")
            }
            null
        }
        controller.commit()
        val failed = controller.state.value
        assertEquals(AppPhase.Disconnected, failed.phase)
        assertEquals(null, failed.identity)
        assertTrue(failed.values.isEmpty())
        assertTrue(failed.staged.isEmpty())
        assertEquals(listOf("tx.001.backup.json"), failed.backups)
        assertTrue(failed.status.contains("may remain applied"))
        controller.commit()
        assertEquals(1, backend.requests.count { it.string("op") == "commit" })
    }

    @Test
    fun stoppedBatchReportsWhichChangesReachedTheBike() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("lamp", "1")
        controller.stage("destination", "4")
        backend.handler = { request ->
            if (request.string("op") == "commit") {
                error("batch stopped at operation 2; 1 completed operations remain applied; inspect /data/backups/tx.journal: BLE response timeout or notification overflow")
            }
            null
        }
        controller.commit()
        // The region is sent first, so the lamp is the second operation.
        assertEquals("1 of 2 changes were applied before the error. Wired light output was not written. " +
            "The bike stopped responding over Bluetooth. Reconnect to read its current settings.", controller.state.value.error)
    }

    @Test
    fun stoppedBatchLabelsFollowTheNativePlanOrder() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("speed-limit", "20")
        controller.stage("lamp", "1")
        backend.handler = { request ->
            if (request.string("op") == "commit") error("batch stopped at operation 2; 1 completed operations remain applied; inspect /x: refused")
            null
        }
        controller.commit()
        // Native sorts non-region settings by name, so lamp runs first.
        assertTrue(controller.state.value.error!!.startsWith("1 of 2 changes were applied before the error. Assist speed limit was not written."))
    }

    @Test
    fun undoRemovesAChangeWhoseBikeValueIsNotWritable() = runTest {
        val controller = SessionController(FakeBackend(fixture(extraValues = mapOf("lamp" to "5"))))
        controller.connect()
        controller.stage("lamp", "1")
        assertEquals(mapOf("lamp" to "1"), controller.state.value.staged)
        controller.stage("lamp", "5")
        assertTrue(controller.state.value.staged.isEmpty())
        assertEquals(null, controller.state.value.error)
    }

    @Test
    fun incompleteReadbackCannotBeReportedAsSuccessfulSave() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("lamp", "1")
        backend.handler = { if (it.string("op") == "commit") fixture() else null }
        controller.commit()
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        assertTrue(controller.state.value.error.orEmpty().contains("readbacks"))
    }

    @Test
    fun failedRefreshInvalidatesValuesAndChangedSerialCannotReplaceTarget() = runTest {
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        backend.handler = { if (it.string("op") == "read") fixture().withIdentity("serial", JsonPrimitive("AABBCCDDEEFF")) else null }
        controller.refresh()
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        assertTrue(controller.state.value.values.isEmpty())
        assertTrue(controller.state.value.error.orEmpty().contains("different drive unit"))
    }

    @Test
    fun restoreRequiresKnownBasenameIdleStateAndMatchingSerial() = runTest {
        val backend = FakeBackend().apply { backups = listOf("original.backup.json") }
        val controller = SessionController(backend)
        controller.connect()
        controller.restore("../original.backup.json")
        controller.restore("missing.backup.json")
        controller.stage("lamp", "1")
        controller.restore("original.backup.json")
        assertFalse(backend.requests.any { it.string("op") == "restore" })
        controller.discard()
        controller.restore("original.backup.json")
        val request = backend.requests.single { it.string("op") == "restore" }
        assertEquals("010203040506", request.string("serial"))
        assertEquals("original.backup.json", request.string("file"))
        assertEquals(AppPhase.Ready, controller.state.value.phase)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun backendOperationsAreSerializedAndStagingBlockedDuringSave() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backend = FakeBackend()
        val controller = SessionController(backend)
        controller.connect()
        controller.stage("lamp", "1")
        backend.handler = {
            if (it.string("op") == "commit") {
                entered.complete(Unit)
                release.await()
            }
            null
        }
        val saving = launch { controller.commit() }
        entered.await()
        val reading = launch { controller.refresh() }
        runCurrent()
        assertFalse(backend.requests.any { it.string("op") == "read" })
        controller.stage("lamp", "0")
        assertEquals("1", controller.state.value.staged["lamp"])
        release.complete(Unit)
        saving.join()
        reading.join()
        assertEquals(listOf("connect", "commit", "read"), backend.requests.map { it.string("op") })
    }

    @Test
    fun olderMotorFamilyCannotReceiveNewerSchemaFields() = runTest {
        val legacy = fixture().withIdentity("model_series", JsonPrimitive(8))
            .withIdentity("settings_model", JsonPrimitive("e6000"))
        val controller = SessionController(FakeBackend(legacy))
        controller.connect()
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        assertTrue(controller.state.value.error.orEmpty().contains("motor family"))
    }

    @Test
    fun localBackupsRefreshWithoutConnectionAndPreservePendingChanges() = runTest {
        val backend = FakeBackend().apply { backups = listOf("imported.backup.json") }
        val controller = SessionController(backend)
        controller.refreshBackups()
        assertEquals(AppPhase.Disconnected, controller.state.value.phase)
        assertEquals(listOf("imported.backup.json"), controller.state.value.backups)
        controller.connect()
        controller.stage("lamp", "1")
        backend.backups = listOf("imported.backup.json", "new.backup.json")
        controller.refreshBackups()
        assertEquals(AppPhase.Ready, controller.state.value.phase)
        assertEquals(mapOf("lamp" to "1"), controller.state.value.staged)
        assertEquals(2, controller.state.value.backups.size)
        assertFalse(backend.requests.any { it.string("op") in listOf("commit", "restore", "disconnect") })
    }

    @Test
    fun calendarAliasesCannotBeStagedTogetherIncludingUnset() = runTest {
        val dateSchema = JsonObject(schema("maintenance-date", 0, 0) + mapOf(
            "value_type" to JsonPrimitive("date"), "nullable" to JsonPrimitive(true),
        ))
        val backend = FakeBackend(fixture(
            extraSchema = listOf(dateSchema, schema("maintenance-year", 0, 99),
                schema("maintenance-month", 1, 12), schema("maintenance-day", 1, 31)),
            extraValues = mapOf("maintenance-date" to "2024-01-01", "maintenance-year" to "24",
                "maintenance-month" to "1", "maintenance-day" to "1"),
        ))
        val controller = SessionController(backend)
        controller.connect()
        for (date in listOf("2025-03-01", "unset")) {
            controller.discard()
            controller.stage("maintenance-date", date)
            for ((field, value) in mapOf("maintenance-year" to "25", "maintenance-month" to "3", "maintenance-day" to "2")) {
                controller.stage(field, value)
                assertEquals(mapOf("maintenance-date" to date), controller.state.value.staged)
                assertTrue(controller.state.value.error.orEmpty().contains("individual fields"))
            }
        }
        controller.discard()
        controller.stage("maintenance-year", "25")
        controller.stage("maintenance-date", "2025-03-01")
        assertEquals(mapOf("maintenance-year" to "25"), controller.state.value.staged)
        assertNotNull(controller.state.value.error)
        assertEquals(listOf("connect"), backend.requests.map { it.string("op") })
    }

    @Test
    fun profileNamesDatesAndModernSpeedAreValidated() {
        val name = TuningSetting("profile1.name", "Profile name", "profiles", 0.0, 0.0, 1.0,
            emptyList(), "", true, valueType = "string")
        assertEquals("Cargo", TuningRules.validate(name, "Cargo"))
        assertTrue(runCatching { TuningRules.validate(name, "Too long profile") }.isFailure)
        assertTrue(runCatching { TuningRules.validate(name, "Ride\n") }.isFailure)
        val date = name.copy(name = "maintenance-date", valueType = "date", nullable = true)
        assertEquals("2024-02-29", TuningRules.validate(date, "2024-02-29"))
        assertEquals("unset", TuningRules.validate(date, "unset"))
        assertTrue(runCatching { TuningRules.validate(date, "2025-02-29") }.isFailure)
        assertEquals(19.0..45.0, TuningRules.speedRange("ep801", 5))
        assertEquals(null, TuningRules.speedRange("ep800-crg", 5))
    }

    @Test
    fun physicalUnitPresentationPreservesCanonicalValuesAndBounds() {
        val light = TuningRules.parseSchema(JsonArray(listOf(schema("light-output", 135, 2700))), "ep800-crg").single()
        assertEquals(135.0, light.min)
        assertEquals(2700.0, light.max)
        assertEquals(1.0, light.step)
        assertEquals("W", light.unit)
        assertEquals(1.35, light.displayMin)
        assertEquals(27.0, light.displayMax)
        assertEquals(0.01, light.displayStep)
        assertEquals(13.75, light.displayNumber(1375.0))
        assertEquals("13.75", light.inputText("1375"))
        assertEquals("1375", light.backendInput("13.75"))
        assertEquals("139", light.backendInput(light.inputText("139")))
        assertEquals("13.75 W", formatSettingValue("light-output", "1375"))
        assertEquals("1.39 W", formatSettingValue("light-output", "139"))
        val low = assertFailsWith<IllegalArgumentException> { light.backendInput("0") }
        assertTrue(low.message.orEmpty().contains("1.35–27 W"))
        val precision = assertFailsWith<IllegalArgumentException> { light.backendInput("13.751") }
        assertTrue(precision.message.orEmpty().contains("0.01 W"))
    }

    @Test
    fun calibrationAndCalendarUsePhysicalInputsWithoutChangingWireUnits() {
        val calibration = TuningRules.parseSchema(JsonArray(listOf(schema("display-speed-adjustment", -50, 50, step = 5))), "ep800-crg").single()
        assertEquals(-50.0, calibration.min)
        assertEquals(5.0, calibration.step)
        assertEquals(-5.0, calibration.displayMin)
        assertEquals(5.0, calibration.displayMax)
        assertEquals(0.5, calibration.displayStep)
        assertEquals("%", calibration.unit)
        assertEquals(-1.5, calibration.displayNumber(-15.0))
        assertEquals("-1.5", calibration.inputText("-15"))
        assertEquals("-15", calibration.backendInput("-1.5"))
        assertEquals("-1.5%", formatSettingValue("display-speed-adjustment", "-15"))
        val precision = assertFailsWith<IllegalArgumentException> { calibration.backendInput("-1.55") }
        assertTrue(precision.message.orEmpty().contains("0.5%"))
        val year = TuningRules.parseSchema(JsonArray(listOf(schema("maintenance-year", 0, 99))), "ep800-crg").single()
        assertEquals("2025", year.inputText("25"))
        assertEquals("25", year.backendInput("2025"))
        assertEquals("2025", formatSettingValue("maintenance-year", "25"))
    }

    @Test
    fun formattedNamesDatesAndChoicesPreserveTheirMeaning() {
        val name = TuningSetting("profile1.name", "Profile name", "profiles", 0.0, 0.0, 1.0,
            emptyList(), "", true, valueType = "string")
        for (text in listOf("Cargo.0", "001.0", "")) {
            assertEquals(text, name.inputText(text))
            assertEquals(text, name.backendInput(text))
            assertEquals(text, formatSettingValue("profile1.name", text))
        }
        val date = name.copy(name = "maintenance-date", valueType = "date", nullable = true)
        assertEquals("2025-03-01", date.inputText("2025-03-01"))
        assertEquals("2025-03-01", date.backendInput("2025-03-01"))
        assertEquals("unset", date.inputText("unset"))
        assertEquals("unset", date.backendInput("unset"))
        assertEquals("Not set", formatSettingValue("maintenance-date", "unset"))
        assertEquals("On", formatSettingValue("lamp", "1"))
        assertEquals("Disabled", formatSettingValue("walk-assist", "0"))
        assertEquals("Profile 2", formatSettingValue("assist-pattern", "6"))
        assertEquals("Comfort", formatSettingValue("assist-pattern", "0", "e6100"))
        assertEquals("Sportive", formatSettingValue("assist-pattern", "1", "e6100"))
        assertEquals("Dynamic", formatSettingValue("assist-pattern", "2", "e8000"))
        assertEquals("Explorer", formatSettingValue("assist-pattern", "3", "e7000"))
        assertEquals("Custom", formatSettingValue("assist-pattern", "4", "e8000"))
        assertEquals("Low", formatSettingValue("boost-level", "0", "e8000"))
        assertEquals("Medium", formatSettingValue("boost-level", "1", "e8000"))
        assertEquals("High", formatSettingValue("boost-level", "2", "e8000"))
        assertEquals("Low", formatSettingValue("trail-level", "0", "e7000"))
        assertEquals("Medium", formatSettingValue("trail-level", "1", "e7000"))
        assertEquals("High", formatSettingValue("trail-level", "2", "e7000"))
        assertEquals("Eco / Trail / Boost", formatSettingValue("profile1.display-oem", "1"))
        assertEquals("Level 3", formatSettingValue("profile1.eco.character", "3"))
        assertEquals("45°", formatSettingValue("mounting-angle", "45"))
    }

    @Test
    fun everyKnownTuningFieldHasAnIntentionalDescription() {
        val known = mutableListOf("lamp", "light-output", "lighting-time", "walk-assist", "tire-circumference",
            "mounting-angle", "destination", "assist-pattern", "speed-limit", "display-speed-adjustment",
            "maintenance-alert", "maintenance-distance", "maintenance-year", "maintenance-month",
            "maintenance-day", "maintenance-date", "torque-minimum", "torque-maximum",
            "boost-level", "trail-level")
        for (profile in 1..2) {
            known += "profile$profile.name"
            for (factory in listOf("", "-oem")) {
                known += "profile$profile.display$factory"
                for (mode in listOf("eco", "trail", "boost")) for (field in listOf("torque", "character", "start")) {
                    known += "profile$profile.$mode.$field$factory"
                }
            }
        }
        for (mode in listOf("eco", "trail", "boost")) known += "max-power.$mode"
        known.forEach { name ->
            assertTrue(TuningRules.allowedName(name), name)
            val metadata = settingPresentation(name)
            assertTrue(metadata.description.isNotBlank(), name)
            assertFalse(metadata.description.startsWith("Value reported"), name)
            assertFalse(metadata.unit in listOf("enum", "profile", "raw index", "0.01 W", "0.1 percent"), name)
        }
        assertTrue(settingPresentation("profile1.eco.torque").description.contains("torque limit"))
        assertTrue(settingPresentation("profile1.eco.character").description.contains("pedaling effort"))
        assertTrue(settingPresentation("profile1.eco.start-oem").description.contains("startup response"))
        assertTrue(settingPresentation("profile1.eco.start-oem").description.startsWith("Factory default"))
    }

    @Test
    fun legacyAssistTuningSchemaAndPresentationFitModelRules() {
        assertEquals("Assist pattern", settingPresentation("assist-pattern", "e6100").label)
        assertTrue(settingPresentation("assist-pattern", "e6100").description.contains("Comfort"))
        assertEquals("Assist mode preset", settingPresentation("assist-pattern", "e8000").label)
        assertEquals("Assist mode preset", settingPresentation("assist-pattern", "e7000").label)
        assertTrue(settingPresentation("assist-pattern", "e8000").description.contains("Boost and Trail"))
        assertEquals("Boost assist level", settingPresentation("boost-level").label)
        assertEquals("Trail assist level", settingPresentation("trail-level").label)

        val e6100Pattern = schema("assist-pattern", 0, 1, choices = listOf(0, 1))
        val e6100Settings = TuningRules.parseSchema(JsonArray(listOf(e6100Pattern)), "e6100")
        assertEquals(1, e6100Settings.size)
        assertEquals("profiles", e6100Settings.single().section)
        assertFailsWith<IllegalArgumentException> {
            TuningRules.parseSchema(JsonArray(listOf(schema("boost-level", 0, 2, choices = listOf(0, 1, 2)))), "e6100")
        }

        val e8000Specs = JsonArray(listOf(
            schema("assist-pattern", 2, 4, choices = listOf(2, 3, 4)),
            schema("boost-level", 0, 2, choices = listOf(0, 1, 2)),
            schema("trail-level", 0, 2, choices = listOf(0, 1, 2)),
        ))
        val e8000Settings = TuningRules.parseSchema(e8000Specs, "e8000")
        assertEquals(3, e8000Settings.size)
        assertTrue(e8000Settings.all { it.section == "profiles" })

        val e7000Settings = TuningRules.parseSchema(e8000Specs, "e7000")
        assertEquals(3, e7000Settings.size)

        assertFailsWith<IllegalArgumentException> {
            TuningRules.parseSchema(e8000Specs, "e8000-pre41")
        }
        assertFailsWith<IllegalArgumentException> {
            TuningRules.parseSchema(e8000Specs, "ep800-crg")
        }
    }

    @Test
    fun shortNamedRangesAreEditedAsChoices() {
        val settings = TuningRules.parseSchema(JsonArray(listOf(
            schema("assist-pattern", 5, 6),
            schema("profile1.display", 0, 1),
            schema("lamp", 0, 2),
            schema("walk-assist", 0, 2),
            schema("profile1.eco.start", 0, 4),
            schema("maintenance-month", 1, 12),
        )), "ep800-crg").associateBy { it.name }
        assertEquals(listOf("5", "6"), settings.getValue("assist-pattern").editChoices("ep800-crg"))
        assertEquals(listOf("Profile 1", "Profile 2"),
            settings.getValue("assist-pattern").editChoices("ep800-crg").map { formatSettingValue("assist-pattern", it, "ep800-crg") })
        assertEquals(listOf("0", "1"), settings.getValue("profile1.display").editChoices("ep800-crg"))
        assertEquals(listOf("0", "1", "2"), settings.getValue("lamp").editChoices("ep800-crg"))
        // A value without a known name keeps the numeric editor rather than offering an unnamed button.
        assertTrue(settings.getValue("walk-assist").editChoices("ep800-crg").isEmpty())
        // Plain levels and long ranges keep the slider.
        assertTrue(settings.getValue("profile1.eco.start").editChoices("ep800-crg").isEmpty())
        assertTrue(settings.getValue("maintenance-month").editChoices("ep800-crg").isEmpty())
        // Schema choices still win.
        val e6100 = TuningRules.parseSchema(JsonArray(listOf(schema("assist-pattern", 0, 1, choices = listOf(0, 1)))), "e6100")
        assertEquals(listOf("0", "1"), e6100.single().editChoices("e6100"))
    }

    @Test
    fun legacyAssistPresetsAndLevelsCoordinateInSessionController() = runTest {
        val specs = listOf(
            schema("lamp", 0, 1, choices = listOf(0, 1)),
            schema("tire-circumference", 2000, 2400),
            schema("mounting-angle", 0, 45),
            schema("assist-pattern", 2, 4, choices = listOf(2, 3, 4)),
            schema("boost-level", 0, 2, choices = listOf(0, 1, 2)),
            schema("trail-level", 0, 2, choices = listOf(0, 1, 2)),
        )
        val values = mapOf(
            "lamp" to "0", "tire-circumference" to "2280", "mounting-angle" to "0",
            "assist-pattern" to "2", "boost-level" to "2", "trail-level" to "0",
        )
        val snapshot = fixture()
            .withIdentity("model_series", JsonPrimitive(0x12))
            .withIdentity("model_name", JsonPrimitive("DU-E8000"))
            .withIdentity("settings_model", JsonPrimitive("e8000"))
            .withIdentity("dcas_version", JsonPrimitive("4.8.0.0"))
            .withSnapshotValues(values.mapValues { buildJsonObject { put("value", it.value) } })
            .let { JsonObject(it + ("schema" to JsonArray(specs))) }
        val controller = SessionController(FakeBackend(snapshot))
        controller.connect()

        // Staging Explorer (3) stages assist-pattern=3, boost-level=1, trail-level=1
        controller.stage("assist-pattern", "3")
        assertEquals("3", controller.state.value.staged["assist-pattern"])
        assertEquals("1", controller.state.value.staged["boost-level"])
        assertEquals("1", controller.state.value.staged["trail-level"])

        // Changing Boost to 0 auto-stages Custom (4)
        controller.stage("boost-level", "0")
        assertEquals("0", controller.state.value.staged["boost-level"])
        assertEquals("1", controller.state.value.staged["trail-level"])
        assertEquals("4", controller.state.value.staged["assist-pattern"])

        // Staging Dynamic (2) re-sets Boost=2 and Trail=0; pattern=2 matches initial so it un-stages
        controller.stage("assist-pattern", "2")
        assertFalse(controller.state.value.staged.containsKey("assist-pattern"))
        assertFalse(controller.state.value.staged.containsKey("boost-level"))
        assertFalse(controller.state.value.staged.containsKey("trail-level"))
    }

    @Test
    fun revertingAssistPatternPresetCleansUpOrphanedAutoStagedLevels() = runTest {
        val specs = listOf(
            schema("lamp", 0, 1, choices = listOf(0, 1)),
            schema("tire-circumference", 2000, 2400),
            schema("mounting-angle", 0, 45),
            schema("assist-pattern", 2, 4, choices = listOf(2, 3, 4)),
            schema("boost-level", 0, 2, choices = listOf(0, 1, 2)),
            schema("trail-level", 0, 2, choices = listOf(0, 1, 2)),
        )
        // Bike starts in Custom (4) with Boost=0, Trail=2.
        val customValues = mapOf(
            "lamp" to "0", "tire-circumference" to "2280", "mounting-angle" to "0",
            "assist-pattern" to "4", "boost-level" to "0", "trail-level" to "2",
        )
        val customSnapshot = fixture()
            .withIdentity("model_series", JsonPrimitive(0x12))
            .withIdentity("model_name", JsonPrimitive("DU-E8000"))
            .withIdentity("settings_model", JsonPrimitive("e8000"))
            .withIdentity("dcas_version", JsonPrimitive("4.8.0.0"))
            .withSnapshotValues(customValues.mapValues { buildJsonObject { put("value", it.value) } })
            .let { JsonObject(it + ("schema" to JsonArray(specs))) }
        val controller = SessionController(FakeBackend(customSnapshot))
        controller.connect()

        // Stage Explorer (3) -> auto-stages boost=1, trail=1; reverting back to Custom (4) clears all three.
        controller.stage("assist-pattern", "3")
        assertEquals(mapOf("assist-pattern" to "3", "boost-level" to "1", "trail-level" to "1"), controller.state.value.staged)
        controller.stage("assist-pattern", "4")
        assertTrue(controller.state.value.staged.isEmpty())

        // Stage Dynamic (2) -> auto-stages boost=2, trail=0; switching to Explorer (3) then reverting to Custom (4) clears all three.
        controller.stage("assist-pattern", "2")
        assertEquals(mapOf("assist-pattern" to "2", "boost-level" to "2", "trail-level" to "0"), controller.state.value.staged)
        controller.stage("assist-pattern", "3")
        assertEquals(mapOf("assist-pattern" to "3", "boost-level" to "1", "trail-level" to "1"), controller.state.value.staged)
        controller.stage("assist-pattern", "4")
        assertTrue(controller.state.value.staged.isEmpty())

        // Prior user-staged boost-level is preserved when trying a preset and reverting.
        controller.stage("boost-level", "1")
        assertEquals(mapOf("boost-level" to "1"), controller.state.value.staged)
        controller.stage("assist-pattern", "2")
        assertEquals(mapOf("assist-pattern" to "2", "boost-level" to "2", "trail-level" to "0"), controller.state.value.staged)
        controller.stage("assist-pattern", "4")
        assertEquals(mapOf("boost-level" to "1"), controller.state.value.staged)

        // Bike starting on Dynamic (2) with custom ratios: re-staging unchanged Dynamic (2) must not clobber custom ratios,
        // and staging Explorer (3) then reverting to Dynamic (2) clears all staged edits.
        val customRatioValues = customValues + mapOf(
            "assist-pattern" to "2",
            "boost-level" to "custom (230%)",
            "trail-level" to "custom (100%)",
        )
        val ratioSnapshot = customSnapshot
            .withSnapshotValues(customRatioValues.mapValues { buildJsonObject { put("value", it.value) } })
        val ratioController = SessionController(FakeBackend(ratioSnapshot))
        ratioController.connect()
        ratioController.stage("assist-pattern", "2")
        assertTrue(ratioController.state.value.staged.isEmpty())
        ratioController.stage("assist-pattern", "3")
        assertEquals(mapOf("assist-pattern" to "3", "boost-level" to "1", "trail-level" to "1"), ratioController.state.value.staged)
        ratioController.stage("assist-pattern", "2")
        assertTrue(ratioController.state.value.staged.isEmpty())
    }

    @Test
    fun e8000NormalBleLocksRegulationWritesFrom490WhileKeepingAssistWritableAndCustomRatiosRestorable() = runTest {
        assertTrue(e8000AllowsNormalBleRegulationWrites("4.8.0.0"))
        assertFalse(e8000AllowsNormalBleRegulationWrites("4.9.0.0"))
        assertFalse(e8000AllowsNormalBleRegulationWrites("4.10.0.0"))
        assertFalse(e8000AllowsNormalBleRegulationWrites(null))

        val specs = listOf(
            schema("destination", 0, 1, choices = listOf(0, 1)),
            schema("tire-circumference", 1300, 3000),
            schema("lamp", 0, 1, choices = listOf(0, 1)),
            schema("assist-pattern", 2, 4, choices = listOf(2, 3, 4)),
            schema("boost-level", 0, 2, choices = listOf(0, 1, 2)),
            schema("trail-level", 0, 2, choices = listOf(0, 1, 2)),
        )
        val values = mapOf(
            "destination" to "1",
            "tire-circumference" to "1799",
            "lamp" to "1",
            "assist-pattern" to "2",
            "boost-level" to "custom (230%)",
            "trail-level" to "custom (100%)",
        )
        val snapshot = fixture()
            .withIdentity("master_routing", JsonPrimitive(false))
            .withIdentity("model_series", JsonPrimitive(0x12))
            .withIdentity("model_name", JsonPrimitive("DU-E8000"))
            .withIdentity("settings_model", JsonPrimitive("e8000"))
            .withIdentity("dcas_version", JsonPrimitive("4.10.0.0"))
            .withSnapshotValues(values.mapValues { buildJsonObject { put("value", it.value) } })
            .let { JsonObject(it + ("schema" to JsonArray(specs))) }
        val controller = SessionController(FakeBackend(snapshot))
        controller.connect(master = false)

        val byName = controller.state.value.settings.associateBy { it.name }
        assertFalse(byName.getValue("destination").writable)
        assertFalse(byName.getValue("tire-circumference").writable)
        assertFalse(byName.getValue("lamp").writable)
        assertTrue(byName.getValue("destination").readOnlyReason.orEmpty().let { it.contains("4.9.0 or newer") && it.contains("SM-PCE02") })
        assertTrue(byName.getValue("tire-circumference").readOnlyReason.orEmpty().let { it.contains("4.9.0 or newer") && it.contains("SM-PCE02") })
        assertTrue(byName.getValue("lamp").readOnlyReason.orEmpty().contains("SM-PCE02"))
        assertEquals(null, byName.getValue("assist-pattern").readOnlyReason)
        val supportNote = e8000BluetoothSupportNote(controller.state.value.identity!!)
        assertTrue(supportNote.orEmpty().contains("4.9.0 or newer") && supportNote.orEmpty().contains("SM-PCE02"))
        assertTrue(byName.getValue("assist-pattern").writable)
        assertTrue(byName.getValue("boost-level").writable)
        assertTrue(byName.getValue("trail-level").writable)
        assertEquals("custom (230%)", controller.state.value.values["boost-level"])
        assertEquals("custom (100%)", controller.state.value.values["trail-level"])
        assertTrue(byName.getValue("boost-level").canWriteBack("custom (230%)"))
        assertFalse(byName.getValue("boost-level").canWriteBack("custom (350%)"))
        assertEquals("custom (230%)", formatSettingValue("boost-level", "custom (230%)", "e8000"))

        controller.stage("destination", "0")
        assertTrue(controller.state.value.staged.isEmpty())
        assertTrue(controller.state.value.error!!.contains("4.9.0 or newer") && controller.state.value.error!!.contains("SM-PCE02"))
        controller.stage("tire-circumference", "2200")
        assertTrue(controller.state.value.staged.isEmpty())
        assertTrue(controller.state.value.error!!.contains("4.9.0 or newer") && controller.state.value.error!!.contains("SM-PCE02"))

        // Staging Boost preset works over normal BLE and auto-stages Custom (4);
        // selecting Dynamic (2) applies Boost=2/Trail=0 and unstages assist-pattern, then
        // undoing trail-level and boost-level back to custom ratios must not re-stage assist-pattern.
        controller.stage("boost-level", "2")
        assertEquals("2", controller.state.value.staged["boost-level"])
        assertEquals("4", controller.state.value.staged["assist-pattern"])
        controller.stage("assist-pattern", "2")
        assertEquals(mapOf("boost-level" to "2", "trail-level" to "0"), controller.state.value.staged)
        controller.stage("trail-level", "custom (100%)")
        assertEquals(mapOf("boost-level" to "2"), controller.state.value.staged)
        controller.stage("boost-level", "custom (230%)")
        assertTrue(controller.state.value.staged.isEmpty())

        // Firmware strictly below 4.9.0.0 keeps destination and tire-circumference writable over normal BLE while locking lamp.
        val legacySnapshot = snapshot.withIdentity("dcas_version", JsonPrimitive("4.8.0.0"))
        val legacyController = SessionController(FakeBackend(legacySnapshot))
        legacyController.connect(master = false)
        val legacyByName = legacyController.state.value.settings.associateBy { it.name }
        assertTrue(legacyByName.getValue("destination").writable)
        assertTrue(legacyByName.getValue("tire-circumference").writable)
        assertEquals(null, legacyByName.getValue("destination").readOnlyReason)
        assertFalse(legacyByName.getValue("lamp").writable)
        assertTrue(legacyByName.getValue("lamp").readOnlyReason.orEmpty().contains("SM-PCE02"))
        val legacyNote = e8000BluetoothSupportNote(legacyController.state.value.identity!!)
        assertTrue(legacyNote.orEmpty().contains("Region, wheel circumference, and assist tuning can be saved over Bluetooth"))
        assertTrue(legacyNote.orEmpty().contains("SM-PCE02"))

        // Unavailable boost/trail levels must not be auto-staged when changing assist-pattern.
        val availableValues = mapOf(
            "destination" to "1",
            "tire-circumference" to "1799",
            "lamp" to "1",
            "assist-pattern" to "2",
        )
        val unavailableSnapshot = fixture()
            .withIdentity("master_routing", JsonPrimitive(false))
            .withIdentity("model_series", JsonPrimitive(0x12))
            .withIdentity("model_name", JsonPrimitive("DU-E8000"))
            .withIdentity("settings_model", JsonPrimitive("e8000"))
            .withIdentity("dcas_version", JsonPrimitive("4.10.0.0"))
            .withSnapshotValues(availableValues.mapValues { buildJsonObject { put("value", it.value) } })
            .let {
                val snap = it["snapshot"] as JsonObject
                JsonObject(it + ("schema" to JsonArray(specs)) + ("snapshot" to JsonObject(snap + ("unavailable" to buildJsonObject {
                    put("boost-level", "unavailable")
                    put("trail-level", "unavailable")
                }))))
            }
        val unavailController = SessionController(FakeBackend(unavailableSnapshot))
        unavailController.connect(master = false)
        assertEquals(AppPhase.Ready, unavailController.state.value.phase)
        unavailController.stage("assist-pattern", "3")
        assertEquals(mapOf("assist-pattern" to "3"), unavailController.state.value.staged)
    }

    @Test
    fun physicalEditsKeepCanonicalStateAndNativeSaveContract() = runTest {
        val backend = FakeBackend(fixture(
            extraSchema = listOf(schema("light-output", 135, 2700), schema("display-speed-adjustment", -50, 50, step = 5)),
            extraValues = mapOf("light-output" to "1350", "display-speed-adjustment" to "15"),
        ))
        val controller = SessionController(backend)
        controller.connect()
        val light = controller.state.value.settings.single { it.name == "light-output" }
        val calibration = controller.state.value.settings.single { it.name == "display-speed-adjustment" }
        assertEquals("13.5", light.inputText(controller.state.value.values.getValue(light.name)))
        assertFailsWith<IllegalArgumentException> { light.backendInput("13.755") }
        assertTrue(controller.state.value.staged.isEmpty())
        assertFalse(backend.requests.any { it.string("op") == "commit" })
        controller.stage(light.name, light.backendInput("13.75"))
        controller.stage(calibration.name, calibration.backendInput("-1.5"))
        assertEquals("1350", controller.state.value.values[light.name])
        assertEquals("1375", controller.state.value.staged[light.name])
        assertEquals("-15", controller.state.value.staged[calibration.name])
        controller.commit()
        val changes = backend.requests.single { it.string("op") == "commit" }["changes"] as JsonObject
        assertEquals("1375", changes.string(light.name))
        assertEquals("-15", changes.string(calibration.name))
        assertEquals("1375", controller.state.value.values[light.name])
        assertEquals("-15", controller.state.value.values[calibration.name])
        assertTrue(controller.state.value.staged.isEmpty())
    }

    @Test
    fun usbConnectionUnlocksE8000RegionWheelAndLightingWithoutRestartPrompt() = runTest {
        val specs = listOf(
            schema("destination", 0, 1, choices = listOf(0, 1)),
            schema("tire-circumference", 1300, 3000),
            schema("lamp", 0, 1, choices = listOf(0, 1)),
        )
        val values = mapOf(
            "destination" to "1",
            "tire-circumference" to "1799",
            "lamp" to "0",
        )
        val e8000Snapshot = fixture()
            .withIdentity("master_routing", JsonPrimitive(false))
            .withIdentity("model_series", JsonPrimitive(0x12))
            .withIdentity("model_name", JsonPrimitive("DU-E8000"))
            .withIdentity("settings_model", JsonPrimitive("e8000"))
            .withIdentity("dcas_version", JsonPrimitive("4.10.0.0"))
            .withSnapshotValues(values.mapValues { buildJsonObject { put("value", it.value) } })
            .let { JsonObject(it + ("schema" to JsonArray(specs))) }

        // Normal BLE reports lock reasons for region, wheel, lamp.
        val bleController = SessionController(FakeBackend(e8000Snapshot))
        bleController.connect(master = false)
        assertNotNull(bleController.state.value.bluetoothLockReason("destination"))
        assertNotNull(bleController.state.value.bluetoothLockReason("tire-circumference"))
        assertNotNull(bleController.state.value.bluetoothLockReason("lamp"))

        // Wired SM-PCE02 USB unlocks every setting and never requests a bike restart on disconnect.
        val usbBackend = FakeBackend(e8000Snapshot.withIdentity("transport", JsonPrimitive("usb")))
        val usbController = SessionController(usbBackend)
        usbController.connect(master = false, transport = "usb")
        val connectReq = usbBackend.requests.first()
        assertEquals("usb", connectReq.string("transport"))
        assertEquals("false", connectReq.string("master"))
        assertTrue(usbController.state.value.identity!!.isUsb)
        assertEquals(null, usbController.state.value.bluetoothLockReason("destination"))
        assertEquals(null, usbController.state.value.bluetoothLockReason("tire-circumference"))
        assertEquals(null, usbController.state.value.bluetoothLockReason("lamp"))
        assertEquals(null, e8000BluetoothSupportNote(usbController.state.value.identity!!))
        usbController.stage("destination", "0")
        usbController.stage("tire-circumference", "2200")
        usbController.stage("lamp", "1")
        assertEquals(3, usbController.state.value.staged.size)
        usbController.commit()
        assertTrue(usbController.state.value.staged.isEmpty())
        assertEquals("0", usbController.state.value.values["destination"])
        assertEquals("2200", usbController.state.value.values["tire-circumference"])
        assertEquals("1", usbController.state.value.values["lamp"])
        usbController.disconnect()
        assertFalse(usbController.state.value.restartBike)
    }

    @Test
    fun connectForwardsGatewayNameAndNormalRoutingFallbackToBackend() = runTest {
        val backend = FakeBackend(fixture().withIdentity("master_routing", JsonPrimitive(false)))
        val controller = SessionController(backend)
        controller.connect(master = false, gatewayName = "SC-E7000")
        val request = backend.requests.single()
        assertEquals("connect", request.string("op"))
        assertEquals("false", request.string("master"))
        assertEquals("SC-E7000", request.string("gateway_name"))
    }
}

private data class MotorCase(val series: Int, val name: String, val version: String, val slug: String)

private fun e600xFixture(series: Int, slug: String, version: String): JsonObject {
    val specs = listOf(schema("lamp", 0, 1, choices = listOf(0, 1)),
        schema("tire-circumference", 2000, 2400), schema("mounting-angle", 0, 45)) +
        if (slug == "e6002") listOf(schema("destination", 0, 4, choices = listOf(0, 1, 4))) else emptyList()
    val values = mapOf("lamp" to "0", "tire-circumference" to "2280", "mounting-angle" to "0") +
        if (slug == "e6002") mapOf("destination" to "0") else emptyMap()
    val base = fixture().withIdentity("model_series", JsonPrimitive(series))
        .withIdentity("settings_model", JsonPrimitive(slug)).withIdentity("dcas_version", JsonPrimitive(version))
        .withSnapshotValues(values.mapValues { buildJsonObject { put("value", it.value) } })
    return JsonObject(base + ("schema" to JsonArray(specs)))
}

private class FakeBackend(var snapshot: JsonObject = fixture()) : AppBackend {
    val requests = mutableListOf<JsonObject>()
    var backups = emptyList<String>()
    var handler: (suspend (JsonObject) -> JsonObject?)? = null

    override suspend fun execute(request: JsonObject): JsonObject {
        requests += request
        handler?.invoke(request)?.let { return it }
        when (request.string("op")) {
            "commit" -> {
                val old = snapshot["snapshot"]!!.jsonObject["values"]!!.jsonObject.toMutableMap()
                (request["changes"] as JsonObject).forEach { (name, value) ->
                    old[name] = buildJsonObject { put("value", value); put("raw", "") }
                }
                val originalSnapshot = snapshot["snapshot"]!!.jsonObject
                snapshot = JsonObject(snapshot + ("snapshot" to JsonObject(originalSnapshot + ("values" to JsonObject(old)))))
            }
            "backups", "disconnect" -> return buildJsonObject { put("backups", JsonArray(backups.map(::JsonPrimitive))) }
        }
        return JsonObject(snapshot + ("backups" to JsonArray(backups.map(::JsonPrimitive))))
    }
}

private fun fixture(
    extraSchema: List<JsonObject> = emptyList(),
    extraValues: Map<String, String> = emptyMap(),
    unavailable: Map<String, String> = emptyMap(),
): JsonObject = buildJsonObject {
    put("identity", Json.parseToJsonElement("""{
      "model_name":"DU-EP800","serial":"010203040506","slot":0,"model_series":35,"model_unit":0,
      "settings_model":"ep800-crg","dcas_version":"4.2.0.0","rx_version":"4.2.0.0",
      "master_routing":true
    }"""))
    put("schema", JsonArray(listOf(
        schema("lamp", 0, 2, choices = listOf(0, 1, 2)),
        schema("destination", 0, 4, choices = listOf(0, 1, 3, 4)),
        schema("speed-limit", 1500, 3200, step = 100, scale = 100),
    ) + extraSchema))
    put("snapshot", buildJsonObject {
        put("model", "DU-EP800/DU-EP800-CRG")
        put("slot", 0)
        put("values", buildJsonObject {
            (mapOf("lamp" to "0", "destination" to "3", "speed-limit" to "25") + extraValues).forEach { (name, value) ->
                put(name, buildJsonObject { put("value", value); put("raw", "") })
            }
        })
        put("unavailable", buildJsonObject { unavailable.forEach { (name, value) -> put(name, value) } })
    })
    put("backups", JsonArray(emptyList()))
}

private fun schema(name: String, min: Int, max: Int, step: Int = 1, scale: Int = 1,
                   choices: List<Int> = emptyList(), readOnly: Boolean = false): JsonObject = buildJsonObject {
    put("name", name)
    put("min_raw", min)
    put("max_raw", max)
    put("step_raw", step)
    put("wire_units_per_input", scale)
    put("choices", JsonArray(choices.map(::JsonPrimitive)))
    put("unit", "")
    put("read_only", readOnly)
    put("value_type", "number")
}

private fun JsonObject.withIdentity(name: String, value: JsonPrimitive): JsonObject =
    JsonObject(this + ("identity" to JsonObject(this["identity"]!!.jsonObject + (name to value))))

private fun JsonObject.withSchema(spec: JsonObject): JsonObject = JsonObject(this + ("schema" to JsonArray(listOf(spec))))

private fun JsonObject.withSnapshotValues(values: Map<String, JsonObject>): JsonObject = JsonObject(this +
    ("snapshot" to JsonObject(this["snapshot"]!!.jsonObject + ("values" to JsonObject(values)))))
