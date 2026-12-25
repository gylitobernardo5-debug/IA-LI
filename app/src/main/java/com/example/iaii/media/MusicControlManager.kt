package com.example.iaii.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

data class LocalAudioTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val contentUri: Uri
)

sealed interface LocalSearchResult {
    data class Tracks(val items: List<LocalAudioTrack>) : LocalSearchResult
    data class PermissionRequired(val permissionName: String, val message: String) : LocalSearchResult
    data class Error(val message: String) : LocalSearchResult
}

/**
 * Controlo real de música local (MediaStore autorizado + MediaPlayer)
 * e comandos multimédia/volume do Android (AudioManager).
 */
class MusicControlManager(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var player: MediaPlayer? = null
    private var playlist: List<LocalAudioTrack> = emptyList()
    private var currentIndex: Int = -1

    private val _currentTrack = MutableStateFlow<LocalAudioTrack?>(null)
    val currentTrack: StateFlow<LocalAudioTrack?> = _currentTrack.asStateFlow()

    private val _isPlayingLocal = MutableStateFlow(false)
    val isPlayingLocal: StateFlow<Boolean> = _isPlayingLocal.asStateFlow()

    fun requiredAudioPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    fun hasAudioReadPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            requiredAudioPermission()
        ) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun searchLocalAudio(query: String): LocalSearchResult = withContext(Dispatchers.IO) {
        if (!hasAudioReadPermission()) {
            return@withContext LocalSearchResult.PermissionRequired(
                permissionName = requiredAudioPermission(),
                message = "Autoriza a permissão de áudio/música nas Definições para procurar ficheiros locais no telemóvel."
            )
        }
        val clean = query.trim().lowercase()
        val tracks = mutableListOf<LocalAudioTrack>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        try {
            appContext.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val title = cursor.getString(titleCol).orEmpty().trim()
                    val artist = cursor.getString(artistCol).orEmpty().trim()
                    val duration = cursor.getLong(durationCol).coerceAtLeast(0L)
                    if (matchesQuery(title, artist, clean)) {
                        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        tracks.add(LocalAudioTrack(id, title.ifBlank { "Sem título" }, artist.ifBlank { "Desconhecido" }, duration, uri))
                    }
                    if (tracks.size >= 40) break
                }
            }
            LocalSearchResult.Tracks(tracks)
        } catch (e: SecurityException) {
            LocalSearchResult.PermissionRequired(
                requiredAudioPermission(),
                "Sem acesso autorizado aos ficheiros de música neste dispositivo."
            )
        } catch (e: Exception) {
            LocalSearchResult.Error("Falha ao consultar músicas locais: ${e.localizedMessage ?: "erro interno"}")
        }
    }

    fun playLocalTracks(tracks: List<LocalAudioTrack>, startIndex: Int = 0): String {
        if (tracks.isEmpty()) {
            return "Não encontrei músicas locais correspondentes."
        }
        playlist = tracks
        currentIndex = startIndex.coerceIn(0, tracks.lastIndex)
        return startCurrentTrack()
    }

    private fun startCurrentTrack(): String {
        val track = playlist.getOrNull(currentIndex) ?: return "Lista de reprodução vazia."
        releasePlayerOnly()
        return try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(appContext, track.contentUri)
                setOnCompletionListener {
                    if (currentIndex + 1 < playlist.size) {
                        currentIndex++
                        startCurrentTrack()
                    } else {
                        _isPlayingLocal.value = false
                    }
                }
                setOnErrorListener { _, _, _ ->
                    _isPlayingLocal.value = false
                    releasePlayerOnly()
                    true
                }
                prepare()
                start()
            }
            player = mp
            _currentTrack.value = track
            _isPlayingLocal.value = true
            "A reproduzir localmente: \"${track.title}\" (${track.artist})."
        } catch (e: Exception) {
            _isPlayingLocal.value = false
            releasePlayerOnly()
            "Não foi possível reproduzir \"${track.title}\": ${e.localizedMessage ?: "ficheiro inválido"}."
        }
    }

    fun pauseMedia(): String {
        val local = player
        return if (local != null && local.isPlaying) {
            local.pause()
            _isPlayingLocal.value = false
            "Música local em pausa."
        } else {
            val ok = sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            if (ok) "Pedi para pausar a música atual."
            else "Não foi possível controlar o leitor de música externo."
        }
    }

    fun resumeMedia(): String {
        val local = player
        return if (local != null && !local.isPlaying) {
            local.start()
            _isPlayingLocal.value = true
            "Música local retomada."
        } else {
            val ok = sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            if (ok) "Pedi para retomar a música atual."
            else "Não foi possível retomar o leitor de música externo."
        }
    }

    fun stopMedia(): String {
        val hadLocal = player != null
        if (hadLocal) {
            releasePlayerOnly()
            _currentTrack.value = null
            _isPlayingLocal.value = false
            return "Música local parada."
        }
        val ok = sendMediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
        return if (ok) "Pedi para parar a música."
        else "Não foi possível parar o leitor externo."
    }

    fun nextTrack(): String {
        if (playlist.isNotEmpty() && player != null) {
            currentIndex = (currentIndex + 1) % playlist.size
            return startCurrentTrack()
        }
        val ok = sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        return if (ok) "Passei para a próxima música."
        else "A aplicação atual não respondeu ao comando de próxima música."
    }

    fun previousTrack(): String {
        if (playlist.isNotEmpty() && player != null) {
            currentIndex = if (currentIndex - 1 < 0) playlist.lastIndex else currentIndex - 1
            return startCurrentTrack()
        }
        val ok = sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        return if (ok) "Voltei para a música anterior."
        else "A aplicação atual não respondeu ao comando de música anterior."
    }

    fun adjustVolume(increase: Boolean): String {
        val am = audioManager ?: return "Controlo de volume indisponível neste dispositivo."
        val dir = if (increase) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        return try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val pct = (current * 100) / max
            if (increase) "Aumentei o volume para cerca de $pct%."
            else "Diminuí o volume para cerca de $pct%."
        } catch (_: Exception) {
            "Não consegui alterar o volume do dispositivo."
        }
    }

    private fun sendMediaKey(keyCode: Int): Boolean {
        val am = audioManager ?: return false
        return try {
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun releasePlayerOnly() {
        val p = player
        player = null
        if (p != null) {
            try {
                p.stop()
            } catch (_: Exception) {
            }
            try {
                p.release()
            } catch (_: Exception) {
            }
        }
    }

    fun shutdown() {
        releasePlayerOnly()
        _currentTrack.value = null
        _isPlayingLocal.value = false
    }

    companion object {
        fun matchesQuery(title: String, artist: String, normalizedQuery: String): Boolean {
            if (normalizedQuery.isBlank()) return true
            val bag = "${title.lowercase()} ${artist.lowercase()}"
            if (bag.contains(normalizedQuery)) return true
            val tokens = normalizedQuery.split(Regex("\\s+")).filter { it.length >= 2 }
            return tokens.isNotEmpty() && tokens.all { bag.contains(it) }
        }
    }
}
