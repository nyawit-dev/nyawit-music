package com.metrolist.shared.settings

internal val LyricsTextSizeRange = 10f..40f
private const val LYRICS_VIEW_SIZE_SCALE = 0.62f
private const val LYRICS_VIEW_MIN_SIZE_SP = 13f

internal fun zoomedLyricsTextSize(
    size: Float,
    zoom: Float,
): Float = if (zoom.isFinite() && zoom > 0f) (size * zoom).coerceIn(LyricsTextSizeRange) else size

internal fun scaledLyricsViewTextSize(
    size: Float,
    multiplier: Float = 1.0f,
): Float = (size * multiplier * LYRICS_VIEW_SIZE_SCALE).coerceAtLeast(LYRICS_VIEW_MIN_SIZE_SP)
