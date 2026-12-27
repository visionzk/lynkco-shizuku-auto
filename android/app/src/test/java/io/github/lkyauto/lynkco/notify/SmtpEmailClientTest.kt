package io.github.lkyauto.lynkco.notify

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.SecretMasker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class SmtpEmailClientTest {

    @Before
    fun setUp() {
        SecretMasker.clear()
    }

    @After
    fun tearDown() {
        SecretMasker.clear()
    }

    @Test
    fun test_plain_or_starttls_smtp_commands_and_utf8_subject() {
        val receivedCommands = CopyOnWriteArrayList<String>()
        val receivedDataLines = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val executor = Executors.newSingleThreadExecutor()

        val serverFuture: Future<*> = executor.submit {
            server.use { srv ->
                srv.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                    val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), StandardCharsets.US_ASCII), false)
                    fun sendLine(line: String) {
                        writer.print("$line\r\n")
                        writer.flush()
                    }

                    sendLine("220 mock.smtp.local ESMTP Ready")
                    var inData = false
                    var authStage = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (inData) {
                            if (line == ".") {
                                inData = false
                                sendLine("250 2.0.0 Ok: queued as 12345")
                            } else {
                                receivedDataLines += line
                            }
                            continue
                        }

                        if (authStage == 1) {
                            receivedCommands += "AUTH_USER:$line"
                            authStage = 2
                            sendLine("334 UGFzc3dvcmQ6")
                            continue
                        }
                        if (authStage == 2) {
                            receivedCommands += "AUTH_PASS:$line"
                            authStage = 0
                            sendLine("235 2.7.0 Authentication successful")
                            continue
                        }

                        receivedCommands += line
                        val upper = line.uppercase()
                        when {
                            upper.startsWith("EHLO ") -> {
                                sendLine("250-mock.smtp.local Hello")
                                sendLine("250-STARTTLS")
                                sendLine("250 AUTH LOGIN PLAIN")
                            }
                            upper == "STARTTLS" -> {
                                sendLine("220 2.0.0 Ready to start TLS")
                            }
                            upper == "AUTH LOGIN" -> {
                                authStage = 1
                                sendLine("334 VXNlcm5hbWU6")
                            }
                            upper.startsWith("MAIL FROM:") -> sendLine("250 2.1.0 Ok")
                            upper.startsWith("RCPT TO:") -> sendLine("250 2.1.5 Ok")
                            upper == "DATA" -> {
                                inData = true
                                sendLine("354 End data with <CR><LF>.<CR><LF>")
                            }
                            upper == "QUIT" -> {
                                sendLine("221 2.0.0 Bye")
                                break
                            }
                            else -> sendLine("500 Unknown command: $line")
                        }
                    }
                }
            }
        }

        val createdSslSockets = CopyOnWriteArrayList<TrackingSSLSocket>()
        val trackingSslFactory = TrackingSSLSocketFactory { raw, host, port ->
            TrackingSSLSocket(raw, host, port).also { createdSslSockets += it }
        }
        val recordedTimeouts = mutableListOf<Pair<Int, Int>>()
        val client = SmtpEmailClient(
            socketFactory = {
                TrackingRawSocket { connectTimeout, soTimeout ->
                    recordedTimeouts += connectTimeout to soTimeout
                }
            },
            sslSocketFactory = trackingSslFactory
        )

        val cfg = SmtpConfig(
            preset = "outlook",
            host = "127.0.0.1",
            port = server.localPort,
            security = "starttls",
            username = "sender@outlook.com",
            password = "MyStartTlsSecret99",
            recipients = listOf("alice@example.com", "bob@example.com")
        )

        val result = client.send(cfg, "领克每日签到 成功", "积分 +10\n能量体 +20")
        serverFuture.get(5, TimeUnit.SECONDS)
        executor.shutdownNow()

        assertTrue("Expected email send success, error=${result.error}", result.sent)
        assertFalse(result.skipped)
        assertEquals("email", result.channel)

        // Verify TLS upgrade happened with HTTPS hostname verification
        assertEquals(1, createdSslSockets.size)
        val sslSock = createdSslSockets.first()
        assertTrue("Expected startHandshake() called on STARTTLS upgrade", sslSock.handshakeCalled)
        assertEquals("HTTPS", sslSock.sslParameters.endpointIdentificationAlgorithm)

        // Verify timeouts: connect 8000ms, read 15000ms
        assertTrue(recordedTimeouts.isNotEmpty())
        assertEquals(8_000, recordedTimeouts.first().first)
        assertEquals(15_000, recordedTimeouts.first().second)

        // Verify full STARTTLS command sequence
        assertTrue(receivedCommands.any { it.startsWith("EHLO ") })
        assertTrue(receivedCommands.contains("STARTTLS"))
        val startTlsIndex = receivedCommands.indexOf("STARTTLS")
        val secondEhloIndex = receivedCommands.drop(startTlsIndex + 1).indexOfFirst { it.startsWith("EHLO ") }
        assertTrue("Expected second EHLO after STARTTLS", secondEhloIndex >= 0)
        assertTrue(receivedCommands.contains("AUTH LOGIN"))
        val expectedUserB64 = Base64.getEncoder().encodeToString("sender@outlook.com".toByteArray(StandardCharsets.UTF_8))
        val expectedPassB64 = Base64.getEncoder().encodeToString("MyStartTlsSecret99".toByteArray(StandardCharsets.UTF_8))
        assertTrue(receivedCommands.contains("AUTH_USER:$expectedUserB64"))
        assertTrue(receivedCommands.contains("AUTH_PASS:$expectedPassB64"))
        assertTrue(receivedCommands.contains("MAIL FROM:<sender@outlook.com>"))
        assertTrue(receivedCommands.contains("RCPT TO:<alice@example.com>"))
        assertTrue(receivedCommands.contains("RCPT TO:<bob@example.com>"))
        assertTrue(receivedCommands.contains("DATA"))
        assertTrue(receivedCommands.contains("QUIT"))

        // Verify UTF-8 Base64 Subject & Body
        val subjectHeader = receivedDataLines.firstOrNull { it.startsWith("Subject:") } ?: ""
        val expectedSubjectB64 = Base64.getEncoder().encodeToString("领克每日签到 成功".toByteArray(StandardCharsets.UTF_8))
        assertEquals("Subject: =?UTF-8?B?$expectedSubjectB64?=", subjectHeader)

        val blankLineIdx = receivedDataLines.indexOf("")
        assertTrue("Expected MIME header/body separator", blankLineIdx > 0)
        val bodyB64 = receivedDataLines.drop(blankLineIdx + 1).joinToString("")
        val decodedBody = String(Base64.getDecoder().decode(bodyB64), StandardCharsets.UTF_8)
        assertEquals("积分 +10\n能量体 +20", decodedBody)
    }

    @Test
    fun test_ssl_465_implicit_tls_handshake_and_dot_stuffing() {
        val receivedCommands = CopyOnWriteArrayList<String>()
        val receivedDataLines = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val executor = Executors.newSingleThreadExecutor()

        val serverFuture: Future<*> = executor.submit {
            server.use { srv ->
                srv.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                    val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), StandardCharsets.US_ASCII), false)
                    fun sendLine(line: String) {
                        writer.print("$line\r\n")
                        writer.flush()
                    }

                    // Implicit SSL: server greets immediately after TLS handshake
                    sendLine("220 smtp.qq.com Esmtp QQ Mail Server")
                    var inData = false
                    var authStage = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (inData) {
                            if (line == ".") {
                                inData = false
                                sendLine("250 OK: queued")
                            } else {
                                receivedDataLines += line
                            }
                            continue
                        }
                        if (authStage == 1) {
                            authStage = 2
                            sendLine("334 UGFzc3dvcmQ6")
                            continue
                        }
                        if (authStage == 2) {
                            authStage = 0
                            sendLine("235 Authentication successful")
                            continue
                        }

                        receivedCommands += line
                        val upper = line.uppercase()
                        when {
                            upper.startsWith("EHLO ") -> {
                                sendLine("250-smtp.qq.com")
                                sendLine("250 AUTH LOGIN PLAIN")
                            }
                            upper == "AUTH LOGIN" -> {
                                authStage = 1
                                sendLine("334 VXNlcm5hbWU6")
                            }
                            upper.startsWith("MAIL FROM:") -> sendLine("250 OK")
                            upper.startsWith("RCPT TO:") -> sendLine("250 OK")
                            upper == "DATA" -> {
                                inData = true
                                sendLine("354 End data with <CR><LF>.<CR><LF>")
                            }
                            upper == "QUIT" -> {
                                sendLine("221 Bye")
                                break
                            }
                            else -> sendLine("500 Unexpected: $line")
                        }
                    }
                }
            }
        }

        val createdSslSockets = CopyOnWriteArrayList<TrackingSSLSocket>()
        val client = SmtpEmailClient(
            sslSocketFactory = TrackingSSLSocketFactory { raw, host, port ->
                TrackingSSLSocket(raw, host, port).also { createdSslSockets += it }
            }
        )

        val cfg = SmtpConfig(
            preset = "qq",
            host = "127.0.0.1",
            port = server.localPort,
            security = "ssl",
            username = "123456@qq.com",
            password = "qqAuthCodeSuperSecret",
            recipients = listOf("target@qq.com")
        )

        val result = client.send(cfg, "SSL 465 测试", "正文内容")
        serverFuture.get(5, TimeUnit.SECONDS)
        executor.shutdownNow()

        assertTrue("Expected SSL 465 send success, error=${result.error}", result.sent)
        assertFalse(result.skipped)
        assertEquals(1, createdSslSockets.size)
        assertTrue(createdSslSockets.first().handshakeCalled)
        assertEquals("HTTPS", createdSslSockets.first().sslParameters.endpointIdentificationAlgorithm)
        assertFalse("SSL 465 should NOT issue STARTTLS", receivedCommands.contains("STARTTLS"))
        assertTrue(receivedCommands.any { it.startsWith("EHLO ") })
        assertTrue(receivedCommands.contains("AUTH LOGIN"))
        assertTrue(receivedCommands.contains("QUIT"))

        // Verify dot-stuffing helper and header sanitization helper
        val stuffed = SmtpEmailClient.dotStuff("normal\n.hidden\r\n..double\nend")
        assertEquals("normal\r\n..hidden\r\n...double\r\nend", stuffed)

        val sanitized = SmtpEmailClient.sanitizeHeader("Title\r\nBcc: evil@attacker.com\u0000")
        assertFalse(sanitized.contains("\r"))
        assertFalse(sanitized.contains("\n"))
        assertFalse(sanitized.contains("\u0000"))
        assertEquals("Title Bcc: evil@attacker.com", sanitized)
    }

    @Test
    fun test_qq_and_outlook_presets_and_password_masking() {
        assertEquals("smtp.qq.com", EmailPresets.QQ.host)
        assertEquals(465, EmailPresets.QQ.port)
        assertEquals("ssl", EmailPresets.QQ.security)

        assertEquals("smtp-mail.outlook.com", EmailPresets.OUTLOOK.host)
        assertEquals(587, EmailPresets.OUTLOOK.port)
        assertEquals("starttls", EmailPresets.OUTLOOK.security)

        assertEquals("", EmailPresets.CUSTOM.host)
        assertEquals(465, EmailPresets.CUSTOM.port)
        assertEquals("ssl", EmailPresets.CUSTOM.security)

        // Verify AppConfig preset resolution when host is omitted
        val outlookCfg = SmtpConfig.fromAppConfig(
            AppConfig(
                emailPreset = "outlook",
                emailUsername = "user@outlook.com",
                emailPassword = "pw",
                emailRecipients = "dest@example.com"
            )
        )
        assertEquals("smtp-mail.outlook.com", outlookCfg.host)
        assertEquals(587, outlookCfg.port)
        assertEquals("starttls", outlookCfg.security)

        // Simulate 535 auth failure and assert secret password is never leaked
        val secretAuthCode = "QqSecretAuthCode2026"
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val executor = Executors.newSingleThreadExecutor()

        val serverFuture: Future<*> = executor.submit {
            server.use { srv ->
                srv.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                    val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), StandardCharsets.US_ASCII), false)
                    fun sendLine(line: String) {
                        writer.print("$line\r\n")
                        writer.flush()
                    }
                    sendLine("220 smtp.qq.com Ready")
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
                            sendLine("535 Error: authentication failed for password=$secretAuthCode")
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

        val client = SmtpEmailClient(
            sslSocketFactory = TrackingSSLSocketFactory { raw, host, port ->
                TrackingSSLSocket(raw, host, port)
            }
        )
        val cfg = SmtpConfig(
            preset = "qq",
            host = "127.0.0.1",
            port = server.localPort,
            security = "ssl",
            username = "123456@qq.com",
            password = secretAuthCode,
            recipients = listOf("dest@example.com")
        )

        val result = client.send(cfg, "Test", "Body")
        serverFuture.get(5, TimeUnit.SECONDS)
        executor.shutdownNow()

        assertFalse(result.sent)
        assertFalse(result.skipped)
        assertTrue("Expected 535 error reported", result.error.contains("535"))
        assertFalse("Plaintext password must NEVER appear in error: ${result.error}", result.error.contains(secretAuthCode))
        assertTrue("Expected masked placeholder *** in error", result.error.contains("***"))
        assertEquals("***", SecretMasker.redact(secretAuthCode))
    }

    @Test
    fun test_rejects_more_than_five_recipients_and_invalid_addresses() {
        val client = SmtpEmailClient()
        val tooMany = SmtpConfig(
            host = "127.0.0.1",
            port = 465,
            security = "ssl",
            username = "u@example.com",
            password = "secretPassword1",
            recipients = listOf(
                "r1@example.com",
                "r2@example.com",
                "r3@example.com",
                "r4@example.com",
                "r5@example.com",
                "r6@example.com"
            )
        )
        val res = client.send(tooMany, "Hello", "World")
        assertFalse(res.sent)
        assertFalse(res.skipped)
        assertTrue(res.error.contains("5"))

        val injectedRecipient = SmtpConfig(
            host = "127.0.0.1",
            port = 465,
            security = "ssl",
            recipients = listOf("good@example.com\r\nRCPT TO:<evil@example.com>")
        )
        val resInjected = client.send(injectedRecipient, "Hello", "World")
        assertFalse(resInjected.sent)
        assertFalse(resInjected.skipped)
    }

    private class TrackingRawSocket(
        private val onConnectAndTimeout: (connectTimeout: Int, soTimeout: Int) -> Unit
    ) : Socket() {
        private var pendingSoTimeout: Int = 0
        private var lastConnectTimeout: Int = -1

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            lastConnectTimeout = timeout
            super.connect(endpoint, timeout)
            if (pendingSoTimeout > 0) {
                super.setSoTimeout(pendingSoTimeout)
            }
        }

        override fun setSoTimeout(timeout: Int) {
            pendingSoTimeout = timeout
            if (isConnected) {
                super.setSoTimeout(timeout)
            }
            if (lastConnectTimeout >= 0) {
                onConnectAndTimeout(lastConnectTimeout, timeout)
            }
        }
    }

    private class TrackingSSLSocketFactory(
        private val wrapper: (Socket, String, Int) -> TrackingSSLSocket
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = emptyArray()
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            return wrapper(s, host, port)
        }
        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
    }

    private class TrackingSSLSocket(
        private val delegate: Socket,
        private val peerHost: String,
        private val peerPort: Int
    ) : SSLSocket() {
        var handshakeCalled: Boolean = false
            private set
        private var params: SSLParameters = SSLParameters()

        override fun getInputStream(): InputStream = delegate.getInputStream()
        override fun getOutputStream(): OutputStream = delegate.getOutputStream()
        override fun setSoTimeout(timeout: Int) {
            delegate.soTimeout = timeout
        }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun isConnected(): Boolean = delegate.isConnected
        override fun getSSLParameters(): SSLParameters = params
        override fun setSSLParameters(p: SSLParameters) {
            params = p
        }
        override fun startHandshake() {
            handshakeCalled = true
        }
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun setEnabledCipherSuites(suites: Array<out String>?) = Unit
        override fun getSupportedProtocols(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = emptyArray()
        override fun setEnabledProtocols(protocols: Array<out String>?) = Unit
        override fun getSession(): SSLSession = throw UnsupportedOperationException("No SSLSession in loopback mock for $peerHost:$peerPort")
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun getUseClientMode(): Boolean = true
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getNeedClientAuth(): Boolean = false
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getWantClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getEnableSessionCreation(): Boolean = true
        override fun setEnableSessionCreation(flag: Boolean) = Unit
    }
}
