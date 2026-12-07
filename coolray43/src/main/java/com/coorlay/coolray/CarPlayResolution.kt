package com.coorlay.coolray

import kotlin.math.min

/** Pixel sizes, independent of density. Keep the factory size as an explicit fallback. */
internal object CarPlayResolution {
    data class Size(val width: Int, val height: Int) {
        init { require(width > 0 && height > 0) }
        override fun toString() = "${width}x$height"
    }
    data class Selection(val viewport: Size, val base: Size, val video: Size,
        val automatic: Boolean, val reduced: Boolean) {
        fun diagnostic() = "DISPLAY viewport=$viewport mode=${if (automatic) "auto" else "fixed"} " +
            "base=$base video=$video reduced=$reduced limit=$MAX_WIDTH" + "x$MAX_HEIGHT fps=30"
    }

    val FACTORY = Size(1920, 720)
    // Do not request a 4K stream from the API-18 media backend. A decoder may still
    // need the reduced-load option; this is a request ceiling, not a capability claim.
    const val MAX_WIDTH = 1920
    const val MAX_HEIGHT = 1080

    fun select(width: Int, height: Int, automatic: Boolean = true, reduced: Boolean = false,
        zoom: String? = null): Selection {
        val viewport = if (width >= 2 && height >= 2) Size(width, height) else FACTORY
        val requested = if (!automatic) FACTORY else when (zoom) {
            "small" -> Size(1920, 640)
            "large" -> Size(1440, 480)
            "medium" -> viewport
            else -> viewport
        }
        val factor = min(1.0, min(MAX_WIDTH.toDouble() / requested.width, MAX_HEIGHT.toDouble() / requested.height))
        val base = scaled(requested, factor)
        val video = if (reduced) scaled(base, 27.0 / 40.0) else base
        return Selection(viewport, base, video, automatic, reduced)
    }

    /** Fit the frozen session canvas into the current window without stretching. */
    fun fit(viewport: Size, video: Size, zoom: Float = 1f): Size {
        val width = min(viewport.width.toLong(), viewport.height.toLong() * video.width / video.height)
            .coerceAtLeast(1).toInt()
        val height = min(viewport.height.toLong(), width.toLong() * video.height / video.width)
            .coerceAtLeast(1).toInt()
        val zoomedWidth = (width * zoom).toInt().coerceAtLeast(1)
        val zoomedHeight = (height * zoom).toInt().coerceAtLeast(1)
        return Size(zoomedWidth, zoomedHeight)
    }

    private fun scaled(size: Size, factor: Double) = Size(even(size.width * factor), even(size.height * factor))
    private fun even(value: Double) = (value.toInt() / 2 * 2).coerceAtLeast(2)
}
