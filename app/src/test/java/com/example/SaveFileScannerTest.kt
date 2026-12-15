package com.example

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.SaveFileScanner
import com.example.data.model.CloudGame
import com.example.data.model.GameCategory
import com.example.data.model.LinkedFolder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SaveFileScannerTest {

    @Test
    fun `inferTitleFromManualPath resolves MyBoy variations to My Boy GBA`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scanner = SaveFileScanner(context)

        val (titleUpper, pkgUpper) = scanner.inferTitleFromManualPath("MyBoy/Save")
        assertEquals("My Boy! GBA", titleUpper)
        assertEquals("com.fastemulator.gba", pkgUpper)

        val (titleAndroidData, pkgAndroidData) = scanner.inferTitleFromManualPath(
            "Android/data/com.fastemulator.gba/files"
        )
        assertEquals("My Boy! GBA", titleAndroidData)
        assertEquals("com.fastemulator.gba", pkgAndroidData)
    }

    @Test
    fun `scanFolderPathDetailed scans direct folder and detects missing folder`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scanner = SaveFileScanner(context)
        @Suppress("DEPRECATION")
        val extRoot = Environment.getExternalStorageDirectory()
        val myBoySaveDir = File(extRoot, "MyBoy/save").apply { mkdirs() }
        val testSave = File(myBoySaveDir, "PokemonEmerald.sav").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        try {
            val outcome = scanner.scanFolderPathDetailed(
                relativeFolderPath = "MyBoy/save",
                appTitleOverride = "My Boy! GBA",
                packageHintOverride = "com.fastemulator.gba"
            )
            assertFalse(outcome.folderNotFound)
            assertEquals(1, outcome.files.size)
            assertEquals("PokemonEmerald.sav", outcome.files.first().fileName)

            val missingOutcome = scanner.scanFolderPathDetailed(
                relativeFolderPath = "NonExistentEmulator/DoesNotExist",
                appTitleOverride = "Missing",
                packageHintOverride = null
            )
            assertTrue(missingOutcome.folderNotFound)
        } finally {
            testSave.delete()
            myBoySaveDir.delete()
            myBoySaveDir.parentFile?.delete()
        }
    }

    @Test
    fun `readAndCompressSave and decompressGzipAndVerify roundtrip binary saves`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scanner = SaveFileScanner(context)
        val tempSave = File(context.cacheDir, "roundtrip_test.sav")
        val rawBytes = ByteArray(1024) { (it * 31 and 0xFF).toByte() }
        tempSave.writeBytes(rawBytes)

        try {
            val payload = scanner.readAndCompressSave(Uri.fromFile(tempSave).toString()).getOrThrow()
            assertTrue(payload.compressedData.isNotEmpty())
            assertEquals(rawBytes.size.toLong(), payload.originalBytes)

            val restored = scanner.decompressGzipAndVerify(
                compressedBytes = payload.compressedData,
                expectedSha256 = payload.sha256
            ).getOrThrow()
            assertArrayEquals(rawBytes, restored)
        } finally {
            tempSave.delete()
        }
    }

    @Test
    fun `resolveOriginalDeviceDestination preserves emulator path and avoids Ginx fallback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scanner = SaveFileScanner(context)

        val myBoyGame = CloudGame(
            id = "my_boy_gba",
            gameTitle = "My Boy! GBA",
            packageHint = "com.fastemulator.gba",
            folderLabel = "MyBoy/save",
            category = GameCategory.EMULATOR.name
        )
        assertEquals(
            "MyBoy/save",
            scanner.resolveOriginalDeviceDestination(myBoyGame, emptyList())
        )

        val hubOnlyGame = CloudGame(
            id = "hub_game",
            gameTitle = "Custom Game",
            packageHint = null,
            folderLabel = "Documents/Ginx/Custom Game",
            category = GameCategory.OTHER.name
        )
        assertNull(scanner.resolveOriginalDeviceDestination(hubOnlyGame, emptyList()))
    }

    @Test
    fun `resolveBestSafTargetFolder matches Android 14 Documents MyBoy and MyBoy Save trees`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scanner = SaveFileScanner(context)

        val game = CloudGame(
            id = "my_boy_gba",
            gameTitle = "My Boy! GBA",
            packageHint = "com.fastemulator.gba",
            folderLabel = "MyBoy/save",
            category = GameCategory.EMULATOR.name
        )

        val docsMyBoyFolder = LinkedFolder(
            uriString = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FMyBoy",
            displayName = "MyBoy",
            linkedAtMs = 1L
        )
        val matchDocs = scanner.resolveBestSafTargetFolder(game, listOf(docsMyBoyFolder))
        assertNotNull(matchDocs)
        assertEquals(docsMyBoyFolder.uriString, matchDocs?.folder?.uriString)

        val myBoySaveCapFolder = LinkedFolder(
            uriString = "content://com.android.externalstorage.documents/tree/primary%3AMyBoy%2FSave",
            displayName = "Save",
            linkedAtMs = 2L
        )
        val matchExactCap = scanner.resolveBestSafTargetFolder(game, listOf(myBoySaveCapFolder))
        assertNotNull(matchExactCap)
        assertEquals(null, matchExactCap?.subdirPrefix)
    }
}
