package my.noveldokusha.scraper

import kotlinx.serialization.Serializable

/**
 * Плоская копия SourceInterface для кэширования на диск.
 */
@Serializable
data class SourceCacheEntry(
    val id: String,
    val name: String,
    val nameStrId: String,
    val baseUrl: String,
    val language: String? = null,
    val iconUrl: String? = null,
)
