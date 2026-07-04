package com.example.kursovikkmp.uikit.component.image

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage

@Composable
fun EpsImage(
    state: EpsImageState,
    modifier: Modifier = Modifier,
) {
    AsyncImage(
        model = state.url,
        contentDescription = state.contentDescription,
        modifier = modifier,
        contentScale = ContentScale.Crop,
    )
}
