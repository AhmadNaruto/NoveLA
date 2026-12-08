package my.noveldokusha.scraper

import android.content.Context

internal data class BundledDatabaseSpec(
    val id: String,
    val name: String,
    val version: String,
    val language: String,
    val iconUrl: String,
    val assetPath: String,
)

internal object BundledDatabases {
    val entries: List<BundledDatabaseSpec> = listOf(
        BundledDatabaseSpec(
            id = "novel_updates",
            name = "Novel Updates",
            version = "1.0.0",
            language = "en",
            iconUrl = "https://raw.githubusercontent.com/HnDK0/external-sources/main/icons/novelupdates.png",
            assetPath = "lua_databases/novel_updates.lua",
        ),
        BundledDatabaseSpec(
            id = "baka_updates",
            name = "Baka-Updates",
            version = "1.0.0",
            language = "en",
            iconUrl = "https://raw.githubusercontent.com/HnDK0/external-sources/main/icons/manga-updates.png",
            assetPath = "lua_databases/baka_updates.lua",
        ),
    )

    private val byId = entries.associateBy { it.id }

    fun findById(id: String): BundledDatabaseSpec? = byId[id]

    fun readAssetCode(context: Context, spec: BundledDatabaseSpec): String? =
        runCatching {
            context.assets.open(spec.assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
}
