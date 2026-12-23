package com.app.ralaunch.core.platform.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PortHubSdlChoiceTest {
    private fun program(vararg strings: String) = File.createTempFile("game", ".exe").apply {
        deleteOnExit()
        writeBytes(strings.fold(byteArrayOf('M'.code.toByte(), 'Z'.code.toByte())) { b, s ->
            b + (s.length * 2 + 1).toByte() + s.toByteArray(Charsets.UTF_16LE) + 0
        })
    }

    @Test fun `only a game that picks SDL3 itself gets it`() {
        assertTrue(SdlVersion.choosesSdl3(program("a", "FNA_PLATFORM_BACKEND", "SDL3", "b")))
        assertFalse(SdlVersion.choosesSdl3(program("FNA_PLATFORM_BACKEND", "SDL2")))
        assertFalse("FNA's own check", SdlVersion.choosesSdl3(program("SDL3", "FNA_PLATFORM_BACKEND", "b")))
        assertFalse(SdlVersion.choosesSdl3(File("nothing here")))
    }
}
