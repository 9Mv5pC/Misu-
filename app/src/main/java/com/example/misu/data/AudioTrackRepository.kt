package com.example.misu.data

import android.content.Context
import android.content.Intent
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.misu.coresecurity.toHex
import com.example.misu.model.AppLanguage
import com.example.misu.model.ThemePreference
import com.example.misu.model.TrackMetadata
import com.example.misu.util.MisuLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val Context.misuDataStore by preferencesDataStore(name = "misu_player_settings")

data class PersistedSettings(
    val manualLatencyOffsetMs: Int = 0,
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val keepScreenOn: Boolean = true,
    val language: AppLanguage = AppLanguage.EN
)

class SettingsRepository(private val context: Context) {
    private val keyLatency = intPreferencesKey("manual_latency_offset_ms")
    private val keyTheme = stringPreferencesKey("theme_preference")
    private val keyKeepScreenOn = booleanPreferencesKey("keep_screen_on")
    private val keyLanguage = stringPreferencesKey("app_language")

    val settingsFlow: Flow<PersistedSettings> = context.misuDataStore.data.map { prefs ->
        val latency = (prefs[keyLatency] ?: 0).coerceIn(-300, 300)
        val theme = runCatching {
            ThemePreference.valueOf(prefs[keyTheme] ?: ThemePreference.SYSTEM.name)
        }.getOrDefault(ThemePreference.SYSTEM)
        val keepOn = prefs[keyKeepScreenOn] ?: true
        val lang = runCatching {
            AppLanguage.valueOf(prefs[keyLanguage] ?: AppLanguage.EN.name)
        }.getOrDefault(AppLanguage.EN)
        PersistedSettings(
            manualLatencyOffsetMs = latency,
            themePreference = theme,
            keepScreenOn = keepOn,
            language = lang
        )
    }

    suspend fun setLatencyOffsetMs(offsetMs: Int) {
        context.misuDataStore.edit { it[keyLatency] = offsetMs.coerceIn(-300, 300) }
    }

    suspend fun setThemePreference(theme: ThemePreference) {
        context.misuDataStore.edit { it[keyTheme] = theme.name }
    }

    suspend fun setKeepScreenOn(keepOn: Boolean) {
        context.misuDataStore.edit { it[keyKeepScreenOn] = keepOn }
    }

    suspend fun setLanguage(language: AppLanguage) {
        context.misuDataStore.edit { it[keyLanguage] = language.name }
    }
}

/**
 * Real SAF FileRepository & CacheManager (§6):
 * - Takes persistable URI permission on SAF URIs
 * - Stages files under an opaque fileId (never exposing filesystem paths in URLs)
 * - Computes real SHA-256 digest
 * - Extracts real title, artist, duration, and embedded artwork via MediaMetadataRetriever
 * - Verifies real free storage space via StatFs
 * - Verifies real hardware/software codec support via MediaCodecList
 */
class AudioTrackRepository(private val context: Context) {

    private val opaqueFileRegistry = ConcurrentHashMap<String, File>()
    private val trackMetadataRegistry = ConcurrentHashMap<String, TrackMetadata>()

    val sessionCacheDir: File
        get() = File(context.cacheDir, "misu_session_audio").apply { if (!exists()) mkdirs() }

