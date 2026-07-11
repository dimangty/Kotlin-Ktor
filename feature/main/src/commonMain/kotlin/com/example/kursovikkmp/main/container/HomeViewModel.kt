package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.mvvm.BaseViewModel

class HomeViewModel(
    private val shopRepository: ShopRepository,
) : BaseViewModel<HomeUiEvent, HomeState>(HomeState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    suspend fun loadHomeData(limit: Int = 4): List<ShopProduct>? {
        return shopRepository.getPopularProducts(limit = limit)
    }

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toHomeContentState().withHomeCallbacks(containerState))
        }
    }

    override fun processUiEvent(event: HomeUiEvent) {
        when (event) {
            is HomeUiEvent.OnSearchChanged -> onContainerUiEvent(MainContainerUiEvent.OnHomeSearchChanged(event.value))
            is HomeUiEvent.OnCategorySelected -> onContainerUiEvent(MainContainerUiEvent.OnCategorySelected(event.value))
            is HomeUiEvent.OnProductSelected -> onContainerUiEvent(MainContainerUiEvent.OnProductSelected(event.productId))
            HomeUiEvent.OnCatalogClicked -> onContainerUiEvent(MainContainerUiEvent.OnTabSelected(MainTab.Catalog))
            HomeUiEvent.OnProfileClicked -> onContainerUiEvent(MainContainerUiEvent.OnTabSelected(MainTab.Profile))
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsHomeContentState.withHomeCallbacks(
        containerState: MainContainerState,
    ) = copy(
        headerState = headerState.copy(
            actionButtonState = headerState.actionButtonState?.copy(
                onClick = { onUiEvent(HomeUiEvent.OnProfileClicked) },
            ),
        ),
        searchState = searchState.copy(
            onValueChange = { onUiEvent(HomeUiEvent.OnSearchChanged(it)) },
        ),
        categoryStates = categoryStates.map { categoryState ->
            categoryState.copy(
                onClick = { onUiEvent(HomeUiEvent.OnCategorySelected(categoryState.text)) },
            )
        },
        popularHeaderState = popularHeaderState.copy(
            actionButtonState = popularHeaderState.actionButtonState?.copy(
                onClick = { onUiEvent(HomeUiEvent.OnCatalogClicked) },
            ),
        ),
        popularProducts = containerState.popularProducts.map { product ->
            product.toProductState().copy(
                cardState = product.cardState.copy(
                    onClick = { onUiEvent(HomeUiEvent.OnProductSelected(product.id)) },
                ),
            )
        },
    )
}
