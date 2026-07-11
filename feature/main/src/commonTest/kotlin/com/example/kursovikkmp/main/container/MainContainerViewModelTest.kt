package com.example.kursovikkmp.main.container

import com.example.kursovikkmp.auth.domain.AuthPinDevice
import com.example.kursovikkmp.auth.domain.AuthService
import com.example.kursovikkmp.auth.domain.SignUpData
import com.example.kursovikkmp.common.device.DeviceService
import com.example.kursovikkmp.common.resource.StringsService
import com.example.kursovikkmp.home.domain.CheckoutUseCase
import com.example.kursovikkmp.mvvm.LceStateManager
import com.example.kursovikkmp.mvvm.common.connectivity.ConnectivityService
import com.example.kursovikkmp.mvvm.common.singleclick.SingleClickService
import com.example.kursovikkmp.mvvm.common.singleclick.SingleClickServiceImpl
import com.example.kursovikkmp.mvvm.common.topbar.TopBarStateManager
import com.example.kursovikkmp.navigation.NavigationAction
import com.example.kursovikkmp.navigation.navigationservice.AppNavigator
import com.example.kursovikkmp.profile.domain.CustomerProfile
import com.example.kursovikkmp.profile.domain.ProfileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.jetbrains.compose.resources.StringResource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.mp.KoinPlatformTools
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainContainerViewModelTest {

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
    fun initLoadsHomeWithPopularProducts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        setupKoin()

        val shopRepo = FakeShopRepository().apply {
            categories = listOf("Electronics", "Books")
            popularProducts = listOf(sampleShopProduct(id = "p1", name = "Popular Item", priceRub = "199.99"))
        }

        val vm = createViewModel(shopRepository = shopRepo)
        advanceUntilIdle()

        val state = vm.stateFlow.first().state
        assertEquals(MainTab.Home, state.selectedTab)
        assertEquals(1, state.popularProducts.size)
        assertEquals("p1", state.popularProducts[0].id)
        assertEquals("Popular Item", state.popularProducts[0].name)
        assertEquals(2, state.homeCategoryStates.size)
    }

    @Test
    fun tabSwitchChangesSelectedTab() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        setupKoin()

        val shopRepo = FakeShopRepository().apply {
            categories = listOf("Electronics")
            popularProducts = listOf(sampleShopProduct(id = "p1"))
        }

        val vm = createViewModel(shopRepository = shopRepo)
        advanceUntilIdle()

        vm.onUiEvent(MainContainerUiEvent.OnTabSelected(MainTab.Catalog))
        advanceUntilIdle()

        val state = vm.stateFlow.first().state
        assertEquals(MainTab.Catalog, state.selectedTab)
    }

    @Test
    fun cartQuantityChangeCallsSetCartQuantity() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        setupKoin()

        val shopRepo = FakeShopRepository().apply {
            categories = listOf("Electronics")
            popularProducts = listOf(sampleShopProduct(id = "p1"))
            cartItems = Pair(
                listOf(sampleShopCartItem(productId = "prod1", productName = "Cart Product", quantity = 3)),
                "300.00",
            )
        }

        val vm = createViewModel(shopRepository = shopRepo)
        advanceUntilIdle()

        vm.onUiEvent(MainContainerUiEvent.OnCartQuantityChanged("prod1", 2))
        advanceUntilIdle()

        assertEquals(1, shopRepo.setCartQuantityCalls.size)
        assertEquals("prod1", shopRepo.setCartQuantityCalls[0].first)
        assertEquals(2, shopRepo.setCartQuantityCalls[0].second)
    }

    @Test
    fun searchDebouncePropagatesQuery() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        setupKoin()

        val shopRepo = FakeShopRepository().apply {
            categories = listOf("Electronics")
            popularProducts = listOf(sampleShopProduct(id = "p1"))
        }

        val vm = createViewModel(shopRepository = shopRepo)
        advanceUntilIdle()

        shopRepo.getProductsCalls.clear()
        shopRepo.searchQueries.clear()

        vm.onUiEvent(MainContainerUiEvent.OnHomeSearchChanged("phone"))
        advanceUntilIdle()

        // Drop(1) means the first search after init is skipped;
        // the search flow debounces 400ms, so advance past that.
        testScheduler.advanceTimeBy(500)
        advanceUntilIdle()

        assertTrue(shopRepo.searchQueries.any { it == "phone" })
    }

    @Test
    fun initLoadsCategoriesWhenNullReturnsEmpty() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        setupKoin()

        val shopRepo = FakeShopRepository().apply {
            categories = null
            popularProducts = null
        }

        val vm = createViewModel(shopRepository = shopRepo)
        advanceUntilIdle()

        val state = vm.stateFlow.first().state
        assertTrue(state.homeCategoryStates.isEmpty())
        assertTrue(state.popularProducts.isEmpty())
        assertNotNull(state.homeError)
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

internal class FakeAuthService : AuthService {
    override fun hasConfiguredPin(): Boolean = false
    override fun hasSavedSession(): Boolean = false
    override suspend fun restoreSession(): Boolean = true
    override suspend fun login(email: String, password: String): Result<Unit> = Result.success(Unit)
    override suspend fun signUp(data: SignUpData): Result<Unit> = Result.success(Unit)
    override fun shouldCreatePinAfterPasswordLogin(): Boolean = false
    override suspend fun createPin(pin: String): Result<Unit> = Result.success(Unit)
    override suspend fun changePin(currentPin: String, newPin: String): Result<Unit> = Result.success(Unit)
    override suspend fun loginByPin(pin: String): Result<Unit> = Result.success(Unit)
    override suspend fun getPinDevices(): List<AuthPinDevice> = emptyList()
    override suspend fun revokePinDevice(deviceId: String) {}
    override suspend fun logout() {}
}

internal class FakeProfileRepository : ProfileRepository {
    var profile: CustomerProfile = CustomerProfile(
        fullName = "Test User",
        email = "test@example.com",
        phone = "+79130000000",
        defaultAddress = "Test Address",
    )

    override suspend fun getProfile(): CustomerProfile = profile
    override suspend fun updateProfile(fullName: String, phone: String, defaultAddress: String): CustomerProfile {
        profile = profile.copy(fullName = fullName, phone = phone, defaultAddress = defaultAddress)
        return profile
    }

    override suspend fun getPinDevices(): List<com.example.kursovikkmp.profile.domain.PinDevice> = emptyList()
}

internal class FakeConnectivityService : ConnectivityService {
    override suspend fun checkInternetAvailable(onAvailable: () -> Unit, onNotAvailable: () -> Unit) {
        onAvailable()
    }
}

internal class FakeStringsService : StringsService {
    override suspend fun getString(stringRes: StringResource): String = ""
    override suspend fun getString(stringRes: StringResource, args: List<String>): String = ""
}

internal class FakeAppNavigator : AppNavigator {
    override val backstack: androidx.navigation3.runtime.NavBackStack<NavigationAction>
        get() = error("backstack not used in tests")
    override val currentDestination: kotlinx.coroutines.flow.StateFlow<NavigationAction?> =
        MutableStateFlow(null)

    override fun push(route: NavigationAction, singleTop: Boolean) {}
    override fun pop() {}
    override fun popTo(route: NavigationAction, inclusive: Boolean) {}
    override fun clear() {}
    override fun replaceAll(route: NavigationAction) {}
    override fun replaceAll(routes: List<NavigationAction>) {}
    override fun <T> setPreviousBackStackEntry(key: String, value: T) {}
    override fun <T> getCurrentBackStackEntry(key: String): T? = null
    override fun <T> clearCurrentBackStackEntry(key: String) {}
}
