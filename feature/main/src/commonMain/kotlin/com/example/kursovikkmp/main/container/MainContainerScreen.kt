package com.example.kursovikkmp.main.container

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.example.kursovikkmp.uikit.component.screen.EpsNavigationScreen
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun MainContainerScreen() {
    val viewModel = koinViewModel<MainContainerViewModel>()
    val state by viewModel.stateFlow.collectAsState()

    MainContainerView(
        state = state.state,
        onUiEvent = viewModel::onUiEvent,
    )
}

@Composable
private fun MainContainerView(
    state: MainContainerState,
    onUiEvent: (MainContainerUiEvent) -> Unit,
) {
    EpsNavigationScreen(
        screenSurfaceState = state.screenSurfaceState,
        navigationItems = state.navigationItems,
    ) {
        when {
            state.selectedProduct != null -> ProductDetailsScreen(state, onUiEvent)
            state.selectedTab == MainTab.Home -> HomeScreen(state, onUiEvent)
            state.selectedTab == MainTab.Catalog -> CatalogScreen(state, onUiEvent)
            state.selectedTab == MainTab.Cart -> CartScreen(state, onUiEvent)
            state.selectedTab == MainTab.Profile && state.isOrderHistoryOpen -> OrderHistoryScreen(state, onUiEvent)
            state.selectedTab == MainTab.Profile && state.isDevicesOpen -> DeviceListScreen(state, onUiEvent)
            state.selectedTab == MainTab.Profile && state.isEditingProfile -> EditProfileScreen(state, onUiEvent)
            state.selectedTab == MainTab.Profile -> ProfileScreen(state, onUiEvent)
        }
    }
}
