package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import java.time.Instant
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.coalesce
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction

internal class CatalogService {
    @Volatile private var categoryTreeCache: Pair<Instant, Map<String, Set<String>>>? = null
    private val categoryTreeTtlSeconds = AppConstants.CATEGORY_TREE_TTL_SECONDS
    private val categoryTreeLock = Any()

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
}
