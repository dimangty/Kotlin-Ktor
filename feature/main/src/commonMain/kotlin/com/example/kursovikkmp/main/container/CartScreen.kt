package com.example.kursovikkmp.main.container

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import com.example.kursovikkmp.uikit.component.divider.EpsDivider
import com.example.kursovikkmp.uikit.component.shop.EpsCartItem
import com.example.kursovikkmp.uikit.component.shop.EpsCartContentState
import com.example.kursovikkmp.uikit.component.shop.EpsCartTotal
import com.example.kursovikkmp.uikit.component.shop.EpsEmptyState
import com.example.kursovikkmp.uikit.component.shop.EpsPaymentSelector
import com.example.kursovikkmp.uikit.component.shop.EpsScreenHeader
import com.example.kursovikkmp.uikit.component.shop.EpsSuccessMessage
import com.example.kursovikkmp.uikit.component.text.EpsText
import com.example.kursovikkmp.uikit.component.text.EpsTextState
import com.example.kursovikkmp.uikit.component.text.EpsTextStyle
import com.example.kursovikkmp.uikit.component.textfield.defaulttextfield.EpsTextField
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun CartScreen(
    containerState: MainContainerState,
    onContainerUiEvent: (MainContainerUiEvent) -> Unit,
) {
    if (containerState.cartError != null) {
        CartErrorView(
            message = containerState.cartError,
            onRetry = { onContainerUiEvent(MainContainerUiEvent.OnCartRetryClicked) },
        )
        return
    }

    val viewModel = koinViewModel<CartViewModel>()
    LaunchedEffect(containerState) {
        viewModel.bind(containerState, onContainerUiEvent)
    }
    val state by viewModel.stateFlow.collectAsState()
    val contentState = state.state.contentState ?: return

    CartView(contentState)
}

@Composable
private fun CartView(state: EpsCartContentState) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { EpsScreenHeader(state.headerState) }
        if (state.items.isEmpty()) {
            item {
                EpsEmptyState(
                    title = state.emptyState.title,
                    subtitle = state.emptyState.subtitle,
                    cardState = state.emptyState.cardState,
                )
            }
        } else {
            items(state.items) { itemState ->
                EpsCartItem(itemState)
            }
            item { EpsDivider(state.dividerState) }
            item { EpsCartTotal(state.totalState) }
            item { EpsTextField(state.cityTextFieldState) }
            item { EpsTextField(state.streetTextFieldState) }
            item { EpsTextField(state.houseTextFieldState) }
            item { EpsTextField(state.apartmentTextFieldState) }
            item { EpsPaymentSelector(state.paymentSelectorState) }
            item {
                EpsButton(
                    state = state.checkoutButtonState,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            state.checkoutStatusMessage?.let { message ->
                item { EpsSuccessMessage(message) }
            }
        }
    }
}

@Composable
private fun CartErrorView(message: String?, onRetry: () -> Unit) {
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
