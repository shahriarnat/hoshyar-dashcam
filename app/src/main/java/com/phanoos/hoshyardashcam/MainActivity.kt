package com.phanoos.hoshyardashcam

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import com.phanoos.hoshyardashcam.ui.AppRoot
import com.phanoos.hoshyardashcam.ui.HoshyarTheme

class MainActivity : AppCompatActivity() {
    private val vm: AppViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        requestNeededPermissions()
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            HoshyarTheme {
                AppRoot(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Lets the user open a dashcam video from a file manager straight into our player (with GPS map). */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "video"
        vm.open(Overlay.Player(uri.toString(), name, null))
    }

    private fun requestNeededPermissions() {
        // Location (or Nearby Wi-Fi on 13+) is needed to read the Wi-Fi name and to join networks.
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.NEARBY_WIFI_DEVICES
        if (Build.VERSION.SDK_INT <= 28) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        permissionLauncher.launch(perms.toTypedArray())
    }
}
