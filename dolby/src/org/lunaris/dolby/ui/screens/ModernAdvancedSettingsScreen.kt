/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.lunaris.dolby.ui.screens

import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import org.lunaris.dolby.R
import org.lunaris.dolby.domain.models.DolbyUiState
import org.lunaris.dolby.ui.components.*
import org.lunaris.dolby.ui.viewmodel.DolbyViewModel

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModernAdvancedSettingsScreen(
    viewModel: DolbyViewModel,
    navController: NavController,
    bottomPadding: Dp = 0.dp,
) {
    val uiState by viewModel.uiState.collectAsState()

    val listState = rememberLazyListState()
    val showTitle by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 } }
    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }

    Scaffold(
        topBar = {
            DolbyTopAppBar(
                title = stringResource(R.string.dolby_category_adv_settings),
                showTitle = showTitle || uiState !is DolbyUiState.Success,
                scrolled = isScrolled,
            )
        },
        containerColor = MaterialTheme.colorScheme.surface,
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
                ModernAdvancedSettingsContent(
                    state = state,
                    listState = listState,
                    viewModel = viewModel,
                    navController = navController,
                    bottomPadding = bottomPadding,
                    modifier = Modifier.padding(paddingValues)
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
}

@Composable
private fun ModernAdvancedSettingsContent(
    state: DolbyUiState.Success,
    listState: LazyListState,
    viewModel: DolbyViewModel,
    navController: NavController,
    bottomPadding: Dp,
    modifier: Modifier = Modifier
) {
    val latestProfileSettings by rememberUpdatedState(state.profileSettings)
    val latestSettings by rememberUpdatedState(state.settings)

    var bassExpanded by rememberSaveable { mutableStateOf(false) }
    var dynamicExpanded by rememberSaveable { mutableStateOf(false) }
    var clarityExpanded by rememberSaveable { mutableStateOf(false) }
    var midExpanded by rememberSaveable { mutableStateOf(false) }
    var speakerExpanded by rememberSaveable { mutableStateOf(false) }
    var levelerExpanded by rememberSaveable { mutableStateOf(false) }
    var virtualizerExpanded by rememberSaveable { mutableStateOf(false) }
    var dialogueExpanded by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(
            start = 20.dp, top = 12.dp, end = 20.dp, bottom = 12.dp + bottomPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        item {
            val isDolbyMode = state.settings.soundEngineMode == org.lunaris.dolby.SoundEngineMode.DOLBY_ATMOS
            val profileEntries = androidx.compose.ui.res.stringArrayResource(R.array.dolby_profile_entries)
            val profileValues = androidx.compose.ui.res.stringArrayResource(R.array.dolby_profile_values)
            val activeProfileIndex = profileValues.indexOfFirst { it.toIntOrNull() == state.settings.currentProfile }
            val activeProfileName = profileEntries.getOrElse(activeProfileIndex.coerceAtLeast(0)) { "" }
            val scenarioEntries = androidx.compose.ui.res.stringArrayResource(R.array.xiaomi_sound_scenario_entries)
            val activeScenarioName = scenarioEntries.getOrElse(state.miSoundSettings.scenario.coerceIn(0, 3)) { "" }
            val activeModeLabel = if (isDolbyMode) activeProfileName else activeScenarioName
            val contextBadge = if (state.settings.enabled && activeModeLabel.isNotEmpty()) {
                activeModeLabel
            } else {
                null
            }
            DolbyPageHeading(
                title = stringResource(R.string.dolby_category_adv_settings),
                subtitle = stringResource(R.string.dolby_advanced_summary),
                badgeText = contextBadge,
                badgeIcon = if (contextBadge != null) Icons.Default.Tune else null,
            )
        }
        if (state.settings.enabled && state.settings.soundEngineMode == org.lunaris.dolby.SoundEngineMode.DOLBY_ATMOS) {
        if (state.isOnSpeaker) {
            item {
                ModernSettingsCard(
                    title = stringResource(R.string.dolby_category_settings),
                    icon = Icons.Default.Tune
                ) {
                    val speakerOn = state.profileSettings.speakerCorrection > 0
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ViperExpandableRow(
                            title = stringResource(R.string.dolby_speaker_correction),
                            checked = speakerOn,
                            onCheckedChange = { enabled ->
                                if (enabled) {
                                    val target = if (latestProfileSettings.speakerCorrection > 0) latestProfileSettings.speakerCorrection else 50
                                    viewModel.setSpeakerCorrection(target)
                                } else {
                                    viewModel.setSpeakerCorrection(0)
                                }
                            },
                            expanded = speakerExpanded,
                            onExpandedChange = { speakerExpanded = it },
                            icon = Icons.Default.Speaker
                        )

                        AnimatedVisibility(
                            visible = speakerExpanded,
                            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                                expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                                shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec())
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                ViperInfoRow(text = stringResource(R.string.dolby_speaker_correction_summary))
                                ViperSliderRow(
                                    title = stringResource(R.string.dolby_speaker_correction_strength),
                                    value = if (speakerOn) state.profileSettings.speakerCorrection else 1,
                                    valueText = { if (speakerOn) "$it%" else "Off" },
                                    onValueChange = { viewModel.setSpeakerCorrection(it) },
                                    valueRange = 1f..100f,
                                    enabled = speakerOn,
                                )
                            }
                        }
                    }
                }
            }
        }
        

            item {
                ModernSettingsCard(
                    title = "Volume Leveler",
                    icon = Icons.Default.VolumeDown
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ViperExpandableRow(
                            title = stringResource(R.string.dolby_volume_leveler),
                            checked = state.settings.volumeLevelerEnabled,
                            onCheckedChange = { viewModel.setVolumeLeveler(it) },
                            expanded = levelerExpanded,
                            onExpandedChange = { levelerExpanded = it },
                            icon = Icons.Default.BarChart
                        )

                        AnimatedVisibility(
                    visible = levelerExpanded,
                    enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                        expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec())
                ) {
                            ViperInfoRow(text = stringResource(R.string.dolby_volume_leveler_summary))
                        }
                    }
                }
            }

            if (!state.isOnSpeaker) {
                item {
                    ModernSettingsCard(
                        title = "3D sound",
                        icon = Icons.Default.Headphones
                    ) {
                        val surroundOn = state.profileSettings.viperSurroundEnabled
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ViperExpandableRow(
                                title = stringResource(R.string.dolby_viper_surround),
                                checked = surroundOn,
                                onCheckedChange = { viewModel.setViperSurroundEnabled(it) },
                                expanded = virtualizerExpanded,
                                onExpandedChange = { virtualizerExpanded = it },
                                icon = Icons.Default.Headphones
                            )

                            AnimatedVisibility(
                        visible = virtualizerExpanded,
                        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                            expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                            shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec())
                    ) {
                                ViperInfoRow(text = stringResource(R.string.dolby_viper_surround_summary))
                            }
                        }
                    }
                }
            }

            if (!state.isOnSpeaker && state.settings.currentProfile != 0) {
                item {
                    ModernSettingsCard(
                        title = "Dialogue Enhancement",
                        icon = Icons.Default.RecordVoiceOver
                    ) {
                        val dialogueOn = state.profileSettings.dialogueEnhancerEnabled
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ViperExpandableRow(
                                title = stringResource(R.string.dolby_dialogue_enhancer),
                                checked = dialogueOn,
                                onCheckedChange = { viewModel.setDialogueEnhancer(it) },
                                expanded = dialogueExpanded,
                                onExpandedChange = { dialogueExpanded = it },
                                icon = Icons.Default.RecordVoiceOver
                            )

                            AnimatedVisibility(
                    visible = dialogueExpanded,
                    enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                        expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) +
                        shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec())
                ) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ViperInfoRow(text = stringResource(R.string.dolby_dialogue_enhancer_summary))
                                    ViperSliderRow(
                                        title = stringResource(R.string.dolby_dialogue_enhancer_dolby_strength),
                                        value = if (dialogueOn) state.profileSettings.dialogueEnhancerAmount else 1,
                                        valueText = { if (dialogueOn) "$it" else "Off" },
                                        onValueChange = { viewModel.setDialogueEnhancerAmount(it) },
                                        valueRange = 1f..12f,
                                        steps = 10,
                                        enabled = dialogueOn,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(
                                if (state.settings.enabled && state.settings.soundEngineMode == org.lunaris.dolby.SoundEngineMode.XIAOMI_SOUND)
                                    R.string.xiaomi_sound_active_notice
                                else if (!state.settings.enabled && state.settings.soundEngineMode == org.lunaris.dolby.SoundEngineMode.XIAOMI_SOUND)
                                    R.string.xiaomi_sound_disabled_advanced_summary
                                else
                                    R.string.dolby_disabled_advanced_summary
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
        }

    }
}
