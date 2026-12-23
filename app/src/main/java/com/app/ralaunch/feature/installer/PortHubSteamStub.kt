package com.app.ralaunch.feature.installer

import android.content.Context
import java.io.File

/**
 * PortHub: Steamworks.NET 20.x games stop when Steam doesn't start. This gives them PortHub's stand-in Steam API
 * (porthub/steam-stub, which reports "Steam running, nothing to report").
 *
 * Android won't load native code from shared storage, where the launcher keeps games, so the library goes to
 * the app's private files and a Steamworks.NET.dll.config next to the game maps "steam_api" to it (Mono reads
 * per-assembly dllmaps). Games on the older Steamworks.NET (7.x-9.x, e.g. Celeste) call Steam through the CSteamworks
 * wrapper instead; they get the stand-in CSteamworks (porthub/steam-stub/csteamworks_stub.c) the same way. Other games
 * keep their behaviour.
 */
object PortHubSteamStub {
    /** Where [ensure] keeps the stand-in for the newer Steamworks.NET. */
    fun library(context: Context) = File(File(context.filesDir, "porthub"), "libsteam_api.so")

    /** Sets the stand-in up for the game in [gameDir] when it needs it. Safe to call on every launch. */
    fun ensure(context: Context, gameDir: File) {
        dropStartupSection(gameDir)
        if (gameDir.listFiles().orEmpty().any { it.name.endsWith(".runtimeconfig.json") }) {
            // .NET reads no dllmaps: PortHub's patch (SteamLibrary.cs) looks for this copy.
            privateCopy(context, "libsteam_api.so")
            return
        }
        val steamworks = File(gameDir, "Steamworks.NET.dll")
        if (!steamworks.isFile) return
        val maps = when {
            isVersion20(steamworks) -> privateCopy(context, "libsteam_api.so").let { listOf("steam_api" to it, "steam_api64" to it) }
            usesCSteamworks(steamworks) -> listOf("CSteamworks" to privateCopy(context, "libCSteamworks.so"))
            else -> return
        }
        val config = File(gameDir, "Steamworks.NET.dll.config")
        val wanted = """<?xml version="1.0" encoding="utf-8"?>
<!-- PortHub: Steam isn't on Android; map Steamworks.NET to PortHub's stand-in Steam API. -->
<configuration>
""" + maps.joinToString("") { (dll, lib) -> "  <dllmap dll=\"$dll\" target=\"${lib.absolutePath}\" />\n" } + """</configuration>
"""
        if (!config.isFile || config.readText() != wanted) config.writeText(wanted)
        // A copy next to the game can't be loaded from shared storage and only confuses things.
        File(gameDir, "libsteam_api.so").delete()
    }

    /** Copies the bundled stand-in [name] to the app's private files, refreshed whenever a launcher update changes it. */
    private fun privateCopy(context: Context, name: String): File {
        val lib = File(File(context.filesDir, "porthub"), name)
        val bundled = context.assets.open("porthub/$name").use { it.readBytes() }
        if (!lib.isFile || !lib.readBytes().contentEquals(bundled)) {
            lib.parentFile?.mkdirs()
            lib.writeBytes(bundled)
            lib.setReadable(true, false)
        }
        return lib
    }

    /** The older Steamworks.NET imports its native calls from "CSteamworks" (stored as ASCII in the metadata). */
    private fun usesCSteamworks(dll: File): Boolean = runCatching {
        String(dll.readBytes(), Charsets.ISO_8859_1).contains("CSteamworks\u0000")
    }.getOrDefault(false)

    /**
     * Windows .exe.config files carry a <startup\b> block (which .NET Framework to use). The launcher's Mono has no
     * machine.config declaring it, so System.Configuration rejects the whole file and anything reading settings
     * (log4net, XmlReader's resolver) fails. The block means nothing on Mono: drop it.
     */
    private fun dropStartupSection(gameDir: File) {
        gameDir.listFiles { f -> f.name.endsWith(".exe.config", ignoreCase = true) }?.forEach { config ->
            runCatching {
                val text = config.readText()
                val fixed = text.replace(Regex("""<startup\b.*?</startup>|<startup\b[^>]*/>""",RegexOption.DOT_MATCHES_ALL), "")
                if (fixed != text) config.writeText(fixed)
            }
        }
    }

    /** AssemblyFileVersion is stored as UTF-16 text: look for "20." (the API the stand-in was generated from). */
    private fun isVersion20(dll: File): Boolean = runCatching {
        Regex("2\u00000\u0000\\.\u0000[0-9]").containsMatchIn(String(dll.readBytes(), Charsets.ISO_8859_1))
    }.getOrDefault(false)
}
