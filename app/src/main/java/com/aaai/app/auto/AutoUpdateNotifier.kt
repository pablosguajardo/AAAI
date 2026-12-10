package com.aaai.app.auto

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import android.content.ComponentName
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.aaai.app.GithubSearchActivity
import com.aaai.app.R
import com.aaai.app.data.GithubRepo
import com.aaai.app.data.GithubRepoDbHelper
import com.aaai.app.services.GitHubReleaseService
import com.aaai.app.utils.ApkPackageRenamer
import com.aaai.app.utils.InstalledVersionTracker
import com.aaai.app.utils.PackageNaming
import com.aaai.app.utils.VersionCompare
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Posts a notification (on the phone) when some installed app has an update.
 *
 * Triggered from GithubSearchActivity (app open) and from [UpdateCheckJobService]
 * (periodic background check, no extra permission needed).
 * It only notifies when the SET of pending updates changes, and removes the notification
 * when nothing is pending anymore.
 *
 * Uses the same data as the main screen:
 *  - catalog: github_repos.db (GithubRepoDbHelper)
 *  - installed version: InstalledVersionTracker, or the version stamped inside the installed APK
 *  - latest version: GitHub releases through GitHubReleaseService (24 h disk cache, expired cache
 *    used if offline), falling back to the tag stored in the DB.
 */
class AutoUpdateNotifier(private val context: Context) {

    companion object {
        private const val TAG = "com.aaai.app-AutoUpdateNotifier"
        const val CHANNEL_ID = "aaai_auto_updates"
        const val NOTIFICATION_ID = 2001
        /** Foreground work (activity) must stay short. */
        private const val NETWORK_BUDGET_MS = 7_000L
        /** A background job has a much longer window. */
        private const val BACKGROUND_NETWORK_BUDGET_MS = 60_000L
        /** Budget for the refresh the UI triggers when it opens (first run may need many requests). */
        private const val FOREGROUND_REFRESH_BUDGET_MS = 30_000L
        /** Foreground checks (onResume, car connection) are not repeated more often than this. */
        private const val MIN_FOREGROUND_CHECK_MS = 10 * 60 * 1_000L
        private const val PREFS = "aaai_prefs"
        /** Signature (appId=latest pairs) of the last set of updates we notified about. */
        private const val KEY_LAST_SIGNATURE = "auto_last_notified_updates"
        private const val KEY_LAST_CHECK = "auto_last_check_ms"
        private const val KEY_LAST_RUN = "auto_last_run_summary"

        /** Outcome of the most recent background check ("time - what happened"), shown in the alerts menu. */
        fun lastRun(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAST_RUN, null) ?: "never ran yet"
    }

    /** Last value read from the Android Auto connection provider, kept only for [record]. */
    private var lastCarState: String = "?"

