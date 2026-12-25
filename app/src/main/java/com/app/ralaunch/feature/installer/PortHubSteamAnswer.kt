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
 */
internal object PortHubSteamAnswer {
    private const val EXTRA_YES = "porthub_steam_yes"
    private const val EXTRA_NO = "porthub_steam_no"
    private const val PORTHUB = "dev.porthub"
    private val CERTIFICATE = "75c153dcc2c91342b9c87d17be790429f3e8595b4f60a6b9080eeeb50307c840"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private const val TERRARIA = "terraria_steam_yes"
    const val ENV = "PORTHUB_STEAM_OWNS_TERRARIA"

    @Volatile private var yesAt = 0L

    fun take(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences(PortHubGameLaunch.PREFS, Context.MODE_PRIVATE)
        @Suppress("DEPRECATION")
        val yes = intent.getParcelableExtra<PendingIntent>(EXTRA_YES)
        if (intent.getBooleanExtra(EXTRA_NO, false)) prefs.edit().remove(TERRARIA).apply()
        else if (yes != null && fromPortHub(context, yes)) prefs.edit().putLong(TERRARIA, System.currentTimeMillis() / 1000).apply()
        yesAt = prefs.getLong(TERRARIA, 0)
    }

    private fun fromPortHub(context: Context, proof: PendingIntent) = proof.creatorPackage == PORTHUB &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        context.packageManager.hasSigningCertificate(PORTHUB, CERTIFICATE, PackageManager.CERT_INPUT_SHA256)

    /** For Terraria: the time of Steam's yes in seconds, or 0. */
    fun env(zip: File): Map<String, String> =
        if (zip.name.equals("Terraria.zip", ignoreCase = true)) mapOf(ENV to yesAt.toString()) else emptyMap()
}
