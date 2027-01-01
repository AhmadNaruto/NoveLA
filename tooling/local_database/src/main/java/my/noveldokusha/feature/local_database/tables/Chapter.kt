package my.noveldokusha.feature.local_database.tables

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    indices = [
        Index(value = ["bookUrl", "position"]),
        Index(value = ["bookUrl", "read"]),
    ]
)
data class Chapter(
    val title: String,
    @PrimaryKey val url: String,
    val bookUrl: String,
    val position: Int,
    val read: Boolean = false,
    val lastReadPosition: Int = 0,
    val lastReadOffset: Int = 0,
    /** Дата публикации главы (unix epoch, секунды); null — неизвестна. */
    val uploaded: Long? = null,
    /** Сезон/том (поле volume из Lua-плагина); null — неизвестен. */
    val volume: String? = null,
)