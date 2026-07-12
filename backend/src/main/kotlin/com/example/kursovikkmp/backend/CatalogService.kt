package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import java.time.Instant
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.SqlExpressionBuilder.coalesce
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/**
 * Сервис каталога: категории, товары, управление остатками (admin)
 * и синхронизация товаров с поисковым индексом OpenSearch.
 */
internal class CatalogService {
    // Кэш дерева категорий (категория → все её потомки) с TTL,
    // чтобы не пересчитывать иерархию при каждом запросе списка товаров.
    @Volatile private var categoryTreeCache: Pair<Instant, Map<String, Set<String>>>? = null
    private val categoryTreeTtlSeconds = AppConstants.CATEGORY_TREE_TTL_SECONDS
    private val categoryTreeLock = Any()

    /** Категории верхнего уровня (parentId=null) или дочерние категории заданной. */
    suspend fun getCategories(parentId: String?): List<CategoryDto> = withContext(Dispatchers.IO) {
        transaction {
            CategoriesTable.selectAll().where {
                if (parentId == null) CategoriesTable.parentId.isNull()
                else CategoriesTable.parentId eq uuidFrom(parentId)
            }.orderBy(CategoriesTable.sortOrder).map { it.toCategoryDto() }
        }
    }

    suspend fun getCategory(id: String): CategoryDto = withContext(Dispatchers.IO) {
        transaction {
            CategoriesTable.selectAll().where { CategoriesTable.id eq uuidFrom(id) }.singleOrNull()?.toCategoryDto()
                ?: throw ApiException(HttpStatusCode.NotFound, "CATEGORY_NOT_FOUND", "Category not found")
        }
    }

