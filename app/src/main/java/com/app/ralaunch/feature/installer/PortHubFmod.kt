package com.app.ralaunch.feature.installer

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.Inflater

/**
 * PortHub: FMOD isn't part of this build. Games that use it (Celeste, Cobalt Core) get FMOD's Android libraries on
 * the device, from a public release that already ships them, and only for the FMOD version the game was made with
 * (read from the game's own fmod.dll).
 *
 * The launcher fetches just libfmod.so and libfmodstudio.so out of the source's zip (by HTTP range requests, so not
 * the whole release), checks them against pinned SHA-256s ([ensure]) and keeps them in its private files. The game
 * process ([load]) loads them; their JNI_OnLoad finds PortHub's own org.fmod stand-in classes, and the game's own
 * P/Invokes ("fmod", "fmodstudio") then find the libraries by name.
 */
object PortHubFmod {
    private const val TAG = "PortHubFmod"

    /** Where one FMOD version comes from: a zip (or APK) [url]; [files]: entry inside it -> its SHA-256. */
    private class Source(val url: String, val files: Map<String, String>)

    /** By FMOD version "major.minor" (two-digit minor), as the game's fmod.dll gives it. */
    private val sources = mapOf(
        // CelesteAndroid's public release (FMOD 1.10, the version Celeste uses).
        "1.10" to Source(
            "https://github.com/BelmanteGu/CelesteAndroid/releases/download/v1.1.0/CelesteAndroid-1.1.0.apk",
            mapOf(
                "lib/arm64-v8a/libfmod.so" to "2b51208d5138136ce452b353a1844427f5eb60eb6d6b19d83e3eb03ffec14041",
                "lib/arm64-v8a/libfmodstudio.so" to "3b5f54616b5b62d0e38bc6862d952da99e3c5437506ae0df425b5c1f20eec5ab",
            ),
        ),
        // fmod-gdextension's public release 5.0.4 (FMOD 2.02.12; 2.02 banks load on any 2.02).
        "2.02" to Source(
            "https://github.com/utopia-rise/fmod-gdextension/releases/download/5.0.4-4.3.0/addons.zip",
            mapOf(
                "fmod/libs/android/arm64/libfmod.so" to "33ace0065d314e0423d306e415b99b2d2dc02e0557d07c123f3d625bd25ba9b3",
                "fmod/libs/android/arm64/libfmodstudio.so" to "1e37c3d5e95d6c1d4edea247263123c518537acb6181784084409a6b535dcf4f",
            ),
        ),
    )

    private const val LIB_FMOD = "libfmod.so"
    private const val LIB_STUDIO = "libfmodstudio.so"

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
     * Fetches FMOD [version]'s libraries when they aren't on the device yet. Runs in the launcher, off the main
     * thread; [onProgress] gets a message and a percentage.
     */
    fun ensure(context: Context, version: String, onProgress: (String, Int) -> Unit) {
        if (isReady(context, version)) return
        val source = sources[version] ?: error("No source for FMOD $version")
        val d = dir(context, version).apply { mkdirs() }
        val label = "Downloading the FMOD sound engine ($version)"
        onProgress(label, 0)
        val zip = RemoteZip(source.url)
        val entries = zip.entries()
        val total = source.files.keys.sumOf { entries[it]?.compressedSize ?: 0L }.coerceAtLeast(1)
        var done = 0L
        for ((entry, sha) in source.files) {
            val e = entries[entry] ?: error("$entry missing from ${source.url}")
            val bytes = zip.read(e) { n -> onProgress(label, ((done + n) * 100 / total).toInt().coerceAtMost(100)) }
            done += e.compressedSize
            val got = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (got != sha) error("$entry in ${source.url} has changed (SHA-256 $got)")
            val out = File(d, localName(entry))
            val tmp = File(d, out.name + ".tmp")
            tmp.writeBytes(bytes)
            out.delete()
            tmp.renameTo(out)
        }
    }

    /** Reads single entries of a zip on a web server, by HTTP range requests (GitHub's release CDN serves them). */
    private class RemoteZip(url: String) {
        class Entry(val name: String, val method: Int, val compressedSize: Long, val size: Long, val localHeader: Long)

        private val location: String
        private val length: Long

