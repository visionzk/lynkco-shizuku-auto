package io.github.lkyauto.lynkco.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleNoticesTest {

    @Test
    fun parsesRegularVehicleMessagesWithTitleContentAndRead() {
        val messages = Json.parseToJsonElement(
            """
            [
              {"id":"msg-1001","title":"车辆充电完成","content":"本次交流充电已完成，当前电量 90%。","read":false,"timestamp":1710000200000},
              {"id":"msg-1002","title":"远程空调已关闭","content":"车内空调已按计划自动关闭。","read":true,"timestamp":1710000100000}
            ]
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = messages, alarms = null)

        assertEquals(2, notices.size)

        val first = notices[0]
        assertEquals("车辆充电完成", first.title)
        assertEquals("本次交流充电已完成，当前电量 90%。", first.body)
        assertEquals(VehicleNoticeKind.REMINDER, first.kind)
        assertEquals(false, first.read)
        assertEquals(1710000200000L, first.timeMillis)

        val second = notices[1]
        assertEquals("远程空调已关闭", second.title)
        assertEquals("车内空调已按计划自动关闭。", second.body)
        assertEquals(VehicleNoticeKind.REMINDER, second.kind)
        assertEquals(true, second.read)
        assertEquals(1710000100000L, second.timeMillis)
    }

    @Test
    fun classifiesVehicleMessageAsAlarmByKeywordOrType() {
        val messages = Json.parseToJsonElement(
            """
            [
              {"id":"msg-alarm-type","title":"胎压状态变化","content":"右前轮胎压低于建议范围。","type":"ALARM","read":false,"timestamp":1710000400000},
              {"id":"msg-alarm-cn-1","title":"车辆防盗报警","content":"检测到车门异常开启。","type":"NOTICE","read":false,"timestamp":1710000300000},
              {"id":"msg-alarm-cn-2","title":"状态提示","content":"动力电池温度告警，请及时检查。","read":true,"timestamp":1710000200000},
              {"id":"msg-normal","title":"保养提醒","content":"距离下次例行保养还有 1000 公里。","type":"REMINDER","read":true,"timestamp":1710000100000}
            ]
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = messages, alarms = null)

        assertEquals(4, notices.size)
        assertEquals(VehicleNoticeKind.ALARM, notices[0].kind)
        assertEquals("胎压状态变化", notices[0].title)
        assertEquals(VehicleNoticeKind.ALARM, notices[1].kind)
        assertEquals("车辆防盗报警", notices[1].title)
        assertEquals(VehicleNoticeKind.ALARM, notices[2].kind)
        assertEquals("状态提示", notices[2].title)
        assertEquals(VehicleNoticeKind.REMINDER, notices[3].kind)
        assertEquals("保养提醒", notices[3].title)
    }

    @Test
    fun parsesSentryEventsWithoutMedia() {
        val alarms = Json.parseToJsonElement(
            """
            {"events":[
              {"id":"sentry-evt-1","alarmType":"哨兵震动触发","alarmTime":1710000500},
              {"id":"sentry-evt-2","alarmType":"哨兵异常靠近","alarmTime":1710000400000,"media":[],"videoUrl":null}
            ]}
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = null, alarms = alarms)

        assertEquals(2, notices.size)

        val first = notices[0]
        assertEquals(VehicleNoticeKind.ALARM, first.kind)
        assertTrue(first.title.isNotBlank())
        assertTrue(
            first.title.contains("哨兵震动触发") || first.body.contains("哨兵震动触发")
        )
        assertEquals(1710000500000L, first.timeMillis)

        val second = notices[1]
        assertEquals(VehicleNoticeKind.ALARM, second.kind)
        assertTrue(second.title.isNotBlank())
        assertTrue(
            second.title.contains("哨兵异常靠近") || second.body.contains("哨兵异常靠近")
        )
        assertEquals(1710000400000L, second.timeMillis)
    }

    @Test
    fun parsesSentryItemsWithoutMedia() {
        val alarms = Json.parseToJsonElement(
            """
            {"items":[
              {"id":"sentry-item-1","alarmType":"哨兵碰撞监测","alarmTime":1710000600000}
            ]}
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = null, alarms = alarms)

        assertEquals(1, notices.size)
        val notice = notices[0]
        assertEquals(VehicleNoticeKind.ALARM, notice.kind)
        assertTrue(notice.title.isNotBlank())
        assertTrue(
            notice.title.contains("哨兵碰撞监测") || notice.body.contains("哨兵碰撞监测")
        )
        assertEquals(1710000600000L, notice.timeMillis)
    }

    @Test
    fun sortsMixedSecondAndMillisecondTimestampsDescending() {
        val messages = Json.parseToJsonElement(
            """
            [
              {"id":"msg-sec","title":"秒级车联消息","content":"使用 10 位秒级时间戳。","read":false,"timestamp":1710000700},
              {"id":"msg-ms","title":"毫秒级车联消息","content":"使用 13 位毫秒级时间戳。","read":true,"timestamp":1710000800500}
            ]
            """.trimIndent()
        )
        val alarms = Json.parseToJsonElement(
            """
            {"events":[
              {"id":"alarm-ms","alarmType":"哨兵毫秒告警","alarmTime":1710000600250},
              {"id":"alarm-sec","alarmType":"哨兵秒级告警","alarmTime":1710000900}
            ]}
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = messages, alarms = alarms)

        assertEquals(
            listOf(
                1710000900000L,
                1710000800500L,
                1710000700000L,
                1710000600250L
            ),
            notices.map { it.timeMillis }
        )
        assertEquals(
            listOf(
                VehicleNoticeKind.ALARM,
                VehicleNoticeKind.REMINDER,
                VehicleNoticeKind.REMINDER,
                VehicleNoticeKind.ALARM
            ),
            notices.map { it.kind }
        )
    }

    @Test
    fun deduplicatesSameIdWithinSameSource() {
        val messages = Json.parseToJsonElement(
            """
            [
              {"id":"dup-msg-1","title":"车门未锁提醒","content":"请检查车门是否已完全关闭。","read":false,"timestamp":1710000300000},
              {"id":"dup-msg-1","title":"车门未锁提醒","content":"请检查车门是否已完全关闭。","read":false,"timestamp":1710000300000},
              {"id":"unique-msg-2","title":"车窗未关提醒","content":"左后车窗未完全升起。","read":true,"timestamp":1710000100000}
            ]
            """.trimIndent()
        )
        val alarms = Json.parseToJsonElement(
            """
            {"events":[
              {"id":"dup-alarm-1","alarmType":"哨兵持续震动","alarmTime":1710000200000},
              {"id":"dup-alarm-1","alarmType":"哨兵持续震动","alarmTime":1710000200000}
            ]}
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = messages, alarms = alarms)

        assertEquals(3, notices.size)
        assertEquals(1, notices.count { it.title == "车门未锁提醒" })
        assertEquals(1, notices.count { it.title == "车窗未关提醒" })
        assertEquals(
            1,
            notices.count {
                it.kind == VehicleNoticeKind.ALARM &&
                    (it.title.contains("哨兵持续震动") || it.body.contains("哨兵持续震动"))
            }
        )
    }

    @Test
    fun preservesDifferentEventsWithSameIdAcrossSources() {
        val messages = Json.parseToJsonElement(
            """
            [
              {"id":"shared-42","title":"车联保养提醒","content":"建议近期预约例行保养。","read":false,"timestamp":1710000200000}
            ]
            """.trimIndent()
        )
        val alarms = Json.parseToJsonElement(
            """
            {"events":[
              {"id":"shared-42","alarmType":"哨兵外力触发","alarmTime":1710000300000}
            ]}
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = messages, alarms = alarms)

        assertEquals(2, notices.size)
        assertEquals(VehicleNoticeKind.ALARM, notices[0].kind)
        assertEquals(1710000300000L, notices[0].timeMillis)
        assertTrue(
            notices[0].title.contains("哨兵外力触发") || notices[0].body.contains("哨兵外力触发")
        )

        assertEquals(VehicleNoticeKind.REMINDER, notices[1].kind)
        assertEquals("车联保养提醒", notices[1].title)
        assertEquals("建议近期预约例行保养。", notices[1].body)
        assertEquals(false, notices[1].read)
        assertEquals(1710000200000L, notices[1].timeMillis)
    }

    @Test
    fun ignoresNullUnstructuredAndContentlessRecords() {
        assertTrue(parseVehicleNotices(messages = null, alarms = null).isEmpty())
        assertTrue(parseVehicleNotices(messages = JsonNull, alarms = JsonNull).isEmpty())
        assertTrue(
            parseVehicleNotices(
                messages = Json.parseToJsonElement("\"not-a-list\""),
                alarms = Json.parseToJsonElement("12345")
            ).isEmpty()
        )

        val mixedMessages = Json.parseToJsonElement(
            """
            [
              null,
              "raw-text",
              99,
              [],
              {},
              {"id":"empty-msg-1","title":"   ","content":"","read":false,"timestamp":1710000100000},
              {"id":"empty-msg-2","read":true,"timestamp":1710000150000},
              {"id":"valid-msg-1","title":"轮胎状态提醒","content":"四轮胎压正常。","read":true,"timestamp":1710000200000}
            ]
            """.trimIndent()
        )
        val mixedAlarms = Json.parseToJsonElement(
            """
            {"events":[
              null,
              "unexpected-entry",
              {},
              {"id":"empty-alarm-1","alarmType":"   ","alarmTime":1710000300000},
              {"id":"empty-alarm-2","alarmTime":1710000350000},
              {"id":"valid-alarm-1","alarmType":"哨兵玻璃震动","alarmTime":1710000400000}
            ]}
            """.trimIndent()
        )

        val notices = parseVehicleNotices(messages = mixedMessages, alarms = mixedAlarms)

        assertEquals(2, notices.size)
        assertEquals(VehicleNoticeKind.ALARM, notices[0].kind)
        assertEquals(1710000400000L, notices[0].timeMillis)
        assertTrue(
            notices[0].title.contains("哨兵玻璃震动") || notices[0].body.contains("哨兵玻璃震动")
        )

        assertEquals(VehicleNoticeKind.REMINDER, notices[1].kind)
        assertEquals("轮胎状态提醒", notices[1].title)
        assertEquals("四轮胎压正常。", notices[1].body)
        assertEquals(true, notices[1].read)
        assertEquals(1710000200000L, notices[1].timeMillis)
    }
}
