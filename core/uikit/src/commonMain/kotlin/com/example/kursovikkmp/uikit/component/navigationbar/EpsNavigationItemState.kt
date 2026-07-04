package com.example.kursovikkmp.uikit.component.navigationbar

data class EpsNavigationItemState(
    val text: String,
    val selected: Boolean,
    val onClick: () -> Unit,
)
