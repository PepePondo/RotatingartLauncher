package com.app.ralaunch.feature.installer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PortHubGameLaunchTest {
    @Test fun `only a change of contents counts as an update`() {
        val first = zip(1_000_000_000_000, "Game.exe" to "one", "Content/a" to "x")
        assertEquals(first, zip(1_100_000_000_000, "Content/a" to "x", "Game.exe" to "one"))
        assertNotEquals(first, zip(1_000_000_000_000, "Game.exe" to "two", "Content/a" to "x"))
        assertNotEquals(first, zip(1_000_000_000_000, "Game.exe" to "one"))
        assertNull(PortHubGameLaunch.contentsOf(File("missing.zip")))
    }

    @Test fun `one file is one game, however it is named`() {
        val f = File.createTempFile("game", ".zip")
        assertEquals(PortHubGameLaunch.realPath(f.path), PortHubGameLaunch.realPath("${f.parent}/./x/../${f.name}"))
        f.delete()
    }

    @Test fun `Terraria first gets the screen's shape, and keeps the player's size`() {
        val saves = File.createTempFile("saves", "").also { it.delete() }
        PortHubGameLaunch.setFirstTerrariaSize(saves, 1080, 1920)
        val first = File(saves, "tModLoader/config.json")
        assertEquals("{\"LastLaunchedTModLoaderVersion\":\"2023.9\",\"DisplayWidth\":1280,\"DisplayHeight\":720}", first.readText().filterNot { it.isWhitespace() })
        assertEquals(first.readText(), File(saves, "config.json").readText())
        first.writeText("mine")
        PortHubGameLaunch.setFirstTerrariaSize(saves, 2340, 1080)
        assertEquals("mine", first.readText())
        saves.deleteRecursively()
    }

    private fun zip(time: Long, vararg files: Pair<String, String>): String? {
        val f = File.createTempFile("game", ".zip")
        ZipOutputStream(f.outputStream()).use { z ->
            for ((name, text) in files) { z.putNextEntry(ZipEntry(name).also { it.time = time }); z.write(text.toByteArray()); z.closeEntry() }
        }
        return PortHubGameLaunch.contentsOf(f).also { f.delete() }
    }
}
