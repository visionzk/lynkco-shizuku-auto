package io.github.lkyauto.lynkco.rules

import java.io.File

class RulesRepository(
    private val defaultLoader: () -> String,
    private val overrideFile: File
) {
    private val defaultRawLazy: String by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { defaultLoader() }

    @Volatile
    private var cachedOverrideRaw: String? = null

    @Volatile
    private var cachedOverrideLastMod: Long = 0L

    @Volatile
    private var cachedOverrideLength: Long = 0L

    @Volatile
    private var cachedParsedResult: ParsedRulesResult? = null

    @Volatile
    private var cachedParsedFromOverride: Boolean = false

    fun hasOverride(): Boolean = overrideFile.exists() && overrideFile.length() > 0L

    @Synchronized
    fun readActiveRawJson(): String {
        val exists = overrideFile.exists()
        val length = if (exists) overrideFile.length() else 0L
        if (exists && length > 0L) {
            val lastMod = overrideFile.lastModified()
            val hit = cachedOverrideRaw
            if (hit != null && lastMod == cachedOverrideLastMod && length == cachedOverrideLength) {
                return hit
            }
            val loaded = runCatching { overrideFile.readText(Charsets.UTF_8) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            if (loaded != null) {
                cachedOverrideRaw = loaded
                cachedOverrideLastMod = lastMod
                cachedOverrideLength = length
                return loaded
            }
        }
        return defaultRawLazy
    }

    @Synchronized
    fun load(): ParsedRulesResult {
        val exists = overrideFile.exists()
        val length = if (exists) overrideFile.length() else 0L
        if (exists && length > 0L) {
            val lastMod = overrideFile.lastModified()
            val cached = cachedParsedResult
            if (cached != null &&
                cachedParsedFromOverride &&
                lastMod == cachedOverrideLastMod &&
                length == cachedOverrideLength
            ) {
                return cached
            }
            val raw = readActiveRawJson()
            if (raw.isNotBlank()) {
                val parsed = runCatching { RulesParser.parse(raw) }.getOrNull()
                if (parsed != null) {
                    cachedParsedResult = parsed
                    cachedParsedFromOverride = true
                    cachedOverrideLastMod = lastMod
                    cachedOverrideLength = length
                    return parsed
                }
            }
        }
        val cachedDefault = cachedParsedResult
        if (cachedDefault != null && !cachedParsedFromOverride) {
            return cachedDefault
        }
        val parsedDefault = RulesParser.parse(defaultRawLazy)
        cachedParsedResult = parsedDefault
        cachedParsedFromOverride = false
        return parsedDefault
    }

    @Synchronized
    fun saveOverride(jsonText: String): ParsedRulesResult {
        val parsed = RulesParser.parse(jsonText)
        overrideFile.parentFile?.mkdirs()
        val tmpFile = File(overrideFile.parentFile, "${overrideFile.name}.tmp")
        tmpFile.writeText(jsonText, Charsets.UTF_8)
        if (overrideFile.exists()) {
            overrideFile.delete()
        }
        if (!tmpFile.renameTo(overrideFile)) {
            overrideFile.writeText(jsonText, Charsets.UTF_8)
            tmpFile.delete()
        }
        cachedOverrideRaw = jsonText
        cachedOverrideLastMod = overrideFile.lastModified()
        cachedOverrideLength = overrideFile.length()
        cachedParsedResult = parsed
        cachedParsedFromOverride = true
        return parsed
    }

    @Synchronized
    fun resetToDefault() {
        cachedOverrideRaw = null
        cachedOverrideLastMod = 0L
        cachedOverrideLength = 0L
        cachedParsedResult = null
        cachedParsedFromOverride = false
        if (overrideFile.exists()) {
            overrideFile.delete()
        }
    }
}
