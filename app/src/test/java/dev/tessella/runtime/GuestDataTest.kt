package dev.tessella.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GuestDataTest {

    @Test
    fun readsExpansionName() {
        val expansion = GuestData.expansion("main.42.com.example.game.obb")
        assertNotNull(expansion)
        assertEquals("main", expansion!!.kind)
        assertEquals("42", expansion.version)
        assertEquals("com.example.game", expansion.packageName)
    }

    @Test
    fun readsPatchWithUppercaseExtension() {
        val expansion = GuestData.expansion("patch.7.com.example.obb")
        assertNotNull(expansion)
        assertEquals("patch", expansion!!.kind)
        assertEquals("com.example", expansion.packageName)
    }

    @Test
    fun ignoresNamesThatAreNotExpansionFiles() {
        assertNull(GuestData.expansion("main.42.com.example.game.obb.bak"))
        assertNull(GuestData.expansion("com.example.game.obb"))
        assertNull(GuestData.expansion("main.42.game.obb"))
        assertNull(GuestData.expansion("main..com.example.obb"))
        assertNull(GuestData.expansion("main.42.com.example.zip"))
        assertNull(GuestData.expansion("xmain.42.com.example.obb"))
    }

    @Test
    fun keepsPlainRelativeZipNames() {
        assertEquals("a.txt", GuestData.safePath("a.txt"))
        assertEquals("Android/obb/com.example/main.1.com.example.obb", GuestData.safePath(
            "Android/obb/com.example/main.1.com.example.obb",
        ))
        assertEquals("a b/c.d", GuestData.safePath("a b/c.d"))
    }

    @Test
    fun dropsTheFolderAnArchiveWasPackedIn() {
        assertEquals(
            "android/obb/com.example/main.1.com.example.obb",
            GuestData.shared("Minecraft/Android/obb/com.example/main.1.com.example.obb"),
        )
        assertEquals(
            "android/data/com.example/files/save.dat",
            GuestData.shared("com.example/Android/data/com.example/files/save.dat"),
        )
    }

    @Test
    fun spellsTheSharedPrefixTheWayTheContainerCreatesIt() {
        assertEquals(
            "android/obb/com.example/main.1.com.example.obb",
            GuestData.shared("Android/obb/com.example/main.1.com.example.obb"),
        )
        assertEquals(
            "android/obb/com.example/main.1.com.example.obb",
            GuestData.shared("tessella/android/obb/com.example/main.1.com.example.obb"),
        )
    }

    @Test
    fun placesAnExpansionFileThatCameWithoutItsPrefix() {
        assertEquals(
            "android/obb/com.example/main.1.com.example.obb",
            GuestData.shared("repack/main.1.com.example.obb"),
        )
        assertEquals(
            "android/obb/com.example/patch.2.com.example.obb",
            GuestData.shared("patch.2.com.example.obb"),
        )
        assertEquals(
            "android/obb/com.example/main.1.com.example.obb",
            GuestData.shared("Android/obb/main.1.com.example.obb"),
        )
    }

    @Test
    fun leavesUnrelatedEntriesWhereTheyAre() {
        assertEquals("game/save.dat", GuestData.shared("game/save.dat"))
        assertEquals("Minecraft/files/config", GuestData.shared("Minecraft/files/config"))
        assertEquals("main.1.com.example.obb.bak", GuestData.shared("main.1.com.example.obb.bak"))
        assertEquals("Android/media/com.example/x.mp3", GuestData.shared(
            "Android/media/com.example/x.mp3",
        ))
    }

    @Test
    fun refusesPathsThatLeaveTheRoot() {
        assertNull(GuestData.safePath("../escape.txt"))
        assertNull(GuestData.safePath("a/../../escape.txt"))
        assertNull(GuestData.safePath("/absolute.txt"))
        assertNull(GuestData.safePath("./relative.txt"))
        assertNull(GuestData.safePath("a//b.txt"))
        assertNull(GuestData.safePath("windows\\path.txt"))
        assertNull(GuestData.safePath("C:/drive.txt"))
        assertNull(GuestData.safePath(""))
    }

    @Test
    fun extractsFilesAndDropsTraversalEntries() {
        val root = Files.createTempDirectory("guestdata").toFile()
        try {
            val archive = ByteArrayOutputStream()
            ZipOutputStream(archive).use { zip ->
                zip.putNextEntry(ZipEntry("game/save.dat"))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("readme.txt"))
                zip.write("hello".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("../escape.txt"))
                zip.write(byteArrayOf(9))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("__MACOSX/junk"))
                zip.write(byteArrayOf(9))
                zip.closeEntry()
            }

            val result = GuestData.extract(
                ByteArrayInputStream(archive.toByteArray()),
                root,
                expected = archive.size().toLong(),
            )

            assertEquals(2, result.files)
            assertEquals(5L + 3L, result.bytes)
            assertEquals(2, result.skipped)
            assertEquals(3, File(root, "game/save.dat").readBytes().size)
            assertEquals("hello", File(root, "readme.txt").readText())
            assertFalse(File(root.parentFile, "escape.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unpacksAWrappedArchiveIntoTheSharedTree() {
        val root = Files.createTempDirectory("guestdata").toFile()
        try {
            val archive = ByteArrayOutputStream()
            ZipOutputStream(archive).use { zip ->
                zip.putNextEntry(ZipEntry("Minecraft/Android/obb/com.example/main.1.com.example.obb"))
                zip.write(byteArrayOf(7, 7, 7, 7))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("Minecraft/Android/data/com.example/files/save.dat"))
                zip.write(byteArrayOf(1, 2))
                zip.closeEntry()
            }

            val result = GuestData.extract(
                ByteArrayInputStream(archive.toByteArray()),
                root,
                expected = archive.size().toLong(),
                place = GuestData::shared,
            )

            assertEquals(2, result.files)
            assertEquals(4, File(root, "android/obb/com.example/main.1.com.example.obb")
                .readBytes().size)
            assertEquals(2, File(root, "android/data/com.example/files/save.dat")
                .readBytes().size)
            assertFalse(File(root, "Minecraft").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stopsWhenCancelled() {
        val root = Files.createTempDirectory("guestdata").toFile()
        try {
            val archive = ByteArrayOutputStream()
            ZipOutputStream(archive).use { zip ->
                zip.putNextEntry(ZipEntry("one.txt"))
                zip.write(ByteArray(1024))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("two.txt"))
                zip.write(ByteArray(1024))
                zip.closeEntry()
            }

            val result = GuestData.extract(
                ByteArrayInputStream(archive.toByteArray()),
                root,
                expected = 0,
                cancelled = { true },
            )

            assertEquals(0, result.files)
            assertFalse(File(root, "one.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun normalizesGameloftSharedCachePrefix() {
        assertEquals(
            "gameloft/games/GloftBPHP/data/file.dat",
            GuestData.shared("Cache/Gameloft/Games/GloftBPHP/data/file.dat"),
        )
        assertEquals(
            "gameloft/games/GloftMCHP/data/a.dat",
            GuestData.shared("gameloft/games/GloftMCHP/data/a.dat"),
        )
        assertEquals(
            "gameloft/games/GloftN2HP/actors.gla",
            GuestData.shared("NOVA2/GloftN2HP/actors.gla"),
        )
        assertEquals(
            "android/data/com.gameloft.android.ANMP.GloftCAHM/files/Buildings.bar",
            GuestData.shared("com.gameloft.android.ANMP.GloftCAHM/files/Buildings.bar"),
        )
        assertEquals(
            "android/data/com.ea.games.r3_row/cache/app.dat",
            GuestData.shared("Cache/com.ea.games.r3_row/cache/app.dat"),
        )
        assertFalse(GuestData.hasSharedLayout("random/folder/save.dat"))
        assertFalse(GuestData.hasSharedLayout("Minecraft/files/config"))
        assertEquals(true, GuestData.hasSharedLayout("Cache/Gameloft/Games/GloftBPHP/data/file.dat"))
        assertEquals(true, GuestData.hasSharedLayout("Pkg/Android/obb/com.example/main.1.com.example.obb"))
        assertEquals(true, GuestData.hasSharedLayout("com.gameloft.android.ANMP.GloftCAHM/files/a.dat"))
        assertEquals(true, GuestData.hasSharedLayout("GloftN2HP/actors.gla"))
    }

    @Test
    fun prefersExternalFilesWhenNonEmpty() {
        val root = Files.createTempDirectory("tessella-ext-1").toFile()
        try {
            val external = File(root, "external/files").apply { mkdirs() }
            val internal = File(root, "files").apply { mkdirs() }
            File(external, "user.dat").writeBytes(ByteArray(16))
            File(internal, "big.obb").writeBytes(ByteArray(1024 * 1024 + 16))
            assertEquals(external, GuestStorage.resolveExternalFilesDir(external, internal))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fallsBackToInternalFilesWhenExternalEmptyAndInternalHasAssets() {
        val root = Files.createTempDirectory("tessella-ext-2").toFile()
        try {
            val external = File(root, "external/files").apply { mkdirs() }
            val internal = File(root, "files").apply { mkdirs() }
            File(external, ".nomedia").writeText("")
            val largeFile = File(internal, "main.sa2.game.obb").apply { writeBytes(ByteArray(1024 * 1024)) }
            assertEquals(internal, GuestStorage.resolveExternalFilesDir(external, internal))

            largeFile.delete()
            val sub = File(internal, "data").apply { mkdirs() }
            File(sub, "level.pak").writeText("ok")
            assertEquals(internal, GuestStorage.resolveExternalFilesDir(external, internal))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun keepsExternalFilesWhenInternalOnlyHasSmallOrRuntimeFiles() {
        val root = Files.createTempDirectory("tessella-ext-3").toFile()
        try {
            val external = File(root, "external/files").apply { mkdirs() }
            val internal = File(root, "files").apply { mkdirs() }
            File(internal, ".nomedia").writeText("")
            File(internal, "settings").writeBytes(ByteArray(256))
            val runtimeLibDir = File(internal, "DecRawsoLib").apply { mkdirs() }
            File(runtimeLibDir, "libgame.so").writeBytes(ByteArray(2048))
            assertEquals(external, GuestStorage.resolveExternalFilesDir(external, internal))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolvesObbVersionCodeAndLooseObbNamesForTargetGame() {
        val mismatched = GuestData.resolveObbTarget(
            fileName = "main.100.com.example.game.obb",
            targetPackage = "com.example.game",
            targetVersionCode = 205L,
        )
        assertNotNull(mismatched)
        assertEquals("main", mismatched!!.kind)
        assertEquals("205", mismatched.version)
        assertEquals("com.example.game", mismatched.packageName)

        val looseMain = GuestData.resolveObbTarget(
            fileName = "game_assets.obb",
            targetPackage = "com.example.game",
            targetVersionCode = 42L,
        )
        assertNotNull(looseMain)
        assertEquals("main", looseMain!!.kind)
        assertEquals("42", looseMain.version)
        assertEquals("com.example.game", looseMain.packageName)

        val loosePatch = GuestData.resolveObbTarget(
            fileName = "patch_hd.OBB",
            targetPackage = "com.example.game",
            targetVersionCode = 42L,
        )
        assertNotNull(loosePatch)
        assertEquals("patch", loosePatch!!.kind)
        assertEquals("42", loosePatch.version)

        assertNull(GuestData.resolveObbTarget("loose.obb", targetPackage = null, targetVersionCode = null))
        assertNull(GuestData.resolveObbTarget("archive.zip", targetPackage = "com.example.game", targetVersionCode = 42L))
    }

    @Test
    fun validatesFreeSpaceWithSafetyMargin() {
        assertEquals(true, GuestData.hasEnoughFreeSpace(availableBytes = 200L, requiredBytes = 100L, marginBytes = 50L))
        assertFalse(GuestData.hasEnoughFreeSpace(availableBytes = 149L, requiredBytes = 100L, marginBytes = 50L))
        assertFalse(GuestData.hasEnoughFreeSpace(availableBytes = 0L, requiredBytes = 10L, marginBytes = 0L))
        assertEquals(true, GuestData.hasEnoughFreeSpace(availableBytes = 10L, requiredBytes = 0L, marginBytes = 50L))
    }

    @Test
    fun atomicExtractRollsBackCompletelyOnCancellationAndLeavesNoTempFiles() {
        val root = Files.createTempDirectory("tessella-atomic-cancel").toFile()
        try {
            val existing = File(root, "android/data/com.example/files/save.dat").apply {
                parentFile!!.mkdirs()
                writeText("original-save")
            }
            val archive = ByteArrayOutputStream()
            ZipOutputStream(archive).use { zip ->
                zip.putNextEntry(ZipEntry("Android/data/com.example/files/save.dat"))
                zip.write("overwritten-save".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("Android/obb/com.example/main.1.com.example.obb"))
                zip.write(ByteArray(4096) { 0x5A })
                zip.closeEntry()
            }
            val raw = archive.toByteArray()
            var progressCalls = 0
            val result = GuestData.extract(
                input = ByteArrayInputStream(raw),
                root = root,
                expected = raw.size.toLong(),
                cancelled = { progressCalls >= 1 },
                place = GuestData::shared,
                progress = { progressCalls++ },
            )
            assertEquals(0, result.files)
            assertEquals("original-save", existing.readText())
            assertFalse(File(root, "android/obb/com.example/main.1.com.example.obb").exists())
            val leftovers = root.walkTopDown().filter {
                it.name.endsWith(".part") || it.name.startsWith(".tessella-stage-")
            }.toList()
            assertEquals(emptyList<File>(), leftovers)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicExtractRollsBackCompletelyOnCorruptedZipStream() {
        val root = Files.createTempDirectory("tessella-atomic-corrupt").toFile()
        try {
            val archive = ByteArrayOutputStream()
            ZipOutputStream(archive).use { zip ->
                zip.putNextEntry(ZipEntry("Android/data/com.example/files/first.bin"))
                zip.write("valid-first-file".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("Android/data/com.example/files/second.bin"))
                val rng = java.util.Random(42L)
                val noisy = ByteArray(16 * 1024).also { rng.nextBytes(it) }
                zip.write(noisy)
                zip.closeEntry()
            }
            val raw = archive.toByteArray()
            val truncated = raw.copyOf(raw.size / 2)
            var failed = false
            try {
                GuestData.extract(
                    input = ByteArrayInputStream(truncated),
                    root = root,
                    expected = truncated.size.toLong(),
                    place = GuestData::shared,
                )
            } catch (_: Exception) {
                failed = true
            }
            assertEquals(true, failed)
            assertFalse(File(root, "android/data/com.example/files/first.bin").exists())
            assertFalse(File(root, "android/data/com.example/files/second.bin").exists())
            val leftovers = root.walkTopDown().filter {
                it.name.endsWith(".part") || it.name.startsWith(".tessella-stage-")
            }.toList()
            assertEquals(emptyList<File>(), leftovers)
        } finally {
            root.deleteRecursively()
        }
    }
}
