package com.app.ralaunch.feature.installer

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.app.ralaunch.R
import com.app.ralaunch.core.platform.AppConstants
import com.app.ralaunch.feature.init.vm.InitializationViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.io.File

/**
 * PortHub's entry point: PortHub starts this with "porthub_game_path", the ZIP of a game it copied to
 * Internal storage/PortHub/<Game>. Everything the launcher's own first-run screens do happens here as pop-ups over
 * PortHub, and the game starts straight away, so the launcher's screens never show:
 *  1. its legal notice, as one dialog (first time only);
 *  2. All files access, on Android's settings page (needed to read the game PortHub copied);
 *  3. unpacking the .NET/Mono runtime, with a progress dialog (first time only);
 *  4. adding the game (first time) and starting it, through [PortHubGameLaunch].
 */
class PortHubLaunchActivity : ComponentActivity() {
    private val initViewModel: InitializationViewModel by viewModel()
    private val prefs by lazy { getSharedPreferences(AppConstants.PREFS_NAME, MODE_PRIVATE) }
    private var askedForAccess = false
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) PortHubSteamAnswer.take(this, intent)
        askedForAccess = savedInstanceState?.getBoolean("asked") ?: false
        if (!askedForAccess) next()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("asked", askedForAccess)
    }

    override fun onResume() {
        super.onResume()
        if (askedForAccess) {
            askedForAccess = false
            if (hasAccess()) next() else finish()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    private val gamePath get() = intent.getStringExtra(EXTRA_GAME_PATH)

    private fun hasAccess() = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /** Runs the first step still to do; each step calls this again when it's done. */
    private fun next() {
        val path = gamePath
        // Before All files access, Android hides other apps' files but not the folder: check that instead.
        if (path == null || File(path).parentFile?.isDirectory != true) {
            finish()
            return
        }
        when {
            !prefs.getBoolean(AppConstants.InitKeys.LEGAL_AGREED, false) -> askLegal()
            !hasAccess() -> askAccess(path)
            !prefs.getBoolean(AppConstants.InitKeys.COMPONENTS_EXTRACTED, false) -> unpackRuntime()
            else -> startGame(path)
        }
    }

    private fun askLegal() {
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.init_legal_title)
            .setMessage(getString(R.string.init_legal_terms) + "\n\n" + getString(R.string.init_legal_accept_hint))
            .setCancelable(false)
            .setPositiveButton("Accept and continue") { _, _ ->
                initViewModel.acceptLegal()
                next()
            }
            .setNegativeButton("Exit") { _, _ -> finish() }
            .show()
    }

    private fun askAccess(path: String) {
        dialog = AlertDialog.Builder(this)
            .setTitle("Allow access to the game")
            .setMessage("PortHub copied the game to ${path.replace(Environment.getExternalStorageDirectory().path, "Internal storage")}. " +
                "To start it, switch on \"All files access\" for this app on the next screen, then come back.")
            .setCancelable(false)
            .setPositiveButton("Open settings") { _, _ ->
                askedForAccess = true
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .show()
    }

    /** Shows a progress dialog titled [title]; the returned function updates its bar (0-100) and message. */
    private fun showProgress(title: String): (String, Int) -> Unit {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val label = TextView(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(bar)
            addView(label)
        }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(content)
            .setCancelable(false)
            .show()
        return { message, percent ->
            bar.progress = percent
            label.text = message
        }
    }

    /** The launcher's first-run unpack of its .NET and Mono runtimes, shown as a progress dialog. */
    private fun unpackRuntime() {
        val update = showProgress("Preparing the game engine (first time only)")
        initViewModel.markPermissions(true)
        initViewModel.startExtraction()
        lifecycleScope.launch {
            initViewModel.uiState.collect { state -> update(state.statusMessage, state.overallProgress) }
        }
        lifecycleScope.launch {
            val done = initViewModel.uiState.first { it.isComplete || it.error != null }
            dialog?.dismiss()
            if (done.isComplete) next() else showError("Couldn't prepare the game engine: ${done.error}")
        }
    }

    private fun startGame(path: String) {
        var update: ((String, Int) -> Unit)? = null
        PortHubGameLaunch.run(this, path,
            onStarted = { finish() },
            onFailed = { message -> showError(message) },
            tModLoader = intent.getStringExtra(EXTRA_MOD_LOADER) == "tmodloader",
            // Only the first launch adds the game, so the dialog only shows then.
            onProgress = { message, percent ->
                val u = update ?: showProgress("Setting up the game (first time only)").also { update = it }
                u(message, percent)
            })
    }

    private fun showError(message: String) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("PortHub")
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
            .show()
    }

    companion object {
        const val EXTRA_GAME_PATH = "porthub_game_path"

        /** "tmodloader": Terraria with tModLoader instead of plain Terraria. */
        const val EXTRA_MOD_LOADER = "porthub_mod_loader"
    }
}
