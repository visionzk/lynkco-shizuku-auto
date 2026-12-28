package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.protocol.DrivingTrackPoint
import io.github.lkyauto.lynkco.protocol.RemoteControlEngine
import io.github.lkyauto.lynkco.protocol.VehicleChargingStatus
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class VehicleInteractionsTest {
    @Test fun customNameIsPerCarAndSupportsResetAndEmoji() {
        val a = carNameKey("fake-vehicle-A")
        val b = carNameKey("fake-vehicle-B")
        assertEquals(a, carNameKey(" FAKE-VEHICLE-a "))
        assertNotEquals(a, b)
        assertFalse(a.contains("fake-vehicle"))
        val renamed = updatedCarNames(mapOf(b to "另一辆"), a, "  领克\n07🚙  ")
        assertEquals("领克07🚙", renamed[a])
        assertEquals(mapOf(b to "另一辆"), updatedCarNames(renamed, a, " "))
        assertEquals("🚙".repeat(20), limitCarName("🚙".repeat(25)))
    }

    @Test fun longPressTogglesBothSeatsWhileShortTapCycles() {
        assertEquals(listOf(1, 2, 3, 0), (0..3).map { nextSeatLevel(it, false) })
        assertEquals(listOf(1, 0, 0, 0), (0..3).map { nextSeatLevel(it, true) })
        for (action in listOf("seat_heat", "seat_ventilation")) {
            for ((seat, key) in listOf("driver" to "11", "passenger" to "19")) {
                for (active in listOf(true, false)) {
                    val level = nextSeatLevel(if (active) 0 else 3, true)
                    val params = RemoteControlEngine.validateParams(action, mapOf("level" to level, "seat" to seat))
                    val options = RemoteControlEngine.buildCandidates(action, params, tspPlatform = "3")
                    val zaf = options.first { it.serviceId == "ZAF" }.body.toString()
                    assertTrue(zaf.contains(if (action == "seat_heat") "SH.$key" else "SV.$key"))
                    assertTrue(zaf.contains("\"value\":$active"))
                }
            }
        }
    }

    @Test fun healthFeedbackRequiresActualReadback() {
        val off = VehicleChargingStatus(healthChargingActive = false)
        assertTrue(healthChargeReceipt(true, null).contains("未返回"))
        assertTrue(healthChargeReceipt(true, off).contains("仍为关闭"))
        assertTrue(healthChargeReceipt(false, off).contains("已关闭"))
        assertTrue(healthChargeReceipt(true, off.copy(healthChargingActive = true)).contains("已开启"))
        assertTrue(healthChargeReceipt(true, off.copy(healthChargingSupported = false)).contains("不支持"))
    }

    @Test fun pendingReceiptDoesNotSayOffOrReissueWhileVehicleIsWorking() {
        val unknown = VehicleChargingStatus(healthChargingSupported = true)
        assertTrue(healthChargeReceipt(true, unknown, "processing").contains("刷新回执"))
        assertTrue(healthChargeReceipt(false, unknown, "success").contains("关闭指令已执行"))
        assertFalse(healthChargeReceipt(true, unknown, "success").contains("已开启"))
        assertTrue(healthChargeReceipt(true, unknown.copy(healthChargingActive = true), "processing").contains("已开启"))
    }

    @Test fun unpluggedHomeShowsTheSavedWindowSeparatelyFromLiveStatus() {
        val unplugged = VehicleChargingStatus(
            isPluggedIn = false, isScheduledCharging = true, chargePhaseCode = "scheduled",
            bookingEnabled = true, bookingRepeat = true, scheduledStart = "21:00", scheduledEnd = "08:00",
            powerKw = 7.2, timeToFullMin = 30
        )
        assertEquals("未插枪", liveChargeLabel(unplugged))
        assertEquals("未插枪", liveChargeLabel(unplugged, compact = true))
        assertEquals("每日 21:00–次日 08:00", chargeReservationLabel(unplugged, compact = true))
        assertEquals("每日 插枪后开始，08:00 结束", chargeReservationLabel(
            unplugged.copy(bookingStartOnPlug = true), compact = true))
        for (inactive in listOf(unplugged.copy(bookingEnabled = false), unplugged.copy(bookingEnabled = null),
            unplugged.copy(scheduledStart = ""), unplugged.copy(scheduledEnd = "21:00"))) {
            assertEquals("", chargeReservationLabel(inactive, compact = true))
        }
    }

    @Test fun onlyLiveChargingShowsPowerAndRemainingTime() {
        val status = VehicleChargingStatus(isPluggedIn = true, powerKw = 7.2, timeToFullMin = 30)
        for ((code, label) in mapOf(
            "scheduled" to "预约待充", "plugged_idle" to "已插枪未充电", "completed" to "充电完成",
            "heating" to "电池预热中", "fault" to "充电故障", "discharging" to "对外放电中"
        )) {
            assertEquals(label, liveChargeLabel(status.copy(chargePhaseCode = code)))
        }
        assertEquals("状态未知", liveChargeLabel(null))
        assertEquals("未充电", liveChargeLabel(VehicleChargingStatus(isCharging = false)))
        assertEquals("充电中 · 7.2 kW · 约 30 分钟", liveChargeLabel(status.copy(chargePhaseCode = "charging")))
        assertEquals("超充中 7.2 kW", liveChargeLabel(status.copy(chargePhaseCode = "super_charging"), compact = true))
        assertEquals("充电中", liveChargeLabel(status.copy(isCharging = true, powerKw = 0.0, timeToFullMin = -1)))
    }

    @Test fun reservationSeparatesMissingDisabledAndScheduledAcrossMidnight() {
        val scheduled = VehicleChargingStatus(isScheduledCharging = true, chargePhaseCode = "scheduled")
        assertFalse(chargeReservationLabel(null).contains("关闭"))
        assertFalse(chargeReservationLabel(scheduled.copy(bookingEnabled = false)).contains("关闭"))
        assertTrue(chargeReservationLabel(scheduled).contains("时段暂未返回"))
        assertTrue(chargeReservationLabel(VehicleChargingStatus(bookingEnabled = false)).contains("已关闭"))
        val daily = scheduled.copy(bookingEnabled = true, bookingRepeat = true, scheduledStart = "21:00", scheduledEnd = "08:00")
        assertEquals("原车预约已开启 · 每日 21:00–次日 08:00", chargeReservationLabel(daily))
        assertEquals("原车预约已开启 · 单次 08:00–09:00", chargeReservationLabel(
            daily.copy(bookingRepeat = false, scheduledStart = "08:00", scheduledEnd = "09:00")))
        assertFalse(chargeReservationLabel(scheduled.copy(bookingEnabled = true, scheduledStart = "invalid")).contains("invalid"))
    }

    @Test fun plugInTimeAndHealthDirectionAreNotReportedAsFixedOrConfirmed() {
        val plug = VehicleChargingStatus(bookingEnabled = true, bookingStartOnPlug = true,
            scheduledStart = "21:00", scheduledEnd = "08:00")
        assertEquals("原车预约已开启 · 每日 插枪后开始，08:00 结束", chargeReservationLabel(plug))
        assertTrue(chargeReservationLabel(plug.copy(bookingStartOnPlug = false, scheduledStart = "")).contains("开始方式待确认"))
        val result = io.github.lkyauto.lynkco.protocol.RemoteControlResult(
            action = "health_charge_stop", commandStatus = "processing", executedAtIso = "2026-12-28T01:33:00+08:00"
        )
        assertEquals("01:33 · 请求关闭 · 处理中", healthCommandLabel(result, pending = true))
        assertEquals("01:33 · 请求关闭 · 回执待确认", healthCommandLabel(result, pending = false))
        assertFalse(healthCommandLabel(result, true).contains("已关闭"))
        assertTrue(healthChargeReceipt(true, null, "unconfirmed").contains("尚未收到"))
        assertEquals("", healthCommandLabel(result.copy(action = "charge_stop"), false))
    }

    @Test fun validTrackIsVisibleBeforeAnyTilesLoad() {
        val route = projectTrack(listOf(
            DrivingTrackPoint(0.0, 0.0), DrivingTrackPoint(null, 0.0),
            DrivingTrackPoint(Double.NaN, 121.0),
            DrivingTrackPoint(31.10, 121.30), DrivingTrackPoint(31.25, 121.52), DrivingTrackPoint(31.15, 121.42)
        ))
        assertEquals(3, route.size)
        assertNull(TrackCamera.fit(route, 0, 0, 3.0))
        for (density in listOf(1.0, 2.625, 4.0)) {
            val camera = TrackCamera.fit(route, (280 * density).toInt(), (230 * density).toInt(), density)!!
            assertTrue(route.all { camera.screenX(it.x) in 0.0..camera.width.toDouble() &&
                camera.screenY(it.y) in 0.0..camera.height.toDouble() })
            assertTrue(camera.tiles().size in 1..32)
            assertTrue(camera.tiles().all { it.left < it.right && it.top < it.bottom })
            assertTrue(camera.tiles().any { it.left <= 0 && it.top <= 0 })
            assertTrue(camera.tiles().any { it.right >= camera.width && it.bottom >= camera.height })
            val first = route.first()
            val zoom = camera.move(2.0, 15.0, -7.0, camera.screenX(first.x), camera.screenY(first.y))
            assertEquals(camera.screenX(first.x) + 15, zoom.screenX(first.x), 0.001)
            assertEquals(camera.screenY(first.y) - 7, zoom.screenY(first.y), 0.001)
        }
    }

    @Test fun singlePointPolesAndDateLineStayFinite() {
        val points = projectTrack(listOf(DrivingTrackPoint(30.0, 120.0)))
        val camera = TrackCamera.fit(points, 1080, 680, 3.0)!!
        assertEquals(camera.originX, camera.screenX(points.first().x), 0.0001)
        assertEquals(camera.originY, camera.screenY(points.first().y), 0.0001)
        assertEquals(18.0, camera.move(32.0).zoom, 0.0)
        val across = projectTrack(listOf(DrivingTrackPoint(90.0, 179.95), DrivingTrackPoint(90.0, -179.95)))
        assertTrue(across.all { it.y.isFinite() })
        val crossing = TrackCamera.fit(across, 1080, 680, 3.0)!!
        assertTrue(crossing.zoom > 9.0)
        assertTrue(crossing.tiles().all { it.tile.x in 0 until (1 shl it.tile.z) && it.tile.y >= 0 })
    }

    @Test fun tileRequestsAreIsolatedAndRejectErrorsOrUnboundedContent() {
        val id = TileId(3, 6, 3)
        fun read(code: Int, media: String, bytes: ByteArray): ByteArray? {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                assertEquals("https", req.url.scheme)
                assertEquals("webrd02.is.autonavi.com", req.url.host)
                assertNull(req.header("Authorization"))
                assertNull(req.header("Cookie"))
                assertNull(req.body)
                assertEquals(setOf("lang", "size", "scale", "style", "x", "y", "z"), req.url.queryParameterNames)
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("test")
                    .body(bytes.toResponseBody(media.toMediaType())).build()
            }.build()
            return readMapTile(client, id)
        }
        val bytes = byteArrayOf(1, 2, 3)
        assertArrayEquals(bytes, read(200, "image/png", bytes))
        assertNull(read(502, "image/png", bytes))
        assertNull(read(200, "text/html", bytes))
        assertNull(read(200, "image/png", ByteArray(512 * 1024 + 1)))
    }
}
