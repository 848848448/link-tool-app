package com.linktool.app

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

/**
 * Library: all downloaded files, grouped by folder -- music is
 * filed into artist/album folders and the library mirrors that
 * grouping -- with search, total size, in-app playback, and
 * open/share/delete per item. Within a folder, audio comes first,
 * then video, then other files. Rows show the cover art and the
 * artist/album when known.
 */
class LibraryActivity : Activity() {

    private lateinit var searchInput: EditText
    private lateinit var totalSize: TextView
    private lateinit var sectionsList: LinearLayout

    private val audioExts = setOf("mp3", "m4a", "opus", "ogg", "wav", "flac")
    private val videoExts = setOf("mp4", "webm", "mkv", "mov", "avi")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_library)
        searchInput = findViewById(R.id.searchInput)
        totalSize = findViewById(R.id.totalSize)
        sectionsList = findViewById(R.id.sectionsList)
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { load() }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun allFiles(): List<File> {
        val root = Downloader.downloadsDir(this)
        return root.walkTopDown()
            .filter {
                it.isFile && !it.name.endsWith(".part") &&
                    !it.name.endsWith(".meta.json") && !it.name.endsWith("_art.jpg")
            }
            .toList()
    }

    private fun load() {
        val query = searchInput.text.toString().trim().lowercase(Locale.US)
        val files = allFiles()
        totalSize.text = "סך הכּל: ${formatSize(files.sumOf { it.length() })} (${files.size} טעקעס)"
        sectionsList.removeAllViews()
        if (files.isEmpty()) {
            sectionsList.addView(TextView(this).apply { text = "נאָך גאָרנישט געזיכערט" })
            return
        }
        val root = Downloader.downloadsDir(this)
        val groups = files.groupBy { file ->
            file.parentFile?.relativeTo(root)?.path ?: ""
        }
        for ((folder, groupFiles) in groups.entries.sortedBy { it.key }) {
            val visible = groupFiles.filter { file ->
                if (query.isEmpty()) true else {
                    val meta = MediaMeta.read(file)
                    val hay = (file.name + " " + (meta?.artist ?: "") + " " +
                        (meta?.album ?: "") + " " + (meta?.title ?: ""))
                        .lowercase(Locale.US)
                    query in hay
                }
            }
            if (visible.isEmpty()) continue
            sectionsList.addView(TextView(this).apply {
                text = if (folder.isEmpty()) "אַלגעמיין" else folder.replace("/", " — ")
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
            })
            val sorted = visible.sortedWith(
                compareBy(
                    { file ->
                        when (file.extension.lowercase(Locale.US)) {
                            in audioExts -> 0
                            in videoExts -> 1
                            else -> 2
                        }
                    },
                    { it.name.lowercase(Locale.US) }
                )
            )
            val audioFiles = sorted.filter {
                it.extension.lowercase(Locale.US) in audioExts
            }
            for (file in sorted) addRow(file, audioFiles)
        }
    }

    private fun addRow(file: File, audioFiles: List<File>) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val art = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(96, 96)
        }
        val artFile = MediaMeta.artFileFor(file)
        if (artFile.exists()) {
            val bmp = BitmapFactory.decodeFile(artFile.path)
            if (bmp != null) art.setImageBitmap(bmp)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val meta = MediaMeta.read(file)
        val nameView = TextView(this).apply { text = file.name }
        val metaView = TextView(this).apply {
            val parts = mutableListOf<String>()
            if (meta != null) {
                if (meta.artist.isNotBlank()) parts.add(meta.artist)
                if (meta.album.isNotBlank()) parts.add(meta.album)
            }
            parts.add(formatSize(file.length()))
            text = parts.joinToString(" • ")
        }
        texts.addView(nameView)
        texts.addView(metaView)
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val ext = file.extension.lowercase(Locale.US)
        if (ext in audioExts || ext in videoExts) {
            buttons.addView(Button(this).apply {
                text = "שפּילן"
                setOnClickListener { playFile(file, audioFiles) }
            })
        }
        buttons.addView(Button(this).apply {
            text = "עפֿן"
            setOnClickListener { openFile(file) }
        })
        buttons.addView(Button(this).apply {
            text = "טיילן"
            setOnClickListener { shareFile(file) }
        })
        buttons.addView(Button(this).apply {
            text = "מעקן"
            setOnClickListener { deleteFile(file) }
        })
        if (meta != null && meta.artist.isNotBlank() && meta.title.isNotBlank()) {
            buttons.addView(Button(this).apply {
                text = "ווערטער"
                setOnClickListener {
                    LyricsFetcher.show(this@LibraryActivity, meta.artist, meta.title)
                }
            })
        }
        row.addView(art)
        row.addView(texts)
        row.addView(buttons)
        sectionsList.addView(row)
    }

    private fun playFile(file: File, audioFiles: List<File>) {
        val ext = file.extension.lowercase(Locale.US)
        val intent = Intent(this, PlayerActivity::class.java)
        if (ext in audioExts) {
            // Radio mode: the whole folder's audio plays one after
            // another, endlessly (shuffle/repeat in the player).
            intent.putStringArrayListExtra(
                "paths", ArrayList(audioFiles.map { it.absolutePath })
            )
            intent.putExtra("index", audioFiles.indexOf(file).coerceAtLeast(0))
        } else {
            intent.putStringArrayListExtra("paths", arrayListOf(file.absolutePath))
            intent.putExtra("index", 0)
        }
        intent.putExtra("name", file.name)
        startActivity(intent)
    }

    private fun openFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase(Locale.US)) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "קיין אַפּ קען דאָס נישט עפֿענען", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase(Locale.US)) ?: "*/*"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "טיילן"))
    }

    private fun deleteFile(file: File) {
        file.delete()
        MediaMeta.metaFileFor(file).delete()
        MediaMeta.artFileFor(file).delete()
        load()
        Toast.makeText(this, "געמעקט", Toast.LENGTH_SHORT).show()
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
            else -> String.format(Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        }
    }
}
