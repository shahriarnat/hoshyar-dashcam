package com.phanoos.hoshyardashcam

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.phanoos.hoshyardashcam.ui.AppRoot
import com.phanoos.hoshyardashcam.ui.HoshyarTheme
import com.phanoos.hoshyardashcam.ui.LockScreen
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private val vm: AppViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    private val localNetworkLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { vm.onLocalNetworkAnswer(it) }
    private val notificationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val ownerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == RESULT_OK) vm.unlock() }
    private var heatListener: Any? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        requestNeededPermissions()
        if (savedInstanceState == null) handleIntent(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.connectToKnownWifi() }
                launch { vm.localNetworkRequests.collect { localNetworkLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) } }
                if (Build.VERSION.SDK_INT >= 33) launch {
                    (application as HoshyarApp).downloadNotifier.permissionRequests.collect { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                }
            }
        }
        setContent {
            HoshyarTheme {
                val locked by vm.locked.collectAsStateWithLifecycle()
                if (locked) LockScreen(::askWhoItIs) else AppRoot(vm)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        vm.onShown()
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!vm.prefs.appLock)
        if (Build.VERSION.SDK_INT >= 29) {
            val l = PowerManager.OnThermalStatusChangedListener { vm.onHeat(it) }
            getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, l)
            heatListener = l
        }
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= 29) (heatListener as? PowerManager.OnThermalStatusChangedListener)?.let { getSystemService(PowerManager::class.java).removeThermalStatusListener(it) }
        if (!isChangingConfigurations) vm.onHidden()
        super.onStop()
    }

    /** Fingerprint, face or PIN: whatever the phone itself is locked with. */
    @Suppress("DEPRECATION") // The replacement needs another library and does the same.
    private fun askWhoItIs() {
        val ask = getSystemService(KeyguardManager::class.java).createConfirmDeviceCredentialIntent(getString(R.string.app_name), null)
        // No lock on the phone any more: it could only be taken off by its owner.
        if (ask == null) vm.unlock() else ownerLauncher.launch(ask)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** A tapped download notification, or a dashcam video opened from a file manager (into our player, with GPS map). */
    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_DOWNLOADS -> return vm.openOnce(Overlay.Downloads)
            ACTION_MAPS -> return vm.openOnce(Overlay.OfflineMaps)
            Intent.ACTION_VIEW -> {}
            else -> return
        }
        val uri = intent.data ?: return
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "video"
        vm.open(Overlay.Player(uri.toString(), name, null))
    }

    private fun requestNeededPermissions() {
        // Location (or Nearby Wi-Fi on 13+) is needed to read the Wi-Fi name and to join networks.
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.NEARBY_WIFI_DEVICES
        // Android 17+ drops all traffic to the camera without this one.
        if (Build.VERSION.SDK_INT >= 37) perms += Manifest.permission.ACCESS_LOCAL_NETWORK
        if (Build.VERSION.SDK_INT <= 28) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        permissionLauncher.launch(perms.toTypedArray())
    }

    companion object {
        const val ACTION_DOWNLOADS = "com.phanoos.hoshyardashcam.DOWNLOADS"
        const val ACTION_MAPS = "com.phanoos.hoshyardashcam.MAPS"
    }
}
