package com.example.kursovikkmp.main

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.mvvm.BaseActivityScreen
import com.example.kursovikkmp.navigation.NavigationAction
import com.example.kursovikkmp.navigation.RoutesSerializationConfig
import com.example.kursovikkmp.navigation.navigationservice.AppNavigator
import com.example.kursovikkmp.uikit.component.main.EpsRootScaffold
import org.koin.compose.koinInject
import org.koin.compose.navigation3.koinEntryProvider
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.annotation.KoinExperimentalAPI
import org.koin.core.parameter.parametersOf

@OptIn(KoinExperimentalAPI::class)
@Composable
fun MainView() {
    val authService = koinInject<AuthService>()
    // M1: асинхронное восстановление сессии — при протухшем refresh-токене
    // пользователь попадёт на Login, а не на пустой Main.
    var sessionRestored by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var startDestination by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<NavigationAction>(NavigationAction.NavigateToLogin)
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        startDestination = if (authService.hasConfiguredPin()) {
            NavigationAction.NavigateToPinLogin
        } else if (authService.hasSavedSession()) {
            // Проверяем сессию на сервере: если токены протухли — попадём на Login.
            val restored = authService.restoreSession()
            if (restored) NavigationAction.NavigateToMain else NavigationAction.NavigateToLogin
        } else {
            NavigationAction.NavigateToLogin
        }
        sessionRestored = true
    }
    if (!sessionRestored) {
        // Splash-экран во время восстановления сессии
        com.example.kursovikkmp.uikit.component.main.EpsRootScaffold { }
        return
    }
    val backstack = rememberNavBackStack(
        RoutesSerializationConfig,
        startDestination,
    )
    val coroutineScope = rememberCoroutineScope()
    val appNavigator = koinInject<AppNavigator> { parametersOf(backstack, coroutineScope) }
    val viewModel: MainViewModel = koinViewModel()
    val state by viewModel.stateFlow.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onUiEvent(MainUiEvent.OnAppUiStarted)
                Lifecycle.Event.ON_STOP -> viewModel.onUiEvent(MainUiEvent.OnAppUiStopped)
                else -> Unit
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    EpsRootScaffold { navModifier ->
        BaseActivityScreen(
            lceState = state.lceState,
            defaultEffectFlow = viewModel.defaultEffectFlow,
            onDefaultUiEvent = viewModel::onDefaultUiEvent,
        ) {
            NavDisplay(
                backStack = appNavigator.backstack,
                entryDecorators = listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberViewModelStoreNavEntryDecorator()
                ),
                entryProvider = koinEntryProvider(),
                onBack = { appNavigator.pop() },
                modifier = navModifier,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                popTransitionSpec = { fadeIn() togetherWith fadeOut() },
                predictivePopTransitionSpec = { fadeIn() togetherWith fadeOut() },
            )
        }
    }
}
