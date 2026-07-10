package com.example.kursovikkmp.di

import com.example.kursovikkmp.network.DateSerializer
import com.example.kursovikkmp.network.DateTimeSerializer
import com.example.kursovikkmp.network.BackendSession
import com.example.kursovikkmp.network.NetworkSettings
import com.example.kursovikkmp.network.auth.AuthApi
import com.example.kursovikkmp.network.auth.AuthApiImpl
import com.example.kursovikkmp.network.api.request.DeleteRequest
import com.example.kursovikkmp.network.api.request.GetRequest
import com.example.kursovikkmp.network.api.request.PatchRequest
import com.example.kursovikkmp.network.api.request.PostRequest
import com.example.kursovikkmp.network.api.request.PutRequest
import com.example.kursovikkmp.network.api.request.RequestExecutor
import com.example.kursovikkmp.network.profile.ProfileApi
import com.example.kursovikkmp.network.shop.ShopApi
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import org.koin.core.module.Module
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

@OptIn(ExperimentalSerializationApi::class)
val moduleNetwork
    get() = module {
        includes(commonModule, platformModule)
    }

internal val commonModule = module {
    single {
        Json {
            encodeDefaults = false
            isLenient = true
            ignoreUnknownKeys = true
            explicitNulls = false
            prettyPrint = true
            serializersModule = SerializersModule {
                contextual(LocalDateTime::class, DateTimeSerializer)
                contextual(LocalDate::class, DateSerializer)
            }
        }
    }

    singleOf(::NetworkSettings)
    singleOf(::BackendSession)
    single { RequestExecutor(get<com.example.kursovikkmp.network.api.ApiHttpClient>().client, get(), get()) }
    singleOf(::GetRequest)
    singleOf(::PostRequest)
    singleOf(::PutRequest)
    singleOf(::PatchRequest)
    singleOf(::DeleteRequest)
    single<AuthApi> { AuthApiImpl(get(), get(), get(), get()) }
    singleOf(::ProfileApi)
    singleOf(::ShopApi)
}

internal expect val platformModule: Module
