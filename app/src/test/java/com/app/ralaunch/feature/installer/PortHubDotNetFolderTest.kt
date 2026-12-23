package com.app.ralaunch.feature.installer

import com.app.ralaunch.feature.installer.plugins.PortHubDotNetFolderInstallPlugin.Companion.gameIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PortHubDotNetFolderTest {
    @Test fun `finds the game among its files`() {
        val game = listOf("Game.dll", "Game.exe", "Game.runtimeconfig.json", "MonoGame.Framework.dll", "Content/a.xnb")
        assertEquals("Game", gameIn(game))
        assertEquals("in a folder", "Game", gameIn(game.map { "In here/$it" }))
        assertNull("no MonoGame", gameIn(game - "MonoGame.Framework.dll"))
        assertNull("FNA games have their own way", gameIn(game + "FNA.dll"))
        assertNull(".NET Framework", gameIn(game - "Game.runtimeconfig.json"))
        assertNull("two programs", gameIn(game + listOf("Tool.dll", "Tool.runtimeconfig.json")))
    }
}