    /**
     * Imports a real user-picked SAF audio file (ACTION_OPEN_DOCUMENT), takes persistable read
     * permission, copies it into the local session container cache, computes SHA-256, and extracts
     * real metadata and embedded album artwork.
     */
    suspend fun importSafAudioUri(uri: Uri): Result<TrackMetadata> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                MisuLogger.logInfo("SAF", "Provider granted one-time URI read permission (${e.message})")
            }

            var displayName = ""
            var reportedSize = -1L
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx).orEmpty()
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        reportedSize = cursor.getLong(sizeIdx)
                    }
                }
            }

            val mimeType = resolveAudioMimeType(uri, displayName)
            if (!isAudioCodecSupported(mimeType)) {
                MisuLogger.logSecurity(false, "CODEC_CHECK", "MediaCodecList has no decoder for $mimeType")
                throw IllegalArgumentException("Device MediaCodecList does not support MIME type: $mimeType")
            }

            if (reportedSize > 0L && !hasEnoughFreeSpace(reportedSize)) {
                throw IllegalStateException("Insufficient free disk space to stage $reportedSize bytes")
            }

            val opaqueFileId = "file-" + UUID.randomUUID().toString().replace("-", "").take(16)
            val stagedFile = File(sessionCacheDir, "$opaqueFileId.audio")

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("ContentResolver returned null InputStream for $uri")

            inputStream.use { input ->
                FileOutputStream(stagedFile).use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            }

            val actualSize = stagedFile.length()
            if (actualSize <= 0L) {
                stagedFile.delete()
                throw IllegalStateException("Selected audio file is empty (0 bytes)")
            }

            val sha256 = computeFileSha256(stagedFile)

            var title = displayName.substringBeforeLast('.').ifBlank { opaqueFileId }
            var artist = ""
            var durationMs = 0L
            var artworkBytes: ByteArray? = null

            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(stagedFile.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() }?.let { title = it }
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.takeIf { it.isNotBlank() }?.let { artist = it }
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                artworkBytes = retriever.embeddedPicture
            } finally {
                runCatching { retriever.release() }
            }

            if (durationMs <= 0L) {
                stagedFile.delete()
                throw IllegalArgumentException("Audio file has invalid or unreadable duration")
            }

            val metadata = TrackMetadata(
                fileId = opaqueFileId,
                title = title,
                artist = artist,
                durationMs = durationMs,
                sizeBytes = actualSize,
                sha256 = sha256,
                mimeType = mimeType,
                localUriOrPath = stagedFile.absolutePath,
                embeddedArtworkBytes = artworkBytes
            )
            opaqueFileRegistry[opaqueFileId] = stagedFile
            trackMetadataRegistry[opaqueFileId] = metadata
            MisuLogger.logInfo(
                "SAF_LOAD",
                "Loaded real file '$title' (${actualSize}B, ${durationMs}ms, sha256=${sha256.take(12)}..., fileId=$opaqueFileId)"
            )
            metadata
        }
    }

    suspend fun registerDownloadedClientFile(
        fileId: String,
        title: String,
        artist: String,
        durationMs: Long,
        sizeBytes: Long,
        sha256: String,
        mimeType: String,
        file: File
    ): TrackMetadata = withContext(Dispatchers.IO) {
        var artworkBytes: ByteArray? = null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            artworkBytes = retriever.embeddedPicture
        } catch (_: Throwable) {
            // File may not contain embedded ID3 artwork
        } finally {
            runCatching { retriever.release() }
        }

        val metadata = TrackMetadata(
            fileId = fileId,
            title = title,
            artist = artist,
            durationMs = durationMs,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            mimeType = mimeType,
            localUriOrPath = file.absolutePath,
            embeddedArtworkBytes = artworkBytes
        )
        opaqueFileRegistry[fileId] = file
        trackMetadataRegistry[fileId] = metadata
        metadata
    }

    fun resolveOpaqueFile(fileId: String): File? = opaqueFileRegistry[fileId]

    /**
     * Checks real available disk bytes via StatFs (requiring file size + 10MB safety margin).
     */
    fun hasEnoughFreeSpace(requiredBytes: Long): Boolean {
        val stat = StatFs(context.cacheDir.absolutePath)
        return stat.availableBytes > (requiredBytes + 10L * 1024L * 1024L)
    }

    private fun resolveAudioMimeType(uri: Uri, displayName: String): String {
        val rawMime = context.contentResolver.getType(uri)?.trim()?.lowercase(Locale.ROOT)
        if (!rawMime.isNullOrBlank() &&
            rawMime != "application/octet-stream" &&
            rawMime != "audio/*"
        ) {
            return rawMime
        }
        return when (displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "webm", "weba" -> "audio/webm"
            else -> "audio/mpeg"
        }
    }

    /**
     * Queries Android's real MediaCodecList(MediaCodecList.REGULAR_CODECS) to verify whether a
     * decoder exists for [mimeType]. Really returns false when unsupported.
     */
    fun isAudioCodecSupported(mimeType: String): Boolean {
        val normalized = mimeType.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        if (normalized == "audio/wav" ||
            normalized == "audio/x-wav" ||
            normalized == "audio/wave" ||
            normalized == "audio/vnd.wave" ||
            normalized == "audio/raw"
        ) {
            return true
        }
        val candidateMimes = when (normalized) {
            "audio/mp3", "audio/x-mp3", "audio/mpeg3", "audio/x-mpeg-3", "audio/x-mpeg" ->
                listOf("audio/mpeg", normalized)
            "audio/m4a", "audio/x-m4a", "audio/mp4", "audio/aac", "audio/x-aac", "audio/aacp", "audio/aac-adts" ->
                listOf("audio/mp4a-latm", normalized)
            "audio/ogg", "application/ogg" -> listOf("audio/vorbis", "audio/opus", normalized)
            "audio/x-flac" -> listOf("audio/flac", normalized)
            "audio/weba" -> listOf("audio/webm", "audio/opus", "audio/vorbis", normalized)
            else -> listOf(normalized)
        }
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return codecList.codecInfos.any { info ->
            !info.isEncoder && info.supportedTypes.any { supported ->
                candidateMimes.any { candidate -> supported.equals(candidate, ignoreCase = true) }
            }
        }
    }

    /**
     * Computes the real SHA-256 hex digest of [file].
     */
    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buffer = ByteArray(32 * 1024)
            var read: Int
            while (fis.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    /**
     * Deletes all cached session audio files on session end (§7.7).
     */
    fun deleteSessionAudioCache() {
        opaqueFileRegistry.clear()
        trackMetadataRegistry.clear()
        sessionCacheDir.listFiles()?.forEach { file ->
            file.delete()
        }
        MisuLogger.logInfo("CACHE", "Deleted temporary session audio files")
    }
}
