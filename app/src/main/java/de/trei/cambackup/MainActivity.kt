package de.trei.cambackup

import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.requiredSize
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import de.trei.cambackup.ui.components.HazardStripe
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import de.trei.cambackup.library.LibraryViewModel
import de.trei.cambackup.ui.DriveState
import de.trei.cambackup.ui.DriveViewModel
import de.trei.cambackup.ui.MediaChangeListener
import de.trei.cambackup.ui.OverviewScreen
import de.trei.cambackup.ui.gallery.GalleryScreen
import de.trei.cambackup.ui.settings.InfoScreen
import de.trei.cambackup.ui.settings.SettingsScreen
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import de.trei.cambackup.ui.BackupState
import de.trei.cambackup.ui.BackupViewModel
import de.trei.cambackup.ui.FreeUpState
import de.trei.cambackup.ui.FreeUpViewModel
import de.trei.cambackup.ui.RestoreState
import de.trei.cambackup.ui.RestoreViewModel
import de.trei.cambackup.ui.components.rememberSmoothPulse
import de.trei.cambackup.ui.theme.CamBackupTheme
import de.trei.cambackup.ui.theme.LocalSiteColors

class MainActivity : ComponentActivity() {
    // Vor Android 13 setzt die App die gewählte Sprache selbst (ab 13 übernimmt das System)
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(de.trei.cambackup.util.AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CamBackupTheme { MainScaffold() }
        }
    }
}

/** Kleines Schild oben rechts mit pulsierender Status-LED und USB-/Cloud-Symbol. */
@Composable
private fun DriveChip(connected: Boolean, isCloud: Boolean) {
    val site = LocalSiteColors.current
    val pulse by rememberSmoothPulse(connected, cyclesPerSecond = 0.45f)
    val bg by animateColorAsState(
        targetValue = if (connected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceVariant,
        animationSpec = tween(260, easing = FastOutSlowInEasing),
        label = "chipBg",
    )
    val fg by animateColorAsState(
        targetValue = if (connected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurface,
        animationSpec = tween(260, easing = FastOutSlowInEasing),
        label = "chipFg",
    )
    val border by animateColorAsState(
        targetValue = if (connected) site.stickerEdge.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outlineVariant,
        animationSpec = tween(260),
        label = "chipBorder",
    )
    val ledColor = if (connected) site.ledOnline else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .padding(end = 12.dp)
            .clip(RoundedCornerShape(50))
            .background(bg)
            .border(1.2.dp, border, RoundedCornerShape(50))
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .drawBehind {
                    if (connected && pulse > 0.01f) {
                        drawCircle(ledColor.copy(alpha = 0.18f + 0.28f * pulse), radius = size.minDimension * (0.75f + 0.35f * pulse))
                    }
                    drawCircle(ledColor, radius = size.minDimension / 2f)
                },
        )
        Icon(
            painterResource(if (isCloud) R.drawable.ic_cloud_upload else R.drawable.ic_usb),
            contentDescription = null,
            tint = if (connected) MaterialTheme.colorScheme.primary else fg.copy(alpha = 0.7f),
            modifier = Modifier.size(14.dp),
        )
        Text(
            stringResource(if (connected) R.string.chip_drive_connected else R.string.chip_drive_missing),
            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
            color = fg,
        )
    }
}

