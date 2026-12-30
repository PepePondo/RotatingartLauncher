package com.app.ralaunch.feature.installer

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import com.app.ralaunch.core.logging.AppLog
import com.app.ralaunch.feature.game.ui.legacy.GameActivity
import com.app.ralaunch.feature.game.ui.sdl2.GameActivitySdl2
import kotlinx.coroutines.delay

/**
 * PortHub: the game that's still open behind other apps. Starting it again brings it back as it is. Starting another one
 * closes it first: all games share one process, which ends with the game because .NET can't start twice in it.
 */
object PortHubRunningGame {
    private const val TAG = "PortHubRunningGame"
    private const val KEY_RUNNING = "running_game"
    private const val QUIT_WAIT_MS = 4000L

    /** Called whenever a game's screen is opened, also from the launcher's own list. */
    fun note(context: Context, gameId: String) {
        prefs(context).edit().putString(KEY_RUNNING, gameId).apply()
    }

    /** True if [gameId] was open and is in front again. */
    fun bringBack(context: Context, gameId: String): Boolean {
        if (prefs(context).getString(KEY_RUNNING, null) != gameId || process(context) == null) return false
        val task = tasks(context).firstOrNull() ?: return false
        return runCatching { task.moveToFront() }.isSuccess
    }

    /** Closes the open game, if there is one, and waits until its process is gone. */
    suspend fun close(context: Context) {
        val pid = process(context) ?: return
        tasks(context).forEach { runCatching { it.finishAndRemoveTask() } }
        val until = SystemClock.elapsedRealtime() + QUIT_WAIT_MS
        while (process(context) == pid && SystemClock.elapsedRealtime() < until) delay(50)
        if (process(context) == pid) {
            AppLog.w(TAG, "The last game didn't close in time")
            Process.killProcess(pid)
            delay(300)
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PortHubGameLaunch.PREFS, Context.MODE_PRIVATE)
    private fun manager(context: Context) = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    private fun process(context: Context): Int? =
        manager(context).runningAppProcesses.orEmpty().firstOrNull { it.processName == "${context.packageName}:game" }?.pid

    private fun tasks(context: Context): List<ActivityManager.AppTask> = manager(context).appTasks.filter { task ->
        runCatching { task.taskInfo.topActivity?.className }.getOrNull() in setOf(GameActivity::class.java.name, GameActivitySdl2::class.java.name)
    }
}
