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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Inflater
import java.util.zip.ZipFile

/**
 * PortHub: installs a .NET game published as one self-contained Windows .exe (a .NET "single-file bundle", e.g.
 * Cobalt Core) from a ZIP of its PC files. The bundle is unpacked on the device; the .NET runtime files it carries
 * (Windows builds) are left out, so the game runs on the launcher's own .NET with a framework-dependent
 * runtimeconfig. The game's own assemblies, MonoGame included, are cross-platform.
 */
class PortHubDotNetBundleInstallPlugin : BaseInstallPlugin() {
    override val pluginId = "porthub-dotnet-bundle"
    override val displayName = ".NET single-file game (PortHub)"
    override val supportedGames: List<GameDefinition> = emptyList()

    private val helperExes = setOf("crashreporter.exe", "unitycrashhandler64.exe", "vc_redist.x64.exe", "dxsetup.exe")

    override fun detectGame(gameFile: File): GameDetectResult? {
        if (!gameFile.name.endsWith(".zip", ignoreCase = true)) return null
        return runCatching {
            ZipFile(gameFile).use { zip ->
                val names = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name.replace('\\', '/') }.toList()
                val lower = names.map { it.lowercase() }
                // Other engines have their own plugins.
                if (lower.any { it.endsWith("/fna.dll") || it == "fna.dll" || it.endsWith("unityplayer.dll") }) return@use null
                // A big .exe with no managed .dll of the same name next to it: the bundle candidate.
                val exe = names.filter { n ->
                    n.endsWith(".exe", true) && n.substringAfterLast('/').lowercase() !in helperExes &&
                        n.removeSuffix(n.substringAfterLast('.')).let { base -> (base + "dll") !in names && (base + "runtimeconfig.json") !in names } &&
                        (zip.getEntry(n)?.size ?: 0L) > 20L * 1024 * 1024
                }.maxByOrNull { zip.getEntry(it)?.size ?: 0L } ?: return@use null
                if (!isBundle(zip, exe)) return@use null
                val base = exe.substringAfterLast('/').removeSuffix(".exe").removeSuffix(".EXE")
                GameDetectResult(GameDefinition(
                    displayName = gameFile.nameWithoutExtension,
                    launchTarget = "$base.dll",
                    iconPatterns = listOf(base),
                    gameId = "PortHub_$base",
                ))
            }
        }.getOrNull()
    }

    override fun detectModLoader(modLoaderFile: File): ModLoaderDetectResult? = null

    override fun install(gameFile: File, modLoaderFile: File?, gameStorageRoot: File, callback: InstallCallback) {
        isCancelled = false
        installJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val definition = detectGame(gameFile)?.definition ?: error("${gameFile.name} isn't a .NET single-file game")
                val exeName = definition.launchTarget.removeSuffix(".dll") + ".exe"
                withContext(Dispatchers.Main) { callback.onProgress("Unpacking ${definition.displayName}…", 0) }
                if (!gameStorageRoot.exists()) gameStorageRoot.mkdirs()
                val result = GameExtractorUtils.extractZip(
                    zipFile = gameFile,
                    outputDir = gameStorageRoot,
                    progressCallback = { msg, progress ->
                        if (!isCancelled) CoroutineScope(Dispatchers.Main).launch {
                            callback.onProgress(msg, (progress * 70).toInt().coerceIn(0, 70))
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
                val exeFile = gameStorageRoot.walkTopDown().maxDepth(3)
                    .firstOrNull { it.isFile && it.name.equals(exeName, true) }
                    ?: error("$exeName not found after unpacking")
                val gameDir = exeFile.parentFile!!
                // The icon comes from the .exe, which goes once its contents are out.
                val iconPath = extractIcon(gameDir, definition)
                withContext(Dispatchers.Main) { callback.onProgress("Unpacking $exeName…", 75) }
                unbundle(exeFile, gameDir)
                exeFile.delete()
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
        /** SHA-256 of ".net core bundle", which the app host carries right after the bundle header offset. */
        private val SIGNATURE = byteArrayOf(
            0x8b.toByte(), 0x12, 0x02, 0xb9.toByte(), 0x6a, 0x61, 0x20, 0x38, 0x72, 0x7b, 0x93.toByte(), 0x02, 0x14,
            0xd7.toByte(), 0xa0.toByte(), 0x32, 0x13, 0xf5.toByte(), 0xb9.toByte(), 0xe6.toByte(), 0xef.toByte(),
            0xae.toByte(), 0x33, 0x18, 0xee.toByte(), 0x3b, 0x2d, 0xce.toByte(), 0x24, 0xb3.toByte(), 0x6a, 0xae.toByte(),
        )

        /** True when [exe] in [zip] is a .NET single-file bundle (the signature sits in the app host). */
        private fun isBundle(zip: ZipFile, exe: String): Boolean =
            zip.getInputStream(zip.getEntry(exe)).use { find(it) } >= 0

        /** Offset of [SIGNATURE] in [input] (the app host, which comes first: about 8 MB for .NET 6), or -1. */
        private fun find(input: java.io.InputStream, limit: Long = 64L shl 20): Long {
            val chunk = 1 shl 20
            val buf = ByteArray(chunk + SIGNATURE.size)
            var kept = 0
            var base = 0L // file offset of buf[0]
            while (base < limit) {
                var n = kept
                while (n < buf.size) {
                    val r = input.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                val i = indexOf(buf, n, SIGNATURE)
                if (i >= 0) return base + i
                if (n < buf.size) return -1
                // Keep the tail so a signature across chunks is still found.
                kept = SIGNATURE.size - 1
                System.arraycopy(buf, n - kept, buf, 0, kept)
                base += (n - kept)
            }
            return -1
        }

        private fun indexOf(data: ByteArray, length: Int, needle: ByteArray): Int {
            outer@ for (i in 0..length - needle.size) {
                for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
                return i
            }
            return -1
        }

        private class Entry(val offset: Long, val size: Long, val compressed: Long, val type: Int, val path: String)

        /**
         * Writes the game's files from the bundle in [exe] to [dir]: everything but the .NET runtime pack the bundle
         * was published with, plus a framework-dependent runtimeconfig.json. Bundle format: header v2+ (.NET 5+),
         * compressed entries from v6 (.NET 6).
         */
        fun unbundle(exe: File, dir: File) {
            val sig = exe.inputStream().buffered().use { find(it) }
            require(sig >= 8) { "${exe.name} isn't a .NET single-file bundle" }
            RandomAccessFile(exe, "r").use { f ->
                val off = ByteArray(8)
                f.seek(sig - 8); f.readFully(off)
                var p = le64(off, 0)
                fun u8(): Int { f.seek(p); p++; return f.read() }
                fun i32(): Int { val b = ByteArray(4); f.seek(p); f.readFully(b); p += 4; return le32(b, 0) }
                fun i64(): Long { val b = ByteArray(8); f.seek(p); f.readFully(b); p += 8; return le64(b, 0) }
                fun str(): String {
                    var len = 0; var shift = 0
                    while (true) { val c = u8(); len = len or ((c and 0x7f) shl shift); shift += 7; if (c < 0x80) break }
                    val b = ByteArray(len); f.seek(p); f.readFully(b); p += len
                    return String(b, Charsets.UTF_8)
                }
                val major = i32(); i32()
                val count = i32()
                str() // bundle id
                if (major >= 2) p += 8 * 4 + 8 // deps.json and runtimeconfig.json locations, flags
                val entries = (0 until count).map {
                    val offset = i64(); val size = i64()
                    val compressed = if (major >= 6) i64() else 0L
                    val type = u8()
                    Entry(offset, size, compressed, type, str())
                }
                fun read(e: Entry): ByteArray {
                    val raw = ByteArray((if (e.compressed > 0) e.compressed else e.size).toInt())
                    f.seek(e.offset); f.readFully(raw)
                    if (e.compressed == 0L) return raw
                    val out = ByteArray(e.size.toInt())
                    val inflater = Inflater(true)
                    try {
                        inflater.setInput(raw)
                        var n = 0
                        while (n < out.size && !inflater.finished()) n += inflater.inflate(out, n, out.size - n)
                    } finally { inflater.end() }
                    return out
                }
                val deps = entries.firstOrNull { it.type == 3 }?.let { JSONObject(String(read(it), Charsets.UTF_8)) }
                val runtimeFiles = deps?.let { runtimePackFiles(it) } ?: emptySet()
                for (e in entries) {
                    if (e.type == 3) continue // deps.json: the self-contained one would point at the left-out runtime
                    val name = e.path.substringAfterLast('/')
                    if (name in runtimeFiles) continue
                    val bytes = read(e)
                    val out = File(dir, e.path)
                    out.parentFile?.mkdirs()
                    out.writeBytes(if (e.type == 4) frameworkDependent(String(bytes, Charsets.UTF_8)).toByteArray() else anyCpu(bytes))
                }
            }
        }

        /**
         * A game built for win-x64 stamps its own IL-only assemblies as x64, and CoreCLR on arm64 refuses to load those.
         * IL has no CPU, so such an assembly (one without ReadyToRun code) is restamped as arm64. Anything else is kept as is.
         */
        internal fun anyCpu(b: ByteArray): ByteArray {
            fun u16(o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
            try {
                if (b.size < 0x40 || u16(0) != 0x5A4D) return b
                val pe = le32(b, 0x3C)
                if (le32(b, pe) != 0x4550 || u16(pe + 4) != 0x8664) return b
                val sections = u16(pe + 6)
                val optSize = u16(pe + 20)
                val opt = pe + 24
                if (u16(opt) != 0x20B) return b // PE32+ only
                val cliRva = le32(b, opt + 112 + 14 * 8)
                if (cliRva == 0) return b
                var cli = -1
                for (i in 0 until sections) {
                    val sh = opt + optSize + i * 40
                    val va = le32(b, sh + 12); val rawSize = le32(b, sh + 16); val raw = le32(b, sh + 20)
                    if (cliRva >= va && cliRva < va + rawSize) { cli = cliRva - va + raw; break }
                }
                if (cli < 0) return b
                val ilOnly = le32(b, cli + 16) and 1 != 0
                val readyToRun = le32(b, cli + 64) != 0
                if (!ilOnly || readyToRun) return b
                b[pe + 4] = 0x64; b[pe + 5] = 0xAA.toByte()
            } catch (_: IndexOutOfBoundsException) {
            }
            return b
        }

        /** File names the bundle's runtime packs (runtimepack.*) contribute, per its deps.json. */
        internal fun runtimePackFiles(deps: JSONObject): Set<String> {
            val out = HashSet<String>()
            val targets = deps.optJSONObject("targets") ?: return out
            for (t in targets.keys()) {
                val libs = targets.getJSONObject(t)
                for (lib in libs.keys()) {
                    if (!lib.startsWith("runtimepack.")) continue
                    val l = libs.getJSONObject(lib)
                    for (kind in listOf("runtime", "native", "resources")) {
                        l.optJSONObject(kind)?.keys()?.forEach { out.add(it.substringAfterLast('/')) }
                    }
                }
            }
            return out
        }

        /** A self-contained runtimeconfig (includedFrameworks) turned into one that uses the installed .NET. */
        internal fun frameworkDependent(json: String): String {
            val root = JSONObject(json)
            val options = root.optJSONObject("runtimeOptions") ?: JSONObject().also { root.put("runtimeOptions", it) }
            val included = options.optJSONArray("includedFrameworks")
            options.remove("includedFrameworks")
            val frameworks = JSONArray()
            if (included != null) for (i in 0 until included.length()) {
                val fw = included.getJSONObject(i)
                frameworks.put(JSONObject().put("name", fw.getString("name")).put("version", fw.getString("version")))
            }
            if (frameworks.length() == 0) frameworks.put(JSONObject().put("name", "Microsoft.NETCore.App").put("version", "6.0.0"))
            if (frameworks.length() == 1) options.put("framework", frameworks.getJSONObject(0)) else options.put("frameworks", frameworks)
            options.put("rollForward", "LatestMajor")
            return root.toString(2)
        }

        private fun le32(b: ByteArray, o: Int) =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

        private fun le64(b: ByteArray, o: Int) = (le32(b, o).toLong() and 0xFFFFFFFFL) or (le32(b, o + 4).toLong() shl 32)
    }
}
