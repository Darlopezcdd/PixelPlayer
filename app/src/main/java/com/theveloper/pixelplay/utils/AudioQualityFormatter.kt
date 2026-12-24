package com.theveloper.pixelplay.utils

import com.theveloper.pixelplay.data.model.Song
import java.util.Locale

object AudioQualityFormatter {

    fun formatBadge(song: Song): String? {
        val codec = detectCodec(song.mimeType, song.path)
        val sampleRateLabel = formatSampleRate(song.sampleRate)
        val bitrateLabel = formatBitrate(song.bitrate)

        val isLossless = codec in setOf("FLAC", "ALAC", "WAV", "AIFF", "DSD")
        return when {
            codec != null && isLossless && sampleRateLabel != null -> "$codec · $sampleRateLabel"
            codec != null && bitrateLabel != null -> "$codec · $bitrateLabel"
            codec != null && sampleRateLabel != null -> "$codec · $sampleRateLabel"
            codec != null -> codec
            bitrateLabel != null -> bitrateLabel
            else -> null
        }
    }

    internal fun detectCodec(mimeType: String?, path: String?): String? {
        val m = mimeType?.lowercase(Locale.US).orEmpty()
        val ext = path?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
        return when {
            m.contains("flac") || ext == "flac" -> "FLAC"
            m.contains("alac") || ext == "alac" -> "ALAC"
            m.contains("opus") || ext == "opus" -> "OPUS"
            m.contains("vorbis") || ext == "ogg" -> "OGG"
            m.contains("wav") || m.contains("x-wav") || ext == "wav" -> "WAV"
            m.contains("aiff") || ext == "aif" || ext == "aiff" -> "AIFF"
            m.contains("dsf") || ext == "dsf" || ext == "dff" -> "DSD"
            m.contains("aac") || m.contains("mp4") || ext == "m4a" || ext == "aac" -> "AAC"
            m.contains("mpeg") || m.contains("mp3") || ext == "mp3" -> "MP3"
            else -> null
        }
    }

    internal fun formatSampleRate(sampleRateHz: Int?): String? {
        if (sampleRateHz == null || sampleRateHz <= 0) return null
        val khz = sampleRateHz / 1000.0
        return if (sampleRateHz % 1000 == 0) {
            "${sampleRateHz / 1000} kHz"
        } else {
            String.format(Locale.US, "%.1f kHz", khz)
        }
    }

    internal fun formatBitrate(bitrate: Int?): String? {
        if (bitrate == null || bitrate <= 0) return null
        val kbps = if (bitrate > 10_000) bitrate / 1000 else bitrate
        if (kbps <= 0) return null
        return "$kbps kbps"
    }
}
