package io.github.lkyauto.lynkco.state

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Only app-created, reproducible files under cacheDir. Never traverse subtrees or links. */
internal object AppCacheCleaner {
    const val TEMP_RETENTION_MILLIS = 24L * 60 * 60 * 1000
    const val ARTIFACT_RETENTION_MILLIS = 7 * TEMP_RETENTION_MILLIS
    private val cover = Regex("cover_import_[0-9]+\\.tmp")
    private val diagnostic = Regex("lynkco_diag_.+\\.zip")

    fun clean(cacheDir: File, nowMillis: Long = System.currentTimeMillis(), skipOta: Boolean = false): Long {
        val root = cacheDir.toPath()
        if (nowMillis <= 0L || !Files.isDirectory(root, NOFOLLOW_LINKS)) return 0L
        var deleted = cleanDirectory(root, nowMillis) { name ->
            TEMP_RETENTION_MILLIS.takeIf { cover.matches(name) }
        }
        deleted += cleanDirectory(root.resolve("exports"), nowMillis) { name ->
            ARTIFACT_RETENTION_MILLIS.takeIf { diagnostic.matches(name) }
        }
        if (!skipOta) {
            deleted += cleanDirectory(root.resolve("ota"), nowMillis) { name ->
                when {
                    name.endsWith(".apk.part") && name.length > ".apk.part".length -> TEMP_RETENTION_MILLIS
                    name.endsWith(".apk") && name.length > ".apk".length -> ARTIFACT_RETENTION_MILLIS
                    else -> null
                }
            }
        }
        return deleted
    }

    private fun cleanDirectory(dir: Path, now: Long, retention: (String) -> Long?): Long {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return 0
        var bytes = 0L
        // A concurrent eviction by Android should not cancel cleanup of other files.
        runCatching {
            Files.newDirectoryStream(dir).use { files ->
                for (path in files) {
                    val ttl = retention(path.fileName.toString()) ?: continue
                    runCatching {
                        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                        val stamp = attrs.lastModifiedTime().toMillis()
                        if (attrs.isRegularFile && stamp > 0 && now - stamp > ttl && Files.deleteIfExists(path)) {
                            bytes += attrs.size()
                        }
                    }
                }
            }
        }
        return bytes
    }
}
