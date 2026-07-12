package com.example.kursovikkmp.backend

import io.ktor.http.HttpStatusCode
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.avg
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.innerJoin
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/** Сервис отзывов: просмотр, создание (только после покупки) и удаление с пересчётом рейтинга. */
internal class ReviewService {
    /** Постраничный список отзывов активного товара, новые — первыми. */
    suspend fun getReviews(productId: String, page: Int, size: Int): PageResponse<ReviewDto> = withContext(Dispatchers.IO) {
        transaction {
            activeProduct(productId)
            val safePage = page.coerceAtLeast(0)
            val safeSize = size.coerceIn(1, 100)
            val query = ReviewsTable.selectAll().where { ReviewsTable.productId eq uuidFrom(productId) }
            val totalItems = query.count()
            val sorted = query.orderBy(ReviewsTable.createdAt to SortOrder.DESC)
                .limit(safeSize).offset((safePage * safeSize).toLong()).toList()
            val userIds = sorted.map { it[ReviewsTable.userId] }.distinct()
            val userNames = UsersTable.selectAll()
                .where { UsersTable.id inList userIds }
                .associate { it[UsersTable.id] to it[UsersTable.fullName] }
            val items = sorted.map { row ->
                ReviewDto(
                    id = row[ReviewsTable.id].toString(),
                    userId = row[ReviewsTable.userId].toString(),
                    authorName = userNames[row[ReviewsTable.userId]] ?: "Unknown",
                    productId = productId,
                    rating = row[ReviewsTable.rating],
                    text = row[ReviewsTable.text],
                    createdAt = row[ReviewsTable.createdAt].toString(),
                )
            }
            val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / safeSize).toInt()
            PageResponse(items, safePage, safeSize, totalPages, totalItems.toInt())
        }
    }

    /**
     * Создание отзыва. Требования: рейтинг 1–5, текст до 2000 символов,
     * один отзыв на товар от пользователя и завершённый (COMPLETED) заказ с этим товаром.
     * После создания пересчитывается средний рейтинг товара.
     */
    suspend fun createReview(userId: String, productId: String, request: CreateReviewRequest): ReviewDto = withContext(Dispatchers.IO) {
        if (request.rating !in 1..5 || request.text.length > 2000) {
            throw ApiException(HttpStatusCode.BadRequest, "VALIDATION_ERROR", "Invalid review")
        }
        transaction {
            val productRow = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!productRow[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.BadRequest, "PRODUCT_INACTIVE", "Product is not available")
            }
            val existing = ReviewsTable.selectAll().where {
                (ReviewsTable.userId eq uuidFrom(userId)) and (ReviewsTable.productId eq uuidFrom(productId))
            }.singleOrNull()
            if (existing != null) {
                throw ApiException(HttpStatusCode.Conflict, "REVIEW_EXISTS", "Review already exists")
            }
            val hasCompletedOrder = (OrderItemsTable innerJoin OrdersTable)
                .select(OrderItemsTable.id)
                .where {
                    (OrdersTable.userId eq uuidFrom(userId)) and
                        (OrdersTable.status eq OrderStatus.COMPLETED.name) and
                        (OrderItemsTable.productId eq uuidFrom(productId))
                }
                .any()
            if (!hasCompletedOrder) {
                throw ApiException(HttpStatusCode.Forbidden, "PURCHASE_REQUIRED", "Completed purchase is required")
            }
            val reviewId = uuid()
            ReviewsTable.insert {
                it[ReviewsTable.id] = uuidFrom(reviewId)
                it[ReviewsTable.userId] = uuidFrom(userId)
                it[ReviewsTable.productId] = uuidFrom(productId)
                it[ReviewsTable.rating] = request.rating
                it[ReviewsTable.text] = request.text.trim()
                it[ReviewsTable.createdAt] = nowInstant()
            }
            recalculateRating(productId)
            val user = requireUserById(userId)
            ReviewDto(reviewId, userId, user.fullName, productId, request.rating, request.text.trim(), now())
        }
    }

    /** Удаление отзыва автором или администратором с пересчётом рейтинга товара. */
    suspend fun deleteReview(user: UserRecord, reviewId: String) = withContext(Dispatchers.IO) {
        transaction {
            val row = ReviewsTable.selectAll().where { ReviewsTable.id eq uuidFrom(reviewId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "REVIEW_NOT_FOUND", "Review not found")
            if (row[ReviewsTable.userId].toString() != user.id && !user.isAdmin) {
                throw ApiException(HttpStatusCode.Forbidden, "REVIEW_FORBIDDEN", "Review belongs to another user")
            }
            val productId = row[ReviewsTable.productId].toString()
            ReviewsTable.deleteWhere { ReviewsTable.id eq uuidFrom(reviewId) }
            recalculateRating(productId)
        }
    }

    private fun activeProduct(productId: String): ProductRecord {
        return transaction {
            val row = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            if (!row[ProductsTable.isActive]) {
                throw ApiException(HttpStatusCode.NotFound, "PRODUCT_NOT_FOUND", "Product not found")
            }
            row.toProductRecord()
        }
    }

    /** Пересчитывает рейтинг товара как среднее по всем его отзывам (null, если отзывов нет). */
    private fun recalculateRating(productId: String) {
        val productRow = ProductsTable.selectAll().where { ProductsTable.id eq uuidFrom(productId) }.singleOrNull() ?: return
        val avgRating = ReviewsTable.select(ReviewsTable.rating.avg())
            .where { ReviewsTable.productId eq uuidFrom(productId) }
            .single()[ReviewsTable.rating.avg()]?.toDouble()
        ProductsTable.update({ ProductsTable.id eq uuidFrom(productId) }) {
            it[ProductsTable.rating] = avgRating
        }
    }

    private fun requireUserById(userId: String): UserRecord =
        UsersTable.selectAll().where { UsersTable.id eq uuidFrom(userId) }.singleOrNull()?.toUserRecord()
            ?: throw ApiException(HttpStatusCode.Unauthorized, "INVALID_TOKEN", "User not found")
}
