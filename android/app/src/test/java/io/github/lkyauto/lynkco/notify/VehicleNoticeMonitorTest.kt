package io.github.lkyauto.lynkco.notify

import io.github.lkyauto.lynkco.protocol.CloudApiResult
import io.github.lkyauto.lynkco.protocol.VehicleNotice
import io.github.lkyauto.lynkco.protocol.VehicleNoticeCursor
import io.github.lkyauto.lynkco.protocol.VehicleNotices
import io.github.lkyauto.lynkco.protocol.advance
import io.github.lkyauto.lynkco.protocol.vehicleNotices
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.CURRENT_LEGAL_CONSENT_VERSION
import io.github.lkyauto.lynkco.state.ConnectionMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleNoticeMonitorTest {
    private val start = 1_720_000_000_000L
    private var time = start
    private var cfg = AppConfig(
        onboardingCompleted = true,
        legalConsentVersion = CURRENT_LEGAL_CONSENT_VERSION,
        gricSecret = "fixture",
        vehicleNoticePushSince = start
    )
    private val sent = mutableListOf<VehicleNotice>()
    private var cursor = VehicleNoticeCursor()
    private var calls = 0
    private var result: CloudApiResult<VehicleNotices> = CloudApiResult.Success(feed())
    private var wait: CompletableDeferred<Unit>? = null
    private val monitor = VehicleNoticeMonitor(
        config = { cfg },
        fetch = { calls++; wait?.await(); result },
        advance = { since, feed, deliver ->
            val (next, new) = cursor.advance(since, feed)
            new.forEach(deliver)
            cursor = next
        },
        post = { sent.add(it) },
        now = { time }
    )

    private fun feed(messages: String? = "[]", alarms: String? = "[]", vehicle: String = "A") =
        vehicleNotices(messages?.let(Json::parseToJsonElement), alarms?.let(Json::parseToJsonElement),
            messages != null, alarms != null, vehicle)

    private val old = """{"id":1,"title":"旧提醒","read":false,"sendTime":1719000000}"""
    private val reminder = """{"id":2,"title":"充电完成","read":false,"sendTime":1720000020}"""
    private val alarm = """{"id":2,"alarmType":"哨兵震动","alarmTime":1720000030000}"""

    private suspend fun sync(data: VehicleNotices) {
        time += 30_000
        result = CloudApiResult.Success(data)
        assertEquals(NOTICE_INTERVAL_SEC, monitor.refresh(true))
    }

    @Test
    fun visibleInboxSeedsSubscriptionBeforeFirstBackgroundCheck() = runTest {
        cfg = cfg.copy(vehicleNoticePushSince = 0L)
        result = CloudApiResult.Success(feed("[$old]"))
        monitor.refresh(false)
        monitor.prepareSubscription(cfg, start)
        cfg = cfg.copy(vehicleNoticePushSince = start)
        sync(feed("[$reminder,$old]"))
        assertEquals("充电完成", sent.single().title)
    }

    @Test
    fun firstReadIsSilentThenEachSourceAlertsOnceEvenAfterReordering() = runTest {
        sync(feed("[$old]"))
        assertTrue(sent.isEmpty())
        sync(feed("[$reminder,$old]", "[$alarm]"))
        assertEquals(listOf("充电完成", "哨兵震动"), sent.map { it.title })
        sync(feed())
        sync(feed("[$old,$reminder]", "[$alarm]"))
        assertEquals(2, sent.size)
        assertEquals(time, monitor.state.value.lastSuccess)
    }

    @Test
    fun partialFailuresDoNotResetOrPrematurelySeedTheOtherFeed() = runTest {
        sync(feed(alarms = null))
        sync(feed("[$reminder]", "[$alarm]"))
        assertEquals(listOf("充电完成", "哨兵震动"), sent.map { it.title })
        assertEquals(2, sent.map { it.notificationTag }.distinct().size)
        sync(feed(messages = null, alarms = """[$alarm,{"id":7,"alarmType":"碰撞"}]"""))
        assertTrue(monitor.state.value.feed.message.isNotBlank())
        sync(feed("[$reminder]"))
        assertEquals(listOf("充电完成", "哨兵震动", "碰撞"), sent.map { it.title })
    }

    @Test
    fun emptySuccessThenDelayedFirstAlarmAndMissingVinDoNotLoseNewEvents() = runTest {
        sync(feed("{}", null))
        sync(feed("[$reminder]", """{"videos":[],"data":{"events":[$alarm,{"alarmType":"历史","alarmTime":1719000000}]}}""", ""))
        assertEquals("A", cursor.vehicle)
        assertEquals(listOf("充电完成", "哨兵震动"), sent.map { it.title })
        sync(feed("[$reminder]", "[$alarm]"))
        assertEquals(2, sent.size)
    }

    @Test
    fun oversizedFeedDoesNotReplayTailAndToleratesSmallClockDrift() = runTest {
        val messages = (1..105).joinToString(",", "[", "]") {
            """{"id":$it,"title":"车联提醒","sendTime":1719999990}"""
        }
        sync(feed(messages))
        sync(feed(messages))
        assertTrue(sent.isEmpty())
        sync(feed("""[{"id":"extra","title":"胎压告警","createTime":"2024/07/03 17:46:30+0800"}]"""))
        assertEquals(start - 10_000L, sent.single().timeMillis)
    }

    @Test
    fun oldReadAndOtherVehiclesDoNotReplay() = runTest {
        sync(feed())
        sync(feed("""[$old,{"id":4,"title":"已读","read":true}]"""))
        sync(feed("[$reminder]", vehicle = "B"))
        cfg = cfg.copy(vehicleNoticePushSince = time)
        sync(feed(alarms = "[$alarm]", vehicle = "B"))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun connectionErrorsRetainLastSuccessAndRecoverWithoutDuplicatePosts() = runTest {
        sync(feed("[$old]"))
        val last = time
        result = CloudApiResult.NetworkError("offline")
        repeat(2) {
            time += 30_000
            assertEquals(30 shl it, monitor.refresh(true))
        }
        assertEquals(last, monitor.state.value.lastSuccess)
        assertEquals("旧提醒", monitor.state.value.feed.items.single().title)
        sync(feed("[$reminder]"))
        assertEquals("充电完成", sent.single().title)
        assertEquals("", monitor.state.value.error)
    }

    @Test
    fun declinedConsentDisabledPushAndFrozenLocalCredentialsMakeNoBackgroundCalls() = runTest {
        val original = cfg
        for (blocked in listOf(original.copy(upgradeConsentDeclined = true),
            original.copy(featureGricEnabled = false), original.copy(onboardingCompleted = false),
            original.copy(cloudCredentialsFrozen = true), original.copy(vehicleNoticePushSince = 0L))) {
            cfg = blocked
            assertEquals(0, monitor.refresh(true))
        }
        assertEquals(0, calls)
        monitor.refresh(false)
        assertEquals(1, calls)
        assertEquals(VehicleNoticeCursor(), cursor)
    }

    @Test
    fun overlapAndAccountChangeDiscardInFlightResults() = runTest {
        val gate = CompletableDeferred<Unit>()
        wait = gate
        val request = async { monitor.refresh(true) }
        testScheduler.runCurrent()
        assertTrue(monitor.state.value.loading)
        monitor.refresh(false)
        assertEquals(1, calls)
        cfg = cfg.copy(protocolManualDeviceId = "other")
        gate.complete(Unit)
        request.await()
        assertEquals(0L, monitor.state.value.lastSuccess)
        assertEquals(VehicleNoticeCursor(), cursor)
        assertFalse(monitor.state.value.loading)
    }

    @Test
    fun oldCloudServerStopsPollingAndShowsMinimumVersion() = runTest {
        cfg = cfg.copy(
            connectionMode = ConnectionMode.CLOUD_LINKED,
            cloudServerBaseUrl = "https://cloud.example.test",
            cloudDeviceToken = "fixture"
        )
        result = CloudApiResult.HttpError(404, "", "Not Found")
        assertEquals(0, monitor.refresh(true))
        assertEquals(1, calls)
        assertTrue(monitor.state.value.error.contains("2.0.5"))
        assertFalse(monitor.state.value.loading)
        assertTrue(sent.isEmpty())
        sync(feed("[$old]"))
        assertTrue(monitor.state.value.error.isEmpty())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun cloudCooldownIsRespectedAndVaultLockClearsMessages() = runTest {
        sync(feed("[$old]"))
        time += 30_000
        result = CloudApiResult.Cooldown(150, "cooldown")
        assertEquals(150, monitor.refresh(true))
        time += 10_000
        assertEquals(140, monitor.refresh(false))
        assertEquals(2, calls)
        time += 140_000
        result = CloudApiResult.VaultLocked()
        assertEquals(0, monitor.refresh(true))
        assertTrue(monitor.state.value.feed.items.isEmpty())
        assertTrue(monitor.state.value.accessError is CloudApiResult.VaultLocked)
    }
}
