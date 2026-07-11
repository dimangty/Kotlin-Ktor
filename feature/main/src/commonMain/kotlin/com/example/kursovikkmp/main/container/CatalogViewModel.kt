package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.home.domain.ShopProduct
import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.mvvm.BaseViewModel

class CatalogViewModel(
    private val shopRepository: ShopRepository,
) : BaseViewModel<CatalogUiEvent, CatalogState>(CatalogState()) {
    private var onContainerUiEvent: (MainContainerUiEvent) -> Unit = {}

    suspend fun loadCatalogData(query: String, category: String?, page: Int): Pair<List<ShopProduct>, Int>? {
        return shopRepository.getProducts(query = query, category = category, page = page)
    }

    fun bind(
        containerState: MainContainerState,
        onContainerUiEvent: (MainContainerUiEvent) -> Unit,
    ) {
        this.onContainerUiEvent = onContainerUiEvent
        updateState {
            copy(contentState = containerState.toCatalogContentState().withCatalogCallbacks(containerState))
        }
    }

    override fun processUiEvent(event: CatalogUiEvent) {
        when (event) {
            is CatalogUiEvent.OnQueryChanged -> onContainerUiEvent(MainContainerUiEvent.OnCatalogQueryChanged(event.value))
            is CatalogUiEvent.OnCategorySelected -> onContainerUiEvent(MainContainerUiEvent.OnCategorySelected(event.value))
            is CatalogUiEvent.OnProductSelected -> onContainerUiEvent(MainContainerUiEvent.OnProductSelected(event.productId))
        }
    }

    private fun com.example.kursovikkmp.uikit.component.shop.EpsCatalogContentState.withCatalogCallbacks(
        containerState: MainContainerState,
    ) = copy(
        searchState = searchState.copy(
            onValueChange = { onUiEvent(CatalogUiEvent.OnQueryChanged(it)) },
        ),
        categoryStates = categoryStates.map { categoryState ->
            categoryState.copy(
                onClick = { onUiEvent(CatalogUiEvent.OnCategorySelected(categoryState.text)) },
            )
        },
        products = containerState.catalogProducts.map { product ->
            product.toProductState().copy(
                cardState = product.cardState.copy(
                    onClick = { onUiEvent(CatalogUiEvent.OnProductSelected(product.id)) },
                ),
            )
        },
    )
}
