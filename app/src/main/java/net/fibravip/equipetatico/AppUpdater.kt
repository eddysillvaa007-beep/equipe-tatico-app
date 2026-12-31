package net.fibravip.equipetatico

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val notes: String
)

object AppUpdater {

    private const val UPDATE_MANIFEST_PRIMARY =
        "https://api.github.com/repos/eddysillvaa007-beep/equipe-tatico-app/contents/update.json?ref=ota"

    private const val UPDATE_MANIFEST_FALLBACK =
        "https://raw.githubusercontent.com/eddysillvaa007-beep/equipe-tatico-app/ota/update.json"

    private const val MAX_REDIRECTS = 6

    fun getCurrentVersionCode(context: Context): Long {
        return runCatching {
            val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            PackageInfoCompat.getLongVersionCode(pkgInfo)
        }.getOrDefault(0L)
    }

    fun checkForUpdate(context: Context): AppUpdateInfo? {
        val body = fetchManifest(UPDATE_MANIFEST_PRIMARY, acceptRawGitHub = true)
            ?: fetchManifest("$UPDATE_MANIFEST_FALLBACK?t=${System.currentTimeMillis()}", acceptRawGitHub = false)
            ?: return null

        return try {
            val json = JSONObject(body)
            val remoteCode = json.optLong("versionCode", 0L)
            val remoteName = json.optString("versionName", "").trim()
            val apkUrl = json.optString("apkUrl", "").trim()
            val notes = json.optString("notes", "").trim()

            if (remoteCode <= 0L || remoteName.isEmpty() || !apkUrl.startsWith("https://")) {
                return null
            }

            val currentCode = getCurrentVersionCode(context)
            if (remoteCode > currentCode) {
                AppUpdateInfo(
                    versionCode = remoteCode,
                    versionName = remoteName,
                    apkUrl = apkUrl,
                    notes = notes
                )
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchManifest(url: String, acceptRawGitHub: Boolean): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = openWithRedirects(
                initialUrl = url,
                connectTimeoutMs = 7000,
                readTimeoutMs = 7000,
                acceptHeader = if (acceptRawGitHub) "application/vnd.github.raw" else "application/json"
            ) ?: return null

            if (connection.responseCode !in 200..299) {
                return null
            }

            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    fun downloadApk(
        context: Context,
        apkUrl: String,
        onProgress: (percent: Int?) -> Unit
    ): File? {
        var connection: HttpURLConnection? = null
        return try {
            connection = openWithRedirects(apkUrl, connectTimeoutMs = 15000, readTimeoutMs = 30000)
                ?: return null

            if (connection.responseCode !in 200..299) {
                return null
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val tempFile = File(updatesDir, "EquipeTatico-update.tmp")
            val finalFile = File(updatesDir, "EquipeTatico-update.apk")
            if (tempFile.exists()) tempFile.delete()

            val totalBytes = connection.contentLengthLong
            var downloadedBytes = 0L
            var lastReportedPct = -1

            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        if (totalBytes > 0L) {
                            val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        } else if (lastReportedPct == -1) {
                            lastReportedPct = 0
                            onProgress(null)
                        }
                    }
                    output.flush()
                }
            }

            if (!isValidApkFile(tempFile)) {
                tempFile.delete()
                return null
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            finalFile
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createUnknownSourcesIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    fun createInstallApkIntent(context: Context, apkFile: File): Intent {
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 100_000L) return false
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                if (input.read(header) != 4) return false
                header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun openWithRedirects(
        initialUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        acceptHeader: String? = null
    ): HttpURLConnection? {
        var currentUrl = initialUrl
        for (attempt in 0 until MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "EquipeTaticoAndroid/1.2")
                if (!acceptHeader.isNullOrBlank()) {
                    setRequestProperty("Accept", acceptHeader)
                }
            }
            val code = conn.responseCode
            if (code in listOf(
                    HttpURLConnection.HTTP_MOVED_PERM,
                    HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER,
                    307,
                    308
                )
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) return null
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        return null
    }
}
