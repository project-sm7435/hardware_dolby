/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.lunaris.dolby.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import org.lunaris.dolby.R
import org.lunaris.dolby.SoundEngineMode
import org.lunaris.dolby.domain.models.AudioOutputType
import org.lunaris.dolby.domain.models.DolbyUiState
import org.lunaris.dolby.ui.components.AppProfileSettingsCard
import org.lunaris.dolby.ui.components.CreditsDialog
import kotlinx.coroutines.launch
import org.lunaris.dolby.ui.components.DolbyMainCard
import org.lunaris.dolby.ui.components.HeroBackgroundPickerSheet
import org.lunaris.dolby.ui.components.HeroMediaStore
import org.lunaris.dolby.ui.components.DolbyPageHeading
import org.lunaris.dolby.ui.components.DolbyTopAppBar
import org.lunaris.dolby.ui.components.ExpressiveErrorState
import org.lunaris.dolby.ui.components.ExpressiveLoadingState
import org.lunaris.dolby.ui.components.ModernConfirmDialog
import org.lunaris.dolby.ui.components.ModernIeqSelector
import org.lunaris.dolby.ui.components.ModernProfileSelector
import org.lunaris.dolby.ui.components.NotificationListenerPermissionCard
import org.lunaris.dolby.ui.components.SoundEngineSelectorCard
import org.lunaris.dolby.ui.components.XiaomiSoundSettingsCard
import org.lunaris.dolby.ui.viewmodel.DolbyViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModernDolbySettingsScreen(
    viewModel: DolbyViewModel,
    navController: NavController,
    onNavigateToEqualizer: () -> Unit = {},
    bottomPadding: Dp = 0.dp,
) {
    val uiState by viewModel.uiState.collectAsState()
    val listState = rememberLazyListState()
    val showTitle by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 60 } }
    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }
    var showResetDialog by remember { mutableStateOf(false) }
    var showCreditsDialog by remember { mutableStateOf(false) }

    val isXiaomiMode = (uiState as? DolbyUiState.Success)?.settings?.soundEngineMode == SoundEngineMode.XIAOMI_SOUND

    Scaffold(
        topBar = {
            DolbyTopAppBar(
                title = stringResource(if (isXiaomiMode) R.string.sound_engine_xiaomi else R.string.dolby_title),
                showTitle = showTitle || uiState !is DolbyUiState.Success,
                scrolled = isScrolled,
                actions = {
                    FilledTonalIconButton(
                        onClick = { showCreditsDialog = true },
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = stringResource(R.string.dolby_credits)
                        )
                    }
                    FilledTonalIconButton(
                        onClick = { showResetDialog = true },
                        modifier = Modifier.padding(end = 8.dp),
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RestartAlt,
                            contentDescription = stringResource(R.string.dolby_reset_all)
                        )
                    }
                }
            )
        },
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        contentWindowInsets = WindowInsets.safeDrawing.only(
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        )
    ) { paddingValues ->
        Box(modifier = Modifier.fillMaxSize()) {
            when (val state = uiState) {
                is DolbyUiState.Loading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues),
                        contentAlignment = Alignment.Center
                    ) {
                        ExpressiveLoadingState(message = stringResource(R.string.loading))
                    }
                }
                is DolbyUiState.Success -> {
                    ModernDolbySettingsContent(
                        state = state,
                        listState = listState,
                        viewModel = viewModel,
                        navController = navController,
                        onNavigateToEqualizer = onNavigateToEqualizer,
                        topPadding = paddingValues.calculateTopPadding(),
                        bottomPadding = bottomPadding
                    )
                }
                is DolbyUiState.Error -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues),
                        contentAlignment = Alignment.Center
                    ) {
                        ExpressiveErrorState(
                            message = state.message,
                            onRetry = { viewModel.loadSettings() }
                        )
                    }
                }
            }
        }
    }

    if (showResetDialog) {
        ModernConfirmDialog(
            title = stringResource(R.string.dolby_reset_all),
            message = stringResource(
                if (isXiaomiMode) R.string.xiaomi_sound_reset_all_message
                else R.string.dolby_reset_all_message
            ),
            icon = Icons.Rounded.RestartAlt,
            isDestructive = true,
            onConfirm = {
                viewModel.resetAllProfiles()
                showResetDialog = false
            },
            onDismiss = { showResetDialog = false }
        )
    }

    if (showCreditsDialog) {
        CreditsDialog(
            onDismiss = { showCreditsDialog = false }
        )
    }
}

