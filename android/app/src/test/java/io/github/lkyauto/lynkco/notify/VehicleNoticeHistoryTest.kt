package io.github.lkyauto.lynkco.notify

import io.github.lkyauto.lynkco.protocol.CloudApiResult
import io.github.lkyauto.lynkco.protocol.VehicleNotice
import io.github.lkyauto.lynkco.protocol.VehicleNoticeKind
import io.github.lkyauto.lynkco.protocol.VehicleNotices
import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.CURRENT_LEGAL_CONSENT_VERSION
import io.github.lkyauto.lynkco.state.ConnectionMode
import io.github.lkyauto.lynkco.state.SecretCipher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VehicleNoticeHistoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val testCipher = object : SecretCipher {
        override fun encrypt(plain: String) = Base64.getEncoder().encodeToString(plain.toByteArray())
        override fun decrypt(cipherText: String) = String(Base64.getDecoder().decode(cipherText))
    }
    private val local = AppConfig(
        onboardingCompleted = true, legalConsentVersion = CURRENT_LEGAL_CONSENT_VERSION,
        gricSecret = "fixture", localNoticeProfile = "first"
    )
    private fun store() = VehicleNoticeHistoryStore(temp.root, testCipher)
    private val a = VehicleNotice("充电完成", "测试消息", VehicleNoticeKind.REMINDER, 1L, false, false, "1")
    private val b = VehicleNotice("哨兵", "测试消息", VehicleNoticeKind.ALARM, 2L, null, true, "1")
    private fun feed(vararg messages: VehicleNotice, vin: String = "car-A") = VehicleNotices(
        items = messages.toList(), vehicle = vin, hasMessages = true, hasAlarms = true
    )

    @Test fun unreadIsPerSourceAndOlderReadReceiptsDoNotHideNewArrivals() {
        val first = NoticeHistory().merge(feed(a))
        val next = first.merge(feed(b, a))
        assertEquals(2, next.unread)
        val displayed = next.markRead(first)
        assertEquals(1, displayed.unread)
        assertEquals("哨兵", displayed.items.first().title)
        val updated = displayed.merge(feed(a.copy(title = "已更新")).copy(hasAlarms = false))
        assertEquals(listOf("哨兵", "已更新"), updated.items.map { it.title })
        assertEquals(1, updated.unread)
        assertEquals(0, updated.markRead(updated).merge(feed(a, b)).unread)
        assertEquals(updated, updated.markRead(updated.copy(vehicle = "car-B")))
    }

    @Test fun retainsOlderMessagesWhenFeedIsEmptyAndBoundsHistoryByNewestTime() {
        val many = (1..MAX_HISTORY + 50).map { a.copy(id = "$it", timeMillis = it.toLong()) }
        val saved = NoticeHistory().merge(feed(*many.toTypedArray())).merge(feed())
        assertEquals(MAX_HISTORY, saved.items.size)
        assertEquals(51L, saved.items.last().timeMillis)
        assertEquals(0, saved.merge(feed(vin = "other")).items.size)
        val noDate = b.copy(timeMillis = null)
        val full = saved.merge(feed(noDate), now = 9999)
        assertEquals(noDate.id, full.items.first().id)
        assertNull(full.items.first().timeMillis)
        assertEquals(MAX_HISTORY, full.items.size)
    }

    @Test fun rotatingCredentialsKeepHistoryButExplicitLoginChangesOwner() {
        val database = store()
        val seen = database.merge(local, feed(a))
        database.markRead(local, seen)
        val refreshed = local.copy(protocolManualToken = "new", protocolManualRefreshToken = "rotated")
        assertTrue(store().load(refreshed).items.single().read == true)
        assertTrue(store().load(refreshed.copy(localNoticeProfile = "login-2")).items.isEmpty())
        val cloud = local.copy(connectionMode = ConnectionMode.CLOUD_LINKED, cloudNoticeProfile = "account-A",
            cloudDeviceToken = "device-1", cloudServerBaseUrl = "https://example.test/")
        val cloudHistory = database.merge(cloud, feed(b))
        assertEquals(cloudHistory, store().load(cloud.copy(cloudDeviceToken = "device-2", cloudServerBaseUrl = "https://example.test")))
        assertTrue(store().load(cloud.copy(cloudNoticeProfile = "account-B")).items.isEmpty())
    }

    @Test fun damagedArchiveRecoversButTransientKeyFailureNeverOverwritesHistory() {
        store().merge(local, feed(a))
        val file = temp.root.listFiles()!!.single()
        val saved = file.readText()
        val unavailable = object : SecretCipher by testCipher {
            override fun decrypt(cipherText: String): String = throw java.security.KeyStoreException("locked")
        }
        val locked = VehicleNoticeHistoryStore(temp.root, unavailable)
        assertTrue(runCatching { locked.merge(local, feed(b)) }.isFailure)
        assertEquals(saved, file.readText())
        file.writeText("corrupt%")
        assertTrue(store().load(local).items.isEmpty())
        val recovered = store().merge(local, feed(b))
        assertEquals(recovered, store().load(local))
    }

    @Test fun concurrentDeliveryAndLocalReadAreAtomicAndDoNotMoveAnotherVehicle() {
        val database = store()
        val first = database.merge(local, feed(a))
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val mark = pool.submit { start.await(); database.markRead(local, first) }
            val sync = pool.submit { start.await(); database.merge(local, feed(a,b)) }
            start.countDown()
            mark.get(5, TimeUnit.SECONDS)
            sync.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        val after = store().load(local)
        assertEquals(2, after.items.size)
        assertEquals(1, after.unread)
        assertTrue(after.items.last().read == true)
        val other = database.merge(local, feed(a, vin = "car-B"))
        database.markRead(local, first)
        database.merge(local, feed(b, vin = ""))
        assertEquals(other, store().load(local))
        assertEquals(after, database.merge(local, feed(a)))
    }

    @Test fun readingAnOlderVehicleUpdatesOnlyThatVehicleAndPreservesTheLatestDefault() {
        val database = store()
        val older = database.merge(local, feed(a, vin = "older"))
        val latest = database.merge(local, feed(b, vin = "latest"))
        val seen = database.markRead(local, older)
        assertEquals("older", seen.vehicle)
        assertEquals(0, seen.unread)
        assertEquals(seen, store().load(local, "older"))
        assertEquals(latest, store().load(local))
        assertEquals(1, latest.unread)
    }

    @Test fun readingMessagesWithoutVehicleNeverCreatesAnArchive() {
        val database = store()
        val anonymous = database.merge(local, feed(a, vin = ""))
        assertEquals(0, database.markRead(local, anonymous).unread)
        assertEquals(NoticeHistory(), database.load(local))
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun archiveRoundTripsThroughCipherIsolatedByVehicleAndAccount() {
        val database = store()
        val first = database.merge(local, feed(a))
        val second = database.merge(local, feed(b, vin = "car-B"))
        assertFalse(temp.root.listFiles()!!.single().readText().contains("测试消息"))
        assertEquals(second, store().load(local))
        assertEquals(first, store().load(local, "car-A"))
        assertEquals(NoticeHistory(), store().load(local.copy(localNoticeProfile = "other")))
        val cloud = local.copy(connectionMode = ConnectionMode.CLOUD_LINKED,
            cloudServerBaseUrl = "https://example.test", cloudDeviceToken = "device-A")
        val cloudFirst = database.merge(cloud, feed(a))
        assertEquals(NoticeHistory(), store().load(cloud.copy(cloudDeviceToken = "device-B")))
        assertEquals(cloudFirst, store().load(cloud))
        assertEquals(second, store().load(local))
        database.clear(ConnectionMode.STANDALONE_LOCAL)
        assertEquals(NoticeHistory(), store().load(local))
        assertEquals(cloudFirst, store().load(cloud))
    }

    @Test fun foregroundSyncPersistsWithoutPushAndSurvivesOfflineRestart() = runTest {
        var response: CloudApiResult<VehicleNotices> = CloudApiResult.Success(feed(a,b))
        fun monitor() = VehicleNoticeMonitor(
            config = { local }, fetch = { response },
            advance = { _,_,_ -> fail("disabled push must not advance") },
            post = { fail("disabled push must not notify") }, store = store()
        )
        val initial = monitor()
        initial.refresh(false)
        val shown = initial.state.value.history
        assertEquals(2, shown.unread)
        initial.markRead(local, shown.copy(items = listOf(b)))
        response = CloudApiResult.NetworkError("offline")
        val offline = monitor()
        offline.refresh(false)
        assertEquals(1, offline.state.value.history.unread)
        assertEquals(2, offline.state.value.history.items.size)
        offline.markRead(local, offline.state.value.history)
        assertEquals(0, store().load(local).unread)
        response = CloudApiResult.Success(feed(a,b))
        val reopened = monitor()
        reopened.refresh(false)
        assertEquals(0, reopened.state.value.history.unread)
        reopened.checkAccount(local.copy(localNoticeProfile = "different"))
        assertTrue(reopened.state.value.history.items.isEmpty())
    }

    @Test fun pushSyncSavesHistoryAndVaultLockHidesIt() = runTest {
        val cfg = local.copy(connectionMode = ConnectionMode.CLOUD_LINKED, cloudServerBaseUrl = "https://example.test",
            cloudDeviceToken = "fixture", cloudVaultToken = "test", vehicleNoticePushSince = 1L)
        var time = 10_000L
        var response: CloudApiResult<VehicleNotices> = CloudApiResult.Success(feed(b))
        val monitor = VehicleNoticeMonitor(
            config = { cfg }, fetch = { response }, advance = { _,_,_ -> }, post = {},
            now = { time }, store = store()
        )
        monitor.refresh(true)
        assertEquals(1, store().load(cfg).unread)
        time += 30_000L
        response = CloudApiResult.VaultLocked()
        assertEquals(0, monitor.refresh(true))
        assertTrue(monitor.state.value.history.items.isEmpty())
    }
}
