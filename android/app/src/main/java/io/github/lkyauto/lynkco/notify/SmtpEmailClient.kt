package io.github.lkyauto.lynkco.notify

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.SecretMasker
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class EmailPresetSpec(
    val id: String,
    val label: String,
    val host: String,
    val port: Int,
    val security: String
)

object EmailPresets {
    val QQ = EmailPresetSpec(
        id = "qq",
        label = "QQ 邮箱",
        host = "smtp.qq.com",
        port = 465,
        security = "ssl"
    )

    val OUTLOOK = EmailPresetSpec(
        id = "outlook",
        label = "Outlook / Hotmail",
        host = "smtp-mail.outlook.com",
        port = 587,
        security = "starttls"
    )

    val CUSTOM = EmailPresetSpec(
        id = "custom",
        label = "自定义 SMTP",
        host = "",
        port = 465,
        security = "ssl"
    )

    fun resolve(preset: String?): EmailPresetSpec = when (preset?.trim()?.lowercase(Locale.US)) {
        "qq" -> QQ
        "outlook" -> OUTLOOK
        "custom", "", null -> CUSTOM
        else -> CUSTOM
    }
}

data class SmtpConfig(
    val preset: String = "",
    val host: String = "",
    val port: Int = 0,
    val security: String = "",
    val username: String = "",
    val password: String = "",
    val recipients: List<String> = emptyList(),
    val fromAddress: String = ""
) {
    companion object {
        const val MAX_RECIPIENTS = 5
        private val SPLIT_REGEX = Regex("""[,;\s]+""")

        fun parseRecipients(raw: String): List<String> {
            if (raw.isBlank()) return emptyList()
            val seen = linkedSetOf<String>()
            val out = mutableListOf<String>()
            for (part in SPLIT_REGEX.split(raw.trim())) {
                val cleaned = part.trim()
                if (cleaned.isEmpty()) continue
                val key = cleaned.lowercase(Locale.US)
                if (seen.add(key)) {
                    out += cleaned
                }
            }
            return out
        }

        fun fromAppConfig(config: AppConfig): SmtpConfig {
            val preset = config.emailPreset.trim().lowercase(Locale.US)
            val rawHost = config.emailHost.trim()
            val spec = EmailPresets.resolve(preset)
            val resolvedHost = if (rawHost.isEmpty() && (preset == "qq" || preset == "outlook")) {
                spec.host
            } else {
                rawHost
            }
            val usesDefaultOutlookOverride = rawHost.isEmpty() &&
                preset == "outlook" &&
                config.emailPort == 465 &&
                config.emailSecurity.trim().equals("ssl", ignoreCase = true)

            return SmtpConfig(
                preset = preset,
                host = resolvedHost,
                port = if (usesDefaultOutlookOverride) spec.port else config.emailPort,
                security = if (usesDefaultOutlookOverride) spec.security else config.emailSecurity,
                username = config.emailUsername.trim(),
                password = config.emailPassword,
                recipients = parseRecipients(config.emailRecipients)
            )
        }
    }
}

