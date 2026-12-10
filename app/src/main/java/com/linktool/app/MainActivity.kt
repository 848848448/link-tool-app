package com.linktool.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/** One screen: paste a link, download, progress, and the list of
 *  downloaded items with Open and Share. UI labels in Yiddish.
 *  A download runs the 6-step hunt chain (Google, yt-dlp, direct/page
 *  grab, yt-dlp on the page, in-site hunt); success is an actual file,
 *  and if no way finds one the status says so in one clean line. */
class MainActivity : Activity() {

    private lateinit var linkInput: EditText
    private lateinit var downloadButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var statusText: TextView
    private lateinit var cookiesStatus: TextView
    private lateinit var downloadsList: LinearLayout

    private val scope = CoroutineScope(Dispatchers.Main)
    private val ioScope = CoroutineScope(Dispatchers.IO)

    private val cookiesPicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    Downloader.cookiesFile(this).outputStream().use { out ->
                        input.copyTo(out)
                    }
                }
                cookiesStatus.text = "קוקיז געזיכערט"
                Toast.makeText(this, "קוקיז געזיכערט", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "פֿעלער: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        linkInput = findViewById(R.id.linkInput)
        downloadButton = findViewById(R.id.downloadButton)
        progressBar = findViewById(R.id.progressBar)
        progressText = findViewById(R.id.progressText)
        statusText = findViewById(R.id.statusText)
        cookiesStatus = findViewById(R.id.cookiesStatus)
        downloadsList = findViewById(R.id.downloadsList)

        if (Downloader.cookiesFile(this).exists()) {
            cookiesStatus.text = "קוקיז געזיכערט"
        }
        if (intent?.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { linkInput.setText(it) }
        }
        downloadButton.setOnClickListener { runDownload() }
        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            cookiesPicker.launch("*/*")
        }
        findViewById<Button>(R.id.updateButton).setOnClickListener {
            checkForUpdate(manual = true)
        }

        ioScope.launch {
            MediaEngine.init(this@MainActivity)
            MediaEngine.updateIfNeeded(this@MainActivity)
        }
        checkForUpdate(manual = false)
        refreshDownloads()
    }

    private fun runDownload() {
        val url = linkInput.text.toString().trim()
        if (url.isEmpty()) {
            statusText.text = "לייג אַריין אַ לינק ערשט"
            return
        }
        downloadButton.isEnabled = false
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        progressText.visibility = View.VISIBLE
        progressText.text = "פּראָגרעס: 0%"
        statusText.text = "לאָד אַראָפּ…"
        scope.launch {
            try {
                val outcome = Downloader.download(
                    this@MainActivity, url,
                    onProgress = { pct, done, total ->
                        progressBar.post {
                            progressBar.progress = pct
                            progressText.text = if (total > 0) {
                                "פּראָגרעס: $pct% — ${formatSize(done)} / ${formatSize(total)}"
                            } else {
                                "פּראָגרעס: $pct% — ${formatSize(done)}"
                            }
                        }
                    },
                    onStatus = { msg -> statusText.post { statusText.text = msg } }
                )
                statusText.post {
                    statusText.text = if (outcome.foundFile) {
                        "געזיכערט: " + outcome.files.joinToString(", ") { it.name }
                    } else {
                        "אַלע וועגן פּרוּווט — קיין טעקע נישט געפֿונען אויף דעם לינק"
                    }
                }
            } catch (e: Downloader.FolderException) {
                statusText.post { statusText.text = e.message }
            } catch (e: Exception) {
                statusText.post { statusText.text = "פֿעלער: ${e.message}" }
            } finally {
                progressBar.post { progressBar.visibility = View.GONE }
                progressText.post { progressText.visibility = View.GONE }
                downloadButton.post { downloadButton.isEnabled = true }
                refreshDownloads()
            }
        }
    }

    private fun checkForUpdate(manual: Boolean) {
        val prefs = getSharedPreferences("linktool", MODE_PRIVATE)
        val last = prefs.getLong("app_last_update_check", 0)
        if (!manual && System.currentTimeMillis() - last < 24L * 60 * 60 * 1000) return
        scope.launch {
            val info = UpdateChecker.check(this@MainActivity)
            prefs.edit().putLong("app_last_update_check", System.currentTimeMillis()).apply()
            if (info == null) {
                if (manual) Toast.makeText(this@MainActivity, "קיין נײַע ווערסיע נישט געפֿונען", Toast.LENGTH_SHORT).show()
            } else {
                showUpdateDialog(info)
            }
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.UpdateInfo) {
        AlertDialog.Builder(this)
            .setTitle("נײַע ווערסיע ${info.version}")
            .setMessage("אַ נײַע ווערסיע פֿון לינק טול איז פֿאַראַן. אַראָפּלאָדן און אינסטאַלירן?")
            .setPositiveButton("אַראָפּלאָדן און אינסטאַלירן") { _, _ ->
                scope.launch {
                    try {
                        UpdateChecker.downloadAndInstall(this@MainActivity, info.apkUrl) {}
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity, "פֿעלער: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("שפּעטער", null)
            .show()
    }

    private fun refreshDownloads() {
        val dir = Downloader.downloadsDir(this)
        val files = (dir.listFiles() ?: emptyArray())
            .filter { it.isFile }.sortedByDescending { it.lastModified() }
        downloadsList.removeAllViews()
        if (files.isEmpty()) {
            val empty = TextView(this)
            empty.text = "נאָך גאָרנישט אַראָפּגעלאָדן"
            downloadsList.addView(empty)
            return
        }
        for (file in files) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val label = TextView(this).apply {
                text = "${file.name}\n${formatSize(file.length())}"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val open = Button(this).apply {
                text = "עפֿן"
                setOnClickListener { openFile(file) }
            }
            val share = Button(this).apply {
                text = "טיילן"
                setOnClickListener { shareFile(file) }
            }
            row.addView(label)
            row.addView(open)
            row.addView(share)
            downloadsList.addView(row)
        }
    }

    private fun mimeFor(file: File): String {
        val ext = file.extension.lowercase(Locale.US)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    private fun fileUri(file: File) =
        FileProvider.getUriForFile(this, "com.linktool.app.fileprovider", file)

    private fun openFile(file: File) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri(file), mimeFor(file))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "קיין אַפּ צו עפֿענען די טעקע", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareFile(file: File) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeFor(file)
            putExtra(Intent.EXTRA_STREAM, fileUri(file))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "טיילן"))
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
