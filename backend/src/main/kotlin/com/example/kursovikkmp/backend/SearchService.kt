package com.example.kursovikkmp.backend

import java.math.BigDecimal
import java.time.Instant
import kotlin.math.ceil
import org.slf4j.LoggerFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.SqlExpressionBuilder.coalesce
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.IntegerColumnType
import org.jetbrains.exposed.sql.lowerCase
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.VarCharColumnType

/**
 * Сервис поиска товаров. Основной движок — OpenSearch; при его недоступности
 * или пустом результате поиск постепенно деградирует: полнотекстовый поиск
 * PostgreSQL (tsvector), затем простой LIKE по имени и описанию.
 */
internal class SearchService(
    private val catalogService: CatalogService,
    private val openSearch: OpenSearchClient = OpenSearchClient(),
) {
    private val logger = LoggerFactory.getLogger(SearchService::class.java)

    /**
     * Поиск товаров по строке запроса с фильтрами по категории (включая подкатегории)
     * и диапазону цены. Результаты сохраняют порядок релевантности поискового движка,
     * фильтры и пагинация применяются поверх в БД.
     */
    suspend fun searchProducts(
        q: String,
        categoryId: String?,
        priceMin: BigDecimal?,
        priceMax: BigDecimal?,
        page: Int,
        size: Int,
    ): PageResponse<ProductSummaryDto> = withContext(Dispatchers.IO) {
        val normalized = q.trim().lowercase()

        // Шаг 1: запрос в OpenSearch. null означает «движок недоступен или пусто» —
        // тогда ниже сработает fallback на PostgreSQL.
        val osIds: List<java.util.UUID>? = if (normalized.isNotBlank()) {
            val raw = openSearch.search(normalized, 0, 200)
                ?.mapNotNull { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
            if (raw.isNullOrEmpty()) {
                logger.warn("OpenSearch returned no results for query '$normalized', falling back to PostgreSQL FTS")
                null
            } else raw
        } else null

        transaction {
            val categoryFilter = categoryId?.let { catalogService.categoryWithDescendants(it) }
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)

            // Ветка OpenSearch: фильтруем найденные id в БД и сохраняем порядок релевантности.
            if (osIds != null && osIds.isNotEmpty()) {
                val osUuidSet = osIds.toSet()
                var base = ProductsTable.selectAll().where {
                    ProductsTable.isActive eq true
                }
                if (categoryFilter != null) {
                    val categoryUuids = categoryFilter.map { uuidFrom(it) }
                    base = base.andWhere { ProductsTable.categoryId inList categoryUuids }
                }
                base = base.andWhere { ProductsTable.id inList osUuidSet }
                if (priceMin != null) {
                    base = base.andWhere { coalesce(ProductsTable.discountPrice, ProductsTable.price) greaterEq priceMin }
                }
                if (priceMax != null) {
                    base = base.andWhere { coalesce(ProductsTable.discountPrice, ProductsTable.price) lessEq priceMax }
                }
                val filteredIds = base.map { it[ProductsTable.id] }
                val filteredSet = filteredIds.toSet()
                val orderedIds = osIds.filter { it in filteredSet }
                val totalItems = orderedIds.size
                val pageIds = orderedIds.drop(safePage * safeSize).take(safeSize)
                val pageRows = if (pageIds.isNotEmpty()) {
                    ProductsTable.selectAll().where { ProductsTable.id inList pageIds }.toList()
                } else emptyList()
                val pageRecords = pageRows.toProductRecords()
                val rankOrder = mutableMapOf<java.util.UUID, Int>()
                for (i in orderedIds.indices) {
                    rankOrder[orderedIds[i]] = i
                }
                val items = pageRecords.sortedBy { rankOrder[java.util.UUID.fromString(it.id)] ?: Int.MAX_VALUE }.map { it.toSummaryDto() }
                val totalPages = if (totalItems == 0) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
                return@transaction PageResponse(items, safePage, safeSize, totalPages, totalItems)
            }

            var base = ProductsTable.selectAll().where { ProductsTable.isActive eq true }
            if (categoryFilter != null) {
                val categoryUuids = categoryFilter.map { uuidFrom(it) }
                base = base.andWhere { ProductsTable.categoryId inList categoryUuids }
            }
            // Шаг 2: полнотекстовый поиск PostgreSQL (search_vector, русская морфология)
            // с ранжированием по ts_rank; шаг 3 — LIKE, если и FTS недоступен (например, H2).
            var tsRankIds: List<java.util.UUID>? = null
            if (normalized.isNotBlank()) {
                val escaped = normalized.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                tsRankIds = runCatching {
                    exec("""
                        SELECT p.id FROM products p
                        WHERE p.is_active = TRUE
                          AND p.search_vector @@ websearch_to_tsquery('russian', ?)
                        ORDER BY ts_rank(p.search_vector, websearch_to_tsquery('russian', ?)) DESC
                        LIMIT 200
                    """.trimIndent(),
                        args = listOf(VarCharColumnType() to normalized, VarCharColumnType() to normalized),
                    ) { rs: java.sql.ResultSet ->
                        val ids = mutableListOf<java.util.UUID>()
                        while (rs.next()) ids.add(rs.getObject(1) as java.util.UUID)
                        ids
                    }
                }.getOrNull()
                if (tsRankIds != null) {
                    base = base.andWhere { ProductsTable.id inList tsRankIds }
                } else {
                    base = base.andWhere {
                        (ProductsTable.name.lowerCase() like "%$escaped%") or
                            (ProductsTable.description.lowerCase() like "%$escaped%")
                    }
                }
            }
            if (priceMin != null) {
                base = base.andWhere { coalesce(ProductsTable.discountPrice, ProductsTable.price) greaterEq priceMin }
            }
            if (priceMax != null) {
                base = base.andWhere { coalesce(ProductsTable.discountPrice, ProductsTable.price) lessEq priceMax }
            }
            val items: List<ProductSummaryDto>
            val totalItems: Int
            if (tsRankIds != null && tsRankIds.isNotEmpty()) {
                val tsList = tsRankIds
                val rankOrder = mutableMapOf<java.util.UUID, Int>()
                for (i in tsList.indices) {
                    rankOrder[tsList[i]] = i
                }
                val pageIds = tsList.drop(safePage * safeSize).take(safeSize)
                val pageBase = ProductsTable.selectAll().where { ProductsTable.id inList pageIds }
                val pageRows = pageBase.toList()
                val pageRecords = pageRows.toProductRecords()
                items = pageRecords.sortedBy { rankOrder[java.util.UUID.fromString(it.id)] ?: Int.MAX_VALUE }.map { it.toSummaryDto() }
                totalItems = tsList.size
            } else {
                val rows = base.orderBy(ProductsTable.rating to SortOrder.DESC)
                    .limit(safeSize).offset((safePage * safeSize).toLong())
                    .toList()
                val productRecords = rows.toProductRecords()
                items = productRecords.map { it.toSummaryDto() }
                totalItems = base.count().toInt()
            }
            val totalPages = if (totalItems == 0) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems)
        }
    }

    /**
     * Популярные товары: сортировка по количеству продаж за последние 30 дней
     * (по оплаченным и завершённым заказам), при равенстве — по счётчику sold_last_30_days.
     */
    suspend fun popularProducts(limit: Int): List<ProductSummaryDto> = withContext(Dispatchers.IO) {
        transaction {
            val limitSafe = limit.coerceIn(1, 50)
            val thirtyDaysAgo = Instant.now().minusSeconds(30L * 86400L)
                .truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val thirtyDaysAgoStr = java.time.format.DateTimeFormatter.ISO_INSTANT.format(thirtyDaysAgo)
            val productIds = exec("""
                SELECT p.id FROM products p
                LEFT JOIN (
                    SELECT oi.product_id, SUM(oi.quantity) AS total_qty
                    FROM order_items oi
                    INNER JOIN orders o ON o.id = oi.order_id
                    WHERE o.status IN ('COMPLETED', 'PAID')
                      AND o.created_at >= ?
                    GROUP BY oi.product_id
                ) s ON p.id = s.product_id
                WHERE p.is_active = TRUE
                ORDER BY COALESCE(total_qty, 0) DESC, p.sold_last_30_days DESC
                LIMIT ?
            """.trimIndent(),
                args = listOf(VarCharColumnType() to thirtyDaysAgoStr, IntegerColumnType() to limitSafe),
            ) { rs: java.sql.ResultSet ->
                val ids = mutableListOf<java.util.UUID>()
                while (rs.next()) ids.add(rs.getObject(1) as java.util.UUID)
                ids
            } ?: return@transaction emptyList<ProductSummaryDto>()
            val sortOrder = productIds.withIndex().associate { (index, uuid) -> uuid to index }
            ProductsTable.selectAll()
                .where { ProductsTable.id inList productIds }
                .toList()
                .toProductRecords()
                .sortedBy { sortOrder[java.util.UUID.fromString(it.id)] ?: Int.MAX_VALUE }
                .map { it.toSummaryDto() }
        }
    }
}
