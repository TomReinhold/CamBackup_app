package de.trei.cambackup.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import de.trei.cambackup.R
import de.trei.cambackup.cloud.CloudAccount
import de.trei.cambackup.cloud.CloudItem
import de.trei.cambackup.cloud.CloudOAuthManager
import de.trei.cambackup.cloud.CloudProviderType
import de.trei.cambackup.ui.components.Banner
import de.trei.cambackup.ui.components.BannerTone
import de.trei.cambackup.ui.components.StickerButton
import de.trei.cambackup.ui.theme.LocalSiteColors
import de.trei.cambackup.util.formatBytes

/**
 * Kompakte Speicherauswahl (erst sichtbar, wenn Cloud-Speicher in den Einstellungen aktiviert ist):
 * 1. [StorageSourceDialog]: Lokale Ordner (USB/SD/SAF) + Aufklappmenü für Cloud-Ordner
 * 2. [CloudConnectDialog]: OAuth-2.0-PKCE-Login bzw. WebDAV-Login mit Schnellvorlagen
 * 3. [CloudFolderBrowserDialog]: Nativer Ordner-Browser direkt in der Cloud
 */
@Composable
fun CloudFlowHost(
    flow: CloudFlowState,
    accounts: List<CloudAccount>,
    vm: DriveViewModel,
    onLaunchSaf: () -> Unit,
) {
    when (flow) {
        CloudFlowState.SourcePicker -> StorageSourceDialog(
            accounts = accounts,
            onDismiss = vm::closeCloudFlow,
            onPickLocal = {
                vm.closeCloudFlow()
                onLaunchSaf()
            },
            onConnectProvider = vm::openConnectProvider,
            onOpenAccount = vm::openCloudBrowser,
            onRemoveAccount = vm::removeCloudAccount,
        )
        is CloudFlowState.Connect -> CloudConnectDialog(
            state = flow,
            vm = vm,
            onBack = vm::openStoragePicker,
            onDismiss = vm::closeCloudFlow,
        )
        is CloudFlowState.Browser -> CloudFolderBrowserDialog(
            state = flow,
            onBackToSources = vm::openStoragePicker,
            onDismiss = vm::closeCloudFlow,
            onEnterFolder = vm::enterCloudFolder,
            onNavigateUp = vm::navigateCloudUp,
            onCreateFolder = vm::createCloudSubfolder,
            onSelectCurrent = vm::selectCurrentCloudFolder,
        )
    }
}

