package com.example.kursovikkmp.network.shop

import com.example.kursovikkmp.network.api.ApiRoute
import com.example.kursovikkmp.network.api.request.DeleteRequest
import com.example.kursovikkmp.network.api.request.GetRequest
import com.example.kursovikkmp.network.api.request.PatchRequest
import com.example.kursovikkmp.network.api.request.PostRequest
import com.example.kursovikkmp.remoteresult.RemoteResult

class ShopApi internal constructor(
    private val getRequest: GetRequest,
    private val postRequest: PostRequest,
    private val patchRequest: PatchRequest,
    private val deleteRequest: DeleteRequest,
) {
    suspend fun getCategories(): RemoteResult<List<CategoryDto>> =
        getRequest.get(path = ApiRoute.CATEGORIES)

    suspend fun getProducts(
        categoryId: String? = null,
        page: Int = 0,
        size: Int = 20,
        sort: String? = null,
    ): RemoteResult<PageResponse<ProductSummaryDto>> =
        getRequest.get(
            path = ApiRoute.PRODUCTS,
            queryParams = buildMap {
                categoryId?.let { put("categoryId", it) }
                put("page", page.toString())
                put("size", size.toString())
                sort?.let { put("sort", it) }
            },
        )

    suspend fun searchProducts(
        query: String,
        categoryId: String? = null,
        priceMin: String? = null,
        priceMax: String? = null,
        page: Int = 0,
        size: Int = 20,
    ): RemoteResult<PageResponse<ProductSummaryDto>> =
        getRequest.get(
            path = "${ApiRoute.PRODUCTS}/search",
            queryParams = buildMap {
                put("q", query)
                categoryId?.let { put("categoryId", it) }
                priceMin?.let { put("priceMin", it) }
                priceMax?.let { put("priceMax", it) }
                put("page", page.toString())
                put("size", size.toString())
            },
        )

    suspend fun getPopularProducts(limit: Int): RemoteResult<List<ProductSummaryDto>> =
        getRequest.get(
            path = "${ApiRoute.PRODUCTS}/popular",
            queryParams = mapOf("limit" to limit.toString()),
        )

    suspend fun getProduct(id: String): RemoteResult<ProductDto> =
        getRequest.get(path = "${ApiRoute.PRODUCTS}/$id")

    suspend fun getCart(): RemoteResult<CartDto> =
        getRequest.get(path = ApiRoute.CART, requiresAuth = true)

    suspend fun getOrders(
        page: Int = 0,
        size: Int = 20,
        status: String? = null,
    ): RemoteResult<PageResponse<OrderDto>> =
        getRequest.get(
            path = ApiRoute.ORDERS,
            requiresAuth = true,
            queryParams = buildMap {
                put("page", page.toString())
                put("size", size.toString())
                status?.let { put("status", it) }
            },
        )

    suspend fun getAddresses(): RemoteResult<List<AddressDto>> =
        getRequest.get(path = ApiRoute.ADDRESSES, requiresAuth = true)

    suspend fun addToCart(request: AddCartItemRequest): RemoteResult<CartDto> =
        postRequest.post(path = "${ApiRoute.CART}/items", body = request, requiresAuth = true)

    suspend fun deleteCartItem(productId: String): RemoteResult<Unit> =
        deleteRequest.delete(path = "${ApiRoute.CART}/items/$productId", requiresAuth = true)

    suspend fun updateCartItem(productId: String, request: UpdateCartItemRequest): RemoteResult<CartDto> =
        patchRequest.patch(
            path = "${ApiRoute.CART}/items/$productId",
            body = request,
            requiresAuth = true,
        )

    suspend fun createAddress(request: UpsertAddressRequest): RemoteResult<AddressDto> =
        postRequest.post(path = ApiRoute.ADDRESSES, body = request, requiresAuth = true)

    suspend fun createOrder(request: CreateOrderRequest): RemoteResult<OrderDto> =
        postRequest.post(path = ApiRoute.ORDERS, body = request, requiresAuth = true)

    suspend fun confirmPayment(paymentId: String): RemoteResult<PaymentConfirmResponse> =
        postRequest.post(path = "${ApiRoute.PAYMENTS}/$paymentId/confirm", requiresAuth = true)
}