    /** Logs and also stores the outcome of the check, so it can be read on the phone without logcat. */
    private fun record(msg: String) {
        Log.d(TAG, "record: $msg")
        val time = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_RUN, "$time - $msg").apply()
    }

    /** Información de una app instalada que tiene update disponible. */
    data class AppUpdate(val displayName: String, val installed: String, val latest: String, val repoId: Long = 0L)

    private data class Update(val repo: GithubRepo, val installed: String, val latest: String)

    /**
     * Retorna la lista de apps instaladas del catálogo que tienen una versión más nueva
     * disponible. Puede ser llamado desde la pantalla de Android Auto.
     */
    suspend fun getAvailableUpdates(): List<AppUpdate> =
        findUpdates(NETWORK_BUDGET_MS).map { AppUpdate(it.repo.displayName, it.installed, it.latest, it.repo.id) }

    /**
     * Checks for updates and notifies only when the SET of pending updates differs from the one
     * already announced. When nothing is pending, the notification is removed and the memory reset
     * (so the next update is announced again).
     *
     * @param background true when called from the periodic job (longer network budget, no throttle).
     */
    suspend fun checkAndNotify(background: Boolean = false) {
        Log.d(TAG, "▶ checkAndNotify() START background=$background")
        record("started (background=$background)")

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!background && now - prefs.getLong(KEY_LAST_CHECK, 0L) < MIN_FOREGROUND_CHECK_MS) {
            Log.d(TAG, "▶ checkAndNotify() SKIPPED — checked recently")
            return
        }
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()

        // Cheapest check first: without Android Auto there is nothing to announce, so skip the DB and network.
        if (!isCarConnected()) {
            Log.d(TAG, "▶ checkAndNotify() END — Android Auto not connected, nothing done")
            record("Android Auto not detected as connected (CarConnectionState=$lastCarState), nothing done")
            return
        }
        Log.d(TAG, "Android Auto connected: checking updates")

        val updates = findUpdates(if (background) BACKGROUND_NETWORK_BUDGET_MS else NETWORK_BUDGET_MS)
        Log.d(TAG, "Updates found: ${updates.size}")
        updates.forEach { Log.d(TAG, "  ${it.repo.displayName}: ${it.installed} -> ${it.latest}") }
        if (updates.isEmpty()) {
            // Nothing pending: drop a stale notification and forget the last set
            try { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) } catch (_: Exception) {}
            prefs.edit().remove(KEY_LAST_SIGNATURE).apply()
            Log.d(TAG, "▶ checkAndNotify() END — nothing to notify")
            record("Android Auto connected, no updates pending")
            return
        }

        val signature = updates.map { "${it.repo.appId}=${it.latest}" }.sorted().joinToString(";")
        if (signature == prefs.getString(KEY_LAST_SIGNATURE, null)) {
            Log.d(TAG, "▶ checkAndNotify() END — same updates already notified")
            record("Android Auto connected, ${updates.size} updates but the same set was already notified")
            return
        }

        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        Log.d(TAG, "POST_NOTIFICATIONS granted=$granted")
        if (!granted) {
            Log.w(TAG, "▶ END — notification permission not granted")
            record("Android Auto connected, ${updates.size} updates but notification permission is NOT granted")
            return
        }

        ensureChannel()

        val names = updates.take(3).joinToString(", ") { it.repo.displayName }
        val body = if (updates.size > 3) "$names and ${updates.size - 3} more" else names
        val title = if (updates.size == 1) "1 update available" else "${updates.size} updates available"

        // Tap on the phone: open AAAI directly in "Updates" mode, listing only the apps with an update
        val tap = PendingIntent.getActivity(
            context,
            0,
            Intent(context, GithubSearchActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(
                    GithubSearchActivity.EXTRA_UPDATE_IDS,
                    updates.map { it.repo.id }.toLongArray()
                )
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Tap on the car screen: open AAAI inside Android Auto (the CarAppService shows the updates list)
        val carTap = CarPendingIntent.getCarApp(
            context,
            1,
            Intent(Intent.ACTION_VIEW).setComponent(ComponentName(context, AutoCarAppService::class.java)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // Android Auto only shows it on the car screen with: HIGH importance channel + this category + CarAppExtender
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            // Makes the notification eligible to be shown on the Android Auto screen (heads-up),
            // not only on the phone. Same content as the phone notification.
            .extend(
                CarAppExtender.Builder()
                    .setContentTitle(title)
                    .setContentText(body)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentIntent(carTap)
                    .setImportance(NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setChannelId(CHANNEL_ID)
                    .build()
            )
            .build()

        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            prefs.edit().putString(KEY_LAST_SIGNATURE, signature).apply()
            Log.d(TAG, "✅ Notification posted: $title / $body")
            record("Android Auto connected, notification POSTED ($title)")
        } catch (e: SecurityException) {
            Log.w(TAG, "❌ Cannot post notification: ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Notification failed: ${e.message}", e)
        }
        Log.d(TAG, "▶ checkAndNotify() END")
    }

    /**
     * True when the phone is connected to Android Auto, asked to Car App Library's connection provider
     * (state 2 = projection). No extra permission needed.
     */
    private fun isCarConnected(): Boolean = try {
        context.contentResolver.query(
            Uri.parse("content://androidx.car.app.connection"),
            arrayOf("CarConnectionState"), null, null, null
        )?.use { c ->
            if (c.moveToNext()) {
                val state = c.getInt(c.getColumnIndexOrThrow("CarConnectionState"))
                lastCarState = state.toString()
                Log.d(TAG, "CarConnectionState=$state (0=not connected, 1=native, 2=projection)")
                state == 2
            } else {
                Log.d(TAG, "CarConnectionState: provider returned no rows")
                lastCarState = "no rows"
                false
            }
        } ?: run {
            Log.d(TAG, "CarConnectionState: provider returned null (not available)")
            lastCarState = "provider unavailable"
            false
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not read car connection state: ${e.message}")
        lastCarState = "error: ${e.javaClass.simpleName}"
        false
    }

    /**
     * Refreshes the "latest known tag" of every installed catalog app (GitHub, 24 h disk cache) WITHOUT
     * notifying and without needing Android Auto. The main list uses these tags to show "Update".
     */
    suspend fun refreshLatestTags(networkBudgetMs: Long = FOREGROUND_REFRESH_BUDGET_MS) {
        val helper = GithubRepoDbHelper(context)
        val db = helper.openReadable() ?: return
        try {
            val repos = helper.allWithPackage(db)
            val installedPkgs = PackageNaming.installedPackageNames(context)
            val installed = repos.mapNotNull { repo ->
                val pkg = PackageNaming.resolveInstalled(context, repo.packageName, installedPkgs)
                    ?: return@mapNotNull null
                repo to pkg
            }
            refreshTags(installed, networkBudgetMs)
        } finally {
            try { db.close() } catch (_: Exception) {}
        }
    }

    /** Fetches releases (disk cache first) for installed non-file apps. Bounded in time; failures are ignored. */
    private suspend fun refreshTags(installed: List<Pair<GithubRepo, String>>, networkBudgetMs: Long) {
        withTimeoutOrNull(networkBudgetMs) {
            installed.filter { !it.first.isFileSource }.forEach { (repo, _) ->
                try {
                    val service = GitHubReleaseService(context)
                    val releases = service.getReleases(repo.fullName)
                    val latest = (releases.firstOrNull { !it.prerelease && !VersionCompare.isPreRelease(it.tag) }
                        ?: releases.firstOrNull())?.tag
                    if (latest != null) InstalledVersionTracker.setLatestTag(context, repo.appId, latest)
                } catch (e: Exception) {
                    Log.d(TAG, "No GitHub data for ${repo.fullName}: ${e.message}")
                }
            }
        } ?: Log.w(TAG, "GitHub refresh timed out; using what is cached")
    }

    /** Apps del catálogo instaladas cuya última versión conocida es más nueva que la instalada. */
    private suspend fun findUpdates(networkBudgetMs: Long): List<Update> {
        val helper = GithubRepoDbHelper(context)
        val db = helper.openReadable()
        if (db == null) {
            Log.w(TAG, "github_repos.db not available")
            return emptyList()
        }
        try {
            val repos = helper.allWithPackage(db)
            val installedPkgs = PackageNaming.installedPackageNames(context)
            val installed = repos.mapNotNull { repo ->
                val pkg = PackageNaming.resolveInstalled(context, repo.packageName, installedPkgs)
                    ?: return@mapNotNull null
                repo to pkg
            }
            Log.d(TAG, "Catalog: ${repos.size} apps with package, ${installed.size} installed")

            // Refresh latest tags from GitHub (disk cache first). Bounded in time; failures are ignored.
            refreshTags(installed, networkBudgetMs)

            return installed.mapNotNull { (repo, pkg) ->
                // Installed version: saved tag, else the version stamped inside the installed APK
                var installedVersion = InstalledVersionTracker.getInstalledTag(context, repo.appId)
                if (installedVersion == null) {
                    val stamped = readStampedVersion(pkg)
                    Log.d(TAG, "${repo.appId} pkg=$pkg stamped=$stamped")
                    if (stamped != null) {
                        InstalledVersionTracker.recoverInstalled(context, repo.appId, stamped)
                        installedVersion = stamped
                    }
                }
                val latest = InstalledVersionTracker.getLatestTag(context, repo.appId) ?: repo.lastTag
                if (latest == null) return@mapNotNull null

                if (installedVersion != null) {
                    if (installedVersion == latest) return@mapNotNull null
                    val newer = VersionCompare.compare(latest, installedVersion)?.let { it > 0 }
                        ?: (latest != installedVersion)
                    return@mapNotNull if (newer) Update(repo, installedVersion, latest) else null
                }

                // No tag known at all (installed before version tracking existed, no stamp either):
                // fall back to the installed APK's own versionName, ignoring pre-release suffixes
                // (same fallback the main screen and the old AppMetadataService used).
                val apkVersionName = try { context.packageManager.getPackageInfo(pkg, 0).versionName } catch (e: Exception) { null }
                Log.d(TAG, "${repo.appId} no tag at all, apkVersionName=$apkVersionName latest=$latest")
                val newer = VersionCompare.compare(latest, apkVersionName, ignorePreRelease = true)?.let { it > 0 }
                    ?: (apkVersionName != null && latest != apkVersionName)
                if (newer) Update(repo, apkVersionName ?: "?", latest) else null
            }
        } finally {
            try { db.close() } catch (_: Exception) {}
        }
    }

    private fun readStampedVersion(installedPackage: String): String? = try {
        context.packageManager.getApplicationInfo(installedPackage, PackageManager.GET_META_DATA)
            .metaData?.getString(ApkPackageRenamer.META_CATALOG_VERSION)
            ?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "App update alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifies when apps installed with AAAI have a new version available"
                enableVibration(false)
                setShowBadge(true)
            }
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }
}
