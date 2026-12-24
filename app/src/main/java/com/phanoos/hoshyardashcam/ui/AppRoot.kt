package com.phanoos.hoshyardashcam.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.Tab
import com.phanoos.hoshyardashcam.data.DlStatus

@Composable
fun AppRoot(vm: AppViewModel) {
    val tab by vm.tab.collectAsStateWithLifecycle()
    val overlays by vm.overlays.collectAsStateWithLifecycle()
    val dl by vm.downloads.items.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var fullscreen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.messages.collect { snackbar.showSnackbar(it) }
    }

    BackHandler(enabled = overlays.isNotEmpty() || tab != Tab.LIVE || fullscreen) {
        if (fullscreen && overlays.isEmpty()) fullscreen = false else vm.back()
    }

    KeepScreenOn(vm.prefs.keepScreenOn && (tab == Tab.LIVE || (overlays.lastOrNull() is Overlay.Player || overlays.lastOrNull() is Overlay.Timeline || overlays.lastOrNull() is Overlay.Trim)))

    val activeDownloads = dl.values.count { it.status == DlStatus.RUNNING || it.status == DlStatus.QUEUED }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                if (!fullscreen) NavigationBar {
                    NavigationBarItem(
                        selected = tab == Tab.LIVE, onClick = { vm.selectTab(Tab.LIVE) },
                        icon = { Icon(Icons.Filled.Videocam, null) }, label = { Text(stringResource(R.string.tab_live)) },
                    )
                    NavigationBarItem(
                        selected = tab == Tab.FILES, onClick = { vm.selectTab(Tab.FILES) },
                        icon = {
                            BadgedBox(badge = { if (activeDownloads > 0) Badge { Text("$activeDownloads") } }) {
                                Icon(Icons.Filled.SdStorage, null)
                            }
                        },
                        label = { Text(stringResource(R.string.tab_files)) },
                    )
                    NavigationBarItem(
                        selected = tab == Tab.GALLERY, onClick = { vm.selectTab(Tab.GALLERY) },
                        icon = { Icon(Icons.Filled.PhotoLibrary, null) }, label = { Text(stringResource(R.string.tab_gallery)) },
                    )
                    NavigationBarItem(
                        selected = tab == Tab.SETTINGS, onClick = { vm.selectTab(Tab.SETTINGS) },
                        icon = { Icon(Icons.Filled.Settings, null) }, label = { Text(stringResource(R.string.tab_settings)) },
                    )
                }
            },
        ) { pad ->
            Box(Modifier.padding(if (fullscreen) androidx.compose.foundation.layout.PaddingValues() else pad)) {
                when (tab) {
                    Tab.LIVE -> LiveScreen(vm, fullscreen) { fullscreen = it }
                    Tab.FILES -> FilesScreen(vm)
                    Tab.GALLERY -> GalleryScreen(vm)
                    Tab.SETTINGS -> SettingsScreen(vm)
                }
            }
        }

        overlays.lastOrNull()?.let { o ->
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                when (o) {
                    is Overlay.Player -> PlayerScreen(vm, o)
                    is Overlay.Photo -> PhotoScreen(vm, o)
                    Overlay.CamSettings -> CamSettingsScreen(vm)
                    Overlay.Debug -> DebugScreen(vm)
                    Overlay.Downloads -> DownloadsScreen(vm)
                    Overlay.About -> AboutScreen(vm)
                    Overlay.OfflineMaps -> OfflineMapsScreen(vm)
                    is Overlay.Timeline -> TimelineScreen(vm, o)
                    Overlay.Profiles -> ProfilesScreen(vm)
                    is Overlay.ProfileEdit -> ProfileEditScreen(vm, o)
                    is Overlay.Trim -> TrimScreen(vm, o)
                    Overlay.Trips -> TripsScreen(vm)
                }
            }
        }

        // Above the overlays, so messages from the player, timeline etc. are visible too.
        SnackbarHost(
            snackbar,
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .padding(bottom = if (overlays.isEmpty() && !fullscreen) 80.dp else 0.dp),
        )
    }
}

@Composable
fun KeepScreenOn(on: Boolean) {
    val activity = LocalContext.current as? Activity ?: return
    DisposableEffect(on) {
        if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}
