package io.github.lkyauto.lynkco.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class EngineStartGuardTest {

    private fun parkedReadyStatus(): VehicleSecurityStatus = VehicleSecurityStatus(
        centralLocked = true,
        engineRunning = false,
        electricParkBrake = true,
        isDriving = false,
        trunkOpen = false,
        hoodOpen = false,
        gearLabel = "P",
        speedKmh = 0.0,
        doorsOpenCount = 0,
        doors = listOf("driver", "passenger", "driver_rear", "passenger_rear").associateWith { "0" }
    )

    private fun assertAllowed(security: VehicleSecurityStatus?) {
        val reason = engineStartBlockReason(security)
        assertNull("Expected engine start to be allowed, but was blocked: $reason", reason)
    }

    private fun assertBlocked(security: VehicleSecurityStatus?) {
        val reason = engineStartBlockReason(security)
        assertNotNull("Expected engine start to be blocked", reason)
        assertTrue("Expected non-blank block reason", !reason.isNullOrBlank())
    }

    @Test
    fun onlyExplicitEngineCapabilityEnablesTheControl() {
        fun supported(value: String) = supportsEngineStart(Json.parseToJsonElement(value))
        assertTrue(supported("""{"C_RES_1":"Y"}"""))
        assertTrue(supported("""{"C_RES_1":"Y","V_FUEL_2":"Y"}"""))
        assertFalse(supportsEngineStart(null))
        listOf(
            "{}", """["RES","RCE_2"]""", """{"C_ZAT_1":"Y","C_RES_3":"Y"}""",
            """{"C_RES_1":"N"}""", """{"C_RES_1":"Y","V_FUEL_2":"N"}""",
            """{"C_RES_1":"Y","V_FUEL_2":null}""", """{"C_RES_1":"Y","V_FUEL_2":""}""",
            """{"C_RES_1":true}""", """{"C_RES_1":"1"}""", """{"history":{"C_RES_1":"Y"}}"""
        ).forEach { assertFalse(it, supported(it)) }
    }

    @Test
    fun capabilityBelongsToOneUnambiguousVehicle() {
        val a = GricVehicleSummary(vin = "A", engineStartSupported = true)
        val b = GricVehicleSummary(vin = "B", defaultCarFlag = true)
        val flags = mapOf("capabilities" to Json.parseToJsonElement("""{"C_RES_1":"Y"}"""))
        val snap = VehicleSnapshot(gricVehicles = listOf(a), gricVehicleDetail = a, extendedGric = flags)
        assertEquals(a, snap.engineStartVehicle())
        assertNull(snap.copy(gricVehicles = emptyList()).engineStartVehicle())
        assertNull(snap.copy(gricVehicleDetail = null).engineStartVehicle())
        assertNull(snap.copy(gricVehicleDetail = a.copy(vin = "")).engineStartVehicle())
        assertNull(snap.copy(gricVehicleDetail = b, gricVehicles = listOf(b)).engineStartVehicle())
        assertNull(snap.copy(gricVehicles = listOf(a, b)).engineStartVehicle())
        assertNull(snap.copy(gricVehicles = listOf(a, b.copy(defaultCarFlag = false))).engineStartVehicle())
        assertNull(snap.copy(gricVehicles = listOf(a.copy(defaultCarFlag = true), b)).engineStartVehicle())
        assertEquals(a, snap.copy(gricVehicles = listOf(b.copy(defaultCarFlag = false), a.copy(defaultCarFlag = true))).engineStartVehicle())
    }

    @Test
    fun reportMustBeFreshAtDispatchAccordingToServerClock() {
        val now = Instant.parse("2026-12-14T00:00:00Z")
        val ms = now.toEpochMilli()
        fun checkAt(time: String?, serverMs: Long? = ms, delayMs: Long = 0L) =
            checkEngineStatusTime(VehicleGricStatus(updatedAt = time), serverMs, delayMs)
        checkAt("2026-12-14T08:00:00+08:00")
        checkAt(now.minusMillis(119001).toString())
        checkAt(now.plusMillis(999).toString())
        listOf(null, "", "bad", now.minusMillis(120001).toString(), now.plusSeconds(1).toString()).forEach {
            assertTrue(runCatching { checkAt(it) }.isFailure)
        }
        assertTrue(runCatching { checkAt(now.toString(), serverMs = null) }.isFailure)
        assertTrue(runCatching { checkAt(now.minusMillis(119001).toString(), delayMs = 1) }.isFailure)
        assertTrue(runCatching { checkAt(now.toString(), delayMs = -1) }.isFailure)
        assertTrue(runCatching { checkAt(now.toString(), delayMs = 30001) }.isFailure)
    }

    @Test
    fun requiresExplicitlyClosedPassengerDoors() {
        val parked = parkedReadyStatus()
        assertBlocked(parked.copy(doors = emptyMap()))
        for (key in parked.doors.keys) {
            for (raw in listOf("1", null, "UNKNOWN", "INVALID", "2", "255")) {
                assertBlocked(parked.copy(doors = parked.doors + (key to raw)))
            }
        }
    }

    @Test
    fun commandRejectsInvalidTelemetryThatDisplayParsingWouldIgnore() {
        val ready = """{"drivingSafetyStatus":{"trunkOpenStatus":"0","engineHoodOpenStatus":"0","electricParkBrakeStatus":"1"},
            "runningStatus":{"gearPosition":"P","vehicleSpeed":"0","engineEnableRunning":"0"},"basic":{"engineStatus":"0"}}"""
        val parked = GricStatusParser.parseGricVehicleStatus(Json.parseToJsonElement(ready).jsonObject, engineAction = ENGINE_START)
        assertEquals("P", parked.security.gearLabel)
        assertEquals(0.0, parked.security.speedKmh)
        assertEquals(false, parked.security.engineRunning)
        listOf(
            ready.replace("\"P\"", "\"UNKNOWN\""), ready.replace("\"P\"", "\"D\""),
            ready.replace("Speed\":\"0", "Speed\":\"999"), ready.replace("Speed\":\"0", "Speed\":\"NaN"),
            ready.replace("Speed\":\"0", "Speed\":\"0.001"),
            ready.replace("engineStatus\":\"0", "engineStatus\":\"1"),
            ready.replace("engineEnableRunning\":\"0", "engineEnableRunning\":\"1"),
            ready.replace("electricParkBrakeStatus\":\"1", "electricParkBrakeStatus\":\"invalid"),
            ready.replace("HoodOpenStatus\":\"0", "HoodOpenStatus\":\"255"),
            ready.replace("trunkOpenStatus\":\"0", "trunkOpenStatus\":\"invalid")
        ).plus(listOf("null", "\"\"", "\"   \"", "0.001", "-0.001", "\"1e-6\"", "\"Infinity\"", "\"-Infinity\"").flatMap {
            listOf(ready.replace("\"P\"", it), ready.replace("Speed\":\"0\"", "Speed\":$it"))
        }).forEach {
            val obj = Json.parseToJsonElement(it).jsonObject
            val error = runCatching { GricStatusParser.parseGricVehicleStatus(obj, engineAction = ENGINE_START) }.exceptionOrNull()
            assertTrue(it, error is IllegalStateException)
        }
    }

    @Test
    fun allowsStartWhenAllParkedConditionsAreConfirmed() {
        assertAllowed(parkedReadyStatus())
    }

    @Test
    fun allowsStartWhenOptionalGearAndSpeedAreOmitted() {
        assertAllowed(parkedReadyStatus().copy(gearLabel = null, speedKmh = null))
        assertAllowed(parkedReadyStatus().copy(gearLabel = null))
        assertAllowed(parkedReadyStatus().copy(speedKmh = null))
    }

    @Test
    fun blocksStartWhenDrivingStateIsUnknown() {
        assertBlocked(parkedReadyStatus().copy(isDriving = null))
        assertBlocked(parkedReadyStatus().copy(isDriving = null, gearLabel = null, speedKmh = null))
    }

    @Test
    fun blocksStartWhenSecurityStatusIsNull() {
        assertBlocked(null)
    }

    @Test
    fun blocksStartWhenAllFieldsUseUnknownDefaults() {
        assertBlocked(VehicleSecurityStatus())
    }

    @Test
    fun blocksStartWhenOnlyPartialTelemetryIsKnown() {
        assertBlocked(VehicleSecurityStatus(centralLocked = true))
        assertBlocked(
            VehicleSecurityStatus(
                centralLocked = true,
                engineRunning = false,
                electricParkBrake = true
            )
        )
        assertBlocked(
            VehicleSecurityStatus(
                centralLocked = true,
                engineRunning = false,
                electricParkBrake = true,
                trunkOpen = false
            )
        )
        assertBlocked(
            VehicleSecurityStatus(
                centralLocked = true,
                engineRunning = false,
                electricParkBrake = true,
                hoodOpen = false
            )
        )
    }

    @Test
    fun blocksStartWhenCentralLockIsUnlockedOrUnknown() {
        assertBlocked(parkedReadyStatus().copy(centralLocked = false))
        assertBlocked(parkedReadyStatus().copy(centralLocked = null))
    }

    @Test
    fun blocksStartWhenEngineIsRunningOrUnknown() {
        assertBlocked(parkedReadyStatus().copy(engineRunning = true))
        assertBlocked(parkedReadyStatus().copy(engineRunning = null))
        assertBlocked(parkedReadyStatus().copy(engineRunning = false, remoteEngineStartActive = true))
    }

    @Test
    fun blocksStartWhenElectricParkBrakeIsDisengagedOrUnknown() {
        assertBlocked(parkedReadyStatus().copy(electricParkBrake = false))
        assertBlocked(parkedReadyStatus().copy(electricParkBrake = null))
    }

    @Test
    fun blocksStartWhenTrunkIsOpenOrUnknown() {
        assertBlocked(parkedReadyStatus().copy(trunkOpen = true))
        assertBlocked(parkedReadyStatus().copy(trunkOpen = null))
    }

    @Test
    fun blocksStartWhenHoodIsOpenOrUnknown() {
        assertBlocked(parkedReadyStatus().copy(hoodOpen = true))
        assertBlocked(parkedReadyStatus().copy(hoodOpen = null))
    }

    @Test
    fun blocksStartWhenDoorsOpenCountIsNonZero() {
        listOf(1, 4, -1).forEach { count ->
            assertBlocked(parkedReadyStatus().copy(doorsOpenCount = count))
        }
    }

    @Test
    fun blocksStartWhenIsDrivingIsTrue() {
        assertBlocked(parkedReadyStatus().copy(isDriving = true))
        assertBlocked(parkedReadyStatus().copy(isDriving = true, gearLabel = null, speedKmh = null))
    }

    @Test
    fun blocksStartWhenGearIsNotPark() {
        listOf("D", "R", "N", "M", "S", "1", "PR", "UNKNOWN", "", "p", " P ").forEach { gear ->
            assertBlocked(parkedReadyStatus().copy(gearLabel = gear))
        }
    }

    @Test
    fun blocksStartWhenSpeedIsNonZero() {
        listOf(Double.MIN_VALUE, 0.01, 0.1, 1.0, 60.0, -0.1, -1.0).forEach { speed ->
            assertBlocked(parkedReadyStatus().copy(speedKmh = speed))
        }
    }

    @Test
    fun blocksStartWhenSpeedIsNonFinite() {
        listOf(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY
        ).forEach { speed ->
            assertBlocked(parkedReadyStatus().copy(speedKmh = speed))
        }
    }

    @Test
    fun blocksStartWhenMultipleSafetyViolationsOccurTogether() {
        assertBlocked(
            parkedReadyStatus().copy(
                centralLocked = false,
                hoodOpen = true,
                doorsOpenCount = 2
            )
        )
        assertBlocked(
            parkedReadyStatus().copy(
                engineRunning = true,
                isDriving = true,
                gearLabel = "D",
                speedKmh = 15.0
            )
        )
    }
}
