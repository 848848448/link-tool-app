package com.linktool.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Self-update from this repo's GitHub Releases, same mechanism as
 * yiddish-ai-app: every release publishes a version.json next to the APK;
 * the app fetches it, compares version_code with its own, and installs
 * a newer APK in place via FileProvider.
 * The release notes ("notes" in version.json) and the update prompt
 * are in ENGLISH only; the rest of the app UI is Yiddish.
 * A failed check never breaks the app -- check() just returns null
 * and the app continues normally.
 */
object UpdateChecker {

    private const val VERSION_URL =
        "https://github.com/848848448/link-tool-app/releases/latest/download/version.json"

    data class UpdateInfo(
        val version: String,
        val versionCode: Int,
        val apkUrl: String,
        val notes: String = ""
    )

    /** Returns update info when a newer release exists, else null. */
    suspend fun check(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            val resp = client.newCall(Request.Builder().url(VERSION_URL).build()).execute()
            resp.use {
                if (!it.isSuccessful) return@withContext null
                val json = JSONObject(it.body?.string() ?: return@withContext null)
                val code = json.optInt("version_code", 0)
                if (code <= BuildConfig.VERSION_CODE) return@withContext null
                val version = json.optString("version", "")
                val apkUrl = json.optString("apk_url", "").ifEmpty {
                    "https://github.com/848848448/link-tool-app/releases/download/" +
                        "v$version/link-tool-v$version.apk"
                }
                UpdateInfo(version, code, apkUrl, json.optString("notes", ""))
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Download the APK and open the installer for it. */
    suspend fun downloadAndInstall(
        context: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()
        val resp = client.newCall(Request.Builder().url(apkUrl).build()).execute()
        if (!resp.isSuccessful) throw Exception("Update HTTP ${resp.code}")
        val apkFile = File(context.cacheDir, "link-tool-update.apk")
        val body = resp.body!!
        val total = body.contentLength()
        var done = 0L
        body.byteStream().use { input ->
            apkFile.outputStream().use { output ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    done += n
                    if (total > 0) onProgress(((done * 100) / total).toInt())
                }
            }
        }
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        withContext(Dispatchers.Main) { context.startActivity(intent) }
    }
}
