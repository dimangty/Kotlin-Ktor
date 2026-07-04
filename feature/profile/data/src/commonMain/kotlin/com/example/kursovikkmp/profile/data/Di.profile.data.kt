package com.example.kursovikkmp.profile.data

import com.example.kursovikkmp.profile.domain.ProfileRepository
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.bind
import org.koin.dsl.module

val moduleProfileData = module {
    singleOf(::InMemoryProfileRepository) bind ProfileRepository::class
}
