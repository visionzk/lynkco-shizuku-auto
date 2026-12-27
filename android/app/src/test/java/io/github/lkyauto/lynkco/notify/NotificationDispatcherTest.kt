package io.github.lkyauto.lynkco.notify

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.BarkMethod
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NotificationDispatcherTest {

    private lateinit var server: MockWebServer
    private val localPosts = mutableListOf<Triple<String, String, NotifyPriority>>()
    private val fakeLocal = object : LocalNotificationSink {
        override fun post(title: String, body: String, priority: NotifyPriority) {
            localPosts += Triple(title, body, priority)
        }
    }

    @Before
    fun setUp() {
        SecretMasker.clear()
        localPosts.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        SecretMasker.clear()
    }

    @Test
    fun barkGetModeEncodesTitleBodyAndIncludesGroupAndTtl() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":200}"""))
        val baseUrl = server.url("").toString().trimEnd('/')
        val dispatcher = NotificationDispatcher(fakeLocal, barkBaseUrl = baseUrl)
        val cfg = AppConfig(
            barkKey = "MyBarkKey1234",
            barkGroup = "lynkco",
            barkTtl = 600,
            barkMethod = BarkMethod.GET
        )

        val results = dispatcher.dispatch(cfg, "领克签到 成功", "积分 +10")
        assertTrue(results["bark"]?.sent == true)
        assertEquals(1, localPosts.size)

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        val path = req.path.orEmpty()
        assertTrue(path.startsWith("/MyBarkKey1234/"))
        assertTrue(path.contains("group=lynkco"))
        assertTrue(path.contains("ttl=600"))
        assertFalse(path.contains("+"))
    }

    @Test
    fun barkPostModeSendsJsonPayload() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":200}"""))
        val baseUrl = server.url("").toString().trimEnd('/')
        val dispatcher = NotificationDispatcher(fakeLocal, barkBaseUrl = baseUrl)
        val cfg = AppConfig(
            barkKey = "MyBarkKeyPost",
            barkGroup = "car",
            barkTtl = 300,
            barkMethod = BarkMethod.POST,
            barkIcon = "https://example.com/icon.png"
        )

        val result = dispatcher.testChannel(cfg, "bark")
        assertTrue(result.sent)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/MyBarkKeyPost", req.path)
        val bodyJson = JSONObject(req.body.readUtf8())
        assertEquals("car", bodyJson.getString("group"))
        assertEquals(300, bodyJson.getInt("ttl"))
        assertEquals("https://example.com/icon.png", bodyJson.getString("icon"))
        assertTrue(bodyJson.has("markdown"))
    }

    @Test
    fun feishuDingtalkWecomSendExpectedJsonPayloads() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        val dispatcher = NotificationDispatcher(fakeLocal)
        val cfg = AppConfig(
            feishuWebhook = server.url("/feishu").toString(),
            dingtalkWebhook = server.url("/dingtalk").toString(),
            wecomWebhook = server.url("/wecom").toString()
        )

        val results = dispatcher.dispatch(cfg, "每日汇总", "签到成功")
        assertTrue(results["feishu"]?.sent == true)
        assertTrue(results["dingtalk"]?.sent == true)
        assertTrue(results["wecom"]?.sent == true)

        val requests = listOf(server.takeRequest(), server.takeRequest(), server.takeRequest())
            .associateBy { it.path }

        val feishuJson = JSONObject(requests["/feishu"]!!.body.readUtf8())
        assertEquals("post", feishuJson.getString("msg_type"))
        assertEquals(
            "每日汇总",
            feishuJson.getJSONObject("content").getJSONObject("post").getJSONObject("zh_cn").getString("title")
        )

        val dingJson = JSONObject(requests["/dingtalk"]!!.body.readUtf8())
        assertEquals("markdown", dingJson.getString("msgtype"))
        assertEquals("每日汇总", dingJson.getJSONObject("markdown").getString("title"))

        val wecomJson = JSONObject(requests["/wecom"]!!.body.readUtf8())
        assertEquals("markdown", wecomJson.getString("msgtype"))
        assertTrue(wecomJson.getJSONObject("markdown").getString("content").contains("签到成功"))
    }

    @Test
    fun singleChannelFailureDoesNotBlockOtherChannelsAndMasksSecrets() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("failed for SuperSecretBarkKey88"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        val baseUrl = server.url("").toString().trimEnd('/')
        val dispatcher = NotificationDispatcher(fakeLocal, barkBaseUrl = baseUrl)
        val cfg = AppConfig(
            barkKey = "SuperSecretBarkKey88",
            feishuWebhook = server.url("/feishu").toString()
        )

        val results = dispatcher.dispatch(cfg, "告警", "测试异常", NotifyPriority.HIGH_ALERT)
        assertEquals(1, localPosts.size)
        assertEquals(NotifyPriority.HIGH_ALERT, localPosts.first().third)

        val barkRes = results["bark"]!!
        assertFalse(barkRes.sent)
        assertFalse("Secret leaked in error: ${barkRes.error}", barkRes.error.contains("SuperSecretBarkKey88"))
        assertTrue(results["feishu"]?.sent == true)
        assertTrue(results["email"]?.skipped == true)
    }

    @Test
    fun emailChannelDispatchesAndMasksSecretOnFailure() = runTest {
        val emailSecret = "EmailAuthSecret1234"
        val smtpServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val executor = Executors.newSingleThreadExecutor()
        val serverFuture = executor.submit {
            smtpServer.use { srv ->
                srv.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                    val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), StandardCharsets.US_ASCII), false)
                    fun sendLine(line: String) {
                        writer.print("$line\r\n")
                        writer.flush()
                    }
                    sendLine("220 mock.local ESMTP")
                    var authStage = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (authStage == 1) {
                            authStage = 2
                            sendLine("334 UGFzc3dvcmQ6")
                            continue
                        }
                        if (authStage == 2) {
                            authStage = 0
                            sendLine("535 bad auth for $emailSecret")
                            continue
                        }
                        val upper = line.uppercase()
                        when {
                            upper.startsWith("EHLO ") -> sendLine("250 AUTH LOGIN")
                            upper == "AUTH LOGIN" -> {
                                authStage = 1
                                sendLine("334 VXNlcm5hbWU6")
                            }
                            upper == "QUIT" -> {
                                sendLine("221 Bye")
                                break
                            }
                            else -> sendLine("500 Err")
                        }
                    }
                }
            }
        }

        val dispatcher = NotificationDispatcher(fakeLocal, smtpEmailClient = SmtpEmailClient())
        val cfg = AppConfig(
            emailPreset = "custom",
            emailHost = "127.0.0.1",
            emailPort = smtpServer.localPort,
            emailSecurity = "none",
            emailUsername = "bot@example.com",
            emailPassword = emailSecret,
            emailRecipients = "user@example.com"
        )

        val res = dispatcher.testChannel(cfg, "email")
        serverFuture.get(5, TimeUnit.SECONDS)
        executor.shutdownNow()

        assertFalse(res.sent)
        assertFalse(res.skipped)
        assertTrue(res.error.contains("535"))
        assertFalse(res.error.contains(emailSecret))
        assertEquals("***", SecretMasker.redact(emailSecret))
    }
}