        init {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Range", "bytes=0-0")
            try {
                if (conn.responseCode != 206) error("Range requests refused for $url (${conn.responseCode})")
                location = conn.url.toString()
                // Content-Range: bytes 0-0/<total>
                length = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1
            } finally {
                conn.disconnect()
            }
            require(length > 22) { "Couldn't read $url" }
        }

        private fun range(from: Long, count: Long, onRead: ((Long) -> Unit)? = null): ByteArray {
            val conn = URL(location).openConnection() as HttpURLConnection
            conn.setRequestProperty("Range", "bytes=$from-${from + count - 1}")
            try {
                if (conn.responseCode != 206) error("Range requests refused for $location (${conn.responseCode})")
                val out = ByteArray(count.toInt())
                conn.inputStream.use { input ->
                    var n = 0
                    while (n < out.size) {
                        val r = input.read(out, n, minOf(1 shl 16, out.size - n))
                        if (r < 0) error("Download of $location cut short")
                        n += r
                        onRead?.invoke(n.toLong())
                    }
                }
                return out
            } finally {
                conn.disconnect()
            }
        }

        fun entries(): Map<String, Entry> {
            val tailSize = minOf(length, 65_557L)
            val tail = range(length - tailSize, tailSize)
            var eocd = tail.size - 22
            while (eocd >= 0 && le32(tail, eocd) != 0x06054b50) eocd--
            require(eocd >= 0) { "Not a zip: $location" }
            val cdSize = le32(tail, eocd + 12).toLong() and 0xFFFFFFFFL
            val cdOffset = le32(tail, eocd + 16).toLong() and 0xFFFFFFFFL
            val cd = range(cdOffset, cdSize)
            val out = HashMap<String, Entry>()
            var p = 0
            while (p + 46 <= cd.size && le32(cd, p) == 0x02014b50) {
                val method = le16(cd, p + 10)
                val csize = le32(cd, p + 20).toLong() and 0xFFFFFFFFL
                val size = le32(cd, p + 24).toLong() and 0xFFFFFFFFL
                val nameLen = le16(cd, p + 28)
                val extraLen = le16(cd, p + 30)
                val commentLen = le16(cd, p + 32)
                val local = le32(cd, p + 42).toLong() and 0xFFFFFFFFL
                val name = String(cd, p + 46, nameLen, Charsets.UTF_8)
                out[name] = Entry(name, method, csize, size, local)
                p += 46 + nameLen + extraLen + commentLen
            }
            return out
        }

        fun read(e: Entry, onRead: (Long) -> Unit): ByteArray {
            val header = range(e.localHeader, 30)
            require(le32(header, 0) == 0x04034b50) { "Bad zip entry ${e.name}" }
            val dataStart = e.localHeader + 30 + le16(header, 26) + le16(header, 28)
            val raw = range(dataStart, e.compressedSize, onRead)
            return when (e.method) {
                0 -> raw
                8 -> {
                    val out = ByteArray(e.size.toInt())
                    val inflater = Inflater(true)
                    try {
                        inflater.setInput(raw)
                        var n = 0
                        while (n < out.size && !inflater.finished()) {
                            val r = inflater.inflate(out, n, out.size - n)
                            if (r == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                            n += r
                        }
                        require(n == out.size) { "Couldn't unpack ${e.name}" }
                    } finally {
                        inflater.end()
                    }
                    out
                }
                else -> error("${e.name}: unsupported zip method ${e.method}")
            }
        }

        private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        private fun le32(b: ByteArray, o: Int) = le16(b, o) or (le16(b, o + 2) shl 16)
    }

    @Volatile private var loadedVersion: String? = null

    /**
     * In the game process, before the game starts: makes FMOD available when the game in [gameDir] uses it and its
     * files are on the device. Logs and carries on otherwise (the game then runs as it would without FMOD).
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
            org.fmod.FMOD.init(context)
            System.load(File(d, LIB_FMOD).absolutePath)
            System.load(File(d, LIB_STUDIO).absolutePath)
            loadedVersion = version
            Log.i(TAG, "FMOD $version loaded from ${d.path}")
        } catch (t: Throwable) {
            Log.e(TAG, "Couldn't load FMOD $version", t)
        }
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
