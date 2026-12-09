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
import org.koin.core.context.GlobalContext
import java.io.File

/**
 * PortHub: starts the game PortHub asked for. [PortHubLaunchActivity] calls [run] directly; [maybeRun] still serves
 * a path left as pending by older builds. The first time, the ZIP is added through the launcher's own installer
 * (PortHub's FNA plugin for games it doesn't know); then, and on every later launch, the game starts straight away.
 */
object PortHubGameLaunch {
    const val PREFS = "porthub"
    const val KEY_PENDING = "pending_game"
    private const val KEY_ADDED_PREFIX = "added:"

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
     * Adds the game in the ZIP at [path] the first time, then starts it. [onStarted] runs once the game's activity
     * has been started, [onFailed] with a message to show otherwise.
     */
    fun run(activity: ComponentActivity, path: String, onStarted: () -> Unit, onFailed: (String) -> Unit) {
        if (running) return
        openedByPortHub = true
        val zip = File(path)
        if (!zip.isFile) {
            onFailed("PortHub's copy of the game wasn't found at $path. Set it up again in PortHub.")
            return
        }
        running = true
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val repo = GlobalContext.get().get<IGameRepositoryServiceV3>()
        activity.lifecycleScope.launch {
            try {
                // The game list loads in the background; give it a moment on a cold start.
                repeat(20) { if (repo.games.value.isEmpty()) delay(250) }
                val storageId = prefs.getString(KEY_ADDED_PREFIX + path, null)
                val existing = repo.games.value.firstOrNull { it.id == storageId } ?: earlierCelesteImport(repo, zip)
                if (existing != null) {
                    prefs.edit().putString(KEY_ADDED_PREFIX + path, existing.id).apply()
                    start(activity, repo, existing, onStarted, onFailed)
                } else {
                    install(activity, repo, zip, onFailed) { game ->
                        prefs.edit().putString(KEY_ADDED_PREFIX + path, game.id).apply()
                        start(activity, repo, game, onStarted, onFailed)
                    }
                }
            } finally {
                running = false
            }
        }
    }

    /** Celeste added by the older PortHub import (or by hand) is reused instead of being added twice. */
    private fun earlierCelesteImport(repo: IGameRepositoryServiceV3, zip: File): GameItem? =
        if (!zip.name.equals("Celeste.zip", ignoreCase = true)) null
        else repo.games.value.firstOrNull { it.gameId.equals("Celeste", true) || it.gameId.equals("Everest", true) }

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

    private suspend fun start(activity: ComponentActivity, repo: IGameRepositoryServiceV3, game: GameItem,
                              onStarted: () -> Unit, onFailed: (String) -> Unit) {
        useMonoForCeleste(repo, game)
        // Games added before the stand-in Steam API was set up get it now.
        game.gameExePathFull?.let { File(it).parentFile }?.let { runCatching { PortHubSteamStub.ensure(activity, it) } }
        if (GameLaunchManager(activity).launchGame(game)) onStarted() else onFailed("Couldn't start ${game.displayedName}.")
    }

    private fun install(activity: ComponentActivity, repo: IGameRepositoryServiceV3, zip: File,
                        onFailed: (String) -> Unit, then: suspend (GameItem) -> Unit) {
        val app = activity.applicationContext
        Toast.makeText(app, "Adding ${zip.nameWithoutExtension} from PortHub…", Toast.LENGTH_LONG).show()
        GameInstaller(repo).install(zip.absolutePath, null, object : InstallCallback {
            override fun onProgress(message: String, progress: Int) {}

            override fun onComplete(gameItem: GameItem) {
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
