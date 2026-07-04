package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopRepository
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.bind
import org.koin.dsl.module

val moduleHomeData = module {
    singleOf(::InMemoryShopRepository) bind ShopRepository::class
}