    /** Карточка товара. Неактивные товары для клиентов не существуют (404). */
    suspend fun getProduct(id: String): ProductDto = withContext(Dispatchers.IO) {
        transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(id) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!row[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            }
            row.toProductDto()
        }
    }

    /**
     * Постраничный список активных товаров. Фильтр по категории включает все её
     * подкатегории; сортировка: price_asc, price_desc, rating, new (по умолчанию — по имени).
     */
    suspend fun listProducts(categoryId: String?, page: Int, size: Int, sort: String?): PageResponse<ProductSummaryDto> = withContext(Dispatchers.IO) {
        transaction {
            val categoryFilter = categoryId?.let(::categoryWithDescendants)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            var base = ProductsTable.selectAll().where { ProductsTable.isActive eq true }
            if (categoryFilter != null) {
                val categoryUuids = categoryFilter.map { uuidFrom(it) }
                base = base.andWhere { ProductsTable.categoryId inList categoryUuids }
            }
            val totalItems = base.count()
            val sorted = when (sort) {
                "price_asc" -> base.orderBy(coalesce(ProductsTable.discountPrice, ProductsTable.price) to SortOrder.ASC)
                "price_desc" -> base.orderBy(coalesce(ProductsTable.discountPrice, ProductsTable.price) to SortOrder.DESC)
                "rating" -> base.orderBy(ProductsTable.rating to SortOrder.DESC)
                "new" -> base.orderBy(ProductsTable.createdAt to SortOrder.DESC)
                else -> base.orderBy(ProductsTable.name to SortOrder.ASC)
            }
            val rows = sorted.limit(safeSize).offset((safePage * safeSize).toLong()).toList()
            val items = rows.toProductRecords().map { it.toSummaryDto() }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    /** Изменяет остаток товара на delta (admin). Отрицательный итоговый остаток запрещён. */
    suspend fun patchStock(productId: String, delta: Int): ProductDto = withContext(Dispatchers.IO) {
        transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            val nextStock = row[ProductsTable.stock] + delta
            if (nextStock < 0) {
                throw ApiException(HttpStatusCode.Conflict, "OUT_OF_STOCK", "Stock cannot be negative")
            }
            ProductsTable.update({ ProductsTable.id eq uuidFrom(productId) }) {
                it[ProductsTable.stock] = nextStock
            }
            ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.single().toProductDto()
        }
    }

    /**
     * Возвращает id категории вместе с id всех её потомков.
     * Результат берётся из кэша; при истечении TTL дерево пересчитывается
     * под блокировкой (double-checked locking), чтобы пересчёт шёл один раз.
     */
    fun categoryWithDescendants(categoryId: String): Set<String> {
        val now = Instant.now()
        categoryTreeCache?.let { (exp, map) ->
            if (now.isBefore(exp)) return map[categoryId] ?: setOf(categoryId)
        }
        return synchronized(categoryTreeLock) {
            categoryTreeCache?.let { (exp, map) ->
                if (now.isBefore(exp)) return@synchronized map[categoryId] ?: setOf(categoryId)
            }
            val all = CategoriesTable.selectAll().map { it.toCategoryDto() }
            val descendants = all.associate { cat -> cat.id to computeDescendantSet(cat.id, all) }
            categoryTreeCache = now.plusSeconds(categoryTreeTtlSeconds) to descendants
            descendants[categoryId] ?: setOf(categoryId)
        }
    }

    /** Итеративно собирает множество потомков категории по списку всех категорий. */
    private fun computeDescendantSet(rootId: String, all: List<CategoryDto>): Set<String> {
        val result = linkedSetOf(rootId)
        var changed = true
        while (changed) {
            changed = false
            all.filter { it.parentId in result && it.id !in result }.forEach {
                result += it.id
                changed = true
            }
        }
        return result
    }

    private val openSearch = OpenSearchClient.instance
    private val indexJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** Создаёт товар с изображениями (admin) и индексирует его в OpenSearch. */
    suspend fun createProduct(request: CreateProductRequest): ProductDto = withContext(Dispatchers.IO) {
        val dto = transaction {
            CategoriesTable.selectAll().where { CategoriesTable.id eq uuidFrom(request.categoryId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.BadRequest, "CATEGORY_NOT_FOUND", "Category not found")
            val productId = java.util.UUID.randomUUID()
            ProductsTable.insert {
                it[ProductsTable.id] = productId
                it[ProductsTable.categoryId] = uuidFrom(request.categoryId)
                it[ProductsTable.name] = request.name.trim()
                it[ProductsTable.description] = request.description.trim()
                it[ProductsTable.price] = request.price
                it[ProductsTable.discountPrice] = request.discountPrice
                it[ProductsTable.stock] = request.stock
                it[ProductsTable.rating] = null
                it[ProductsTable.isActive] = true
                it[ProductsTable.soldLast30Days] = 0
                it[ProductsTable.createdAt] = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            }
            request.imageUrls.forEachIndexed { index, url ->
                ProductImagesTable.insert {
                    it[ProductImagesTable.productId] = productId
                    it[ProductImagesTable.url] = url
                    it[ProductImagesTable.sortOrder] = index
                }
            }
            ProductsTable.selectAll().where { ProductsTable.id eq productId }.single().toProductDto()
        }
        syncToOpenSearch(dto)
        dto
    }

    /**
     * Частичное обновление товара (admin): меняются только переданные поля;
     * список изображений при передаче заменяется целиком. Индекс OpenSearch обновляется.
     */
    suspend fun updateProduct(productId: String, request: UpdateProductRequest): ProductDto = withContext(Dispatchers.IO) {
        val dto = transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.forUpdate().singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            request.categoryId?.let { categoryId ->
                CategoriesTable.selectAll().where { CategoriesTable.id eq uuidFrom(categoryId) }.singleOrNull()
                    ?: throw ApiException(HttpStatusCode.BadRequest, "CATEGORY_NOT_FOUND", "Category not found")
            }
            ProductsTable.update({ ProductsTable.id eq uuidFrom(productId) }) { row ->
                request.categoryId?.let { row[ProductsTable.categoryId] = uuidFrom(it) }
                request.name?.takeIf { it.isNotBlank() }?.let { row[ProductsTable.name] = it.trim() }
                request.description?.let { row[ProductsTable.description] = it.trim() }
                request.price?.let { row[ProductsTable.price] = it }
                request.discountPrice?.let { row[ProductsTable.discountPrice] = it }
                request.stock?.let { row[ProductsTable.stock] = it }
                request.isActive?.let { row[ProductsTable.isActive] = it }
            }
            request.imageUrls?.let { imageUrls ->
                ProductImagesTable.deleteWhere { ProductImagesTable.productId eq uuidFrom(productId) }
                imageUrls.forEachIndexed { index, url ->
                    ProductImagesTable.insert {
                        it[ProductImagesTable.productId] = uuidFrom(productId)
                        it[ProductImagesTable.url] = url
                        it[ProductImagesTable.sortOrder] = index
                    }
                }
            }
            ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.single().toProductDto()
        }
        syncToOpenSearch(dto)
        dto
    }

    /** Удаляет товар (admin) из БД и из поискового индекса. */
    suspend fun deleteProduct(productId: String) = withContext(Dispatchers.IO) {
        transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            ProductsTable.deleteWhere { ProductsTable.id eq uuidFrom(productId) }
        }
        openSearch.deleteDocument(productId)
    }

    /** Обновляет документ товара в индексе OpenSearch. */
    private suspend fun syncToOpenSearch(dto: ProductDto) {
        val doc = OpenSearchProductDoc(
            name = dto.name,
            description = dto.description,
            category = dto.categoryId,
            price = (dto.discountPrice ?: dto.price).toDouble(),
        )
        openSearch.indexDocument(dto.id, indexJson.encodeToString(doc))
    }

    /** Массовая индексация всех активных товаров (первичное заполнение пустого индекса). */
    internal suspend fun bulkIndexToOpenSearch() {
        val products = withContext(Dispatchers.IO) {
            transaction {
                ProductsTable.selectAll().where { ProductsTable.isActive eq true }
                    .toList()
                    .toProductRecords()
                    .map { it.toDto() }
            }
        }
        if (products.isEmpty()) return
        val docs = products.map { dto ->
            val doc = OpenSearchProductDoc(
                name = dto.name,
                description = dto.description,
                category = dto.categoryId,
                price = (dto.discountPrice ?: dto.price).toDouble(),
            )
            dto.id to indexJson.encodeToString(doc)
        }
        openSearch.bulkIndex(docs)
    }
}

/** Документ товара в индексе OpenSearch (только поля, участвующие в поиске). */
@Serializable
private data class OpenSearchProductDoc(
    val name: String,
    val description: String,
    val category: String,
    val price: Double,
)
