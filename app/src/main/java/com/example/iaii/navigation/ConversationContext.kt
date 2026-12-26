package com.example.iaii.navigation

/**
 * Mantém contexto conversacional leve entre comandos consecutivos para resolver
 * referências como "essa música", "essa aplicação", "continua", "volta", "faz outra vez".
 */
data class ConversationContext(
    val lastArtist: String? = null,
    val lastSong: String? = null,
    val lastMusicQuery: String? = null,
    val lastAppLabel: String? = null,
    val lastAppPackage: String? = null,
    val lastSearchQuery: String? = null,
    val lastCommandText: String? = null,
    val previousAppPackage: String? = null,
    val previousCommandText: String? = null,
    val awaitingMusicArtist: Boolean = false
) {
    fun withApp(label: String?, packageName: String?): ConversationContext {
        if (label.isNullOrBlank() && packageName.isNullOrBlank()) return this
        val movedPrev = if (!lastAppPackage.isNullOrBlank() && lastAppPackage != packageName) {
            lastAppPackage
        } else {
            previousAppPackage
        }
        return copy(
            previousAppPackage = movedPrev,
            lastAppLabel = label?.takeIf { it.isNotBlank() } ?: lastAppLabel,
            lastAppPackage = packageName?.takeIf { it.isNotBlank() } ?: lastAppPackage
        )
    }

    fun withMusic(query: String, artist: String? = null, song: String? = null): ConversationContext {
        val clean = query.trim()
        if (clean.isBlank()) return this
        return copy(
            lastMusicQuery = clean,
            lastArtist = artist?.takeIf { it.isNotBlank() } ?: lastArtist,
            lastSong = song?.takeIf { it.isNotBlank() } ?: lastSong,
            awaitingMusicArtist = false
        )
    }

    fun withAwaitingMusicArtist(awaiting: Boolean): ConversationContext =
        copy(awaitingMusicArtist = awaiting)

    fun withSearch(query: String): ConversationContext {
        val clean = query.trim()
        if (clean.isBlank()) return this
        return copy(lastSearchQuery = clean)
    }

    fun withCommand(raw: String): ConversationContext {
        val clean = raw.trim()
        if (clean.isBlank()) return this
        val movedPrev = if (!lastCommandText.isNullOrBlank() && lastCommandText != clean) {
            lastCommandText
        } else {
            previousCommandText
        }
        return copy(
            previousCommandText = movedPrev,
            lastCommandText = clean
        )
    }

    fun resolveMusicReference(): String? = lastMusicQuery ?: lastSong ?: lastArtist
    fun resolveAppReference(): String? = lastAppLabel ?: lastSearchQuery
}
