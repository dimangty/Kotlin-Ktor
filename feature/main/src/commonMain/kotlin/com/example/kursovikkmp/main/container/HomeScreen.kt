package com.example.kursovikkmp.main.container

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButton
import com.example.kursovikkmp.uikit.component.button.defaultbutton.EpsButtonState
import com.example.kursovikkmp.uikit.component.chip.EpsChip
import com.example.kursovikkmp.uikit.component.shop.EpsProductCard
import com.example.kursovikkmp.uikit.component.shop.EpsHomeContentState
import com.example.kursovikkmp.uikit.component.shop.EpsSectionHeader
import com.example.kursovikkmp.uikit.component.shop.EpsShopHeader
import com.example.kursovikkmp.uikit.component.spacer.EpsSpacer
import com.example.kursovikkmp.uikit.component.spacer.EpsSpacerState
import com.example.kursovikkmp.uikit.component.text.EpsText
import com.example.kursovikkmp.uikit.component.text.EpsTextState
import com.example.kursovikkmp.uikit.component.text.EpsTextStyle
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextField
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun HomeScreen(
    containerState: MainContainerState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    if (containerState.homeError != null) {
        HomeErrorView(
            message = containerState.homeError,
            onRetry = { onContainerUiEvent(MainContainerUiEvent.OnHomeRetryClicked) },
        )
        return
    }

    val viewModel = koinViewModel<HomeViewModel>()
    LaunchedEffect(containerState) {
        viewModel.bind(containerState, onContainerUiEvent)
    }
    val state by viewModel.stateFlow.collectAsState()
    val contentState = state.state.contentState ?: return

    HomeView(contentState)
}

@Composable
private fun HomeView(contentState: EpsHomeContentState) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { EpsShopHeader(contentState.headerState) }
        item { EpsTextField(contentState.searchState) }
        item {
            EpsSectionHeader(contentState.categoriesHeaderState)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(contentState.categoryStates) { chipState ->
                    EpsChip(chipState)
                }
            }
        }
        item { EpsSectionHeader(contentState.popularHeaderState) }
        items(contentState.popularProducts.chunked(2)) { rowProducts ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                rowProducts.forEach { product ->
                    EpsProductCard(
                        state = product,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (rowProducts.size == 1) {
                    EpsSpacer(
                        state = EpsSpacerState.width(0.dp),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeErrorView(message: String?, onRetry: () -> Unit) {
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
