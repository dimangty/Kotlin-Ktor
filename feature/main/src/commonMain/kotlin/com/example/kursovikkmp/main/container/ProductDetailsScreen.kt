package com.example.kursovikkmp.main.container

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButton
import com.example.kursovikkmp.uikit.component.shop.EpsProductDetails
import com.example.kursovikkmp.uikit.component.shop.EpsProductDetailsContentState
import com.example.kursovikkmp.uikit.component.shop.EpsScreenHeader
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun ProductDetailsScreen(
    containerState: MainContainerState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    val viewModel = koinViewModel<ProductDetailsViewModel>()
    LaunchedEffect(containerState) {
        viewModel.bind(containerState, onContainerUiEvent)
    }
    val state by viewModel.stateFlow.collectAsState()
    val contentState = state.state.contentState ?: return

    ProductDetailsView(contentState)
}

@Composable
private fun ProductDetailsView(state: EpsProductDetailsContentState) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { EpsScreenHeader(state.headerState) }
        item { EpsProductDetails(state.detailsState) }
        item {
            EpsButton(
                state = state.addToCartButtonState,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
