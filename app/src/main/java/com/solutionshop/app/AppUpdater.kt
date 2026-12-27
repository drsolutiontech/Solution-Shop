package com.solutionshop.app

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Asks the shop website for the newest version, then downloads and installs it. */
class AppUpdater(private val activity: AppCompatActivity, private val siteUrl: String) {

    private val handler = Handler(Looper.getMainLooper())
    private var downloadId = -1L

    fun check() {
        Thread {
            try {
                val connection = URL(siteUrl.trimEnd('/') + "/app/version").openConnection() as HttpURLConnection
                connection.connectTimeout = 10000
                connection.readTimeout = 10000
                connection.setRequestProperty("Accept", "application/json")
                val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                connection.disconnect()

                val latest = json.optString("version")
                val url = json.optString("url")
                val notes = if (json.isNull("notes")) "" else json.optString("notes")
                val size = json.optString("size")
                val installed = activity.packageManager
                    .getPackageInfo(activity.packageName, 0).versionName.orEmpty()

                // Only accept a secure link on the shop's own domain.
                val link = Uri.parse(url)
                val ownHost = Uri.parse(siteUrl).host.orEmpty().removePrefix("www.")
                if (link.scheme != "https" || link.host.orEmpty().removePrefix("www.") != ownHost) return@Thread

                if (isNewer(latest, installed)) {
                    handler.post { offer(latest, url, notes, size) }
                }
            } catch (e: Exception) {
                // No internet or no version yet: keep shopping, try again next start.
            }
        }.start()
    }

    private fun isNewer(latest: String, installed: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val a = parts(latest)
        val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun offer(version: String, url: String, notes: String, size: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        notifyUser(version)
        AlertDialog.Builder(activity)
            .setTitle("Update available: $version")
            .setMessage(listOf(notes, size).filter { it.isNotBlank() }.joinToString("\n\n"))
            .setPositiveButton("Download now") { _, _ -> download(version, url) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun notifyUser(version: String) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                activity, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return

        val open = PendingIntent.getActivity(
            activity, 0,
            Intent(activity, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(activity, "site_alerts_high")
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Solution Shop update")
            .setContentText("Version $version is ready. Tap to download.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        activity.getSystemService(NotificationManager::class.java).notify(1001, notification)
    }

    private fun manager() = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun download(version: String, url: String) {
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("Solution Shop $version")
            .setMimeType(APK_TYPE)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(
                activity, Environment.DIRECTORY_DOWNLOADS,
                "solution-shop-${System.currentTimeMillis()}.apk"
            )
        downloadId = manager().enqueue(request)
        toast("Downloading update...")
        watch()
    }

    /** Checks every second until the file is ready, then opens the installer. */
    private fun watch() {
        handler.postDelayed({
            if (activity.isDestroyed) return@postDelayed
            val status = manager().query(DownloadManager.Query().setFilterById(downloadId)).use {
                if (it.moveToFirst()) it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                else DownloadManager.STATUS_FAILED
            }
            when {
                status == DownloadManager.STATUS_FAILED -> toast("Update download failed")
                // Android only lets a visible app open the installer.
                status == DownloadManager.STATUS_SUCCESSFUL && activity.hasWindowFocus() -> install()
                else -> watch()
            }
        }, 1000)
    }

    private fun install() {
        val file = manager().getUriForDownloadedFile(downloadId) ?: return
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(file, APK_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast("Open the downloaded file to install")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val APK_TYPE = "application/vnd.android.package-archive"
    }
}
