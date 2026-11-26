/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.visualizer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Video loops imported by the user for video layers (e.g. downloaded from Pixabay
 * or 4mapper). Copied into app storage so scenes keep working; never bundled.
 */
object VideoLibrary {
    const val PREFIX = "video:"

    private fun dir(ctx: Context) = File(ctx.filesDir, "visualizer/videos").apply { mkdirs() }

    fun fileFor(ctx: Context, id: String): File = File(dir(ctx), id.removePrefix(PREFIX))

    fun uriFor(ctx: Context, id: String): Uri? = fileFor(ctx, id).takeIf { it.exists() }?.let { Uri.fromFile(it) }

    /** Copy a picked video into the library; returns the layer for it. */
    suspend fun import(ctx: Context, uri: Uri): LayerSpec? = withContext(Dispatchers.IO) {
        runCatching {
            val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: "video-${System.currentTimeMillis()}.mp4"
            val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            ctx.contentResolver.openInputStream(uri)?.use { ins -> File(dir(ctx), clean).outputStream().use { ins.copyTo(it) } }
                ?: return@runCatching null
            LayerSpec(
                presetId = PREFIX + clean,
                name = clean.substringBeforeLast('.'),
                blend = LayerSpec.BLEND_KEY,
                opacity = 0.75f,
                kind = LayerSpec.KIND_VIDEO,
            )
        }.getOrNull()
    }
}
