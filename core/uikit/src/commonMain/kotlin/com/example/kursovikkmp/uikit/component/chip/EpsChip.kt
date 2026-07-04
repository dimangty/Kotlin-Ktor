package com.example.kursovikkmp.uikit.component.chip

import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

@Composable
fun EpsChip(state: EpsChipState) {
    if (state.selected) {
        FilterChip(
            selected = true,
            onClick = { state.onClick?.invoke() },
            label = { Text(state.text) },
        )
    } else {
        AssistChip(
            onClick = { state.onClick?.invoke() },
            label = { Text(state.text) },
        )
    }
}
