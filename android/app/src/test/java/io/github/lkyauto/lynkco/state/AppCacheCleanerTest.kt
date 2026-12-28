package io.github.lkyauto.lynkco.state

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppCacheCleanerTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val baseTimeMillis: Long = 1_700_000_000_000L

    @Test
    fun deletesExpiredTargetsAndSumsDeletedBytes() {
        val cacheDir = tempFolder.newFolder("cache")
        val exportsDir = File(cacheDir, "exports").apply { mkdirs() }
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }

        val coverTmp = createFile(File(cacheDir, "cover_import_12345.tmp"), 120, baseTimeMillis)
        val diagZip = createFile(File(exportsDir, "lynkco_diag_20261220.zip"), 250, baseTimeMillis)
        val otaApk = createFile(File(otaDir, "lynkco_1.2.3.apk"), 400, baseTimeMillis)
        val otaPart = createFile(File(otaDir, "lynkco_1.2.4.apk.part"), 80, baseTimeMillis)

        val nowMillis = baseTimeMillis + AppCacheCleaner.ARTIFACT_RETENTION_MILLIS + 1L
        val deletedBytes = AppCacheCleaner.clean(cacheDir, nowMillis)

        assertEquals(120L + 250L + 400L + 80L, deletedBytes)
        assertFalse(coverTmp.exists())
        assertFalse(diagZip.exists())
        assertFalse(otaApk.exists())
        assertFalse(otaPart.exists())
        assertEquals(0L, AppCacheCleaner.clean(cacheDir, nowMillis))
    }

    @Test
    fun preservesPendingUpdatesDuringAnActiveInstall() {
        val cache = tempFolder.newFolder("cache_active")
        val apk = createFile(File(cache, "ota/current.apk"), 42, baseTimeMillis)
        val part = createFile(File(cache, "ota/current.apk.part"), 15, baseTimeMillis)
        val export = createFile(File(cache, "exports/lynkco_diag_1.zip"), 24, baseTimeMillis)
        val now = baseTimeMillis + AppCacheCleaner.ARTIFACT_RETENTION_MILLIS + 5L
        assertEquals(24L, AppCacheCleaner.clean(cache, now, skipOta = true))
        assertTrue(apk.isFile)
        assertTrue(part.isFile)
        assertFalse(export.exists())
    }

    @Test
    fun respectsExactRetentionBoundaries() {
        val cacheDir = tempFolder.newFolder("cache_boundary")
        val exportsDir = File(cacheDir, "exports").apply { mkdirs() }
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }

        val coverTmp = createFile(File(cacheDir, "cover_import_0.tmp"), 32, baseTimeMillis)
        val otaPart = createFile(File(otaDir, "update.apk.part"), 48, baseTimeMillis)
        val diagZip = createFile(File(exportsDir, "lynkco_diag_a.zip"), 64, baseTimeMillis)
        val otaApk = createFile(File(otaDir, "update.apk"), 96, baseTimeMillis)

        val mtime = Files.getLastModifiedTime(coverTmp.toPath()).toMillis()

        // Exact 24h: all retained
        assertEquals(0L, AppCacheCleaner.clean(cacheDir, mtime + AppCacheCleaner.TEMP_RETENTION_MILLIS))
        assertTrue(coverTmp.exists())
        assertTrue(otaPart.exists())
        assertTrue(diagZip.exists())
        assertTrue(otaApk.exists())

        // 24h + 1ms: only temp/part deleted; diag/apk retained
        assertEquals(
            32L + 48L,
            AppCacheCleaner.clean(cacheDir, mtime + AppCacheCleaner.TEMP_RETENTION_MILLIS + 1L),
        )
        assertFalse(coverTmp.exists())
        assertFalse(otaPart.exists())
        assertTrue(diagZip.exists())
        assertTrue(otaApk.exists())

        // Exact 7d: diag/apk still retained
        assertEquals(0L, AppCacheCleaner.clean(cacheDir, mtime + AppCacheCleaner.ARTIFACT_RETENTION_MILLIS))
        assertTrue(diagZip.exists())
        assertTrue(otaApk.exists())

        // 7d + 1ms: diag/apk deleted
        assertEquals(
            64L + 96L,
            AppCacheCleaner.clean(cacheDir, mtime + AppCacheCleaner.ARTIFACT_RETENTION_MILLIS + 1L),
        )
        assertFalse(diagZip.exists())
        assertFalse(otaApk.exists())
    }

    @Test
    fun keepsUnknownAndFutureTimestamps() {
        val cacheDir = tempFolder.newFolder("cache_time")
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }

        val epochZeroFile = createFile(File(cacheDir, "cover_import_1.tmp"), 50, 0L)
        val futureOneMsFile = createFile(File(cacheDir, "cover_import_2.tmp"), 60, baseTimeMillis)
        val futureLaterFile = createFile(File(otaDir, "future.apk"), 70, baseTimeMillis + 60_000L)

        val actualFutureMtime = Files.getLastModifiedTime(futureOneMsFile.toPath()).toMillis()

        assertEquals(0L, AppCacheCleaner.clean(cacheDir, actualFutureMtime - 1L))
        assertTrue(epochZeroFile.exists())
        assertTrue(futureOneMsFile.exists())
        assertTrue(futureLaterFile.exists())

        // Non-positive nowMillis retains everything safely
        val expiredFile = createFile(File(cacheDir, "cover_import_3.tmp"), 40, 1_000L)
        assertEquals(0L, AppCacheCleaner.clean(cacheDir, 0L))
        assertTrue(expiredFile.exists())
    }

    @Test
    fun keepsNonMatchingNamesNestedFilesAndSiblingAppData() {
        val appRoot = tempFolder.newFolder("app_root")
        val cacheDir = File(appRoot, "cache").apply { mkdirs() }
        val filesDir = File(appRoot, "files").apply { mkdirs() }
        val exportsDir = File(cacheDir, "exports").apply { mkdirs() }
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }
        val oldTime = baseTimeMillis
        val nowMillis = baseTimeMillis + 30L * AppCacheCleaner.TEMP_RETENTION_MILLIS

        val preservedFiles = listOf(
            // Sibling filesDir / persistent app data
            createFile(File(filesDir, "cover_import_1.tmp"), 10, oldTime),
            createFile(File(filesDir, "vehicle_status.json"), 10, oldTime),
            createFile(File(filesDir, "account.json"), 10, oldTime),
            createFile(File(filesDir, "notification_history.json"), 10, oldTime),
            // Non-matching root cache files
            createFile(File(cacheDir, "cover_import_.tmp"), 10, oldTime),
            createFile(File(cacheDir, "cover_import_abc.tmp"), 10, oldTime),
            createFile(File(cacheDir, "cover_import_123.tmp.bak"), 10, oldTime),
            createFile(File(cacheDir, "other_cache.dat"), 10, oldTime),
            // Non-matching exports files
            createFile(File(exportsDir, "lynkco_diag_.zip"), 10, oldTime),
            createFile(File(exportsDir, "other_diag_1.zip"), 10, oldTime),
            createFile(File(exportsDir, "lynkco_diag_1.txt"), 10, oldTime),
            // Non-matching ota files
            createFile(File(otaDir, ".apk"), 10, oldTime),
            createFile(File(otaDir, ".apk.part"), 10, oldTime),
            createFile(File(otaDir, "release.apk.sha256"), 10, oldTime),
            createFile(File(otaDir, "readme.txt"), 10, oldTime),
            // Nested files (no recursion)
            createFile(File(cacheDir, "cover_import_999.tmp/cover_import_888.tmp"), 10, oldTime),
            createFile(File(exportsDir, "nested/lynkco_diag_nested.zip"), 10, oldTime),
            createFile(File(exportsDir, "lynkco_diag_dir.zip/inner.txt"), 10, oldTime),
            createFile(File(otaDir, "nested/nested.apk"), 10, oldTime),
            createFile(File(otaDir, "nested/nested.apk.part"), 10, oldTime),
            createFile(File(otaDir, "dir.apk/inner.bin"), 10, oldTime),
        )

        val deletedBytes = AppCacheCleaner.clean(cacheDir, nowMillis)

        assertEquals(0L, deletedBytes)
        preservedFiles.forEach { file ->
            assertTrue("Expected file to be preserved: ${file.path}", file.exists())
        }
    }

    @Test
    fun skipsSymbolicLinkFilesAndDirectories() {
        val workspace = tempFolder.newFolder("symlink_test")
        val cacheDir = File(workspace, "cache").apply { mkdirs() }
        val otaDir = File(cacheDir, "ota").apply { mkdirs() }
        val protectedDir = File(workspace, "protected").apply { mkdirs() }
        val oldTime = baseTimeMillis
        val nowMillis = baseTimeMillis + 30L * AppCacheCleaner.TEMP_RETENTION_MILLIS

        val targetCover = createFile(File(protectedDir, "cover_target.tmp"), 100, oldTime)
        val targetApk = createFile(File(protectedDir, "target.apk"), 200, oldTime)
        val targetDiagInProtectedDir = createFile(
            File(protectedDir, "lynkco_diag_secret.zip"),
            300,
            oldTime,
        )

        val linkCover = cacheDir.toPath().resolve("cover_import_101.tmp")
        val linkApk = otaDir.toPath().resolve("linked.apk")
        val linkExportsDir = cacheDir.toPath().resolve("exports")
        val linkRootCache = workspace.toPath().resolve("cache_link")

        val canCreateSymlinks = tryCreateSymbolicLink(linkCover, targetCover.toPath()) &&
            tryCreateSymbolicLink(linkApk, targetApk.toPath()) &&
            tryCreateSymbolicLink(linkExportsDir, protectedDir.toPath()) &&
            tryCreateSymbolicLink(linkRootCache, cacheDir.toPath())

        assumeTrue("Symbolic link creation is unavailable in this environment", canCreateSymlinks)

        val realExpiredCover = createFile(File(cacheDir, "cover_import_202.tmp"), 42, oldTime)

        // Symlink as cacheDir root must be skipped entirely
        assertEquals(0L, AppCacheCleaner.clean(linkRootCache.toFile(), nowMillis))
        assertTrue(realExpiredCover.exists())

        // Real cacheDir cleans only the real expired file, skipping all symlinks and targets
        assertEquals(42L, AppCacheCleaner.clean(cacheDir, nowMillis))
        assertFalse(realExpiredCover.exists())

        assertTrue(Files.exists(linkCover, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(linkApk, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(linkExportsDir, LinkOption.NOFOLLOW_LINKS))
        assertTrue(targetCover.exists())
        assertTrue(targetApk.exists())
        assertTrue(targetDiagInProtectedDir.exists())
    }

    @Test
    fun handlesMissingCacheDirAndFileCollisionsGracefully() {
        val root = tempFolder.newFolder("edge_cases")
        val nowMillis = baseTimeMillis + 30L * AppCacheCleaner.TEMP_RETENTION_MILLIS

        // Non-existent cacheDir
        assertEquals(0L, AppCacheCleaner.clean(File(root, "does_not_exist"), nowMillis))

        // Regular file passed as cacheDir
        val fileAsCache = createFile(File(root, "not_a_dir"), 25, baseTimeMillis)
        assertEquals(0L, AppCacheCleaner.clean(fileAsCache, nowMillis))
        assertTrue(fileAsCache.exists())

        // Regular files named exports / ota inside cacheDir do not abort root cleanup
        val cacheDir = File(root, "cache_with_files").apply { mkdirs() }
        val exportsFile = createFile(File(cacheDir, "exports"), 15, baseTimeMillis)
        val otaFile = createFile(File(cacheDir, "ota"), 15, baseTimeMillis)
        val expiredCover = createFile(File(cacheDir, "cover_import_7.tmp"), 55, baseTimeMillis)

        assertEquals(55L, AppCacheCleaner.clean(cacheDir, nowMillis))
        assertFalse(expiredCover.exists())
        assertTrue(exportsFile.exists())
        assertTrue(otaFile.exists())
    }

    private fun createFile(
        file: File,
        sizeBytes: Int,
        lastModifiedMillis: Long,
    ): File {
        file.parentFile?.mkdirs()
        Files.write(file.toPath(), ByteArray(sizeBytes) { 1 })
        Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(lastModifiedMillis))
        return file
    }

    private fun tryCreateSymbolicLink(link: Path, target: Path): Boolean {
        return try {
            Files.createSymbolicLink(link, target)
            true
        } catch (ignored: UnsupportedOperationException) {
            false
        } catch (ignored: SecurityException) {
            false
        } catch (ignored: IOException) {
            false
        }
    }
}
