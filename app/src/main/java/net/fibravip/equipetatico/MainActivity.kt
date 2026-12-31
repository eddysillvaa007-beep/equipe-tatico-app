package net.fibravip.equipetatico

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import net.fibravip.equipetatico.databinding.ActivityMainBinding
import net.fibravip.equipetatico.databinding.DialogUpdateProgressBinding
import net.fibravip.equipetatico.databinding.ItemActionCardBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var customTabsClient: CustomTabsClient? = null
    private var customTabsSession: CustomTabsSession? = null
    private var customTabsServiceBound = false

    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val isSyncing = AtomicBoolean(false)
    private val isDownloadingUpdate = AtomicBoolean(false)

    private var availableUpdate: AppUpdateInfo? = null
    private var promptedVersionCode: Long = -1L
    private var pendingInstallApk: File? = null
    private var progressDialog: AlertDialog? = null

    private val customTabsConnection = object : CustomTabsServiceConnection() {
        override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
            customTabsClient = client
            client.warmup(0L)
            customTabsSession = client.newSession(null)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            customTabsClient = null
            customTabsSession = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        applySystemInsets()
        renderVehicleCards()

        binding.swipeRefresh.setColorSchemeResources(
            R.color.fibra_red,
            R.color.fibra_navy,
            R.color.fibra_amber
        )
        binding.swipeRefresh.setOnRefreshListener {
            syncEverything(showSpinner = true, forcePromptUpdate = true)
        }

        binding.btnRefresh.setOnClickListener {
            syncEverything(showSpinner = true, forcePromptUpdate = true)
        }

        binding.updateBannerCard.setOnClickListener {
            availableUpdate?.let { showUpdateDialog(it) }
        }

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "1.3.0"
        binding.footerVersion.text = "${getString(R.string.footer_text)} · v$versionName"

        bindCustomTabsService()
    }

    override fun onResume() {
        super.onResume()

        // If the user just returned from granting "Install unknown apps", resume installation immediately
        val pendingApk = pendingInstallApk
        if (pendingApk != null && pendingApk.exists() && AppUpdater.canInstallPackages(this)) {
            pendingInstallApk = null
            launchApkInstaller(pendingApk)
            return
        }

        // Automatically sync portal links and check for new APK releases whenever the app opens/resumes
        syncEverything(showSpinner = false, forcePromptUpdate = false)
    }

    override fun onDestroy() {
        progressDialog?.dismiss()
        if (customTabsServiceBound) {
            runCatching { unbindService(customTabsConnection) }
            customTabsServiceBound = false
        }
        syncExecutor.shutdownNow()
        downloadExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun applySystemInsets() {
        val initialHeaderTop = binding.headerContainer.paddingTop
        val initialContentBottom = binding.contentContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val topInset = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            ).top
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            binding.headerContainer.updatePadding(top = initialHeaderTop + topInset)
            binding.contentContainer.updatePadding(bottom = initialContentBottom + bottomInset)
            insets
        }
    }

    private fun renderVehicleCards() {
        val items = PortalCatalog.getVehicleItems(this)
        populateSection(binding.vehiclesCardsContainer, items)
    }

    private fun syncEverything(showSpinner: Boolean, forcePromptUpdate: Boolean) {
        if (!isSyncing.compareAndSet(false, true)) {
            if (!showSpinner) binding.swipeRefresh.isRefreshing = false
            return
        }

        if (showSpinner) {
            binding.swipeRefresh.isRefreshing = true
        }
        binding.syncStatusText.setText(R.string.sync_updating)

        if (!isOnline()) {
            isSyncing.set(false)
            binding.swipeRefresh.isRefreshing = false
            binding.syncStatusText.setText(R.string.sync_offline_cache)
            return
        }

        syncExecutor.execute {
            val linksOk = PortalCatalog.syncFromWebsite(applicationContext)
            val updateInfo = AppUpdater.checkForUpdate(applicationContext)
            val timeStr = SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date())

            runOnUiThread {
                isSyncing.set(false)
                if (isFinishing || isDestroyed) return@runOnUiThread

                binding.swipeRefresh.isRefreshing = false
                renderVehicleCards()
                binding.syncStatusText.text = if (linksOk || updateInfo != null) {
                    getString(R.string.sync_updated_at, timeStr)
                } else {
                    getString(R.string.sync_offline_cache)
                }

                if (updateInfo != null) {
                    availableUpdate = updateInfo
                    binding.updateBannerTitle.text =
                        getString(R.string.update_banner_title, updateInfo.versionName)
                    binding.updateBannerCard.visibility = View.VISIBLE

                    if (forcePromptUpdate || promptedVersionCode != updateInfo.versionCode) {
                        promptedVersionCode = updateInfo.versionCode
                        showUpdateDialog(updateInfo)
                    }
                } else {
                    availableUpdate = null
                    binding.updateBannerCard.visibility = View.GONE
                }
            }
        }
    }

    private fun showUpdateDialog(info: AppUpdateInfo) {
        if (isFinishing || isDestroyed || isDownloadingUpdate.get()) return
        val message = info.notes.ifBlank { getString(R.string.update_dialog_default_notes) }

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_dialog_title, info.versionName))
            .setMessage(message)
            .setPositiveButton(R.string.update_action_now) { _, _ ->
                startUpdateDownload(info)
            }
            .setNegativeButton(R.string.update_action_later, null)
            .show()
    }

    private fun startUpdateDownload(info: AppUpdateInfo) {
        if (!isDownloadingUpdate.compareAndSet(false, true)) return

        val dialogBinding = DialogUpdateProgressBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_dialog_title, info.versionName))
            .setView(dialogBinding.root)
            .setCancelable(false)
            .create()
        progressDialog = dialog
        dialog.show()

        downloadExecutor.execute {
            val apkFile = AppUpdater.downloadApk(applicationContext, info.apkUrl) { pct ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (pct != null) {
                        dialogBinding.updateProgressBar.isIndeterminate = false
                        dialogBinding.updateProgressBar.progress = pct
                        dialogBinding.updateProgressLabel.text =
                            getString(R.string.update_downloading_pct, pct)
                    } else {
                        dialogBinding.updateProgressBar.isIndeterminate = true
                        dialogBinding.updateProgressLabel.setText(R.string.update_downloading)
                    }
                }
            }

            runOnUiThread {
                isDownloadingUpdate.set(false)
                dialog.dismiss()
                progressDialog = null
                if (isFinishing || isDestroyed) return@runOnUiThread

                if (apkFile == null) {
                    Snackbar.make(
                        binding.rootCoordinator,
                        R.string.update_error_download,
                        Snackbar.LENGTH_LONG
                    ).show()
                    return@runOnUiThread
                }

                installDownloadedApk(apkFile)
            }
        }
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!AppUpdater.canInstallPackages(this)) {
            pendingInstallApk = apkFile
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.update_permission_title)
                .setMessage(R.string.update_permission_msg)
                .setPositiveButton(R.string.update_permission_action) { _, _ ->
                    runCatching {
                        startActivity(AppUpdater.createUnknownSourcesIntent(this))
                    }
                }
                .setNegativeButton(R.string.update_action_later, null)
                .show()
            return
        }

        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            startActivity(AppUpdater.createInstallApkIntent(this, apkFile))
        } catch (_: Exception) {
            Snackbar.make(
                binding.rootCoordinator,
                R.string.update_error_download,
                Snackbar.LENGTH_LONG
            ).show()
        }
    }

    private fun populateSection(container: LinearLayout, items: List<PortalItem>) {
        val inflater = LayoutInflater.from(this)
        container.removeAllViews()

        items.forEach { item ->
            val cardBinding = ItemActionCardBinding.inflate(inflater, container, false)
            cardBinding.itemTitle.setText(item.titleRes)
            cardBinding.itemDesc.setText(item.descRes)

            cardBinding.itemIcon.setImageResource(item.iconRes)
            cardBinding.itemIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, item.iconTintRes)
            )
            cardBinding.iconContainer.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, item.iconBgRes)
            )

            if (item.badgeRes != null) {
                cardBinding.itemBadge.visibility = View.VISIBLE
                cardBinding.itemBadge.setText(item.badgeRes)
                cardBinding.itemBadge.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, item.badgeBgRes)
                )
                cardBinding.itemBadge.setTextColor(
                    ContextCompat.getColor(this, item.badgeTextRes)
                )
            } else {
                cardBinding.itemBadge.visibility = View.GONE
            }

            cardBinding.cardRoot.setOnClickListener {
                openUrlWithCheck(item.url)
            }

            container.addView(cardBinding.root)
        }
    }

    private fun bindCustomTabsService() {
        val packageName = CustomTabsClient.getPackageName(this, null) ?: return
        customTabsServiceBound = CustomTabsClient.bindCustomTabsService(
            this,
            packageName,
            customTabsConnection
        )
    }

    private fun openUrlWithCheck(url: String) {
        if (!isOnline()) {
            Snackbar.make(binding.rootCoordinator, R.string.error_no_internet, Snackbar.LENGTH_LONG)
                .setAction(R.string.action_open_anyway) { launchUrl(url) }
                .setActionTextColor(ContextCompat.getColor(this, R.color.fibra_amber))
                .show()
            return
        }
        launchUrl(url)
    }

    private fun launchUrl(url: String) {
        val uri = Uri.parse(url)
        val toolbarColor = ContextCompat.getColor(this, R.color.fibra_navy)
        val secondaryToolbarColor = ContextCompat.getColor(this, R.color.fibra_red)

        val colorParams = CustomTabColorSchemeParams.Builder()
            .setToolbarColor(toolbarColor)
            .setSecondaryToolbarColor(secondaryToolbarColor)
            .setNavigationBarColor(ContextCompat.getColor(this, R.color.white))
            .build()

        val customTabsIntent = CustomTabsIntent.Builder(customTabsSession)
            .setDefaultColorSchemeParams(colorParams)
            .setShowTitle(true)
            .setUrlBarHidingEnabled(true)
            .setShareState(CustomTabsIntent.SHARE_STATE_ON)
            .build()

        try {
            customTabsIntent.launchUrl(this, uri)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: ActivityNotFoundException) {
                Snackbar.make(binding.rootCoordinator, R.string.error_open_link, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
