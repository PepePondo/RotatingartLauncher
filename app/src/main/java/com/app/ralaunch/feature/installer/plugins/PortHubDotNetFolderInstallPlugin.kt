package com.app.ralaunch.feature.installer.plugins

import com.app.ralaunch.RaLaunchApp
import com.app.ralaunch.feature.installer.BaseInstallPlugin
import com.app.ralaunch.feature.installer.GameDefinition
import com.app.ralaunch.feature.installer.GameDetectResult
import com.app.ralaunch.feature.installer.GameExtractorUtils
import com.app.ralaunch.feature.installer.InstallCallback
import com.app.ralaunch.feature.installer.ModLoaderDetectResult
import com.app.ralaunch.feature.installer.PortHubSteamStub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * PortHub: installs a MonoGame game for .NET (Core) from a ZIP of its PC files: Game.dll, Game.runtimeconfig.json and
 * MonoGame.Framework.dll in one folder. A copy of .NET it brings along (for Windows) is left out, so it runs on the
 * launcher's own. The game packed into one program is [PortHubDotNetBundleInstallPlugin]'s.
 */
class PortHubDotNetFolderInstallPlugin : BaseInstallPlugin() {
    override val pluginId = "porthub-dotnet-folder"
    override val displayName = ".NET game (PortHub)"
    override val supportedGames: List<GameDefinition> = emptyList()

    override fun detectGame(gameFile: File): GameDetectResult? {
        if (!gameFile.name.endsWith(".zip", ignoreCase = true)) return null
        return runCatching {
            ZipFile(gameFile).use { zip ->
                val base = gameIn(zip.entries().asSequence().filter { !it.isDirectory }.map { it.name.replace('\\', '/') }.toList()) ?: return@use null
                GameDetectResult(GameDefinition(
                    displayName = gameFile.nameWithoutExtension,
                    launchTarget = "$base.dll",
                    iconPatterns = listOf(base),
                    gameId = GAME_ID,
                ))
            }
        }.getOrNull()
    }

    override fun detectModLoader(modLoaderFile: File): ModLoaderDetectResult? = null

    override fun install(gameFile: File, modLoaderFile: File?, gameStorageRoot: File, callback: InstallCallback) {
        isCancelled = false
        installJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val definition = detectGame(gameFile)?.definition ?: error("${gameFile.name} isn't a .NET game")
                withContext(Dispatchers.Main) { callback.onProgress("Unpacking ${definition.displayName}…", 0) }
                if (!gameStorageRoot.exists()) gameStorageRoot.mkdirs()
                val result = GameExtractorUtils.extractZip(
                    zipFile = gameFile,
                    outputDir = gameStorageRoot,
                    progressCallback = { msg, progress ->
                        if (!isCancelled) CoroutineScope(Dispatchers.Main).launch {
                            callback.onProgress(msg, (progress * 90).toInt().coerceIn(0, 90))
                        }
                    },
                )
                if (result is GameExtractorUtils.ExtractResult.Error) {
                    withContext(Dispatchers.Main) { callback.onError(result.message) }
                    return@launch
                }
                if (isCancelled) {
                    withContext(Dispatchers.Main) { callback.onCancelled() }
                    return@launch
                }
                val program = gameStorageRoot.walkTopDown().maxDepth(3)
                    .firstOrNull { it.isFile && it.name.equals(definition.launchTarget, true) }
                    ?: error("${definition.launchTarget} not found after unpacking")
                val gameDir = program.parentFile!!
                val iconPath = extractIcon(gameDir, definition)
                useLauncherDotNet(gameDir, program.nameWithoutExtension)
                PortHubSteamStub.ensure(RaLaunchApp.getInstance(), gameDir)
                createGameInfo(gameDir, definition, iconPath)
                val item = createGameItem(
                    definition = definition,
                    storageRootDir = gameStorageRoot,
                    actualGameDir = gameDir,
                    iconPath = iconPath,
                )
                withContext(Dispatchers.Main) {
                    callback.onProgress("Done", 100)
                    callback.onComplete(item)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { callback.onError(e.message ?: "Couldn't install the game") }
            }
        }
    }

    companion object {
        /** All of these games share it: the patches for MonoGame on .NET name it as one of their games. */
        const val GAME_ID = "PortHub_DotNet"

        /** The name of the game's program among the files [names]; null when there's no such game, or more than one. */
        internal fun gameIn(names: List<String>): String? {
            val all = names.toSet()
            val folder = names.filter { it.substringAfterLast('/') == "MonoGame.Framework.dll" }.minByOrNull { n -> n.count { it == '/' } }
                ?.removeSuffix("MonoGame.Framework.dll") ?: return null
            if (folder + "FNA.dll" in all) return null
            return names.filter { it.startsWith(folder) && it.endsWith(".runtimeconfig.json") }.map { it.removePrefix(folder).removeSuffix(".runtimeconfig.json") }
                .singleOrNull { '/' !in it && "$folder$it.dll" in all }
        }

        /** Takes out the .NET the game was published with, and has it ask for an installed one. */
        internal fun useLauncherDotNet(dir: File, base: String) {
            val deps = File(dir, "$base.deps.json")
            if (deps.isFile) {
                PortHubDotNetBundleInstallPlugin.runtimePackFiles(JSONObject(deps.readText())).forEach { File(dir, it).delete() }
                // It would point at what was just left out.
                deps.delete()
            }
            val config = File(dir, "$base.runtimeconfig.json")
            config.writeText(PortHubDotNetBundleInstallPlugin.frameworkDependent(config.readText()))
            dir.listFiles().orEmpty().filter { it.isFile && it.extension.equals("dll", true) }.forEach { f ->
                val before = f.readBytes()
                val after = PortHubDotNetBundleInstallPlugin.anyCpu(before.copyOf())
                if (!after.contentEquals(before)) f.writeBytes(after)
            }
        }
    }
}