@Composable
private fun ModernDolbySettingsContent(
    state: DolbyUiState.Success,
    listState: LazyListState,
    viewModel: DolbyViewModel,
    navController: NavController,
    onNavigateToEqualizer: () -> Unit,
    topPadding: Dp,
    bottomPadding: Dp,
    modifier: Modifier = Modifier
) {
    val isDolbyMode = state.settings.soundEngineMode == SoundEngineMode.DOLBY_ATMOS
    val profileEntries = stringArrayResource(R.array.dolby_profile_entries)
    val profileValues = stringArrayResource(R.array.dolby_profile_values)
    val activeProfileIndex = profileValues.indexOfFirst { it.toIntOrNull() == state.settings.currentProfile }
    val activeProfileName = profileEntries.getOrElse(activeProfileIndex.coerceAtLeast(0)) { "" }
    val scenarioEntries = stringArrayResource(R.array.xiaomi_sound_scenario_entries)
    val activeScenarioName = scenarioEntries.getOrElse(state.miSoundSettings.scenario.coerceIn(0, 3)) { "" }
    val activeModeLabel = if (isDolbyMode) activeProfileName else ""
    val statusText = if (state.settings.enabled && activeModeLabel.isNotEmpty()) {
        stringResource(R.string.dolby_on_with_profile, activeModeLabel)
    } else {
        stringResource(if (state.settings.enabled) R.string.dolby_on else R.string.dolby_off)
    }

    val outputDeviceText = when (state.outputDevice.type) {
        AudioOutputType.BLUETOOTH -> state.outputDevice.name.ifBlank {
            stringResource(R.string.dolby_output_bluetooth)
        }
        AudioOutputType.USB -> state.outputDevice.name.ifBlank {
            stringResource(R.string.dolby_output_usb)
        }
        AudioOutputType.WIRED_HEADPHONES -> stringResource(R.string.dolby_output_headphones)
        AudioOutputType.SPEAKER -> stringResource(R.string.dolby_output_speaker)
    }
    val outputDeviceIcon = when (state.outputDevice.type) {
        AudioOutputType.BLUETOOTH -> Icons.Rounded.BluetoothAudio
        AudioOutputType.USB -> Icons.Rounded.Usb
        AudioOutputType.WIRED_HEADPHONES -> Icons.Rounded.Headphones
        AudioOutputType.SPEAKER -> Icons.Rounded.Speaker
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isMiSound = !isDolbyMode
    var customMedia by remember(isMiSound) {
        mutableStateOf(HeroMediaStore.getMedia(context, isMiSound))
    }
    var showBackgroundSheet by remember { mutableStateOf(false) }
    val heroTitle = stringResource(if (isDolbyMode) R.string.dolby_title else R.string.sound_engine_xiaomi)

    val mediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val imported = HeroMediaStore.importMedia(context, uri, isMiSound)
                if (imported != null) {
                    customMedia = imported
                }
            }
        }
    }

    if (showBackgroundSheet) {
        HeroBackgroundPickerSheet(
            title = heroTitle,
            isMiSound = isMiSound,
            customMedia = customMedia,
            onPickMedia = {
                mediaPickerLauncher.launch(arrayOf("image/*", "video/*"))
            },
            onResetDefault = {
                HeroMediaStore.clearMedia(context, isMiSound)
                customMedia = null
            },
            onDismiss = { showBackgroundSheet = false },
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(
            start = 20.dp,
            top = topPadding + 8.dp,
            end = 20.dp,
            bottom = 16.dp + bottomPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item(key = "heading") {
            DolbyPageHeading(
                title = stringResource(if (isDolbyMode) R.string.dolby_title else R.string.sound_engine_xiaomi),
                subtitle = stringResource(R.string.dolby_summary),
            )
        }

        item(key = "hero_card") {
            DolbyMainCard(
                enabled = state.settings.enabled,
                onEnabledChange = { viewModel.setDolbyEnabled(it) },
                titleText = heroTitle,
                statusText = statusText,
                outputDeviceText = outputDeviceText,
                outputDeviceIcon = outputDeviceIcon,
                isMiSound = isMiSound,
                customMedia = customMedia,
                mediaPlaying = state.settings.enabled && !showBackgroundSheet,
                onEditBackgroundClick = { showBackgroundSheet = true },
            )
        }

        item(key = "engine_selector") {
            SoundEngineSelectorCard(
                selectedMode = state.settings.soundEngineMode,
                enabled = true,
                onModeSelected = { viewModel.setSoundEngineMode(it) }
            )
        }

        item(key = "engine_content") {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                AnimatedVisibility(
                    visible = state.settings.enabled && isDolbyMode,
                    enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                        expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec())
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        NotificationListenerPermissionCard()
                        ModernProfileSelector(
                            currentProfile = state.settings.currentProfile,
                            onProfileChange = { viewModel.setProfile(it) }
                        )
                        AnimatedVisibility(
                            visible = state.settings.currentProfile != 0,
                            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                                expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                                shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec())
                        ) {
                            ModernIeqSelector(
                                currentPreset = state.profileSettings.ieqPreset,
                                onPresetChange = { viewModel.setIeqPreset(it) }
                            )
                        }
                        AppProfileSettingsCard(
                            onManageClick = { navController.navigate(Screen.AppProfiles.route) }
                        )
                    }
                }
                AnimatedVisibility(
                    visible = state.settings.enabled && !isDolbyMode,
                    enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                        expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec())
                ) {
                    XiaomiSoundSettingsCard(
                        settings = state.miSoundSettings,
                        isOnSpeaker = state.isOnSpeaker,
                        onScenarioChange = { viewModel.setMiSoundScenario(it) },
                        onSurround3dChange = { viewModel.setMiSound3dSurround(it) },
                        onMovieModeChange = { viewModel.setMiSoundMovieMode(it) },
                        onSurroundLevelChange = { viewModel.setMiSoundSurroundLevel(it) },
                        onVocalLevelChange = { viewModel.setMiSoundVocalLevel(it) },
                        onOpenEqualizerClick = onNavigateToEqualizer
                    )
                }
            }
        }
    }
}