@Composable
private fun StorageSourceDialog(
    accounts: List<CloudAccount>,
    onDismiss: () -> Unit,
    onPickLocal: () -> Unit,
    onConnectProvider: (CloudProviderType) -> Unit,
    onOpenAccount: (CloudAccount) -> Unit,
    onRemoveAccount: (String) -> Unit,
) {
    var cloudExpanded by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (cloudExpanded) 180f else 0f,
        animationSpec = tween(260, easing = FastOutSlowInEasing),
        label = "cloudChevron",
    )
    val site = LocalSiteColors.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.background,
            border = BorderStroke(1.5.dp, site.stickerEdge.copy(alpha = 0.35f)),
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().heightIn(max = 620.dp),
        ) {
            Column(Modifier.fillMaxWidth()) {
                // Header
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, top = 16.dp, end = 8.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.cloud_picker_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            stringResource(R.string.cloud_picker_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, stringResource(R.string.action_close))
                    }
                }
                HorizontalDivider()

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // 1. Lokale Ordner (USB / SD / System-Ordner per Android SAF)
                    ProviderRow(
                        badge = "USB",
                        badgeColor = MaterialTheme.colorScheme.primary,
                        title = stringResource(R.string.cloud_source_saf_title),
                        subtitle = stringResource(R.string.cloud_source_saf_desc),
                        tag = "SAF",
                        onClick = onPickLocal,
                    )

                    // 2. Aufklappmenü für Cloud-Ordner
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.5.dp,
                            if (cloudExpanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                            else site.stickerEdge.copy(alpha = 0.25f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { cloudExpanded = !cloudExpanded }
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_cloud_upload),
                                        null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        stringResource(R.string.cloud_dropdown_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        if (accounts.isNotEmpty()) {
                                            stringResource(R.string.cloud_dropdown_connected_count, accounts.size)
                                        } else {
                                            stringResource(R.string.cloud_dropdown_subtitle)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Icon(
                                    Icons.Default.KeyboardArrowDown,
                                    contentDescription = stringResource(if (cloudExpanded) R.string.info_collapse else R.string.info_expand),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.rotate(chevronRotation),
                                )
                            }

                            AnimatedVisibility(
                                visible = cloudExpanded,
                                enter = expandVertically(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)) + fadeIn(tween(200)),
                                exit = shrinkVertically(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)) + fadeOut(tween(150)),
                            ) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    HorizontalDivider(Modifier.padding(bottom = 4.dp))

                                    if (accounts.isNotEmpty()) {
                                        SectionTag(stringResource(R.string.cloud_section_connected))
                                        accounts.forEach { acc ->
                                            ConnectedAccountRow(
                                                account = acc,
                                                onOpen = { onOpenAccount(acc) },
                                                onRemove = { onRemoveAccount(acc.id) },
                                            )
                                        }
                                        Spacer(Modifier.height(2.dp))
                                        SectionTag(stringResource(R.string.cloud_section_providers))
                                    }

                                    ProviderRow(
                                        badge = "GD",
                                        badgeColor = Color(0xFF1A73E8),
                                        title = "Google Drive",
                                        subtitle = stringResource(R.string.cloud_provider_gdrive_desc),
                                        tag = "OAuth",
                                        onClick = { onConnectProvider(CloudProviderType.GOOGLE_DRIVE) },
                                    )
                                    ProviderRow(
                                        badge = "OD",
                                        badgeColor = Color(0xFF0078D4),
                                        title = "Microsoft OneDrive",
                                        subtitle = stringResource(R.string.cloud_provider_onedrive_desc),
                                        tag = "OAuth",
                                        onClick = { onConnectProvider(CloudProviderType.ONEDRIVE) },
                                    )
                                    ProviderRow(
                                        badge = "DB",
                                        badgeColor = Color(0xFF0061FF),
                                        title = "Dropbox",
                                        subtitle = stringResource(R.string.cloud_provider_dropbox_desc),
                                        tag = "OAuth",
                                        onClick = { onConnectProvider(CloudProviderType.DROPBOX) },
                                    )
                                    ProviderRow(
                                        badge = "DAV",
                                        badgeColor = Color(0xFF0082C9),
                                        title = stringResource(R.string.cloud_provider_webdav_title),
                                        subtitle = stringResource(R.string.cloud_provider_webdav_desc),
                                        tag = stringResource(R.string.cloud_tag_ready),
                                        onClick = { onConnectProvider(CloudProviderType.WEBDAV) },
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
                }
            }
        }
    }
}

@Composable
private fun SectionTag(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(
            fontFamily = FontFamily.Monospace,
            letterSpacing = 1.2.sp,
            fontWeight = FontWeight.Bold,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
    )
}

