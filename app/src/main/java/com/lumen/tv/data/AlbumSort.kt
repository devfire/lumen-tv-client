package com.lumen.tv.data

/** Album picker order; persisted by name in [Session]. */
enum class AlbumSort(val label: String) {
    Title("Title A–Z"),
    CreatedAsc("Oldest first"),
    CreatedDesc("Newest first"),
    ;

    fun next(): AlbumSort = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromWire(value: String?): AlbumSort = entries.firstOrNull { it.name == value } ?: Title
    }
}
