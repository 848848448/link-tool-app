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
 */
object UpdateChecker {

    private const val VERSION_URL =
        "https://github.com/848848448/link-tool-app/releases/latest/download/version.json"

    data class UpdateInfo(val version: String, val versionCode: Int, val apkUrl: String)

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
                UpdateInfo(version, code, apkUrl)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Download the APK and open the installer for it. */
    suspend fun downloadAndInstall(
        context: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit
    ) = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()
        val resp = client.newCall(Request.Builder().url(apkUrl).build()).execute()
        resp.use {
            if (!it.isSuccessful) throw Exception("HTTP ${it.code}")
            val body = it.body ?: throw Exception("ליידיקער ענטפֿער")
            val total = body.contentLength()
            val apk = File(context.cacheDir, "link-tool-update.apk")
            var done = 0L
            body.byteStream().use { input ->
                apk.outputStream().use { out ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) onProgress(((done * 100) / total).toInt())
                    }
                }
            }
            val uri: Uri = FileProvider.getUriForFile(
                context, "com.linktool.app.fileprovider", apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
