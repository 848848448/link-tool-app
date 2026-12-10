package com.linktool.app

import org.json.JSONObject
import java.io.File

/**
 * Song metadata and cover art for downloaded files.
 *
 * yt-dlp metadata (artist/album) is the source when the media engine
 * provides it; in v1.0.0 metadata comes from search results
 * (archive.org creator/title). Files are named "Artist - Title"
 * when both are known for a single-file download, and music downloads
 * are filed into artist/album folders (see Downloader.targetDir).
 *
 * Embedding the cover picture and metadata INTO the audio file needs
 * ffmpeg, which this build does not ship -- so the cover is kept
 * beside the file as the item's artwork in the library
 * (<name>_art.jpg) and the metadata as a small sidecar JSON
 * (<name>.meta.json). The library and the player read both.
 */
object MediaMeta {
    data class Meta(val artist: String, val album: String, val title: String)

    fun metaFileFor(file: File): File =
        File(file.parentFile, file.nameWithoutExtension + ".meta.json")

    fun artFileFor(file: File): File =
        File(file.parentFile, file.nameWithoutExtension + "_art.jpg")

    fun write(file: File, meta: Meta) {
        try {
            val json = JSONObject().apply {
                put("artist", meta.artist)
                put("album", meta.album)
                put("title", meta.title)
            }
            metaFileFor(file).writeText(json.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            // Metadata is a bonus; a failed write must not break the download.
        }
    }

    fun read(file: File): Meta? {
        return try {
            val f = metaFileFor(file)
            if (!f.exists()) return null
            val json = JSONObject(f.readText(Charsets.UTF_8))
            Meta(
                artist = json.optString("artist", ""),
                album = json.optString("album", ""),
                title = json.optString("title", "")
            )
        } catch (e: Exception) {
            null
        }
    }

    fun sanitizeFileName(name: String): String {
        var clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        clean = clean.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) clean = "file"
        if (clean.length > 180) clean = clean.substring(0, 180)
        return clean
    }

    /** "Artist - Title" file name when both are known. */
    fun artistTitleName(artist: String, title: String, extension: String): String {
        val base = if (artist.isNotBlank() && title.isNotBlank()) "$artist - $title" else title
        return sanitizeFileName(base) + if (extension.isNotBlank()) ".$extension" else ""
    }
}
