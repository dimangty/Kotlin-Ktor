package com.example.kursovikkmp.uikit.component.shop

import androidx.compose.ui.graphics.Color
import com.example.kursovikkmp.uikit.component.card.EpsCardState

data class EpsOrderRowState(
    val number: Int,
    val status: String,
    val total: String,
    val statusColor: Color,
    val cardState: EpsCardState,
)
