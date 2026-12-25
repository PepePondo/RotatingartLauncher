package com.app.ralaunch.feature.installer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/**
 * Whether Steam says the player's own account has a game, as PortHub asked it just before starting. PortHub sends a
 * [PendingIntent] made by itself with the answer: Android vouches for who made it, and PortHub's certificate is checked too, so another
 * app can't claim a yes. A yes is kept with its time, for starts without internet; a no removes it; no answer leaves what's there.
 *
 * Terraria's answer goes to tModLoader's check. Other games come with their Steam number ([EXTRA_APP]) and names of their own for the
 * answer, so that a launcher that only knows Terraria doesn't take one for the other; the stand-in Steam library passes it on (apps.c).
 */
internal object PortHubSteamAnswer {
    private const val EXTRA_YES = "porthub_steam_yes"
    private const val EXTRA_NO = "porthub_steam_no"
    private const val PORTHUB = "dev.porthub"
    private val CERTIFICATE = "75c153dcc2c91342b9c87d17be790429f3e8595b4f60a6b9080eeeb50307c840"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private const val TERRARIA = "terraria_steam_yes"
    const val ENV = "PORTHUB_STEAM_OWNS_TERRARIA"
    private const val EXTRA_APP = "porthub_steam_app"
    private const val EXTRA_APP_YES = "porthub_steam_app_yes"
    private const val EXTRA_APP_NO = "porthub_steam_app_no"
    const val ENV_APP = "PORTHUB_STEAM_OWNS"

    @Volatile private var yesAt = 0L

    /** The game being started, when it asks whether the player has it, and the time of Steam's yes in seconds, or 0. */
    @Volatile private var asked: Pair<Int, Long>? = null

    fun take(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences(PortHubGameLaunch.PREFS, Context.MODE_PRIVATE)
        @Suppress("DEPRECATION")
        val yes = intent.getParcelableExtra<PendingIntent>(EXTRA_YES)
        if (intent.getBooleanExtra(EXTRA_NO, false)) prefs.edit().remove(TERRARIA).apply()
        else if (yes != null && fromPortHub(context, yes)) prefs.edit().putLong(TERRARIA, System.currentTimeMillis() / 1000).apply()
        yesAt = prefs.getLong(TERRARIA, 0)
        val app = intent.getIntExtra(EXTRA_APP, 0)
        val key = "steam_yes_$app"
        @Suppress("DEPRECATION")
        val appYes = intent.getParcelableExtra<PendingIntent>(EXTRA_APP_YES)
        if (app > 0) {
            if (intent.getBooleanExtra(EXTRA_APP_NO, false)) prefs.edit().remove(key).apply()
            else if (appYes != null && fromPortHub(context, appYes)) prefs.edit().putLong(key, System.currentTimeMillis() / 1000).apply()
        }
        asked = if (app > 0) app to prefs.getLong(key, 0) else null
    }

    private fun fromPortHub(context: Context, proof: PendingIntent) = proof.creatorPackage == PORTHUB &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        context.packageManager.hasSigningCertificate(PORTHUB, CERTIFICATE, PackageManager.CERT_INPUT_SHA256)

    /** What the game in [zip] is started with. */
    fun env(zip: File): Map<String, String> =
        if (zip.name.equals("Terraria.zip", ignoreCase = true)) mapOf(ENV to yesAt.toString())
        else asked?.let { (app, at) -> mapOf(ENV_APP to "$app:$at") }.orEmpty()
}