private enum class Tab(val label: Int, val icon: Int) {
    OVERVIEW(R.string.tab_overview, R.drawable.ic_dashboard),
    GALLERY(R.string.tab_gallery, R.drawable.ic_photo_library),
    SETTINGS(R.string.tab_settings, R.drawable.ic_settings),
    INFO(R.string.tab_info, R.drawable.ic_info),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScaffold() {
    val library: LibraryViewModel = viewModel()
    val drive: DriveViewModel = viewModel()
    val backupVm: BackupViewModel = viewModel()
    val freeUpVm: FreeUpViewModel = viewModel()
    val restoreVm: RestoreViewModel = viewModel()

    val driveState by drive.state.collectAsStateWithLifecycle()
    val backupState by backupVm.state.collectAsStateWithLifecycle()
    val freeUpState by freeUpVm.state.collectAsStateWithLifecycle()
    val restoreState by restoreVm.state.collectAsStateWithLifecycle()
    val backupPaused by backupVm.backupPaused.collectAsStateWithLifecycle()
    val missingPaused by backupVm.missingPaused.collectAsStateWithLifecycle()
    val freeUpPaused by freeUpVm.paused.collectAsStateWithLifecycle()
    val restorePaused by restoreVm.paused.collectAsStateWithLifecycle()

    val anyJobRunning = (backupState is BackupState.Running && !backupPaused) ||
        (backupState is BackupState.ApplyingMissing && !missingPaused) ||
        (freeUpState is FreeUpState.Working && !freeUpPaused) ||
        (restoreState is RestoreState.Running && !restorePaused)

    var tab by rememberSaveable { mutableStateOf(Tab.OVERVIEW) }

    // Medienordner und Speichermedium bei jeder Rückkehr in die App neu prüfen – und sofort, wenn ein
    // Datenträger ein- oder ausgesteckt wird (der Sicherungsstatus hängt davon ab, auf jedem Tab)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        library.refresh()
        drive.refresh()
    }
    MediaChangeListener(onChange = drive::refresh)

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            // Warnstreifen ganz oben auf jedem Tab; läuft bei aktivem Job sanft an und aus
            Column(Modifier.background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
                HazardStripe(running = anyJobRunning)
                when (tab) {
                    Tab.OVERVIEW -> TopAppBar(
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                AppLogo()
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                            }
                        },
                        actions = {
                            val ready = driveState as? DriveState.Ready
                            DriveChip(connected = ready != null, isCloud = ready?.info?.isCloud == true)
                        },
                        windowInsets = WindowInsets(0),
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    )
                    Tab.GALLERY -> CenterAlignedTopAppBar(
                        title = { Text(stringResource(tab.label)) },
                        windowInsets = WindowInsets(0),
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    )
                    Tab.SETTINGS, Tab.INFO -> Unit
                }
            }
        },
        bottomBar = {
            FloatingDock(current = tab, onSelect = { tab = it })
        },
    ) { padding ->
        AnimatedContent(
            targetState = tab,
            transitionSpec = {
                fadeIn(tween(200, easing = FastOutSlowInEasing))
                    .togetherWith(fadeOut(tween(150, easing = FastOutSlowInEasing)))
            },
            label = "mainTab",
        ) { currentTab ->
            when (currentTab) {
                Tab.OVERVIEW -> OverviewScreen(library, padding)
                Tab.GALLERY -> GalleryScreen(library, padding, folderUri = (driveState as? DriveState.Ready)?.info?.folderUri?.toString())
                Tab.SETTINGS -> Box(Modifier.padding(top = padding.calculateTopPadding())) {
                    SettingsScreen(bottomPadding = padding.calculateBottomPadding())
                }
                Tab.INFO -> Box(Modifier.padding(top = padding.calculateTopPadding())) {
                    InfoScreen(bottomPadding = padding.calculateBottomPadding())
                }
            }
        }
    }
}

/** Schwebende Navigationsleiste im Aufkleber-Stil mit weich animierter aktiver Pille. */
@Composable
private fun FloatingDock(current: Tab, onSelect: (Tab) -> Unit) {
    val site = LocalSiteColors.current
    val shape = RoundedCornerShape(30.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(end = 3.dp, bottom = 3.dp)
                .drawBehind {
                    val o = 3.dp.toPx()
                    drawRoundRect(site.stickerShadow, topLeft = Offset(o, o), size = size, cornerRadius = CornerRadius(30.dp.toPx()))
                }
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .border(2.dp, site.stickerEdge, shape)
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Tab.entries.forEach { t ->
                val selected = current == t
                val pillBg by animateColorAsState(
                    targetValue = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainer,
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                    label = "dockBg${t.name}",
                )
                val contentColor by animateColorAsState(
                    targetValue = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                    label = "dockFg${t.name}",
                )
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(24.dp))
                        .background(pillBg)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab,
                            onClick = { onSelect(t) },
                        )
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(painterResource(t.icon), null, tint = contentColor, modifier = Modifier.size(20.dp))
                    Text(
                        stringResource(t.label),
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Das App-Symbol im Kopf: beide Ebenen des adaptiven Icons übereinander, auf den sichtbaren Bereich (72 von 108 dp) zugeschnitten. */
@Composable
private fun AppLogo(size: Dp = 36.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(size / 4)), contentAlignment = Alignment.Center) {
        val layer = Modifier.requiredSize(size * 108 / 72)
        Image(painterResource(R.drawable.ic_launcher_background), null, layer)
        Image(painterResource(R.drawable.ic_launcher_foreground), null, layer)
    }
}
