package io.github.lkyauto.lynkco.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineStopGuardTest {

    @Test
    fun allowsWhenAllSafetyPreconditionsAreSatisfied() {
        assertNull(engineStopBlockReason(safeSecurity()))
    }

    @Test
    fun blocksNullOrDefaultSecurityStatus() {
        assertBlocked("null status", null)
        assertBlocked("default empty status", VehicleSecurityStatus())
    }

    @Test
    fun blocksWhenEngineNotExplicitlyRunning() {
        assertBlocked("engineRunning=false", safeSecurity().copy(engineRunning = false))
        assertBlocked("engineRunning=null", safeSecurity().copy(engineRunning = null))
        assertBlocked("ordinary ignition", safeSecurity().copy(remoteEngineStartActive = false))
        assertBlocked("unknown ignition", safeSecurity().copy(remoteEngineStartActive = null))
    }

    @Test
    fun stopRequiresReportAfterThisStartAndNoMoreThanFifteenSecondsOld() {
        val status = VehicleGricStatus(updatedAt = "2026-12-14T08:00:00+08:00")
        val time = java.time.Instant.parse("2026-12-14T00:00:00Z").toEpochMilli()
        checkEngineStatusTime(status, time + 14_000, 1, time - 30_000)
        fun rejected(now: Long, elapsed: Long, started: Long) =
            assertFalse(runCatching { checkEngineStatusTime(status, now, elapsed, started) }.isSuccess)
        rejected(time, 0, time)
        rejected(time, 0, time + 1)
        rejected(time + 14_000, 2, time - 30_000)
        rejected(time, 0, time - 600_000)
        rejected(time, -1, time - 30_000)
        rejected(time, 30_001, time - 30_000)
        rejected(time - 1000, 0, time - 30_000)
        assertFalse(runCatching { checkEngineStatusTime(status, null, 0, time - 30_000) }.isSuccess)
        assertFalse(runCatching { checkEngineStatusTime(status.copy(updatedAt = "bad"), time, 0, time - 30_000) }.isSuccess)
        val sameSecond = status.copy(updatedAt = "2026-12-14T08:00:00.999+08:00")
        assertFalse(runCatching { checkEngineStatusTime(sameSecond, time + 5000, 0, time) }.isSuccess)
    }

    @Test
    fun rejectsNonPositiveReportServerAndDispatchTimestamps() {
        for (invalid in listOf(0L, -1L)) {
            val epoch = VehicleGricStatus(updatedAt = java.time.Instant.ofEpochMilli(invalid).toString())
            val later = VehicleGricStatus(updatedAt = "1970-01-01T00:00:02Z")
            assertTrue(runCatching { checkEngineStatusTime(epoch, invalid, 0) }.isFailure)
            assertTrue(runCatching { checkEngineStatusTime(epoch, 1000, 0) }.isFailure)
            assertTrue(runCatching { checkEngineStatusTime(later, 3000, 0, invalid) }.isFailure)
        }
    }

    @Test
    fun strictStopRejectsAverageSpeedConflictingSignalsAndUnknownFlags() {
        val ready = """{"basic":{"speed":"0"},"drivingBehaviourStatus":{"gearAutoStatus":"P"},
            "runningStatus":{"engineEnableRunning":"1","rmtEngStartFuncActive":"1","avgSpeedKmh":"0"},
            "drivingSafetyStatus":{"centralLockingStatus":"1","electricParkBrakeStatus":"1",
            "trunkOpenStatus":"0","engineHoodOpenStatus":"0","doorOpenStatusDriver":"0",
            "doorOpenStatusPassenger":"0","doorOpenStatusDriverRear":"0","doorOpenStatusPassengerRear":"0"}}"""
        fun allowed(raw: String): Boolean {
            val obj = Json.parseToJsonElement(raw).jsonObject
            val status = try {
                GricStatusParser.parseGricVehicleStatus(obj, engineAction = ENGINE_STOP)
            } catch (_: IllegalStateException) {
                return false
            }
            return engineStopBlockReason(status.security) == null
        }
        assertTrue(allowed(ready))
        listOf(
            ready.replace("\"speed\":\"0\"", ""),
            ready.replace("\"speed\":\"0\"", "\"speed\":0.001"),
            ready.replace("\"speed\":\"0\"", "\"speed\":\"bad\""),
            ready.replace("LockingStatus\":\"1", "LockingStatus\":\"unknown"),
            ready.replace("\"centralLockingStatus\"", "\"doorLockStatusDriver\":0,\"centralLockingStatus\""),
            ready.replace("OpenStatusDriver\":\"0", "OpenStatusDriver\":\"255"),
            ready.replace("\"gearAutoStatus\":\"P\"", ""),
            ready.replace("\"gearAutoStatus\":\"P\"", "\"gearAutoStatus\":\"P\",\"gearPosition\":\"D\""),
            ready.replace("\"engineEnableRunning\"", "\"gearPosition\":\"D\",\"engineEnableRunning\""),
            ready.replace("\"gearAutoStatus\":\"P\"", "\"gearAutoStatus\":\"R\",\"gearPosition\":\"P\""),
            ready.replace("\"rmtEngStartFuncActive\":\"1\",", ""),
            ready.replace("Active\":\"1", "Active\":\"0"),
            ready.replace("Active\":\"1", "Active\":\"255"),
            ready.replace("Running\":\"1", "Running\":\"0"),
            ready.replace("\"speed\"", "\"ignitionStatus\":\"off\",\"speed\"")
        ).forEach { assertFalse(it, allowed(it)) }
        fun withIgnition(value: String) = ready.replace("\"speed\"", "\"ignitionStatus\":\"$value\",\"speed\"")
        fun rejects(raw: String, reason: String) {
            val error = runCatching {
                GricStatusParser.parseGricVehicleStatus(Json.parseToJsonElement(raw).jsonObject, ENGINE_STOP)
            }.exceptionOrNull()
            assertTrue(raw, error is IllegalStateException && error.message.orEmpty().contains(reason))
        }
        assertTrue(allowed(withIgnition("on")))
        rejects(withIgnition("run"), "点火状态")
        rejects(withIgnition("on").replace("Active\":\"1", "Active\":\"0"), "远程启动状态")
    }

    @Test
    fun onlyMatchingSuccessfulReceiptInThisLoginCanConfirmTheRun() {
        val success = RemoteControlResult(
            ok = true, vin = "car-A", serviceId = "RES", action = ENGINE_START,
            sessionId = "pending-A", commandStatus = "success"
        )
        var now = 5_000L
        fun receipt(result: RemoteControlResult, owner: String = "owner-A", time: Long? = 1000L,
                    target: String = result.vin, dispatched: Long = 5_000L) =
            EngineStartReceipt.fromStart(result, target, owner, time, dispatched) { now }
        val pending = success.copy(commandStatus = "processing")
        assertNull(receipt(pending.copy(sessionId = "")))
        assertNull(receipt(pending.copy(sessionId = " ")))
        assertNull(receipt(success.copy(vin = " ")))
        assertNull(receipt(success.copy(action = ENGINE_STOP)))
        assertNull(receipt(success.copy(ok = false)))
        assertNull(receipt(success.copy(serviceId = "RCE")))
        assertNull(receipt(success, target = "car-B"))
        assertNull(receipt(success, owner = ""))
        assertNull(receipt(success, owner = " "))
        assertNull(receipt(success, dispatched = -1L))
        assertNull(receipt(success, time = null))
        assertNull(receipt(success, time = 0L))
        assertNull(receipt(success, time = -1L))
        assertTrue(receipt(success)!!.authorizesStop("car-A", "owner-A"))
        val run = checkNotNull(receipt(pending))
        assertFalse(run.confirmed)
        assertFalse(run.authorizesStop("car-A", "owner-A"))
        assertFalse(run.afterPoll(pending)!!.confirmed)
        for (status in listOf("failed", "submitted", "", "SUCCESS", "timeout")) {
            assertNull(receipt(success.copy(commandStatus = status)))
            assertNull(run.afterPoll(success.copy(commandStatus = status)))
        }
        assertFalse(run.afterPoll(success.copy(sessionId = "other"))!!.confirmed)
        assertNull(run.afterPoll(success.copy(vin = "car-B")))
        assertNull(run.afterPoll(success.copy(action = ENGINE_STOP)))
        assertNull(run.afterPoll(success.copy(ok = false)))
        assertNull(run.afterPoll(success.copy(serviceId = "RCE")))
        val confirmed = checkNotNull(run.afterPoll(success))
        assertTrue(confirmed.confirmed)
        assertTrue(confirmed.authorizesStop("car-A", "owner-A"))
        assertFalse(confirmed.authorizesStop("car-A", "owner-B"))
        assertFalse(confirmed.authorizesStop("car-B", "owner-A"))
        now = 4_999L
        assertNull(receipt(success))
        assertFalse(confirmed.confirmed)
        now = 605_000L
        assertNull(receipt(success))
        assertFalse(confirmed.authorizesStop("car-A", "owner-A"))
        assertNull(run.afterPoll(success))
    }

    @Test
    fun blocksWhenDrivingOrUnknown() {
        assertBlocked("isDriving=true", safeSecurity().copy(isDriving = true))
        assertBlocked("isDriving=null", safeSecurity().copy(isDriving = null))
    }

    @Test
    fun blocksWhenElectricParkBrakeNotEngaged() {
        assertBlocked("electricParkBrake=false", safeSecurity().copy(electricParkBrake = false))
        assertBlocked("electricParkBrake=null", safeSecurity().copy(electricParkBrake = null))
    }

    @Test
    fun blocksWhenGearIsNotExplicitlyPark() {
        listOf(null, "", "   ", "D", "R", "N", "UNKNOWN").forEach { gear ->
            assertBlocked("gearLabel=$gear", safeSecurity().copy(gearLabel = gear))
        }
    }

    @Test
    fun blocksWhenSpeedIsNotExplicitlyZero() {
        listOf(
            null,
            0.1,
            15.0,
            -0.1,
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
        ).forEach { speed ->
            assertBlocked("speedKmh=$speed", safeSecurity().copy(speedKmh = speed))
        }
    }

    @Test
    fun blocksWhenCentralLockNotEngaged() {
        assertBlocked("centralLocked=false", safeSecurity().copy(centralLocked = false))
        assertBlocked("centralLocked=null", safeSecurity().copy(centralLocked = null))
    }

    @Test
    fun blocksWhenTrunkOrHoodNotExplicitlyClosed() {
        assertBlocked("trunkOpen=true", safeSecurity().copy(trunkOpen = true))
        assertBlocked("trunkOpen=null", safeSecurity().copy(trunkOpen = null))
        assertBlocked("hoodOpen=true", safeSecurity().copy(hoodOpen = true))
        assertBlocked("hoodOpen=null", safeSecurity().copy(hoodOpen = null))
    }

    @Test
    fun blocksWhenDoorsOpenCountIsNonZero() {
        assertBlocked("doorsOpenCount=1", safeSecurity().copy(doorsOpenCount = 1))
        assertBlocked("doorsOpenCount=-1", safeSecurity().copy(doorsOpenCount = -1))
    }

    @Test
    fun blocksWhenAnyRequiredDoorIsMissingNullOpenOrAbnormal() {
        assertBlocked("doors empty", safeSecurity().copy(doors = emptyMap()))

        val requiredDoors = listOf("driver", "passenger", "driver_rear", "passenger_rear")
        requiredDoors.forEach { doorKey ->
            assertBlocked("missing $doorKey", safeSecurity().copy(doors = closedDoors() - doorKey))
            listOf(null, "", "1", "2", "open", "unknown").forEach { badValue ->
                assertBlocked(
                    "$doorKey=$badValue",
                    safeSecurity().copy(doors = closedDoors() + (doorKey to badValue)),
                )
            }
        }
    }

    private fun safeSecurity(): VehicleSecurityStatus = VehicleSecurityStatus(
        centralLocked = true,
        engineRunning = true,
        remoteEngineStartActive = true,
        electricParkBrake = true,
        isDriving = false,
        gearLabel = "P",
        speedKmh = 0.0,
        trunkOpen = false,
        hoodOpen = false,
        doorsOpenCount = 0,
        doors = closedDoors(),
    )

    private fun closedDoors(): Map<String, String?> = mapOf(
        "driver" to "0",
        "passenger" to "0",
        "driver_rear" to "0",
        "passenger_rear" to "0",
    )

    private fun assertBlocked(label: String, security: VehicleSecurityStatus?) {
        val reason = engineStopBlockReason(security)
        assertNotNull("Expected engine stop to be blocked for $label", reason)
        assertFalse("Expected non-blank block reason for $label", reason!!.isBlank())
    }
}
