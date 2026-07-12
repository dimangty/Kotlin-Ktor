package com.example.kursovikkmp.backend

import org.slf4j.LoggerFactory
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/**
 * Генератор мок-изображений товаров: PNG 640x480 с градиентом и названием,
 * цвет детерминированно выводится из имени файла. Результат кэшируется в памяти;
 * при сбое java.awt возвращается минимальный однопиксельный PNG.
 */
internal object MockImages {
    private val logger = LoggerFactory.getLogger(MockImages::class.java)
    // Минимальный валидный PNG 1x1 — запасной вариант при сбое генерации.
    private val fallbackPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53,
        0xDE.toByte(), 0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41,
        0x54, 0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(),
        0xC0.toByte(), 0x00, 0x00, 0x00, 0x03, 0x00, 0x01, 0x6F,
        0x9D.toByte(), 0x4A, 0x57, 0x00, 0x00, 0x00, 0x00, 0x49,
        0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
    )

    private val cache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    fun productPng(name: String): ByteArray =
        cache.computeIfAbsent(name) {
            runCatching { generateProductPng(it) }.getOrElse { e ->
                logger.warn("java.awt image generation failed, using fallback PNG: ${e.message}", e)
                fallbackPng
            }
        }

    private fun generateProductPng(name: String): ByteArray {
        val hue = (name.hashCode().and(0x7FFFFFFF).toFloat() / Int.MAX_VALUE.toFloat() * 0.66f) % 1f
        val color1 = Color.getHSBColor(hue, 0.12f, 0.95f)
        val color2 = Color.getHSBColor(hue, 0.20f, 0.82f)
        val accent = Color.getHSBColor(hue, 0.55f, 0.35f)
        val image = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.paint = GradientPaint(0f, 0f, color1, 640f, 480f, color2)
            graphics.fillRect(0, 0, 640, 480)
            graphics.color = accent
            graphics.fillRoundRect(96, 84, 448, 312, 36, 36)
            val textColor = if (hue < 0.5f) color2.darker() else color1.darker()
            graphics.color = textColor
            graphics.font = Font(Font.SANS_SERIF, Font.BOLD, 42)
            val displayName = name.substringBeforeLast('.').take(20)
            graphics.drawString(displayName, 180, 356)
            graphics.font = Font(Font.SANS_SERIF, Font.PLAIN, 24)
            graphics.drawString("ShopKMP", 260, 390)
        } finally {
            graphics.dispose()
        }
        ByteArrayOutputStream().use { output ->
            ImageIO.write(image, "png", output)
            return output.toByteArray()
        }
    }
}
