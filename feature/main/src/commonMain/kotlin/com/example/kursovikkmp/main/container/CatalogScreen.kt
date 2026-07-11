package com.example.kursovikkmp.main.container

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButton
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.chip.EpsChip
import com.example.kursovikkmp.uikit.component.shop.EpsCatalogContentState
import com.example.kursovikkmp.uikit.component.shop.EpsProductListItem
import com.example.kursovikkmp.uikit.component.shop.EpsScreenHeader
import com.example.kursovikkmp.uikit.component.text.EpsText
import com.example.kursovikkmp.uikit.component.text.EpsTextState
import com.example.kursovikkmp.uikit.component.text.EpsTextStyle
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextField
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun CatalogScreen(
    containerState: MainContainerState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    if (containerState.catalogError != null) {
        CatalogErrorView(
            message = containerState.catalogError,
            onRetry = { onContainerUiEvent(MainContainerUiEvent.OnCatalogRetryClicked) },
        )
        return
    }

    val viewModel = koinViewModel<CatalogViewModel>()
    LaunchedEffect(containerState) {
        viewModel.bind(containerState, onContainerUiEvent)
    }
    val state by viewModel.stateFlow.collectAsState()
    val contentState = state.state.contentState ?: return

    CatalogView(contentState, onContainerUiEvent)
}

@Composable
private fun CatalogErrorView(message: String?, onRetry: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            EpsText(EpsTextState(message ?: "Ошибка загрузки", style = EpsTextStyle.Error))
            EpsButton(
                state = EpsButtonState(
                    text = "Повторить",
                    onClick = onRetry,
                ),
            )
        }
    }
}

@Composable
private fun CatalogView(
    state: EpsCatalogContentState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    val listState = rememberLazyListState()
    val shouldLoadMore by remember {
        derivedStateOf {
            val visibleItems = listState.layoutInfo.visibleItemsInfo
            visibleItems.isNotEmpty() && visibleItems.last().index >= listState.layoutInfo.totalItemsCount - 3
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) {
            onContainerUiEvent(MainContainerUiEvent.OnCatalogLoadMore)
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        state = listState,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { EpsScreenHeader(state.headerState) }
        item { EpsTextField(state.searchState) }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.categoryStates) { chipState ->
                    EpsChip(chipState)
                }
            }
        }
        items(state.products) { productState ->
            EpsProductListItem(productState)
        }
    }
}