class SmtpEmailClient(
    private val socketFactory: () -> Socket = { Socket() },
    private val sslSocketFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) {
    private data class ValidatedSmtpParams(
        val host: String,
        val port: Int,
        val security: String,
        val username: String,
        val password: String,
        val recipients: List<String>,
        val fromAddress: String
    )

    private data class SmtpResponse(
        val code: Int,
        val lines: List<String>,
        val text: String
    )

    fun send(config: SmtpConfig, title: String, body: String): ChannelDispatchResult {
        SecretMasker.register(config.password)
        val extraSecrets = mutableListOf<String>()
        val trimmedPassword = config.password.trim()
        if (trimmedPassword.isNotEmpty()) {
            extraSecrets += trimmedPassword
        }

        return try {
            val params = validate(config)
            val safeTitle = sanitizeHeader(SecretMasker.redact(title)).ifBlank { "轻云签通知" }
            val safeBody = SecretMasker.redact(body)
            sendInternal(params, safeTitle, safeBody, extraSecrets)
            ChannelDispatchResult(channel = "email", sent = true, skipped = false)
        } catch (e: Exception) {
            val msg = redactError(e.message ?: e.toString(), extraSecrets)
            ChannelDispatchResult(channel = "email", sent = false, skipped = false, error = msg)
        }
    }

    private fun validate(config: SmtpConfig): ValidatedSmtpParams {
        val rawPreset = config.preset.trim().lowercase(Locale.US)
        if (rawPreset.isNotEmpty() && rawPreset !in VALID_PRESETS) {
            throw IllegalArgumentException("不支持的邮箱预设: $rawPreset")
        }
        val presetSpec = EmailPresets.resolve(rawPreset)

        val host = config.host.trim().ifEmpty { presetSpec.host }
        if (host.isEmpty() || host.length > 253) {
            throw IllegalArgumentException("SMTP 服务器主机名非法或未填写")
        }
        if (host.any { it.isWhitespace() || it.code < 32 || it.code == 127 } ||
            host.contains("://") || host.contains('/') || host.contains('@')
        ) {
            throw IllegalArgumentException("SMTP 服务器主机名格式非法")
        }

        val security = config.security.trim().lowercase(Locale.US).ifEmpty { presetSpec.security }
        if (security !in VALID_SECURITIES) {
            throw IllegalArgumentException("不支持的 SMTP 加密模式: $security")
        }

        val port = if (config.port > 0) {
            config.port
        } else {
            when (security) {
                "ssl" -> 465
                "starttls" -> 587
                else -> 25
            }
        }
        if (port !in 1..65535) {
            throw IllegalArgumentException("SMTP 端口号须在 1-65535 之间")
        }

        val username = config.username.trim()
        if (username.any { it.code < 32 || it.code == 127 } || username.length > 254) {
            throw IllegalArgumentException("SMTP 用户名格式非法")
        }

        val rawPassword = config.password
        if (rawPassword.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            throw IllegalArgumentException("SMTP 授权码/密码包含非法控制字符")
        }
        val password = rawPassword.trim()
        if (password.length > 512) {
            throw IllegalArgumentException("SMTP 授权码/密码长度不能超过 512")
        }
        if (username.isNotEmpty() xor password.isNotEmpty()) {
            throw IllegalArgumentException("SMTP 认证需要同时填写用户名和授权码/密码")
        }

        val recipients = deduplicateAndValidateRecipients(config.recipients)
        val rawFrom = config.fromAddress.trim()
        val fromAddress = when {
            rawFrom.isNotEmpty() -> {
                validateEmailAddress(rawFrom, "发件邮箱")
                sanitizeHeader(rawFrom)
            }
            username.isNotEmpty() && EMAIL_ADDRESS_REGEX.matches(username) -> sanitizeHeader(username)
            else -> recipients.first()
        }

        return ValidatedSmtpParams(
            host = host,
            port = port,
            security = security,
            username = username,
            password = password,
            recipients = recipients,
            fromAddress = fromAddress
        )
    }

    private fun deduplicateAndValidateRecipients(rawRecipients: List<String>): List<String> {
        val seen = linkedSetOf<String>()
        val result = mutableListOf<String>()
        for (raw in rawRecipients) {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) continue
            validateEmailAddress(cleaned, "收件邮箱")
            val key = cleaned.lowercase(Locale.US)
            if (seen.add(key)) {
                result += sanitizeHeader(cleaned)
            }
        }
        if (result.isEmpty()) {
            throw IllegalArgumentException("请至少填写 1 个有效的收件邮箱")
        }
        if (result.size > MAX_RECIPIENTS) {
            throw IllegalArgumentException("收件邮箱最多支持 $MAX_RECIPIENTS 个")
        }
        return result
    }

    private fun validateEmailAddress(addr: String, label: String) {
        if (addr.any { it.code < 32 || it.code == 127 }) {
            throw IllegalArgumentException("${label}包含非法控制字符")
        }
        if (addr.length > 254 || !EMAIL_ADDRESS_REGEX.matches(addr)) {
            throw IllegalArgumentException("${label}格式非法")
        }
    }

    private fun sendInternal(
        params: ValidatedSmtpParams,
        safeTitle: String,
        safeBody: String,
        extraSecrets: MutableList<String>
    ) {
        val rawSocket = socketFactory()
        var activeSocket: Socket = rawSocket
        try {
            if (!rawSocket.isConnected) {
                rawSocket.connect(InetSocketAddress(params.host, params.port), connectTimeoutMs)
            }
            rawSocket.soTimeout = readTimeoutMs

            if (params.security == "ssl") {
                val tlsSocket = wrapWithTls(rawSocket, params.host, params.port)
                activeSocket = tlsSocket
            }

            var io = openStreams(activeSocket)
            expectCode(readResponse(io.first), 220, label = "Greeting")

            val ehloHost = sanitizeHeader(params.host).ifBlank { "localhost" }
            var ehloResp = sendCommand(io.first, io.second, "EHLO $ehloHost", 250)

            if (params.security == "starttls") {
                sendCommand(io.first, io.second, "STARTTLS", 220)
                val tlsSocket = wrapWithTls(rawSocket, params.host, params.port)
                activeSocket = tlsSocket
                io = openStreams(activeSocket)
                ehloResp = sendCommand(io.first, io.second, "EHLO $ehloHost", 250)
            }

            val reader = io.first
            val writer = io.second

            if (params.username.isNotEmpty() && params.password.isNotEmpty()) {
                authenticate(reader, writer, ehloResp, params.username, params.password, extraSecrets)
            }

            sendCommand(reader, writer, "MAIL FROM:<${params.fromAddress}>", 250)
            for (rcpt in params.recipients) {
                sendCommand(reader, writer, "RCPT TO:<$rcpt>", 250, 251)
            }
            sendCommand(reader, writer, "DATA", 354)

            val mimeMessage = buildMimeMessage(
                fromAddress = params.fromAddress,
                recipients = params.recipients,
                subject = safeTitle,
                body = safeBody,
                domain = ehloHost
            )
            val stuffed = dotStuff(mimeMessage)
            writer.write(stuffed)
            if (!stuffed.endsWith("\r\n")) {
                writer.write("\r\n")
            }
            writer.write(".\r\n")
            writer.flush()

            expectCode(readResponse(reader), 250, label = "DATA end")

            runCatching {
                writeLine(writer, "QUIT")
                readResponse(reader)
            }
        } finally {
            runCatching { activeSocket.close() }
            if (activeSocket !== rawSocket) {
                runCatching { rawSocket.close() }
            }
        }
    }

    private fun wrapWithTls(rawSocket: Socket, host: String, port: Int): Socket {
        val wrapped = sslSocketFactory.createSocket(rawSocket, host, port, true)
        wrapped.soTimeout = readTimeoutMs
        if (wrapped is SSLSocket) {
            val sslParams = wrapped.sslParameters
            sslParams.endpointIdentificationAlgorithm = "HTTPS"
            wrapped.sslParameters = sslParams
            wrapped.startHandshake()
        }
        return wrapped
    }

    private fun openStreams(socket: Socket): Pair<BufferedReader, BufferedWriter> {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII))
        return reader to writer
    }

    private fun authenticate(
        reader: BufferedReader,
        writer: BufferedWriter,
        ehloResponse: SmtpResponse,
        username: String,
        password: String,
        extraSecrets: MutableList<String>
    ) {
        val authMechs = extractAuthMechanisms(ehloResponse)
        val usePlainOnly = "PLAIN" in authMechs && "LOGIN" !in authMechs

        if (usePlainOnly) {
            val payloadBytes = "\u0000$username\u0000$password".toByteArray(StandardCharsets.UTF_8)
            val encoded = Base64.getEncoder().encodeToString(payloadBytes)
            extraSecrets += encoded
            sendCommand(reader, writer, "AUTH PLAIN $encoded", 235)
        } else {
            val userB64 = Base64.getEncoder().encodeToString(username.toByteArray(StandardCharsets.UTF_8))
            val passB64 = Base64.getEncoder().encodeToString(password.toByteArray(StandardCharsets.UTF_8))
            extraSecrets += passB64
            sendCommand(reader, writer, "AUTH LOGIN", 334)
            sendCommand(reader, writer, userB64, 334)
            sendCommand(reader, writer, passB64, 235)
        }
    }

    private fun extractAuthMechanisms(ehloResponse: SmtpResponse): Set<String> {
        val mechs = linkedSetOf<String>()
        for (line in ehloResponse.lines) {
            val payload = if (line.length > 4) line.substring(4).trim() else ""
            if (payload.uppercase(Locale.US).startsWith("AUTH ") ||
                payload.uppercase(Locale.US).startsWith("AUTH=")
            ) {
                val rest = payload.substring(5).trim()
                rest.split(Regex("""\s+"""))
                    .map { it.trim().uppercase(Locale.US) }
                    .filter { it.isNotEmpty() }
                    .forEach { mechs += it }
            }
        }
        return mechs
    }

    private fun buildMimeMessage(
        fromAddress: String,
        recipients: List<String>,
        subject: String,
        body: String,
        domain: String
    ): String {
        val encodedSubject = Base64.getEncoder().encodeToString(subject.toByteArray(StandardCharsets.UTF_8))
        val encodedBody = MIME_BASE64_ENCODER.encodeToString(body.toByteArray(StandardCharsets.UTF_8))
        val dateStr = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now())
        val messageId = "<${UUID.randomUUID()}@${sanitizeHeader(domain).ifBlank { "localhost" }}>"

        val sb = StringBuilder()
        sb.append("From: ").append(sanitizeHeader(fromAddress)).append("\r\n")
        sb.append("To: ").append(recipients.joinToString(", ") { sanitizeHeader(it) }).append("\r\n")
        sb.append("Subject: =?UTF-8?B?").append(encodedSubject).append("?=\r\n")
        sb.append("Date: ").append(dateStr).append("\r\n")
        sb.append("Message-ID: ").append(messageId).append("\r\n")
        sb.append("MIME-Version: 1.0\r\n")
        sb.append("Content-Type: text/plain; charset=UTF-8\r\n")
        sb.append("Content-Transfer-Encoding: base64\r\n")
        sb.append("\r\n")
        sb.append(encodedBody)
        return sb.toString()
    }

    private fun sendCommand(
        reader: BufferedReader,
        writer: BufferedWriter,
        command: String,
        vararg expectedCodes: Int
    ): SmtpResponse {
        writeLine(writer, command)
        val resp = readResponse(reader)
        expectCode(resp, *expectedCodes, label = command.substringBefore(' '))
        return resp
    }

    private fun writeLine(writer: BufferedWriter, line: String) {
        writer.write(line)
        writer.write("\r\n")
        writer.flush()
    }

    private fun readResponse(reader: BufferedReader): SmtpResponse {
        val lines = mutableListOf<String>()
        var code = -1
        while (true) {
            val line = reader.readLine() ?: throw IOException("SMTP 连接意外断开")
            lines += line
            if (line.length >= 3 && line.substring(0, 3).all { it.isDigit() }) {
                val parsed = line.substring(0, 3).toInt()
                if (code == -1) {
                    code = parsed
                }
                val sep = if (line.length > 3) line[3] else ' '
                if (sep == ' ') {
                    return SmtpResponse(code = parsed, lines = lines, text = lines.joinToString(" | "))
                }
                if (sep != '-') {
                    return SmtpResponse(code = parsed, lines = lines, text = lines.joinToString(" | "))
                }
            } else {
                throw IOException("SMTP 响应格式异常: $line")
            }
        }
    }

    private fun expectCode(resp: SmtpResponse, vararg expectedCodes: Int, label: String) {
        if (resp.code !in expectedCodes) {
            throw IOException("SMTP $label 失败 (${resp.code}): ${resp.text}")
        }
    }

    private fun redactError(raw: String, extraSecrets: List<String>): String {
        var out = SecretMasker.redact(raw)
        for (secret in extraSecrets) {
            if (secret.isNotEmpty() && out.contains(secret)) {
                out = out.replace(secret, "***")
            }
        }
        return out
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000
        const val DEFAULT_READ_TIMEOUT_MS = 15_000
        const val MAX_RECIPIENTS = SmtpConfig.MAX_RECIPIENTS

        private val VALID_PRESETS = setOf("qq", "outlook", "custom")
        private val VALID_SECURITIES = setOf("ssl", "starttls", "none")
        private val EMAIL_ADDRESS_REGEX = Regex(
            """^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$"""
        )
        private val HEADER_INJECTION_REGEX = Regex("""[\r\n\u0000]+""")
        private val MIME_BASE64_ENCODER = Base64.getMimeEncoder(
            76,
            byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        )

        internal fun sanitizeHeader(value: String): String {
            return HEADER_INJECTION_REGEX.replace(value, " ").trim()
        }

        internal fun dotStuff(data: String): String {
            if (data.isEmpty()) return ""
            val normalized = data.replace("\r\n", "\n").replace("\r", "\n")
            val lines = normalized.split('\n')
            return lines.joinToString("\r\n") { line ->
                if (line.startsWith(".")) ".$line" else line
            }
        }
    }
}
