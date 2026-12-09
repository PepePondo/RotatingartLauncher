package com.app.ralaunch.feature.installer

import android.content.Context
import android.util.Log
import dalvik.system.BaseDexClassLoader
import dalvik.system.DexClassLoader
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * PortHub: FMOD isn't part of this build. Games that use it (Celeste, Cobalt Core) get FMOD's Android libraries on
 * the device, from a public app release that already ships them, and only for the FMOD version the game was made
 * with (read from the game's own fmod.dll).
 *
 * The launcher downloads the source app once ([ensure], with progress) and keeps libfmod.so, libfmodstudio.so and
 * the app's classes.dex (FMOD's Java side, org.fmod.*) in its private files. The game process ([load]) adds that dex
 * to the app's class loader, then loads the libraries: their JNI_OnLoad looks up org.fmod classes through the
 * loader that loads them, and the game's own P/Invokes ("fmod", "fmodstudio") then find them by name.
 */
object PortHubFmod {
    private const val TAG = "PortHubFmod"

    /** Where one FMOD version comes from. [files]: file inside the source APK -> its SHA-256. */
    private class Source(val url: String, val files: Map<String, String>)

    private const val LIB_FMOD = "lib/arm64-v8a/libfmod.so"
    private const val LIB_STUDIO = "lib/arm64-v8a/libfmodstudio.so"
    private const val DEX = "classes.dex"

    /** By FMOD version "major.minor" (two-digit minor), as the game's fmod.dll gives it. */
    private val sources = mapOf(
        // CelesteAndroid's public release (FMOD 1.10, the version Celeste uses).
        "1.10" to Source(
            "https://github.com/BelmanteGu/CelesteAndroid/releases/download/v1.1.0/CelesteAndroid-1.1.0.apk",
            mapOf(
                LIB_FMOD to "2b51208d5138136ce452b353a1844427f5eb60eb6d6b19d83e3eb03ffec14041",
                LIB_STUDIO to "3b5f54616b5b62d0e38bc6862d952da99e3c5437506ae0df425b5c1f20eec5ab",
                DEX to "5ce56df7c42652f0b8ef7382074e6b2d7d704ffcfc2c423a7743cbfbde15ec0c",
            ),
        ),
    )

    private fun dir(context: Context, version: String) = File(File(context.filesDir, "porthub/fmod"), version)

    private fun localName(entry: String) = entry.substringAfterLast('/')

    /**
     * The FMOD version the game in [gameDir] was built with, from the version stamp of its fmod.dll (or fmod64.dll),
     * or null when the game doesn't use FMOD.
     */
    fun neededVersion(gameDir: File): String? {
        val dll = gameDir.walkTopDown().maxDepth(3).firstOrNull {
            it.isFile && it.name.lowercase().let { n -> n == "fmod.dll" || n == "fmod64.dll" }
        } ?: return null
        // Without a readable stamp, assume Celeste's 1.10 (what this launcher always shipped).
        val version = runCatching { peFileVersion(dll) }.getOrNull()?.let { (major, minor) -> "%d.%02d".format(major, minor) } ?: "1.10"
        Log.i(TAG, "${dll.path}: FMOD $version")
        return version
    }

    /** True when the game needs an FMOD version this build has no source for. */
    fun isUnsupported(version: String) = version !in sources

    fun isReady(context: Context, version: String): Boolean {
        val source = sources[version] ?: return false
        val d = dir(context, version)
        return source.files.keys.all { File(d, localName(it)).isFile }
    }

