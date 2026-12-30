package com.app.ralaunch.feature.installer

import android.content.Context
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.app.ralaunch.core.common.GameLaunchManager
import com.app.ralaunch.core.di.contract.IGameRepositoryServiceV3
import com.app.ralaunch.core.model.GameItem
import com.app.ralaunch.core.platform.runtime.RuntimeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.koin.core.context.GlobalContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * PortHub: starts the game PortHub asked for. [PortHubLaunchActivity] calls [run] directly; [maybeRun] still serves
 * a path left as pending by older builds. The first time, the ZIP is added through the launcher's own installer
 * (PortHub's FNA plugin for games it doesn't know); then, and on every later launch, the game starts straight away.
 * Celeste is added with the Everest mod loader (downloaded from Everest's GitHub releases), the route the launcher
 * supports: it runs on .NET with the launcher's Everest fixes.
 */
object PortHubGameLaunch {
    const val PREFS = "porthub"
    const val KEY_PENDING = "pending_game"
    private const val KEY_ADDED_PREFIX = "added:"
    private const val KEY_CONTENTS_PREFIX = "contents:"

    @Volatile private var running = false

    /** True once PortHub has opened the launcher in this process: its own pop-ups (announcements, updates) wait. */
    @Volatile var openedByPortHub = false
        private set

    /** PortHub has a game waiting (set before the first-run screens). */
    fun hasPending(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PENDING, null) != null

    fun maybeRun(activity: ComponentActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PENDING, null) ?: return
        prefs.edit().remove(KEY_PENDING).apply()
        run(activity, path, onStarted = {}, onFailed = { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() })
    }

    /**
     * Adds the game in the ZIP at [requestedPath] the first time, then starts it. [onStarted] runs once the game's activity
     * has been started, [onFailed] with a message to show otherwise.
     */
    fun run(activity: ComponentActivity, requestedPath: String, onStarted: () -> Unit, onFailed: (String) -> Unit,
            tModLoader: Boolean = false, onProgress: (String, Int) -> Unit = { _, _ -> }) {
        if (running) return
        openedByPortHub = true
        // /sdcard and /storage/emulated/0 are the same place: one file is one game, however it was named.
        val path = realPath(requestedPath)
        val zip = File(path)
        if (!zip.isFile) {
            onFailed("PortHub's copy of the game wasn't found at $path. Set it up again in PortHub.")
            return
        }
        running = true
        // Terraria with tModLoader is a game of its own here, next to plain Terraria from the same ZIP.
        val key = if (tModLoader) "$path|tmodloader" else path
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val repo = GlobalContext.get().get<IGameRepositoryServiceV3>()
        activity.lifecycleScope.launch {
            try {
                // The game list loads in the background; give it a moment on a cold start.
                repeat(20) { if (repo.games.value.isEmpty()) delay(250) }
                val storageId = prefs.getString(KEY_ADDED_PREFIX + key, null)
                var existing = repo.games.value.firstOrNull { it.id == storageId } ?: earlierCelesteImport(repo, zip)
                // Builds before the Everest route added the original Celeste, which doesn't run here: replace it.
                if (existing != null && isCeleste(zip) && existing.gameId.equals("Celeste", true)) {
                    withContext(Dispatchers.IO) { repo.deleteGameFiles(existing!!); repo.removeById(existing!!.id) }
                    existing = null
                }
                val contents = withContext(Dispatchers.IO) { contentsOf(zip) }
                val added = prefs.getString(KEY_CONTENTS_PREFIX + key, null)
                // PortHub set the game up again with an update: add it afresh, or the old version would keep starting.
                // Saves are next to the ZIP, not in the copy. Celeste's copy has Everest and the player's mods in it, so it stays.
                val old = existing?.takeIf { !isCeleste(zip) && contents != null && added != null && contents != added }
                if (existing != null && old == null && PortHubRunningGame.bringBack(activity, existing.id)) {
                    onStarted()
                    return@launch
                }
                PortHubRunningGame.close(activity)
                if (existing != null && old == null) {
                    prefs.edit().putString(KEY_ADDED_PREFIX + key, existing.id).apply {
                        if (added == null && contents != null) putString(KEY_CONTENTS_PREFIX + key, contents)
                    }.apply()
                    start(activity, repo, existing, zip, onStarted, onFailed, onProgress)
                } else {
                    install(activity, repo, zip, tModLoader, onFailed, onProgress) { game ->
                        prefs.edit().putString(KEY_ADDED_PREFIX + key, game.id).putString(KEY_CONTENTS_PREFIX + key, contents).apply()
                        // Only once the new one is there, so a failed update leaves a game that starts.
                        if (old != null && old.id != game.id) withContext(Dispatchers.IO) { repo.deleteGameFiles(old); repo.removeById(old.id) }
                        start(activity, repo, game, zip, onStarted, onFailed, onProgress)
                    }
                }
            } finally {
                running = false
            }
        }
    }

    internal fun realPath(path: String): String = runCatching { File(path).canonicalPath }.getOrDefault(path)

    /** Stands for what's in [zip]: names, sizes and checksums from its list, not the times, which change with every copy. */
    internal fun contentsOf(zip: File): String? = runCatching {
        ZipFile(zip).use { z ->
            val md = MessageDigest.getInstance("SHA-256")
            z.entries().asSequence().filter { !it.isDirectory }.map { "${it.name}\n${it.size}\n${it.crc}\n" }.sorted()
                .forEach { md.update(it.toByteArray()) }
            md.digest().joinToString("") { "%02x".format(it) }
        }
    }.getOrNull()

    /**
     * The game's home and XDG folders, where .NET/FNA games keep their saves (SpecialFolder.Personal,
     * ApplicationData, LocalApplicationData), go to PortHub/<Game>/Saves next to PortHub's copy of the game: on
     * shared storage, where PortHub puts Steam Cloud saves and where they survive the launcher being uninstalled.
     * Stored on the game, since the game screen reads its env vars from the game list.
     */
    private suspend fun withSavesFolder(repo: IGameRepositoryServiceV3, game: GameItem, zip: File): GameItem {
        val saves = File(zip.absoluteFile.parentFile, "Saves")
        runCatching { saves.mkdirs() }
        val env = mapOf("HOME" to saves.path, "XDG_DATA_HOME" to saves.path, "XDG_CONFIG_HOME" to saves.path) +
            // When Steam last confirmed the player's own copy, for games that ask (TModLoaderPatch, porthub/steam-stub/apps.c).
            PortHubSteamAnswer.env(zip)
        if (env.all { (k, v) -> game.gameEnvVars[k] == v }) return game
        val updated = game.copy(gameEnvVars = game.gameEnvVars + env)
        val index = repo.games.value.indexOfFirst { it.id == game.id }.coerceAtLeast(0)
        withContext(Dispatchers.IO) { repo.upsert(updated, index) }
        return updated
    }

    /**
     * Terraria starts at 800x720, stretched over the screen. Before its first start (and tModLoader's) it gets the screen's shape, 720
     * high to keep its text readable; the player's later choice in its Video settings stays.
     */
    internal fun setFirstTerrariaSize(saves: File, screenWidth: Int, screenHeight: Int) {
        val long = maxOf(screenWidth, screenHeight)
        val short = minOf(screenWidth, screenHeight)
        if (short <= 0) return
        val width = (720f * long / short).toInt().coerceIn(800, 1920) / 2 * 2
        for (folder in listOf(saves, File(saves, "tModLoader"))) {
            val config = File(folder, "config.json")
            if (config.exists()) continue
            folder.mkdirs()
            // Without a version tModLoader calls the file incomplete. From 2023.9 on it neither copies saves for Terraria 1.4.3
            // nor shows its welcome page, whose button a controller can't press.
            config.writeText("{\n  \"LastLaunchedTModLoaderVersion\": \"2023.9\",\n  \"DisplayWidth\": $width,\n  \"DisplayHeight\": 720\n}\n")
        }
    }

    private fun isCeleste(zip: File) = zip.name.equals("Celeste.zip", ignoreCase = true)

    /** Celeste with Everest added by hand (or an earlier run) is reused instead of being added twice. */
    private fun earlierCelesteImport(repo: IGameRepositoryServiceV3, zip: File): GameItem? =
        if (!isCeleste(zip)) null else repo.games.value.firstOrNull { it.gameId.equals("Everest", true) }

    /**
     * Downloads the latest stable Everest (its release's main.zip, which the launcher's Celeste plugin installs)
     * to the app's cache, reporting progress.
     */
    private fun downloadEverest(cacheDir: File, onProgress: (String, Int) -> Unit): File {
        val api = URL("https://api.github.com/repos/EverestAPI/Everest/releases?per_page=20").openConnection() as HttpURLConnection
        api.setRequestProperty("Accept", "application/vnd.github+json")
        val releases = JSONArray(api.inputStream.bufferedReader().use { it.readText() })
        var url: String? = null
        var tag = ""
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            if (r.optBoolean("prerelease") || !r.optString("tag_name").startsWith("stable-")) continue
            val assets = r.getJSONArray("assets")
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                if (a.optString("name") == "main.zip") { url = a.optString("browser_download_url"); tag = r.optString("tag_name") }
            }
            if (url != null) break
        }
        return fetch(url ?: error("No stable Everest release found"), File(cacheDir, "everest-main.zip"),
            "Downloading the Everest mod loader (${tag.removePrefix("stable-")})", onProgress)
    }

    /** Downloads the newest stable tModLoader, from its own GitHub releases, to the app's cache. */
    private fun downloadTModLoader(cacheDir: File, onProgress: (String, Int) -> Unit): File {
        val api = URL("https://api.github.com/repos/tModLoader/tModLoader/releases/latest").openConnection() as HttpURLConnection
        api.setRequestProperty("Accept", "application/vnd.github+json")
        val release = JSONObject(api.inputStream.bufferedReader().use { it.readText() })
        val assets = release.getJSONArray("assets")
        val asset = (0 until assets.length()).map(assets::getJSONObject).firstOrNull { it.optString("name") == "tModLoader.zip" }
            ?: error("the release has no tModLoader.zip")
        return fetch(asset.getString("browser_download_url"), File(cacheDir, "tModLoader.zip"),
            "Downloading tModLoader ${release.optString("tag_name").removePrefix("v")}", onProgress)
    }

    private fun fetch(url: String, out: File, label: String, onProgress: (String, Int) -> Unit): File {
        val conn = URL(url).openConnection() as HttpURLConnection
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            out.outputStream().use { output ->
                val buf = ByteArray(1 shl 16)
                var done = 0L
                var last = -1
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    if (pct != last) { last = pct; onProgress(label, pct) }
                }
            }
        }
        if (total > 0 && out.length() != total) error("the download was cut short")
        return out
    }

    /**
     * The original Celeste (not Everest) is a .NET Framework game that runs on the launcher's Mono engine; the
     * global default, CoreCLR, can't start it ("libhostpolicy.so ... was not found").
     */
    private suspend fun useMonoForCeleste(repo: IGameRepositoryServiceV3, game: GameItem) {
        if (!game.gameId.equals("Celeste", ignoreCase = true) || !game.dotNetRuntimeVersionOverride.isNullOrBlank()) return
        game.dotNetRuntimeVersionOverride = RuntimeSpec.encodeMono()
        val index = repo.games.value.indexOfFirst { it.id == game.id }
        withContext(Dispatchers.IO) { repo.upsert(game, if (index < 0) 0 else index) }
    }

    private suspend fun start(activity: ComponentActivity, repo: IGameRepositoryServiceV3, added: GameItem, zip: File,
                              onStarted: () -> Unit, onFailed: (String) -> Unit,
                              onProgress: (String, Int) -> Unit) {
        val game = withSavesFolder(repo, added, zip)
        if (zip.name.equals("Terraria.zip", ignoreCase = true)) {
            @Suppress("DEPRECATION") val screen = android.util.DisplayMetrics().also { activity.windowManager.defaultDisplay.getRealMetrics(it) }
            withContext(Dispatchers.IO) { runCatching { setFirstTerrariaSize(File(zip.absoluteFile.parentFile, "Saves/Terraria"), screen.widthPixels, screen.heightPixels) } }
        }
        useMonoForCeleste(repo, game)
        val gameDir = game.gameExePathFull?.let { File(it).parentFile }
        // Games added before the stand-in Steam API was set up get it now.
        gameDir?.let { runCatching { PortHubSteamStub.ensure(activity, it) } }
        // FMOD isn't part of this build: games that use it get their FMOD version downloaded the first time.
        val fmod = gameDir?.let { withContext(Dispatchers.IO) { PortHubFmod.neededVersion(it) } }
        if (fmod != null && !PortHubFmod.isUnsupported(fmod) && !PortHubFmod.isReady(activity, fmod)) {
            try {
                withContext(Dispatchers.IO) {
                    PortHubFmod.ensure(activity, fmod) { m, p -> activity.runOnUiThread { onProgress(m, p) } }
                }
            } catch (e: Exception) {
                onFailed("Couldn't download the FMOD sound engine ${game.displayedName} needs (${e.message}). Check the internet connection and try again.")
                return
            }
        }
        if (GameLaunchManager(activity).launchGame(game)) onStarted() else onFailed("Couldn't start ${game.displayedName}.")
    }

    private suspend fun install(activity: ComponentActivity, repo: IGameRepositoryServiceV3, zip: File, tModLoader: Boolean,
                                onFailed: (String) -> Unit, report: (String, Int) -> Unit,
                                then: suspend (GameItem) -> Unit) {
        val loader = try {
            withContext(Dispatchers.IO) {
                val progress = { m: String, p: Int -> activity.runOnUiThread { report(m, p) } }
                when {
                    isCeleste(zip) -> downloadEverest(activity.cacheDir, progress)
                    tModLoader -> downloadTModLoader(activity.cacheDir, progress)
                    else -> null
                }
            }
        } catch (e: Exception) {
            val name = if (tModLoader) "tModLoader" else "the Everest mod loader Celeste runs with here"
            onFailed("Couldn't download $name (${e.message}). Check the internet connection and try again.")
            return
        }
        report("Adding ${zip.nameWithoutExtension}…", 0)
        GameInstaller(repo).install(zip.absolutePath, loader?.absolutePath, object : InstallCallback {
            override fun onProgress(message: String, progress: Int) = report(message, progress)

            override fun onComplete(gameItem: GameItem) {
                loader?.delete()
                activity.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repo.upsert(gameItem, 0) }
                    then(gameItem)
                }
            }

            override fun onError(error: String) {
                onFailed("Couldn't add ${zip.nameWithoutExtension} from PortHub: $error")
            }

            override fun onCancelled() {
                onFailed("Adding ${zip.nameWithoutExtension} was cancelled.")
            }
        })
    }
}