@Composable
private fun ProviderRow(
    badge: String,
    badgeColor: Color,
    title: String,
    subtitle: String,
    tag: String,
    onClick: () -> Unit,
) {
    val site = LocalSiteColors.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.5.dp, site.stickerEdge.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(badgeColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    badge,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.ExtraBold,
                    ),
                    color = badgeColor,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Text(
                            tag,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ConnectedAccountRow(
    account: CloudAccount,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    var confirmRemove by remember { mutableStateOf(false) }
    val site = LocalSiteColors.current
    val badgeColor = providerAccent(account.provider)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.5.dp, site.ledOnline.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onOpen),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(badgeColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_cloud_upload), null, tint = badgeColor, modifier = Modifier.size(22.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(account.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    account.accountLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = { confirmRemove = true }) {
                Icon(Icons.Default.Delete, stringResource(R.string.cloud_remove_account), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.primary)
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.cloud_remove_title)) },
            text = { Text(stringResource(R.string.cloud_remove_text, account.displayName, account.accountLabel)) },
            confirmButton = {
                TextButton(onClick = { confirmRemove = false; onRemove() }) {
                    Text(stringResource(R.string.cloud_remove_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

private data class WebDavPreset(val label: String, val urlTemplate: String, val displayName: String)

private val WEBDAV_PRESETS = listOf(
    WebDavPreset("Nextcloud", "https://DEINE-CLOUD.de/remote.php/dav/files/BENUTZER/", "Nextcloud"),
    WebDavPreset("ownCloud", "https://DEINE-CLOUD.de/remote.php/dav/files/BENUTZER/", "ownCloud"),
    WebDavPreset("MagentaCLOUD", "https://magentacloud.de/remote.php/dav/files/BENUTZER/", "MagentaCLOUD"),
    WebDavPreset("HiDrive", "https://webdav.hidrive.strato.com/users/BENUTZER/", "Strato HiDrive"),
    WebDavPreset("GMX", "https://webdav.mc.gmx.net/", "GMX MediaCenter"),
    WebDavPreset("WEB.DE", "https://webdav.smartdrive.web.de/", "WEB.DE Online-Speicher"),
)

@Composable
private fun CloudConnectDialog(
    state: CloudFlowState.Connect,
    vm: DriveViewModel,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack, enabled = !state.busy) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.action_back))
                    }
                    Text(
                        providerTitle(state.provider),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, stringResource(R.string.action_close))
                    }
                }
                HorizontalDivider()

                if (state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    state.error?.let { Banner(it, BannerTone.ERROR) }

                    if (state.provider == CloudProviderType.WEBDAV) {
                        WebDavLoginContent(state.busy, vm::connectWebDav)
                    } else {
                        OAuthLoginContent(state.provider, state.busy, vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun WebDavLoginContent(
    busy: Boolean,
    onConnect: (displayName: String, url: String, user: String, password: String) -> Unit,
) {
    var displayName by rememberSaveable { mutableStateOf("Nextcloud") }
    var url by rememberSaveable { mutableStateOf("https://") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }

    Text(
        stringResource(R.string.cloud_webdav_intro),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WEBDAV_PRESETS.forEach { preset ->
            FilterChip(
                selected = displayName == preset.displayName,
                onClick = {
                    displayName = preset.displayName
                    url = preset.urlTemplate
                },
                label = { Text(preset.label) },
            )
        }
    }

    OutlinedTextField(
        value = displayName,
        onValueChange = { displayName = it },
        label = { Text(stringResource(R.string.cloud_webdav_name)) },
        singleLine = true,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = url,
        onValueChange = { url = it },
        label = { Text(stringResource(R.string.cloud_webdav_url)) },
        placeholder = { Text("https://cloud.example.com/remote.php/dav/files/name/") },
        singleLine = true,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = username,
        onValueChange = { username = it },
        label = { Text(stringResource(R.string.cloud_webdav_user)) },
        singleLine = true,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text(stringResource(R.string.cloud_webdav_password)) },
        singleLine = true,
        enabled = !busy,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            TextButton(onClick = { showPassword = !showPassword }) {
                Text(stringResource(if (showPassword) R.string.cloud_hide_pw else R.string.cloud_show_pw))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )

    Spacer(Modifier.height(4.dp))
    StickerButton(
        text = stringResource(if (busy) R.string.cloud_connecting else R.string.cloud_webdav_connect),
        enabled = !busy && url.trim().startsWith("https://", ignoreCase = true) && url.trim().length > 10,
        onClick = { onConnect(displayName, url, username, password) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun OAuthLoginContent(
    provider: CloudProviderType,
    busy: Boolean,
    vm: DriveViewModel,
) {
    val initialClientId = remember(provider) { vm.effectiveOAuthClientId(provider) }
    val initialSecret = remember(provider) { if (provider == CloudProviderType.GOOGLE_DRIVE) vm.effectiveGDriveSecret() else "" }
    var clientId by rememberSaveable(provider) { mutableStateOf(initialClientId) }
    var clientSecret by rememberSaveable(provider) { mutableStateOf(initialSecret) }
    var showConfig by rememberSaveable(provider) { mutableStateOf(initialClientId.isBlank()) }
    var copiedHint by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    val redirectUri = remember(provider, clientId) { CloudOAuthManager.redirectUriHint(provider, clientId) }

    Text(
        stringResource(R.string.cloud_oauth_intro, providerTitle(provider)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    if (clientId.isNotBlank() && !showConfig) {
        StickerButton(
            text = stringResource(if (busy) R.string.cloud_waiting_browser else R.string.cloud_oauth_signin, providerTitle(provider)),
            enabled = !busy,
            onClick = { vm.signInOAuth(provider, clientId, clientSecret) },
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(onClick = { showConfig = true }, enabled = !busy) {
            Text(stringResource(R.string.cloud_oauth_edit_client_id))
        }
    } else {
        Banner(
            text = oauthGuideText(provider),
            tone = BannerTone.INFO,
            title = stringResource(R.string.cloud_oauth_setup_title),
        )

        // Kopierbare Redirect-URI
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.cloud_oauth_redirect_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        redirectUri,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(redirectUri))
                        copiedHint = true
                    },
                ) {
                    Text(stringResource(if (copiedHint) R.string.cloud_copied else R.string.cloud_copy))
                }
            }
        }

        OutlinedTextField(
            value = clientId,
            onValueChange = { clientId = it },
            label = { Text(stringResource(R.string.cloud_oauth_client_id)) },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )

        if (provider == CloudProviderType.GOOGLE_DRIVE) {
            OutlinedTextField(
                value = clientSecret,
                onValueChange = { clientSecret = it },
                label = { Text(stringResource(R.string.cloud_oauth_client_secret)) },
                supportingText = { Text(stringResource(R.string.cloud_oauth_client_secret_hint)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        StickerButton(
            text = stringResource(if (busy) R.string.cloud_waiting_browser else R.string.cloud_oauth_signin, providerTitle(provider)),
            enabled = !busy && clientId.trim().isNotEmpty(),
            onClick = { vm.signInOAuth(provider, clientId, clientSecret) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun CloudFolderBrowserDialog(
    state: CloudFlowState.Browser,
    onBackToSources: () -> Unit,
    onDismiss: () -> Unit,
    onEnterFolder: (CloudItem) -> Unit,
    onNavigateUp: () -> Unit,
    onCreateFolder: (String) -> Unit,
    onSelectCurrent: () -> Unit,
) {
    var creatingFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    val pathText = "/" + state.current.displayPath
    val folders = remember(state.items) { state.items.filter { it.isDirectory } }
    val files = remember(state.items) { state.items.filter { !it.isDirectory } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                // Header
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = if (state.stack.size > 1) onNavigateUp else onBackToSources) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.action_back))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            state.account.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            pathText,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { newFolderName = ""; creatingFolder = true }, enabled = !state.loading) {
                        Icon(Icons.Default.Add, stringResource(R.string.cloud_new_folder))
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, stringResource(R.string.action_close))
                    }
                }
                HorizontalDivider()

                if (state.loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                state.error?.let {
                    Box(Modifier.padding(16.dp)) { Banner(it, BannerTone.ERROR) }
                }

                if (state.loading && state.items.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item { Spacer(Modifier.height(4.dp)) }

                        if (state.stack.size > 1) {
                            item {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onNavigateUp),
                                ) {
                                    Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(10.dp))
                                        Text(stringResource(R.string.cloud_folder_up), style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }

                        if (folders.isEmpty() && !state.loading && state.error == null) {
                            item {
                                Text(
                                    stringResource(R.string.cloud_folder_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 20.dp),
                                )
                            }
                        }

                        items(folders, key = { it.id }) { folder ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { onEnterFolder(folder) },
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_folder),
                                        null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        folder.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }

                        if (files.isNotEmpty()) {
                            item {
                                Text(
                                    stringResource(R.string.cloud_files_in_folder, files.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                            items(files.take(20), key = { it.id }) { file ->
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        file.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        formatBytes(file.sizeBytes),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        item { Spacer(Modifier.height(12.dp)) }
                    }
                }

                // Bottom-Bar: „Diesen Ordner verwenden“
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StickerButton(
                        text = stringResource(R.string.cloud_use_this_folder),
                        enabled = !state.loading,
                        onClick = onSelectCurrent,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    if (creatingFolder) {
        AlertDialog(
            onDismissRequest = { creatingFolder = false },
            title = { Text(stringResource(R.string.cloud_new_folder)) },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text(stringResource(R.string.drive_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newFolderName.trim().isNotEmpty(),
                    onClick = {
                        creatingFolder = false
                        onCreateFolder(newFolderName.trim())
                    },
                ) { Text(stringResource(R.string.cloud_create)) }
            },
            dismissButton = {
                TextButton(onClick = { creatingFolder = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

private fun providerTitle(provider: CloudProviderType): String = when (provider) {
    CloudProviderType.GOOGLE_DRIVE -> "Google Drive"
    CloudProviderType.ONEDRIVE -> "Microsoft OneDrive"
    CloudProviderType.DROPBOX -> "Dropbox"
    CloudProviderType.WEBDAV -> "WebDAV / Nextcloud / NAS"
}

private fun providerAccent(provider: CloudProviderType): Color = when (provider) {
    CloudProviderType.GOOGLE_DRIVE -> Color(0xFF1A73E8)
    CloudProviderType.ONEDRIVE -> Color(0xFF0078D4)
    CloudProviderType.DROPBOX -> Color(0xFF0061FF)
    CloudProviderType.WEBDAV -> Color(0xFF0082C9)
}

@Composable
private fun oauthGuideText(provider: CloudProviderType): String = when (provider) {
    CloudProviderType.ONEDRIVE -> stringResource(R.string.cloud_guide_onedrive)
    CloudProviderType.DROPBOX -> stringResource(R.string.cloud_guide_dropbox)
    CloudProviderType.GOOGLE_DRIVE -> stringResource(R.string.cloud_guide_gdrive)
    CloudProviderType.WEBDAV -> ""
}
