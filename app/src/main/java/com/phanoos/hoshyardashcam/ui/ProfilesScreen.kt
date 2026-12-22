package com.phanoos.hoshyardashcam.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.phanoos.hoshyardashcam.AppViewModel
import com.phanoos.hoshyardashcam.Conn
import com.phanoos.hoshyardashcam.Overlay
import com.phanoos.hoshyardashcam.R
import com.phanoos.hoshyardashcam.cam.Detector
import com.phanoos.hoshyardashcam.data.CameraProfile

/** One line describing where a profile connects: Wi-Fi · address · protocol. */
@Composable
fun profileSummary(p: CameraProfile): String {
    val parts = listOfNotNull(
        p.wifiSsid.takeIf { it.isNotBlank() },
        p.host.ifBlank { p.lastHost }.takeIf { it.isNotBlank() },
    )
    val proto = protocolLabel(p.protocol).substringBefore(" (")
    return (parts.map(::ltr) + proto).joinToString(" · ")
}

/** A saved camera: tap to connect; edit and delete on the side. */
@Composable
fun SavedCameraRow(
    p: CameraProfile,
    connecting: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    ListItem(
        leadingContent = {
            if (connecting) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            else Icon(Icons.Filled.Videocam, null, tint = MaterialTheme.colorScheme.primary)
        },
        headlineContent = { Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(profileSummary(p), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            Row {
                IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, stringResource(R.string.edit)) }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
fun DeleteProfileDialog(vm: AppViewModel, p: CameraProfile, onDone: () -> Unit) {
    ConfirmDialog(
        title = stringResource(R.string.delete_camera_q, p.name),
        text = stringResource(R.string.delete_camera_text),
        confirm = stringResource(R.string.delete),
        onConfirm = { vm.deleteProfile(p) },
        onDismiss = onDone,
    )
}

/** Saved cameras on the connect screen. */
@Composable
fun SavedCamerasCard(vm: AppViewModel, conn: Conn) {
    val list by vm.profiles.list.collectAsStateWithLifecycle()
    val active by vm.activeProfile.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<CameraProfile?>(null) }
    if (list.isEmpty()) return
    Text(
        stringResource(R.string.saved_cameras),
        Modifier.fillMaxWidth().padding(bottom = 6.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        list.forEachIndexed { i, p ->
            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            SavedCameraRow(
                p,
                connecting = conn is Conn.Working && active?.id == p.id,
                enabled = conn !is Conn.Working,
                onClick = { vm.connectProfile(p) },
                onEdit = { vm.open(Overlay.ProfileEdit(p.id)) },
                onDelete = { deleting = p },
            )
        }
    }
    deleting?.let { p -> DeleteProfileDialog(vm, p) { deleting = null } }
}

/** Settings → Saved cameras. */
@Composable
fun ProfilesScreen(vm: AppViewModel) {
    val list by vm.profiles.list.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<CameraProfile?>(null) }
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.saved_cameras), { vm.back() }) {
            IconButton(onClick = { vm.open(Overlay.ProfileEdit(null)) }) { Icon(Icons.Filled.Add, stringResource(R.string.add_camera)) }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            if (list.isEmpty()) {
                Text(
                    stringResource(R.string.no_saved_cameras),
                    Modifier.padding(24.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            list.forEach { p ->
                SavedCameraRow(
                    p, connecting = false, enabled = true,
                    onClick = { vm.open(Overlay.ProfileEdit(p.id)) },
                    onEdit = { vm.open(Overlay.ProfileEdit(p.id)) },
                    onDelete = { deleting = p },
                )
            }
            OutlinedButton(onClick = { vm.open(Overlay.ProfileEdit(null)) }, modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Icon(Icons.Filled.Add, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.add_camera))
            }
        }
    }
    deleting?.let { p -> DeleteProfileDialog(vm, p) { deleting = null } }
}

/** Add or edit one camera profile. */
@Composable
fun ProfileEditScreen(vm: AppViewModel, o: Overlay.ProfileEdit) {
    val base = remember(o) { o.id?.let { vm.profiles.get(it) } ?: o.draft ?: CameraProfile(name = "") }
    val conn by vm.conn.collectAsStateWithLifecycle()
    var name by rememberSaveable(o) { mutableStateOf(base.name) }
    var ssid by rememberSaveable(o) { mutableStateOf(base.wifiSsid) }
    var wifiPass by rememberSaveable(o) { mutableStateOf(base.wifiPass) }
    var protocol by rememberSaveable(o) { mutableStateOf(base.protocol) }
    var host by rememberSaveable(o) { mutableStateOf(base.host) }
    var live by rememberSaveable(o) { mutableStateOf(base.liveUrl) }
    var tcp by rememberSaveable(o) { mutableStateOf(base.rtspTcp) }
    var user by rememberSaveable(o) { mutableStateOf(base.user) }
    var pass by rememberSaveable(o) { mutableStateOf(base.pass) }
    var showProtocol by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val isNew = o.id == null || vm.profiles.get(o.id) == null

    val save: () -> Unit = {
        vm.saveProfile(
            base.copy(
                name = name.trim(), wifiSsid = ssid.trim(), wifiPass = wifiPass, protocol = protocol,
                host = host.trim(), liveUrl = live.trim(), rtspTcp = tcp, user = user.trim(), pass = pass,
            ),
            // "Save this camera": the running connection now belongs to the new profile.
            adoptForConnection = o.draft != null && conn is Conn.Connected,
        )
        vm.back()
    }
    val canSave = name.isNotBlank()
    val ltrStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr)
    val plain = KeyboardOptions(autoCorrectEnabled = false)

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(if (isNew) R.string.new_camera else R.string.edit_camera), { vm.back() }, base.name.takeIf { !isNew }) {
            IconButton(onClick = save, enabled = canSave) { Icon(Icons.Filled.Check, stringResource(R.string.save)) }
        }
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                name, { name = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
                label = { Text(stringResource(R.string.profile_name)) },
                placeholder = { Text(stringResource(R.string.profile_name_hint)) },
                singleLine = true, isError = !canSave,
            )

            SubTitle(stringResource(R.string.sec_camera_wifi))
            OutlinedTextField(
                ssid, { ssid = it }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.wifi_ssid)) }, singleLine = true, textStyle = ltrStyle, keyboardOptions = plain,
            )
            PasswordField(wifiPass, { wifiPass = it }, stringResource(R.string.wifi_password))

            SubTitle(stringResource(R.string.sec_camera))
            ListItem(
                headlineContent = { Text(stringResource(R.string.protocol)) },
                supportingContent = { Text(protocolLabel(protocol)) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { showProtocol = true },
            )
            OutlinedTextField(
                host, { host = it }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.custom_ip)) }, placeholder = { Text(stringResource(R.string.custom_ip_hint)) },
                singleLine = true, textStyle = ltrStyle, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            OutlinedTextField(
                live, { live = it }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.custom_live)) }, placeholder = { Text("rtsp://192.168.1.254/xxx.mov") },
                singleLine = true, textStyle = ltrStyle, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            SwitchRow(stringResource(R.string.rtsp_tcp), stringResource(R.string.rtsp_tcp_desc), tcp) { tcp = it }

            SubTitle(stringResource(R.string.camera_login))
            Text(stringResource(R.string.camera_login_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                user, { user = it }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.username)) }, singleLine = true, textStyle = ltrStyle, keyboardOptions = plain,
            )
            PasswordField(pass, { pass = it }, stringResource(R.string.password))

            if (base.lastHost.isNotBlank()) {
                Text(
                    stringResource(R.string.last_found, ltr("${protocolLabel(base.lastProtocol.ifBlank { "auto" }).substringBefore(" (")} · ${base.lastHost}")),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(onClick = save, enabled = canSave, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.Filled.Check, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.save))
            }
            if (!isNew) {
                TextButton(onClick = { deleting = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showProtocol) ChoiceDialog(
        stringResource(R.string.protocol),
        Detector.PROTOCOLS.map { it to protocolLabel(it) },
        protocol,
        onDismiss = { showProtocol = false },
    ) { protocol = it }

    if (deleting) {
        ConfirmDialog(
            title = stringResource(R.string.delete_camera_q, base.name),
            text = stringResource(R.string.delete_camera_text),
            confirm = stringResource(R.string.delete),
            onConfirm = { vm.deleteProfile(base); vm.back() },
            onDismiss = { deleting = false },
        )
    }
}

@Composable
private fun SubTitle(text: String) {
    Text(text, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun PasswordField(value: String, onChange: (String) -> Unit, label: String) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(),
        label = { Text(label) }, singleLine = true,
        textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    stringResource(if (visible) R.string.hide_password else R.string.show_password),
                )
            }
        },
    )
}

/** On the live screen after connecting without a profile: offer to save this camera. */
@Composable
fun SaveThisCameraCard(vm: AppViewModel, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.save_this_camera_desc),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            TextButton(onClick = { vm.open(Overlay.ProfileEdit(null, vm.draftFromConnection())) }) {
                Text(stringResource(R.string.save_this_camera))
            }
        }
    }
}
