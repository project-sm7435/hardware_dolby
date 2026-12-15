/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.lunaris.dolby.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.lunaris.dolby.ui.components.FloatingNavToolbar
import org.lunaris.dolby.ui.viewmodel.AppProfileViewModel
import org.lunaris.dolby.ui.viewmodel.DolbyViewModel
import org.lunaris.dolby.ui.viewmodel.EqualizerViewModel

sealed class Screen(val route: String) {
    object Settings : Screen("settings")
    object Equalizer : Screen("equalizer")
    object Advanced : Screen("advanced")
    object AppProfiles : Screen("app_profiles")
    object ImportExport : Screen("import_export")
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MainPagerScreen(
    dolbyViewModel: DolbyViewModel,
    equalizerViewModel: EqualizerViewModel,
    navController: NavController
) {
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { 3 }
    )
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current
    var toolbarHeightPx by remember { mutableIntStateOf(0) }
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val toolbarBottomPadding = with(density) { toolbarHeightPx.toDp() } + navBarBottom + 20.dp

    val tabScrollSpec = remember {
        spring<Float>(dampingRatio = 0.90f, stiffness = 300f)
    }
    val pagerFlingBehavior = PagerDefaults.flingBehavior(
        state = pagerState,
        snapAnimationSpec = spring(dampingRatio = 0.92f, stiffness = 340f)
    )

    val currentRoute by remember {
        derivedStateOf {
            when (pagerState.targetPage) {
                0 -> "settings"
                1 -> "equalizer"
                2 -> "advanced"
                else -> "settings"
            }
        }
    }

    LaunchedEffect(pagerState.settledPage) {
        if (pagerState.settledPage == 1) {
            equalizerViewModel.loadEqualizer()
        }
    }

    Surface(color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.fillMaxSize()) {
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 2,
                flingBehavior = pagerFlingBehavior,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                when (page) {
                    0 -> ModernDolbySettingsScreen(
                        viewModel = dolbyViewModel,
                        navController = navController,
                        onNavigateToEqualizer = {
                            coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                pagerState.animateScrollToPage(1, animationSpec = tabScrollSpec)
                            }
                        },
                        bottomPadding = toolbarBottomPadding,
                    )
                    1 -> ModernEqualizerScreen(
                        viewModel = equalizerViewModel,
                        navController = navController,
                        bottomPadding = toolbarBottomPadding,
                    )
                    2 -> ModernAdvancedSettingsScreen(
                        viewModel = dolbyViewModel,
                        navController = navController,
                        bottomPadding = toolbarBottomPadding,
                    )
                }
            }
            FloatingNavToolbar(
                currentRoute = currentRoute,
                pagerPositionProvider = {
                    pagerState.currentPage + pagerState.currentPageOffsetFraction
                },
                onNavigate = { route ->
                    val target = when (route) {
                        "equalizer" -> 1
                        "advanced" -> 2
                        else -> 0
                    }
                    coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        pagerState.animateScrollToPage(target, animationSpec = tabScrollSpec)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(
                        WindowInsets.navigationBars.union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                    )
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
                    .onSizeChanged { toolbarHeightPx = it.height },
            )
        }
    }
}

@Composable
fun DolbyNavHost(
    dolbyViewModel: DolbyViewModel,
    equalizerViewModel: EqualizerViewModel
) {
    val navController = rememberNavController()
    val slideSpec = remember { spring<IntOffset>(dampingRatio = 0.90f, stiffness = 360f) }
    val scaleSpec = remember { spring<Float>(dampingRatio = 0.90f, stiffness = 360f) }
    val fadeInSpec = remember { tween<Float>(durationMillis = 220, easing = FastOutSlowInEasing) }
    val fadeOutSpec = remember { tween<Float>(durationMillis = 180, easing = FastOutSlowInEasing) }

    NavHost(
        navController = navController,
        startDestination = "main_pager",
        enterTransition = {
            slideInHorizontally(animationSpec = slideSpec) { it / 6 } +
                fadeIn(animationSpec = fadeInSpec)
        },
        exitTransition = {
            scaleOut(targetScale = 0.96f, animationSpec = scaleSpec) +
                fadeOut(animationSpec = fadeOutSpec)
        },
        popEnterTransition = {
            scaleIn(initialScale = 0.96f, animationSpec = scaleSpec) +
                fadeIn(animationSpec = fadeInSpec)
        },
        popExitTransition = {
            slideOutHorizontally(animationSpec = slideSpec) { it / 6 } +
                fadeOut(animationSpec = fadeOutSpec)
        }
    ) {
        composable("main_pager") {
            MainPagerScreen(
                dolbyViewModel = dolbyViewModel,
                equalizerViewModel = equalizerViewModel,
                navController = navController
            )
        }

        composable(Screen.AppProfiles.route) {
            val context = LocalContext.current
            val appProfileViewModel: AppProfileViewModel = viewModel(
                factory = androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(
                    context.applicationContext as android.app.Application
                )
            )

            AppProfileScreen(
                viewModel = appProfileViewModel,
                navController = navController
            )
        }

        composable(Screen.ImportExport.route) {
            PresetImportExportScreen(
                viewModel = equalizerViewModel,
                navController = navController
            )
        }
    }
}
