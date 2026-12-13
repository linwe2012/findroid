package dev.jdtech.jellyfin.player.local.domain

enum class EpisodeAvailability {
    NOT_EPISODIC,
    LOADING,
    AVAILABLE,
    BOUNDARY,
    RETRY,
}

enum class EpisodeDirection(val offset: Int) {
    PREVIOUS(-1),
    NEXT(1),
}

/** Media3 supplies immutable singletons for setMediaItem. Always keep our own mutable queue. */
internal fun <T> MutableList<T>.replaceQueueWith(source: List<T>) {
    if (this === source) return
    clear()
    addAll(source)
}

internal data class QueueInsertion<T>(val index: Int, val item: T)

/** Inserts missing neighbors while keeping the current item between the previous and next items. */
internal fun <T, K> MutableList<T>.insertNeighborsAroundCurrent(
    currentIndex: Int,
    previous: T?,
    next: T?,
    keyOf: (T) -> K,
    // Commit to our mirror only after the backend has accepted the insertion.
    enqueue: (QueueInsertion<T>) -> Unit = {},
): List<QueueInsertion<T>> {
    if (currentIndex !in indices) return emptyList()

    val insertions = mutableListOf<QueueInsertion<T>>()
    val currentKey = keyOf(this[currentIndex])

    // Insert after the active item first. Inserting before it can shift MPV's current index
    // asynchronously, so using the player's index again in the same callback can misorder items.
    if (next != null && keyOf(next) != currentKey && none { keyOf(it) == keyOf(next) }) {
        val index = currentIndex + 1
        val insertion = QueueInsertion<T>(index, next)
        enqueue(insertion)
        add(index, next)
        insertions += insertion
    }

    if (
        previous != null && keyOf(previous) != currentKey && none { keyOf(it) == keyOf(previous) }
    ) {
        val insertion = QueueInsertion<T>(currentIndex, previous)
        enqueue(insertion)
        add(currentIndex, previous)
        insertions += insertion
    }

    return insertions
}

internal fun canSeekToNextMediaItem(
    mediaItemCount: Int,
    currentMediaItemIndex: Int,
    isPlayingAd: Boolean,
): Boolean =
    !isPlayingAd && currentMediaItemIndex >= 0 && currentMediaItemIndex < mediaItemCount - 1
