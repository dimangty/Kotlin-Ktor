package com.example.kursovikkmp.backend

import java.math.BigDecimal
import java.time.Instant
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.coalesce
import org.jetbrains.exposed.sql.transactions.transaction

internal class SearchService(private val catalogService: CatalogService) {
    suspend fun searchProducts(
        q: String,
        categoryId: String?,
        priceMin: BigDecimal?,
        priceMax: BigDecimal?,
        page: Int,
        size: Int,
    ): PageResponse<ProductSummaryDto> = withContext(Dispatchers.IO) {
        val normalized = q.trim().lowercase()
        transaction {
            val categoryFilter = categoryId?.let { catalogService.categoryWithDescendants(it) }
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            var base = ProductsTable.selectAll().where { ProductsTable.isActive eq true }
            if (categoryFilter != null) {
                val categoryUuids = categoryFilter.map { uuidFrom(it) }
                base = base.andWhere { ProductsTable.categoryId inList categoryUuids }
            }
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
                ORDER BY COALESCE(total_qty * 1000000 + CAST(p.sold_last_30_days AS BIGINT), CAST(p.sold_last_30_days AS BIGINT)) DESC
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
