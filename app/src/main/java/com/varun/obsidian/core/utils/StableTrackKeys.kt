package com.varun.obsidian.core.utils

/** A track paired with a key that stays stable while the full list is filtered or reordered. */
internal data class KeyedTrack<T>(val item: T, val key: String)

/**
 * Assigns each track an identity based on its position among tracks sharing the same id in the
 * ORIGINAL list. Filtering a search query therefore never changes an item's key, which preserves
 * LazyColumn item state and avoids re-composing every row while typing.
 */
internal fun <T> keyedTracks(items: List<T>, idOf: (T) -> String): List<KeyedTrack<T>> {
    if (items.isEmpty()) return emptyList()
    val occurrences = HashMap<String, Int>(items.size)
    return items.map { item ->
        val base = idOf(item).ifBlank { "track" }
        val ordinal = occurrences.getOrDefault(base, 0)
        occurrences[base] = ordinal + 1
        KeyedTrack(item, if (ordinal == 0) base else "$base#$ordinal")
    }
}
