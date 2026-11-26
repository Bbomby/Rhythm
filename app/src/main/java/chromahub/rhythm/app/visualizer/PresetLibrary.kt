/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipInputStream

/** A MilkDrop preset either bundled in assets or imported by the user. */
data class PresetRef(val id: String, val name: String, val builtIn: Boolean)

/**
 * Bundled presets live in `assets/visualizer/presets`; user presets are copied
 * into `filesDir/visualizer/presets` (from single files, folders or .zip packs).
 */
class PresetLibrary(private val context: Context) {
    private val userDir = File(context.filesDir, "visualizer/presets").apply { mkdirs() }

    suspend fun list(): List<PresetRef> = withContext(Dispatchers.IO) {
        val builtIn = (context.assets.list(ASSET_DIR) ?: emptyArray())
            .filter { it.endsWith(".milk", ignoreCase = true) }
            .sorted()
            .map { PresetRef("asset:$it", it.removeSuffix(".milk"), true) }
        val user = userDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".milk", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
            .map { PresetRef("file:${it.relativeTo(userDir).path}", it.nameWithoutExtension, false) }
            .toList()
        builtIn + user
    }

    suspend fun read(ref: PresetRef): String? = withContext(Dispatchers.IO) {
        runCatching {
            when {
                ref.id.startsWith("asset:") ->
                    context.assets.open("$ASSET_DIR/${ref.id.removePrefix("asset:")}").use { it.readBytes() }
                ref.id.startsWith("file:") -> File(userDir, ref.id.removePrefix("file:")).readBytes()
                else -> null
            }?.let { decode(it) }
        }.getOrNull()
    }

    /** MilkDrop presets are usually Windows-1252; fall back to it when UTF-8 is invalid. */
    private fun decode(b: ByteArray): String {
        val s = b.toString(Charsets.UTF_8)
        return if (s.contains('�')) String(b, charset("windows-1252")) else s
    }

    suspend fun delete(ref: PresetRef): Boolean = withContext(Dispatchers.IO) {
        !ref.builtIn && File(userDir, ref.id.removePrefix("file:")).delete()
    }

    /** Import .milk files or .zip packs. Returns the number of presets added. */
    suspend fun importUris(uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        var n = 0
        for (u in uris) {
            val name = displayName(u) ?: continue
            when {
                name.endsWith(".milk", true) -> if (copy(u, name)) n++
                name.endsWith(".zip", true) -> n += importZip(u)
            }
        }
        n
    }

    /** Recursively import every .milk under a picked folder (capped to keep storage sane). */
    suspend fun importTree(tree: Uri, limit: Int = 20000): Int = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, tree) ?: return@withContext 0
        var n = 0
        val stack = ArrayDeque<DocumentFile>().apply { add(root) }
        while (stack.isNotEmpty() && n < limit) {
            val d = stack.removeLast()
            for (f in d.listFiles()) {
                if (f.isDirectory) stack.add(f)
                else if (f.name?.endsWith(".milk", true) == true && copy(f.uri, f.name!!)) n++
                if (n >= limit) break
            }
        }
        n
    }

    private fun importZip(u: Uri): Int {
        var n = 0
        context.contentResolver.openInputStream(u)?.use { ins ->
            ZipInputStream(ins).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (!e.isDirectory && e.name.endsWith(".milk", true)) {
                        val target = safeFile(e.name.substringAfterLast('/'))
                        target.outputStream().use { z.copyTo(it) }
                        n++
                    }
                }
            }
        }
        return n
    }

    private fun copy(u: Uri, name: String): Boolean = runCatching {
        context.contentResolver.openInputStream(u)?.use { ins ->
            safeFile(name).outputStream().use { ins.copyTo(it) }
        } != null
    }.getOrDefault(false)

    private fun safeFile(name: String): File {
        val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "preset.milk" }
        return File(userDir, clean)
    }

    private fun displayName(u: Uri): String? =
        context.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: u.lastPathSegment

    companion object {
        const val ASSET_DIR = "visualizer/presets"
    }
}
