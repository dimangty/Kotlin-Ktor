package com.example.kursovikkmp.main.container

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import com.example.kursovikkmp.home.domain.ShopOrderStatus
import com.example.kursovikkmp.home.domain.ShopProduct

// M10: Compose-типы вынесены из ViewModel в presentation-слой.
// ViewModel не должна зависеть от androidx.compose.* (presentation leak).

val ShopProduct.imageColor: Color
    get() = when (category) {
        "Электроника" -> Color(0xFFE4EDFF)
        "Дом" -> Color(0xFFE9F7EF)
        "Спорт" -> Color(0xFFFFF3D8)
        "Дети" -> Color(0xFFFFE7EF)
        else -> Color(0xFFF0ECFF)
    }

val ShopOrderStatus.color: Color
    get() = when (this) {
        ShopOrderStatus.Created -> Color(0xFF2F6FED)
        ShopOrderStatus.Paid -> Color(0xFF0F7A3B)
        ShopOrderStatus.Assembling -> Color(0xFF2F6FED)
        ShopOrderStatus.Delivering -> Color(0xFF2F6FED)
        ShopOrderStatus.Completed -> Color(0xFF0F7A3B)
        ShopOrderStatus.Cancelled -> Color(0xFFC0392B)
    }

val phoneKeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone)