    /**
     * Downloads FMOD [version]'s files when they aren't on the device yet. Runs in the launcher, off the main
     * thread; [onProgress] gets a message and a percentage.
     */
    fun ensure(context: Context, version: String, onProgress: (String, Int) -> Unit) {
        if (isReady(context, version)) return
        val source = sources[version] ?: error("No source for FMOD $version")
        val d = dir(context, version).apply { mkdirs() }
        val apk = File(context.cacheDir, "fmod-$version-source.apk")
        val label = "Downloading the FMOD sound engine ($version)"
        val conn = URL(source.url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            apk.outputStream().use { output ->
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
        try {
            ZipFile(apk).use { zip ->
                for ((entry, sha) in source.files) {
                    val e = zip.getEntry(entry) ?: error("$entry missing from ${source.url}")
                    val bytes = zip.getInputStream(e).use { it.readBytes() }
                    val got = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    if (got != sha) error("$entry in ${source.url} has changed (SHA-256 $got)")
                    val out = File(d, localName(entry))
                    val tmp = File(d, out.name + ".tmp")
                    tmp.writeBytes(bytes)
                    out.delete()
                    tmp.renameTo(out)
                }
            }
        } finally {
            apk.delete()
        }
    }

    @Volatile private var loadedVersion: String? = null

    /**
     * In the game process, before the game starts: makes FMOD available when the game in [gameDir] uses it and its
     * files are on the device. Logs and carries on otherwise (the game then fails where it would without FMOD).
     */
    fun load(context: Context, gameDir: File) {
        val version = neededVersion(gameDir) ?: return
        if (loadedVersion != null) {
            if (loadedVersion != version) Log.w(TAG, "FMOD $loadedVersion already loaded; game wants $version")
            return
        }
        if (!isReady(context, version)) {
            Log.w(TAG, "FMOD $version isn't on this device; the game will have no FMOD")
            return
        }
        val d = dir(context, version)
        try {
            val dex = File(d, DEX)
            // Android 14 refuses dynamically loaded code that is writable.
            dex.setWritable(false, false)
            addDex(context, dex)
            val fmod = Class.forName("org.fmod.FMOD", true, context.classLoader)
            System.load(File(d, localName(LIB_FMOD)).absolutePath)
            System.load(File(d, localName(LIB_STUDIO)).absolutePath)
            fmod.getMethod("init", Context::class.java).invoke(null, context)
            loadedVersion = version
            Log.i(TAG, "FMOD $version loaded from ${d.path}")
        } catch (t: Throwable) {
            Log.e(TAG, "Couldn't load FMOD $version", t)
        }
    }

    /** Appends [dex] to the app's class loader (the way multidex did), so org.fmod.* resolve like built-in classes. */
    private fun addDex(context: Context, dex: File) {
        val loader = context.classLoader as BaseDexClassLoader
        val added = runCatching {
            BaseDexClassLoader::class.java.getMethod("addDexPath", String::class.java).invoke(loader, dex.absolutePath)
        }.isSuccess
        if (added) return
        val pathListField = BaseDexClassLoader::class.java.getDeclaredField("pathList").apply { isAccessible = true }
        val appList = pathListField.get(loader)!!
        val other = pathListField.get(DexClassLoader(dex.absolutePath, context.codeCacheDir.absolutePath, null, loader))!!
        val elementsField = appList.javaClass.getDeclaredField("dexElements").apply { isAccessible = true }
        val a = elementsField.get(appList) as Array<*>
        val b = elementsField.get(other) as Array<*>
        val merged = java.lang.reflect.Array.newInstance(a.javaClass.componentType!!, a.size + b.size)
        for (i in a.indices) java.lang.reflect.Array.set(merged, i, a[i])
        for (i in b.indices) java.lang.reflect.Array.set(merged, a.size + i, b[i])
        elementsField.set(appList, merged)
    }

    /** (major, minor) from a Windows DLL's VS_FIXEDFILEINFO (signature 0xFEEF04BD). */
    private fun peFileVersion(dll: File): Pair<Int, Int>? {
        val bytes = RandomAccessFile(dll, "r").use { f -> ByteArray(f.length().toInt()).also { f.readFully(it) } }
        for (i in 0 until bytes.size - 16) {
            if (bytes[i] == 0xBD.toByte() && bytes[i + 1] == 0x04.toByte() && bytes[i + 2] == 0xEF.toByte() && bytes[i + 3] == 0xFE.toByte()) {
                fun u32(o: Int) = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[o + 2].toInt() and 0xFF) shl 16) or ((bytes[o + 3].toInt() and 0xFF) shl 24)
                val ms = u32(i + 8)
                val ls = u32(i + 12)
                // FMOD stamps 2.02.13 as 0.2.2.13; other DLLs use major.minor.build.revision.
                return if (ms ushr 16 == 0) (ms and 0xFFFF) to (ls ushr 16) else (ms ushr 16) to (ms and 0xFFFF)
            }
        }
        return null
    }
}
