package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.common.device.DeviceService
import com.example.kursovikkmp.common.resource.StringsService
import com.example.kursovikkmp.home.domain.CheckoutUseCase
import com.example.kursovikkmp.mvvm.LceStateManager
import com.example.kursovikkmp.mvvm.common.connectivity.ConnectivityService
import com.example.kursovikkmp.mvvm.common.singleclick.SingleClickService
import com.example.kursovikkmp.mvvm.common.singleclick.SingleClickServiceImpl
import com.example.kursovikkmp.mvvm.common.topbar.TopBarStateManager
import com.example.kursovikkmp.navigation.navigationservice.AppNavigator
import com.example.kursovikkmp.profile.domain.ProfileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.mp.KoinPlatformTools
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainContainerViewModelSearchTest {

    private fun createViewModel(
        authService: AuthService = FakeAuthService(),
        shopRepository: FakeShopRepository = FakeShopRepository(),
        profileRepository: ProfileRepository = FakeProfileRepository(),
    ): MainContainerViewModel = MainContainerViewModel(
        authService, shopRepository, CheckoutUseCase(shopRepository), profileRepository,
        CartViewModel(shopRepository),
        CatalogViewModel(shopRepository),
        HomeViewModel(shopRepository),
    )

    @Test
    fun rapidInput_triggersOnlyOneNetworkRequest() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        setupKoin()

        val shopRepo = FakeShopRepository().apply {
            categories = listOf("Electronics", "Books")
            popularProducts = listOf(sampleShopProduct(id = "p1", name = "Popular", priceRub = "99.00"))
            products = Pair(listOf(sampleShopProduct(id = "p1")), 1)
        }

        val vm = createViewModel(shopRepository = shopRepo)
        advanceUntilIdle()

        shopRepo.getProductsCalls.clear()
        shopRepo.searchQueries.clear()

        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("a"))
        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("ab"))
        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("abc"))
        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("abcd"))
        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("abcde"))
        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("abcdef"))
        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("abcdefg"))

        advanceUntilIdle()
        testScheduler.advanceTimeBy(500)
        advanceUntilIdle()

        assertTrue(
            shopRepo.getProductsCalls.size <= 2,
            "Expected ≤2 getProducts calls after rapid input but got ${shopRepo.getProductsCalls.size}",
        )
    }

    @Test
    fun differentQueries_triggersMultipleRequests() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        setupKoin()

        val shopRepo = FakeShopRepository().apply {
            categories = listOf("Electronics")
            popularProducts = listOf(sampleShopProduct(id = "p1"))
            products = Pair(listOf(sampleShopProduct(id = "p1")), 1)
        }

        val vm = createViewModel(shopRepository = shopRepo)
        advanceUntilIdle()

        shopRepo.getProductsCalls.clear()
        shopRepo.searchQueries.clear()

        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("phone"))
        advanceUntilIdle()
        testScheduler.advanceTimeBy(500)
        advanceUntilIdle()

        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("laptop"))
        advanceUntilIdle()
        testScheduler.advanceTimeBy(500)
        advanceUntilIdle()

        val queries = shopRepo.getProductsCalls.map { it.query }
        assertTrue(queries.any { it == "phone" }, "Expected getProducts call with query 'phone'")
        assertTrue(queries.any { it == "laptop" }, "Expected getProducts call with query 'laptop'")
    }

    companion object {
        private var koinStarted = false

        private fun setupKoin() {
            if (koinStarted) return
            koinStarted = true
            if (KoinPlatformTools.defaultContext().getOrNull() != null) {
                stopKoin()
            }
            startKoin {
                modules(
                    module {
                        single { LceStateManager(DeviceService()) }
                        single { TopBarStateManager() }
                        single<SingleClickService> { SingleClickServiceImpl() }
                        single<ConnectivityService> { FakeConnectivityService() }
                        single<StringsService> { FakeStringsService() }
                        single<AppNavigator> { FakeAppNavigator() }
                    },
                )
            }
        }
    }
}
