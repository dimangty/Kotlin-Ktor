package com.example.kursovikkmp.home.data

import com.example.kursovikkmp.home.domain.ShopRepository
import com.example.kursovikkmp.network.NetworkSettings
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.bind
import org.koin.dsl.module

val moduleHomeData = module {
    single {
        BackendShopRepository(
            shopApi = get(),
            networkBaseUrl = get<NetworkSettings>().serverUrl,
        )
    } bind ShopRepository::class
}
