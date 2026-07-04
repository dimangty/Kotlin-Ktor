package com.example.kursovikkmp.uikit.component.shop

import com.example.kursovikkmp.uikit.component.card.EpsCardState
import com.example.kursovikkmp.uikit.component.imageplaceholder.EpsImagePlaceholderState

data class EpsProductState(
    val name: String,
    val description: String,
    val priceText: String,
    val ratingText: String,
    val imageUrl: String? = null,
    val imageState: EpsImagePlaceholderState,
    val cardState: EpsCardState,
)
