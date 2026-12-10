package com.aaai.app

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.chip.Chip
import com.aaai.app.adapters.GithubRepoAdapter
import com.aaai.app.auto.UpdateCheckJobService
import com.aaai.app.autoconv.AutoMode
import com.aaai.app.data.GithubRepo
import com.aaai.app.data.GithubRepoDbHelper
import com.aaai.app.services.DownloadAndInstallService
import com.aaai.app.services.GitHubReleaseService
import com.aaai.app.services.UpdateChecker
import com.aaai.app.utils.AaMigration
import com.aaai.app.utils.InstallAdCounter
import com.aaai.app.utils.InstalledVersionTracker
import com.aaai.app.utils.NetworkErrors
import com.aaai.app.utils.NotificationPermissionHelper
import com.aaai.app.utils.PackageNaming
import com.startapp.sdk.ads.banner.Banner
import com.startapp.sdk.ads.banner.BannerListener
import com.startapp.sdk.adsbase.adlisteners.AdEventListener
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class GithubSearchActivity : AppCompatActivity() {

    // -------------------------------------------------------------------------
    // Views
    // -------------------------------------------------------------------------
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageButton
    private lateinit var chipVerified: Chip
    private lateinit var chipAndroidAuto: Chip
    private lateinit var chipAndroid: Chip
    private lateinit var spSort: Spinner
    private lateinit var spTopic: Spinner
    private lateinit var cbWithApk: CheckBox
    private lateinit var tvDisclaimer: TextView
    private lateinit var tvResultCount: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvEmpty: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var btnLoadMore: Button
    // Manual install panel
    private lateinit var manualInstallHeader: LinearLayout
    private lateinit var tvManualToggle: TextView
    private lateinit var manualInstallContent: LinearLayout
    private lateinit var etApkUrl: EditText
    private lateinit var btnInstallUrl: Button
    private lateinit var spAutoMode: Spinner
    private lateinit var btnPickApk: Button
    private lateinit var cbManualRename: android.widget.CheckBox

    // -------------------------------------------------------------------------
    // State
    // -------------------------------------------------------------------------
    private lateinit var dbHelper: GithubRepoDbHelper
    private var db: SQLiteDatabase? = null
    private lateinit var adapter: GithubRepoAdapter
    private lateinit var downloadService: DownloadAndInstallService

    private var selectedGroup: String = GROUP_VERIFIED
    private var selectedTopicId: Long? = null
    /** true = list apps that have an APK (default); false = list apps without APK ("Req APK"). AA and Android only. */
    private var withApk: Boolean = true
    private var sortBy: String = SORT_STARS
    private var currentPage = 0
    private var totalCount = 0
    private var allTopics: List<Pair<Long, String>> = emptyList()
    private var dbReady = false
    private var searchJob: Job? = null

    /**
     * "Updates" mode (opened from Android Auto's "Open on phone"): ids of the apps with an update.
     * While not null, no group chip is checked and only those apps are listed. Choosing any chip clears it.
     */
    private var updateIds: List<Long>? = null

    // Install state cache — invalidated on package changes and onResume
    private var cachedInstalledPkgs: Set<String>? = null
    private var cachedOwnCert: String? = null

    // Install state
    private var installDialog: AlertDialog? = null
    private var installDialogMessage: TextView? = null
    private var installDialogProgress: ProgressBar? = null
    private var currentInstallRepo: GithubRepo? = null
    private var currentInstallTag: String? = null
    private var githubBusy = false
    private var versionsDialog: AlertDialog? = null

    // Preloaded full-screen ad, shown before every InstallAdCounter.INSTALLS_PER_AD-th successful install
    private var interstitial: StartAppAd? = null

    private val pickApkLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startInstallFromFile(uri)
    }

    // Android 13+: request POST_NOTIFICATIONS (used from the menu item)
    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            NotificationPermissionHelper.markAsked(this)
        }

    companion object {
        private const val TAG = "com.aaai.app-GithubSearchActivity"
        /** Tag for every Start.io diagnostic log: adb logcat -s com.aaai.app-Ads */
        private const val ADS_TAG = "com.aaai.app-Ads"
        /**
         * Default state of the "Rename package" checkbox. Applies to the manual install panel and to
         * the install dialog used by the Verified, AA and Android groups. Change it here to flip all.
         */
        private const val RENAME_PACKAGE_CHECKED = false
        const val GROUP_VERIFIED = "verified"
        const val GROUP_AUTO = "android-auto"
        const val GROUP_ANDROID = "android"
        /** LongArray extra with the repo ids to list in "Updates" mode. */
        const val EXTRA_UPDATE_IDS = "com.aaai.app.extra.UPDATE_IDS"
        private const val SORT_STARS = "stars"
        private const val SORT_NEWEST = "newest"
        private const val SEARCH_DEBOUNCE_MS = 400L
        private const val MIN_TOPIC_COUNT_VERIFIED = 1
        private const val MIN_TOPIC_COUNT_AUTO     = 6
        private const val MIN_TOPIC_COUNT_ANDROID  = 8
        // Computed based on selected group
        private const val MIN_TOPIC_COUNT = 1  // fallback, overridden per group
        private const val REQUEST_INSTALL = 2001
        private const val REQUEST_SELF_UPDATE = 1002
        private const val REQUEST_AA_COPY = 1003
    }

    // Self-update state
    private var pendingUpdate: UpdateChecker.UpdateInfo? = null
    private var updateDialog: AlertDialog? = null

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Must run BEFORE setContentView(): the Banner widget inflated by the layout tries to
        // request its ad as soon as it's attached, and if the SDK isn't initialized yet that
        // first request silently fails (no crash, no ad, no logged error) — this can explain
        // very few impressions reported by Start.io despite many installs/opens.
        StartAppSDK.setTestAdsEnabled(BuildConfig.DEBUG)
        StartAppSDK.init(this, "210536031", false)
        Log.d(ADS_TAG, "SDK init: pkg=$packageName debug=${BuildConfig.DEBUG} testAds=${BuildConfig.DEBUG} " +
            "isAaCopy=${AaMigration.isAaCopy(this)} appId=210536031")
        loadInterstitial()

        setContentView(R.layout.activity_github_search)
        setupBannerDiagnostics()

        val toolbar = findViewById<Toolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.title = getString(R.string.app_name)

        bindViews()
        downloadService    = DownloadAndInstallService(this)
        dbHelper           = GithubRepoDbHelper(this)

        setupSortSpinner()
        setupGroupChips()
        updateIds = intent.getLongArrayExtra(EXTRA_UPDATE_IDS)?.toList()?.takeIf { it.isNotEmpty() }
        if (updateIds != null) enterUpdatesModeUi()
        setupSearchBar()
        setupAdapter()
        setupManualInstallPanel()

        btnLoadMore.setOnClickListener { loadPage(currentPage + 1, append = true) }

        lifecycleScope.launch { openDb() }
        checkForUpdate()
        maybeOfferAaCopy()

        // Register package change receiver to refresh install states
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(this, packageReceiver, filter,
            ContextCompat.RECEIVER_EXPORTED)
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            invalidateInstallCache()
            refreshInstallStates()
        }
    }

    override fun onResume() {
        super.onResume()
        maybeAskNotificationPermission()
        // Invalidate cache on resume so reinstall/uninstall from outside is reflected
        invalidateInstallCache()
        if (dbReady) refreshInstallStates()
        // Periodic background check (no extra permission); no-op if already scheduled
        UpdateCheckJobService.schedule(this)
        refreshLatestTagsInBackground()
        // A mandatory update must stay on screen: show it again if the user came back without updating
        val pending = pendingUpdate
        if (pending != null && pending.mandatory &&
            updateDialog?.isShowing != true && installDialog?.isShowing != true
        ) {
            showUpdateDialog(pending)
        }
    }

    private var refreshingTags = false

    /**
     * Refreshes the latest known version of the installed apps (GitHub, 24 h disk cache; no
     * notification, independent of Android Auto) and then recomputes the list so "Update" shows up.
     */
    private fun refreshLatestTagsInBackground() {
        if (refreshingTags) return
        refreshingTags = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    com.aaai.app.auto.AutoUpdateNotifier(this@GithubSearchActivity).refreshLatestTags()
                }
                if (dbReady) refreshInstallStates()
            } catch (e: Exception) {
                Log.w(TAG, "Latest tags refresh failed: ${e.message}")
            } finally {
                refreshingTags = false
            }
        }
    }

    private fun maybeAskNotificationPermission() {
        if (!NotificationPermissionHelper.shouldAsk(this)) return
        AlertDialog.Builder(this)
            .setTitle("Update alerts")
            .setMessage("Allow AAAI to send notifications so you get an alert when apps installed with AAAI have a new version and your phone connects to Android Auto.")
            .setPositiveButton("Enable") { _, _ ->
                NotificationPermissionHelper.markAsked(this)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            .setNegativeButton("Not now") { _, _ -> NotificationPermissionHelper.markAsked(this) }
            .show()
    }

    private fun invalidateInstallCache() {
        cachedInstalledPkgs = null
        cachedOwnCert = null
    }

    /** Preloads the full-screen ad, logging whether Start.io delivered one or why it failed. */
    private fun loadInterstitial() {
        interstitial = StartAppAd(this).also { ad ->
            ad.loadAd(object : AdEventListener {
                override fun onReceiveAd(a: Ad) {
                    Log.d(ADS_TAG, "Interstitial RECEIVED")
                }
                override fun onFailedToReceiveAd(a: Ad?) {
                    Log.w(ADS_TAG, "Interstitial FAILED: ${a?.errorMessage ?: "no error message"}")
                }
            })
        }
    }

    /** Diagnostic only: logs what happens with the banner (received / failed + reason / impression / click). */
    private fun setupBannerDiagnostics() {
        val banner = findViewById<Banner>(R.id.startAppBanner) ?: run {
            Log.w(ADS_TAG, "Banner view NOT found in the layout")
            return
        }
        banner.setBannerListener(object : BannerListener {
            override fun onReceiveAd(v: View?) {
                Log.d(ADS_TAG, "Banner RECEIVED size=${v?.width}x${v?.height}")
            }
            override fun onFailedToReceiveAd(v: View?) {
                Log.w(ADS_TAG, "Banner FAILED to receive an ad (no fill, network or account/app problem)")
            }
            override fun onImpression(v: View?) {
                Log.d(ADS_TAG, "Banner IMPRESSION")
            }
            override fun onClick(v: View?) {
                Log.d(ADS_TAG, "Banner CLICK")
            }
        })
        // Some seconds later: is the banner on screen and does it have height? (wrap_content = 0 if no ad)
        banner.postDelayed({
            Log.d(ADS_TAG, "Banner after 10 s: visibility=${banner.visibility} shown=${banner.isShown} " +
                "size=${banner.width}x${banner.height}")
        }, 10_000)
    }

    override fun onDestroy() {
        try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
        db?.close()
        super.onDestroy()
    }

    private fun bindViews() {
        etSearch             = findViewById(R.id.etSearch)
        btnClearSearch       = findViewById(R.id.btnClearSearch)
        chipVerified         = findViewById(R.id.chipVerified)
        chipAndroidAuto      = findViewById(R.id.chipAndroidAuto)
        chipAndroid          = findViewById(R.id.chipAndroid)
        spSort               = findViewById(R.id.spSort)
        spTopic              = findViewById(R.id.spTopic)
        cbWithApk            = findViewById(R.id.cbWithApk)
        tvDisclaimer         = findViewById(R.id.tvDisclaimer)
        tvResultCount        = findViewById(R.id.tvResultCount)
        progressBar          = findViewById(R.id.progressBar)
        tvEmpty              = findViewById(R.id.tvEmpty)
        recyclerView         = findViewById(R.id.recyclerView)
        btnLoadMore          = findViewById(R.id.btnLoadMore)
        manualInstallHeader  = findViewById(R.id.manualInstallHeader)
        tvManualToggle       = findViewById(R.id.tvManualInstallToggle)
        manualInstallContent = findViewById(R.id.manualInstallContent)
        etApkUrl             = findViewById(R.id.etApkUrl)
        btnInstallUrl        = findViewById(R.id.btnInstallUrl)
        spAutoMode           = findViewById(R.id.spAutoMode)
        btnPickApk           = findViewById(R.id.btnPickApk)
        cbManualRename       = findViewById(R.id.cbManualRename)
    }

    // -------------------------------------------------------------------------
    // Menu (same as MainActivity)
    // -------------------------------------------------------------------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu, menu)
        menu.findItem(R.id.version)?.title = "Version v${BuildConfig.VERSION_NAME}"
        menu.findItem(R.id.search_github)?.isVisible = false // we're already here
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        // "Enable Android Auto version": only when it is not enabled yet (not running as the copy, copy not installed)
        menu.findItem(R.id.enable_aa)?.isVisible =
            !AaMigration.isAaCopy(this) && !AaMigration.isAaCopyInstalled(this)
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.infos        -> { startActivity(Intent(this, AboutActivity::class.java)); true }
            R.id.show_intro   -> { startActivity(Intent(this, SetupActivity::class.java)); true }
            R.id.auto_alerts  -> { handleAutoAlertsMenu(); true }
            R.id.enable_aa    -> { enableAaFromMenu(); true }
            R.id.check_update -> { checkForUpdateManually(); true }
            R.id.clear_apps_cache -> { clearAppsCache(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun handleAutoAlertsMenu() {
        if (!NotificationPermissionHelper.isGranted(this)) {
            NotificationPermissionHelper.markAsked(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            } else {
                Toast.makeText(this, "Notifications are enabled automatically on this Android version.", Toast.LENGTH_LONG).show()
            }
            return
        }
        AlertDialog.Builder(this)
            .setTitle("🔔 Update alerts")
            .setMessage(
                "Notifications are enabled ✓\n\n" +
                "AAAI checks for new versions in the background and notifies you when app updates are available " +
                "and your phone is connected to Android Auto. The list is also shown in Android Auto when you open AAAI there.\n\n" +
                "Last background check:\n${com.aaai.app.auto.AutoUpdateNotifier.lastRun(this)}"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    /**
     * Silent check run automatically at startup. Never bothers the user when up to date or when
     * the check fails (offline, etc). Shows [showUpdateDialog] only when a newer release exists.
     */
    private fun checkForUpdate() {
        lifecycleScope.launch {
            val info = UpdateChecker(this@GithubSearchActivity).check() ?: return@launch
            pendingUpdate = info
            showUpdateDialog(info)
        }
    }

    /** Formats a duration like "2 h 45 min" / "12 min" / "less than a minute". */
    private fun formatWait(ms: Long): String {
        val totalMin = (ms + 59_999) / 60_000
        if (totalMin <= 0) return "less than a minute"
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h > 0 && m > 0 -> "$h h $m min"
            h > 0 -> "$h h"
            else -> "$m min"
        }
    }

    /**
     * Menu option: uses its own cache (UpdateChecker.MANUAL_CHECK_INTERVAL_MS), separate from the
     * automatic check. The first press (or the first one after that interval) queries GitHub; presses
     * in between reuse the saved result and tell the user how long to wait. Always reports a result.
     */
    private fun checkForUpdateManually() {
        val checker = UpdateChecker(this)
        val waitMs = checker.manualCooldownRemainingMs()
        val waitText = if (waitMs > 0) {
            "You can check GitHub again in ${formatWait(waitMs)}."
        } else null
        if (waitText == null) {
            Toast.makeText(this, "Checking for updates...", Toast.LENGTH_SHORT).show()
        }
        lifecycleScope.launch {
            val info = checker.check(manual = true)
            if (info != null) {
                if (waitText != null) Toast.makeText(this@GithubSearchActivity, waitText, Toast.LENGTH_LONG).show()
                pendingUpdate = info
                showUpdateDialog(info)
                return@launch
            }
            val error = checker.lastError
            if (error != null) {
                AlertDialog.Builder(this@GithubSearchActivity)
                    .setTitle("Check for updates")
                    .setMessage("Could not check for updates. $error")
                    .setPositiveButton("OK", null)
                    .show()
            } else {
                pendingUpdate = null
                val base = "AAAI is up to date (v${BuildConfig.VERSION_NAME})."
                Toast.makeText(
                    this@GithubSearchActivity,
                    if (waitText != null) "$base $waitText" else base,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.UpdateInfo) {
        if (isFinishing) return
        val daysLeft = (UpdateChecker.MAX_DAYS_WITHOUT_UPDATE - info.daysSincePublished).coerceAtLeast(0)
        val builder = AlertDialog.Builder(this).setTitle("Update available: ${info.tag}")
        if (info.mandatory) {
            builder.setMessage(
                "This version is no longer supported. You must update AAAI to keep using it."
            )
                .setCancelable(false)
                .setPositiveButton("Update") { _, _ -> startSelfUpdate(info) }
                .setNegativeButton("Exit") { _, _ -> finishAffinity() }
        } else {
            builder.setMessage(
                "A new version of AAAI is available."
            )
                .setPositiveButton("Update") { _, _ -> startSelfUpdate(info) }
                .setNegativeButton("Later", null)
        }
        updateDialog = builder.show()
    }

    private fun startSelfUpdate(info: UpdateChecker.UpdateInfo) {
        if (!canInstallPackages()) {
            requestInstallPermission()
            return
        }
        showProgressDialog("Updating AAAI ${info.tag}")
        lifecycleScope.launch {
            downloadService.installSelfUpdate(
                info.tag,
                info.assetUrl,
                onProgress = { p, m -> runOnUiThread { installDialogMessage?.text = m; installDialogProgress?.progress = p } },
                onReadyToInstall = { apk ->
                    runOnUiThread {
                        installDialog?.dismiss()
                        startActivityForResult(downloadService.buildInstallIntent(apk), REQUEST_SELF_UPDATE)
                    }
                },
                onError = { msg ->
                    runOnUiThread {
                        installDialog?.dismiss()
                        showError(msg)
                    }
                }
            )
        }
    }

    // -------------------------------------------------------------------------
    // Android Auto copy (renamed + internally signed AAAI)
    // -------------------------------------------------------------------------

    private var aaOfferShown = false

    /**
     * The GitHub release is not shown by Android Auto; a renamed copy signed with the internal key is.
     * Offered once. "Enable" = flow A (install the copy, later updates are renamed and signed too).
     * "No thanks" = flow B (choice saved, updates are installed as-is).
     */
    private fun maybeOfferAaCopy() {
        if (aaOfferShown || !AaMigration.shouldOffer(this)) return
        aaOfferShown = true
        AlertDialog.Builder(this)
            .setTitle("Enable Android Auto")
            .setMessage(
                "This version does not appear in Android Auto.\n\n" +
                "AAAI can install an Android Auto version of itself (same app, adapted package and signature) " +
                "and then remove this one. Future updates will be adapted automatically.\n\n" +
                "Your installed apps are kept; AAAI settings start from scratch."
            )
            .setCancelable(false)
            .setPositiveButton("Enable") { _, _ ->
                AaMigration.setChoice(this, AaMigration.CHOICE_ACCEPTED)
                startAaCopyInstall()
            }
            .setNegativeButton("No thanks") { _, _ ->
                AaMigration.setChoice(this, AaMigration.CHOICE_DECLINED)
            }
            .show()
    }

    /** Menu entry for users who answered "No thanks" earlier (or whose first attempt failed). */
    private fun enableAaFromMenu() {
        AaMigration.setChoice(this, AaMigration.CHOICE_ACCEPTED)
        startAaCopyInstall()
    }

    private fun startAaCopyInstall() {
        if (!canInstallPackages()) {
            AaMigration.setChoice(this, null)  // ask again after the permission is granted
            requestInstallPermission()
            return
        }
        showProgressDialog("Preparing Android Auto version")
        lifecycleScope.launch {
            val checker = UpdateChecker(this@GithubSearchActivity)
            val info = checker.latest()
            if (info == null) {
                installDialog?.dismiss()
                AaMigration.setChoice(this@GithubSearchActivity, null)
                showError("Could not find the latest AAAI release. ${checker.lastError ?: ""}".trim())
                return@launch
            }
            downloadService.installSelfUpdate(
                info.tag, info.assetUrl, asAaCopy = true,
                onProgress = { p, m -> runOnUiThread { installDialogMessage?.text = m; installDialogProgress?.progress = p } },
                onReadyToInstall = { apk ->
                    runOnUiThread {
                        installDialog?.dismiss()
                        startActivityForResult(downloadService.buildInstallIntent(apk), REQUEST_AA_COPY)
                    }
                },
                onError = { msg ->
                    runOnUiThread {
                        installDialog?.dismiss()
                        AaMigration.setChoice(this@GithubSearchActivity, null)
                        showError(msg)
                    }
                }
            )
        }
    }

    private fun offerRemoveOriginal() {
        AlertDialog.Builder(this)
            .setTitle("Android Auto version installed")
            .setMessage(
                "Open the new AAAI from your launcher. Uninstall this version now so you only keep one?"
            )
            .setPositiveButton("Uninstall this version") { _, _ ->
                startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
            }
            .setNegativeButton("Keep both", null)
            .show()
    }

    private fun clearAppsCache() {
        val size = com.aaai.app.utils.ApkCache.measure(cacheDir)
        if (size.files == 0) {
            Toast.makeText(this, "No downloaded apps to clear", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Clear apps cache")
            .setMessage("Delete ${size.files} file(s) (${com.aaai.app.utils.ApkCache.format(size.bytes)})?")
            .setPositiveButton("Clear") { _, _ ->
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) { com.aaai.app.utils.ApkCache.clearAll(cacheDir) }
                    Toast.makeText(this@GithubSearchActivity,
                        "Freed ${com.aaai.app.utils.ApkCache.format(result.bytes)} (${result.files} file(s))",
                        Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    // -------------------------------------------------------------------------
    // DB
    // -------------------------------------------------------------------------

    private suspend fun openDb() {
        progressBar.visibility = View.VISIBLE
        tvEmpty.visibility = View.VISIBLE
        tvEmpty.text = "Loading apps…"
        val opened = withContext(Dispatchers.IO) { dbHelper.openReadable() }
        progressBar.visibility = View.GONE
        tvEmpty.visibility = View.GONE
        if (opened == null) {
            tvEmpty.visibility = View.VISIBLE
            tvEmpty.text = "App database not available yet.\nRun the indexer script first."
            return
        }
        db = opened
        allTopics = withContext(Dispatchers.IO) {
            dbHelper.allTopics(opened, GROUP_VERIFIED, MIN_TOPIC_COUNT_VERIFIED)
        }
        setupTopicSpinner()
        dbReady = true
        loadPage(0)
    }

    // -------------------------------------------------------------------------
    // Spinners / chips
    // -------------------------------------------------------------------------

    private fun setupSortSpinner() {
        spSort.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Most stars", "Most recent"))
        spSort.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                sortBy = if (pos == 0) SORT_STARS else SORT_NEWEST
                resetSearch()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    /** "Updates" mode UI: no group chip checked, no APK filter, no topic filter. */
    private fun enterUpdatesModeUi() {
        chipVerified.isChecked = false
        chipAndroidAuto.isChecked = false
        chipAndroid.isChecked = false
        cbWithApk.visibility = View.GONE
        tvDisclaimer.visibility = View.GONE
        spTopic.isEnabled = false
    }

    private fun setupGroupChips() {
        fun selectGroup(group: String) {
            // In "Updates" mode every chip is unchecked, so picking one (even the current group) leaves the mode
            val wasUpdatesMode = updateIds != null
            if (selectedGroup == group && !wasUpdatesMode) return
            updateIds = null
            spTopic.isEnabled = true
            selectedGroup = group
            chipVerified.isChecked    = (group == GROUP_VERIFIED)
            chipAndroidAuto.isChecked = (group == GROUP_AUTO)
            chipAndroid.isChecked     = (group == GROUP_ANDROID)
            // The "APK" filter only exists for AA and Android; always starts checked on group change
            withApk = true
            cbWithApk.isChecked = true
            cbWithApk.visibility = if (group == GROUP_AUTO || group == GROUP_ANDROID) View.VISIBLE else View.GONE
            updateDisclaimer()
            reloadTopicsAndSearch()
        }
        chipVerified.setOnClickListener    { selectGroup(GROUP_VERIFIED) }
        chipAndroidAuto.setOnClickListener { selectGroup(GROUP_AUTO) }
        chipAndroid.setOnClickListener     { selectGroup(GROUP_ANDROID) }

        cbWithApk.setOnCheckedChangeListener { _, checked ->
            if (checked == withApk) return@setOnCheckedChangeListener  // programmatic reset from selectGroup
            withApk = checked
            updateDisclaimer()
            reloadTopicsAndSearch()
        }
    }

    private fun updateDisclaimer() {
        when {
            !withApk && selectedGroup != GROUP_VERIFIED -> {
                tvDisclaimer.text = "These repos have no APK in their releases. " +
                    "Tap \"Req APK\" to ask the developer to publish one."
                tvDisclaimer.visibility = View.VISIBLE
            }
            selectedGroup == GROUP_ANDROID -> {
                tvDisclaimer.text = "⚠ These apps were not built for Android Auto and may not be compatible."
                tvDisclaimer.visibility = View.VISIBLE
            }
            else -> tvDisclaimer.visibility = View.GONE
        }
    }

    private fun reloadTopicsAndSearch() {
        val currentDb = db ?: return
        selectedTopicId = null
        dbReady = false
        lifecycleScope.launch {
            allTopics = withContext(Dispatchers.IO) {
                val minCount = when (selectedGroup) {
                    GROUP_ANDROID -> MIN_TOPIC_COUNT_ANDROID
                    GROUP_AUTO    -> MIN_TOPIC_COUNT_AUTO
                    else          -> MIN_TOPIC_COUNT_VERIFIED
                }
                dbHelper.allTopics(currentDb, selectedGroup, minCount, withApk)
            }
            setupTopicSpinner()
            dbReady = true
            resetSearch()
        }
    }

    private fun setupTopicSpinner() {
        val labels = mutableListOf("All topics") + allTopics.map { it.second }
        spTopic.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        var skipFirst = true
        spTopic.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (skipFirst) { skipFirst = false; return }
                selectedTopicId = if (pos == 0) null else allTopics[pos - 1].first
                resetSearch()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun setupSearchBar() {
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {
                btnClearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                searchJob?.cancel()
                searchJob = lifecycleScope.launch {
                    delay(SEARCH_DEBOUNCE_MS)
                    resetSearch()
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { searchJob?.cancel(); resetSearch(); true }
            else false
        }
        btnClearSearch.setOnClickListener { etSearch.setText(""); btnClearSearch.visibility = View.GONE }
    }

    private fun setupAdapter() {
        adapter = GithubRepoAdapter(
            onRepoClick    = { repo -> showRepoDetail(repo) },
            onActionClick  = { repo -> onActionButtonClick(repo) }
        )
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter
    }

    // -------------------------------------------------------------------------
    // Manual install panel
    // -------------------------------------------------------------------------

    private fun setupManualInstallPanel() {
        spAutoMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            AutoMode.selectable.map { it.label })
        cbManualRename.isChecked = RENAME_PACKAGE_CHECKED

        manualInstallHeader.setOnClickListener {
            val open = manualInstallContent.visibility == View.VISIBLE
            manualInstallContent.visibility = if (open) View.GONE else View.VISIBLE
            tvManualToggle.text = if (open) "▶  Manual installation" else "▼  Manual installation"
        }

        btnInstallUrl.setOnClickListener {
            val url = etApkUrl.text.toString().trim()
            if (url.isEmpty()) { Toast.makeText(this, "Enter an APK URL", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            if (!url.startsWith("http", ignoreCase = true)) { Toast.makeText(this, "URL must start with https://", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            if (!canInstallPackages()) { requestInstallPermission(); return@setOnClickListener }
            runAfterAdGate { startInstallFromUrl(url) }
        }

        btnPickApk.setOnClickListener {
            if (!canInstallPackages()) { requestInstallPermission(); return@setOnClickListener }
            runAfterAdGate { pickApkLauncher.launch(arrayOf("*/*")) }
        }
    }

    /**
     * When the install about to start is due for an ad (every InstallAdCounter.INSTALLS_PER_AD
     * successful installs), shows the full-screen ad first. [action] runs when the ad is closed,
     * or right away if no ad is due or none is ready (the user is never blocked).
     * The counter only increases when an install finishes OK (see onActivityResult).
     */
    private fun runAfterAdGate(action: () -> Unit) {
        if (!InstallAdCounter.shouldShowAdNow(this)) {
            action()
            return
        }
        val ad = interstitial
        if (ad == null || !ad.isReady) {
            // Ad not loaded yet: don't block the user, just try to load one for next time
            Log.w(ADS_TAG, "Interstitial due but NOT ready (ad=${ad != null}); install continues without ad")
            loadInterstitial()
            action()
            return
        }

        var done = false
        InstallAdCounter.markAdShown(this)
        val proceed = {
            if (!done) {
                done = true
                loadInterstitial()
                action()
            }
        }
        val shown = ad.showAd(object : AdDisplayListener {
            override fun adHidden(ad: Ad?) { Log.d(ADS_TAG, "Interstitial hidden"); proceed() }
            override fun adDisplayed(ad: Ad?) { Log.d(ADS_TAG, "Interstitial DISPLAYED") }
            override fun adClicked(ad: Ad?) { Log.d(ADS_TAG, "Interstitial clicked") }
            override fun adNotDisplayed(ad: Ad?) {
                Log.w(ADS_TAG, "Interstitial NOT displayed: ${ad?.errorMessage ?: "no error message"}")
                proceed()
            }
        })
        Log.d(ADS_TAG, "Interstitial showAd() returned $shown")
        if (!shown) proceed()
    }

    // -------------------------------------------------------------------------
    // Search
    // -------------------------------------------------------------------------

    private fun resetSearch() {
        if (!dbReady) return
        currentPage = 0
        adapter.submitList(emptyList())
        loadPage(0)
    }

    private fun loadPage(page: Int, append: Boolean = false) {
        val currentDb = db ?: return
        progressBar.visibility = View.VISIBLE
        btnLoadMore.visibility = View.GONE
        val query = etSearch.text.toString()
        val group = selectedGroup
        val topicId = selectedTopicId
        val apkFilter = withApk
        val ids = updateIds
        if (ids != null) {
            // "Updates" mode: only the apps Android Auto reported, filtered by the search text, no paging
            lifecycleScope.launch {
                val list = withContext(Dispatchers.IO) {
                    val rows = dbHelper.byIds(currentDb, ids)
                        .filter { query.isBlank() || it.displayName.contains(query.trim(), ignoreCase = true) }
                    invalidateInstallCache()
                    enrichWithInstallState(rows)
                }
                progressBar.visibility = View.GONE
                currentPage = 0
                totalCount = list.size
                adapter.submitList(list)
                tvResultCount.visibility = View.VISIBLE
                tvResultCount.text = "${list.size} update${if (list.size != 1) "s" else ""} available"
                tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                if (list.isEmpty()) tvEmpty.text = "No updates."
                btnLoadMore.visibility = View.GONE
            }
            return
        }
        lifecycleScope.launch {
            val (results, count) = withContext(Dispatchers.IO) {
                val r = dbHelper.search(currentDb, query, group, topicId, sortBy, page, apkFilter)
                val c = if (page == 0) dbHelper.count(currentDb, query, group, topicId, apkFilter) else totalCount
                r to c
            }
            progressBar.visibility = View.GONE
            currentPage = page
            totalCount = count

            val newList = if (append) {
                // Only enrich the NEW items — existing ones are already enriched
                val existing = (0 until adapter.itemCount).map { adapter.currentList[it] }
                val enrichedNew = withContext(Dispatchers.IO) { enrichWithInstallState(results) }
                existing + enrichedNew
            } else {
                // Fresh load: invalidate cache so we get fresh install state
                invalidateInstallCache()
                withContext(Dispatchers.IO) { enrichWithInstallState(results) }
            }
            adapter.submitList(newList)
            tvResultCount.visibility = if (count > 0) View.VISIBLE else View.GONE
            tvResultCount.text = "$count result${if (count != 1) "s" else ""}"
            if (newList.isEmpty()) {
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.text = if (query.isBlank() && topicId == null) "No apps found." else "No results."
            } else tvEmpty.visibility = View.GONE
            val shown = newList.size
            btnLoadMore.visibility = if (shown < count) View.VISIBLE else View.GONE
            if (shown < count) btnLoadMore.text = "Load more (${count - shown} remaining)"
        }
    }

    // -------------------------------------------------------------------------
    // Install state detection
    // -------------------------------------------------------------------------

    /**
     * Enriches repos with install state (isInstalled, hasUpdate, signatureMismatch).
     * Uses cached package list and own cert to avoid repeated expensive scans.
     * Must be called from an IO coroutine.
     */
    private fun enrichWithInstallState(repos: List<GithubRepo>): List<GithubRepo> {
        if (repos.isEmpty()) return repos
        // Use cached values; scan once per cache cycle
        val installedPkgs = cachedInstalledPkgs
            ?: PackageNaming.installedPackageNames(this).also { cachedInstalledPkgs = it }
        val ownCert = cachedOwnCert
            ?: com.aaai.app.utils.SigningCheck.ownCertHash(this).also { cachedOwnCert = it }

        return repos.map { repo ->
            if (repo.packageName.isBlank()) return@map repo
            val installedPkg = PackageNaming.resolveInstalled(this, repo.packageName, installedPkgs)
            // Package not installed: clear install state flags
                ?: return@map repo.copy(isInstalled = false, hasUpdate = false, signatureMismatch = false)
            // Use installed tag, fall back to pending tag (set right after a successful install)
            // Saved tag lost (app data cleared / AAAI reinstalled): recover it from the version stamped
            // inside the installed APK, same as AppMetadataService does. Otherwise "Update" shows as "Open".
            if (InstalledVersionTracker.getInstalledTag(this, repo.appId) == null) {
                val stamped = readStampedVersion(installedPkg)
                Log.d(TAG, "recover ${repo.appId} pkg=$installedPkg stamped=$stamped")
                stamped?.let { InstalledVersionTracker.recoverInstalled(this, repo.appId, it) }
            }
            val installedVersion = InstalledVersionTracker.getInstalledTag(this, repo.appId)
                ?: InstalledVersionTracker.getPendingTagForDisplay(this, repo.appId)
            // latestVersion: prefer what GitHub told us (set in startVersionPicker), fall back to DB
            val latestVersion = InstalledVersionTracker.getLatestTag(this, repo.appId) ?: repo.lastTag
            val hasUpdate = if (installedVersion != null && latestVersion != null && installedVersion != latestVersion) {
                // Use VersionCompare (same as AppMetadataService.isNewerTag) — handles GitHub tag formats
                com.aaai.app.utils.VersionCompare.compare(latestVersion, installedVersion)
                    ?.let { it > 0 } ?: (latestVersion != installedVersion)
            } else if (installedVersion == null && latestVersion != null) {
                // No tag known at all (installed before version tracking existed, no stamp either):
                // fall back to the installed APK's own versionName, ignoring pre-release suffixes
                // (same fallback AppMetadataService used to do).
                val apkVersionName = try { packageManager.getPackageInfo(installedPkg, 0).versionName } catch (e: Exception) { null }
                com.aaai.app.utils.VersionCompare.compare(latestVersion, apkVersionName, ignorePreRelease = true)
                    ?.let { it > 0 } ?: (apkVersionName != null && latestVersion != apkVersionName)
            } else false
            // Signature check: only compute if package is actually installed
            val mismatch = com.aaai.app.utils.SigningCheck.isMismatch(this, installedPkg, ownCert)
            repo.copy(isInstalled = true, installedVersion = installedVersion,
                      hasUpdate = hasUpdate, signatureMismatch = mismatch)
        }
    }

    /** Version / tag stamped into the installed APK's manifest by ApkPackageRenamer, or null if absent. */
    private fun readStampedVersion(installedPackage: String): String? = try {
        packageManager.getApplicationInfo(installedPackage, android.content.pm.PackageManager.GET_META_DATA)
            .metaData?.getString(com.aaai.app.utils.ApkPackageRenamer.META_CATALOG_VERSION)
            ?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    private fun refreshInstallStates() {
        val currentList = (0 until adapter.itemCount).map { adapter.currentList[it] }
        if (currentList.isEmpty()) return
        lifecycleScope.launch {
            // Invalidate so we get fresh data, then re-enrich
            invalidateInstallCache()
            val enriched = withContext(Dispatchers.IO) { enrichWithInstallState(currentList) }
            adapter.submitList(enriched)
        }
    }

    // -------------------------------------------------------------------------
    // Action button click (Install/Open/Update/Reinstall)
    // -------------------------------------------------------------------------

    private fun onActionButtonClick(repo: GithubRepo) {
        when {
            !repo.hasApk -> requestApk(repo)
            repo.signatureMismatch -> showReinstallDialog(repo)
            repo.hasUpdate || !repo.isInstalled -> startInstallFlow(repo)
            repo.isInstalled -> openApp(repo)
        }
    }

    private fun openApp(repo: GithubRepo) {
        val installed = PackageNaming.resolveInstalled(this, repo.packageName)
        if (installed == null) { Toast.makeText(this, "Not installed", Toast.LENGTH_SHORT).show(); return }
        val intent = packageManager.getLaunchIntentForPackage(installed)
        if (intent != null) startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        else Toast.makeText(this, "${repo.displayName}: open from Android Auto", Toast.LENGTH_LONG).show()
    }

    private fun showReinstallDialog(repo: GithubRepo) {
        AlertDialog.Builder(this)
            .setTitle("Reinstall ${repo.displayName}")
            .setMessage("Signed with a different key. Uninstall first, then reinstall.")
            .setPositiveButton("Uninstall") { _, _ ->
                val pkg = PackageNaming.resolveInstalled(this, repo.packageName) ?: return@setPositiveButton
                InstalledVersionTracker.clearInstalled(this, repo.appId)
                startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun startInstallFlow(repo: GithubRepo) {
        if (!canInstallPackages()) { requestInstallPermission(); return }
        showRepoDetail(repo)
    }

    // -------------------------------------------------------------------------
    // "Req APK": opens a pre-filled GitHub "new issue" page; the user reviews and sends it with their own account.
    // -------------------------------------------------------------------------

    private fun requestedPrefs() = getSharedPreferences("apk_requests", Context.MODE_PRIVATE)

    private fun requestApk(repo: GithubRepo) {
        val alreadyRequested = requestedPrefs().contains(repo.fullName)
        val message = buildString {
            append("You'll be taken to GitHub to open an issue asking the developer of ")
            append(repo.fullName)
            append(" to publish an APK in their releases.\n\nYou can edit the text before sending. ")
            append("One polite request per app is enough.")
            if (alreadyRequested) append("\n\nYou already requested this app before.")
        }
        AlertDialog.Builder(this)
            .setTitle("Request APK")
            .setMessage(message)
            .setPositiveButton(if (alreadyRequested) "Open again" else "Open GitHub") { _, _ ->
                val title = "Please publish an APK in the releases"
                val body = "Please add a new version that includes the APK file.\n" +
                    "This will allow me to download and install it on Android Auto " +
                    "using the AA Apps Installer application.\n\nThank you!"
                val url = "https://github.com/${repo.fullName}/issues/new" +
                    "?title=${Uri.encode(title)}&body=${Uri.encode(body)}"
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    requestedPrefs().edit().putLong(repo.fullName, System.currentTimeMillis()).apply()
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not open the browser", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // -------------------------------------------------------------------------
    // Repo detail dialog (installable apps)
    // -------------------------------------------------------------------------

    private fun showRepoDetail(repo: GithubRepo) {
        val view = layoutInflater.inflate(R.layout.dialog_github_repo_detail, null)
        val ivIcon   = view.findViewById<ImageView>(R.id.ivDetailIcon)
        val tvName   = view.findViewById<TextView>(R.id.tvDetailName)
        val tvFull   = view.findViewById<TextView>(R.id.tvDetailFullName)
        val tvStars  = view.findViewById<TextView>(R.id.tvDetailStars)
        val tvDesc   = view.findViewById<TextView>(R.id.tvDetailDescription)
        val tvTopics = view.findViewById<TextView>(R.id.tvDetailTopics)
        val tvTag    = view.findViewById<TextView>(R.id.tvDetailLastTag)
        val spMode   = view.findViewById<Spinner>(R.id.spDetailAutoMode)
        val cbRename = view.findViewById<CheckBox>(R.id.cbRenamePackage)
        val btnRepo  = view.findViewById<Button>(R.id.btnOpenRepo)

        tvName.text   = repo.displayName
        tvFull.text   = repo.fullName
        tvStars.text  = if (repo.isFileSource) "📦 Included in AAAI" else "⭐ ${repo.stars}"
        tvDesc.text   = repo.description ?: ""
        tvDesc.visibility = if (repo.description.isNullOrBlank()) View.GONE else View.VISIBLE
        tvTopics.text = repo.topics.joinToString(" • ")
        tvTopics.visibility = if (repo.topics.isEmpty()) View.GONE else View.VISIBLE
        tvTag.text    = repo.lastTag?.let { "Latest: $it" } ?: ""
        tvTag.visibility = if (repo.lastTag.isNullOrBlank()) View.GONE else View.VISIBLE

        if (!repo.avatarUrl.isNullOrBlank()) {
            Glide.with(this).load(repo.avatarUrl)
                .placeholder(android.R.drawable.sym_def_app_icon)
                .error(android.R.drawable.sym_def_app_icon).into(ivIcon)
        }

        spMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            AutoMode.selectable.map { it.label })
        // Pre-select: app_action if set; otherwise by current group
        // android-auto/verified = SIGN_ONLY(0), android = GAME(1)
        val defaultMode = if (repo.appAction != null) repo.defaultAutoMode()
                          else if (selectedGroup == GROUP_ANDROID) AutoMode.GAME
                          else AutoMode.SIGN_ONLY
        spMode.setSelection((AutoMode.selectable.indexOf(defaultMode)).coerceAtLeast(0))

        // Default state comes from RENAME_PACKAGE_CHECKED (same for Verified, AA and Android groups)
        cbRename.isChecked = RENAME_PACKAGE_CHECKED
        // FILE apps: hide rename checkbox (rename doesn't apply)
        cbRename.visibility = if (repo.isFileSource) View.GONE else View.VISIBLE

        btnRepo.setOnClickListener {
            if (!repo.isFileSource) {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/${repo.fullName}")))
            } else {
                btnRepo.isEnabled = false
                btnRepo.text = "🔒 Included app"
            }
        }
        if (repo.isFileSource) {
            btnRepo.text = "📦 Included in AAAI"
        }

        if (!repo.hasApk) {
            // Nothing to install: hide the install options, keep "View on GitHub" and offer "Request APK"
            view.findViewById<View>(R.id.dividerInstallOptions).visibility = View.GONE
            view.findViewById<View>(R.id.tvSigningLabel).visibility = View.GONE
            view.findViewById<View>(R.id.tvRenameHint).visibility = View.GONE
            spMode.visibility = View.GONE
            cbRename.visibility = View.GONE
            AlertDialog.Builder(this)
                .setTitle("No APK available")
                .setView(view)
                .setPositiveButton("Request APK") { _, _ -> requestApk(repo) }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle(if (repo.isInstalled && !repo.hasUpdate) repo.displayName else "Install from GitHub")
            .setView(view)
            .setPositiveButton("Choose version") { _, _ ->
                val mode = AutoMode.fromIndex(spMode.selectedItemPosition)
                val skipRename = !cbRename.isChecked
                runAfterAdGate {
                    if (repo.isFileSource) startFileInstall(repo, mode)
                    else startVersionPicker(repo, mode, skipRename)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // -------------------------------------------------------------------------
    // Version picker (GitHub releases)
    // -------------------------------------------------------------------------

    private fun startVersionPicker(repo: GithubRepo, autoMode: AutoMode, skipRename: Boolean = false) {
        if (githubBusy || versionsDialog?.isShowing == true) return
        githubBusy = true
        showProgressDialog("Fetching versions")

        lifecycleScope.launch {
            val service = GitHubReleaseService(this@GithubSearchActivity)
            val releases = try {
                service.getReleases(repo.fullName)
            } catch (e: Exception) {
                githubBusy = false; installDialog?.dismiss()
                showError("Could not load versions. ${NetworkErrors.describe(e)}")
                return@launch
            }
            githubBusy = false; installDialog?.dismiss()
            service.lastWarning?.let { Toast.makeText(this@GithubSearchActivity, it, Toast.LENGTH_LONG).show() }

            if (releases.isEmpty()) {
                Toast.makeText(this@GithubSearchActivity, "No APK releases found", Toast.LENGTH_LONG).show()
                return@launch
            }
            InstalledVersionTracker.setLatestTag(this@GithubSearchActivity, repo.appId, releases[0].tag)

            val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val installedTag = InstalledVersionTracker.getInstalledTag(this@GithubSearchActivity, repo.appId)
            val labels = releases.mapIndexed { i, r ->
                buildString {
                    append(r.tag)
                    if (r.publishedAt > 0) append("  •  ").append(dateFmt.format(Date(r.publishedAt)))
                    if (i == 0) append("  (latest)")
                    if (r.prerelease) append("  [pre-release]")
                    if (r.tag == installedTag) append("  installed")
                }
            }.toTypedArray()

            versionsDialog = AlertDialog.Builder(this@GithubSearchActivity)
                .setTitle("${repo.displayName} — choose version")
                .setItems(labels) { _, which ->
                    val asset = releases[which].bestAsset()
                    if (asset == null) {
                        Toast.makeText(this@GithubSearchActivity, "No compatible APK", Toast.LENGTH_LONG).show()
                        return@setItems
                    }
                    startGithubInstall(repo, releases[which].tag, asset.downloadUrl, autoMode, skipRename)
                }
                .setNegativeButton("Cancel", null).show()
        }
    }

    // -------------------------------------------------------------------------
    // Install flows
    // -------------------------------------------------------------------------

    private fun startGithubInstall(repo: GithubRepo, tag: String, url: String,
                                   autoMode: AutoMode, skipRename: Boolean) {
        currentInstallRepo = repo; currentInstallTag = tag
        showProgressDialog("Installing ${repo.displayName} $tag")
        val actionCode: String? = when (autoMode) {
            AutoMode.GAME -> "g"; AutoMode.NAVIGATION -> "n"
            AutoMode.WEBVIEW -> "w"; AutoMode.MEDIA -> "m"; else -> null
        }
        lifecycleScope.launch {
            downloadService.installGithubRelease(
                repo.toAppMetadata(actionCode), tag, url, skipRename = skipRename,
                onProgress = { p, m -> runOnUiThread { installDialogMessage?.text = m; installDialogProgress?.progress = p } },
                onReadyToInstall = { f -> runOnUiThread { installDialog?.dismiss(); startActivityForResult(downloadService.buildInstallIntent(f), REQUEST_INSTALL) } },
                onError = { e -> runOnUiThread { installDialog?.dismiss(); showError(e) } }
            )
        }
    }

    private fun startFileInstall(repo: GithubRepo, autoMode: AutoMode) {
        currentInstallRepo = repo; currentInstallTag = repo.lastTag
        showProgressDialog("Installing ${repo.displayName}")
        val actionCode: String? = when (autoMode) {
            AutoMode.GAME -> "g"; AutoMode.NAVIGATION -> "n"
            AutoMode.WEBVIEW -> "w"; AutoMode.MEDIA -> "m"; else -> null
        }
        lifecycleScope.launch {
            downloadService.downloadAndInstall(
                repo.toAppMetadata(actionCode),
                onProgress = { p, m -> runOnUiThread { installDialogMessage?.text = m; installDialogProgress?.progress = p } },
                onReadyToInstall = { f -> runOnUiThread { installDialog?.dismiss(); startActivityForResult(downloadService.buildInstallIntent(f), REQUEST_INSTALL) } },
                onError = { e -> runOnUiThread { installDialog?.dismiss(); showError(e) } }
            )
        }
    }

    private fun startInstallFromUrl(url: String) {
        showProgressDialog("Installing from URL")
        val mode = AutoMode.fromIndex(spAutoMode.selectedItemPosition)
        val skipRename = !cbManualRename.isChecked
        lifecycleScope.launch {
            downloadService.installFromUrl(url,
                onProgress = { p, m -> runOnUiThread { installDialogMessage?.text = m; installDialogProgress?.progress = p } },
                onReadyToInstall = { f -> runOnUiThread { installDialog?.dismiss(); startActivityForResult(downloadService.buildInstallIntent(f), REQUEST_INSTALL) } },
                onError = { e -> runOnUiThread { installDialog?.dismiss(); showError(e) } },
                autoMode = mode,
                skipRename = skipRename
            )
        }
    }

    private fun startInstallFromFile(uri: android.net.Uri) {
        showProgressDialog("Installing from file")
        val mode = AutoMode.fromIndex(spAutoMode.selectedItemPosition)
        val skipRename = !cbManualRename.isChecked
        lifecycleScope.launch {
            downloadService.installFromFile(uri,
                onProgress = { p, m -> runOnUiThread { installDialogMessage?.text = m; installDialogProgress?.progress = p } },
                onReadyToInstall = { f -> runOnUiThread { installDialog?.dismiss(); startActivityForResult(downloadService.buildInstallIntent(f), REQUEST_INSTALL) } },
                onError = { e -> runOnUiThread { installDialog?.dismiss(); showError(e) } },
                autoMode = mode,
                skipRename = skipRename
            )
        }
    }

    private fun showProgressDialog(title: String) {
        installDialogMessage = TextView(this).apply { text = "Starting..."; setPadding(48, 32, 48, 8) }
        installDialogProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false; max = 100; progress = 0; setPadding(48, 8, 48, 32)
        }
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(installDialogMessage); addView(installDialogProgress)
        }
        installDialog = AlertDialog.Builder(this).setTitle(title).setView(layout).setCancelable(false).create()
        installDialog?.show()
    }

    private fun showError(msg: String) {
        AlertDialog.Builder(this).setTitle("Error").setMessage(msg).setPositiveButton("OK", null).show()
    }

    // -------------------------------------------------------------------------
    // Permissions
    // -------------------------------------------------------------------------

    private fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) packageManager.canRequestPackageInstalls() else true

    private fun requestInstallPermission() {
        AlertDialog.Builder(this)
            .setTitle("Install permission required")
            .setMessage("AAAI needs permission to install apps from unknown sources.")
            .setPositiveButton("Open settings") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")))
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    // -------------------------------------------------------------------------
    // onActivityResult
    // -------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SELF_UPDATE) {
            when (resultCode) {
                Activity.RESULT_OK -> {
                    Toast.makeText(this, "AAAI updated!", Toast.LENGTH_LONG).show()
                    pendingUpdate = null
                }
                Activity.RESULT_CANCELED -> {
                    Toast.makeText(this, "Update cancelled", Toast.LENGTH_SHORT).show()
                    // Mandatory update: user must update or exit — re-show the dialog
                    pendingUpdate?.let { if (it.mandatory) showUpdateDialog(it) }
                }
                else -> {
                    val code = data?.getIntExtra("android.intent.extra.INSTALL_RESULT", -1) ?: -1
                    showError("Update failed (code: $code)")
                    pendingUpdate?.let { if (it.mandatory) showUpdateDialog(it) }
                }
            }
            return
        }
        if (requestCode == REQUEST_AA_COPY) {
            if (resultCode == Activity.RESULT_OK) {
                offerRemoveOriginal()
            } else {
                AaMigration.setChoice(this, null)  // not installed: offer again next time
                Toast.makeText(this, "Android Auto version not installed", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode != REQUEST_INSTALL) return
        val repo = currentInstallRepo; val tag = currentInstallTag
        currentInstallRepo = null; currentInstallTag = null
        when (resultCode) {
            Activity.RESULT_OK -> {
                Toast.makeText(this, "${repo?.displayName ?: "App"} installed!", Toast.LENGTH_LONG).show()
                // Only successful installs count toward the next ad
                InstallAdCounter.registerSuccessfulInstall(this)
                if (repo != null && tag != null) {
                    // Mark as installed immediately (RESULT_OK is reliable here)
                    InstalledVersionTracker.forceInstalled(this, repo.appId, tag)
                    lifecycleScope.launch(Dispatchers.IO) {
                        com.aaai.app.utils.ApkCache.cleanupAfterInstall(cacheDir, repo.appId, tag)
                    }
                }
                refreshInstallStates()
            }
            Activity.RESULT_CANCELED ->
                Toast.makeText(this, "Installation cancelled", Toast.LENGTH_SHORT).show()
            else -> {
                val code = data?.getIntExtra("android.intent.extra.INSTALL_RESULT", -1) ?: -1
                showError("Installation failed (code: $code)")
            }
        }
    }
}
