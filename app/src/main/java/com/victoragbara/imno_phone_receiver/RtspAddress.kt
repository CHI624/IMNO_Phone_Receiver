package com.victoragbara.imno_phone_receiver

import java.net.URI

/** Small, Android-independent validation helper for user-entered RTSP addresses. */
internal object RtspAddress {
    fun normalize(input: String): String? {
        val raw = input.trim()
        if (raw.isEmpty() || raw.any { it.isWhitespace() }) return null

        val candidate = if (raw.startsWith("rtsp://", ignoreCase = true)) {
            raw
        } else {
            // Do not silently convert a different explicit scheme (for example http://).
            if (raw.contains("://")) return null
            "rtsp://$raw"
        }

        return try {
            val uri = URI(candidate)
            val explicitPort = uri.port
            if (!uri.scheme.equals("rtsp", ignoreCase = true)) return null
            if (uri.host.isNullOrBlank()) return null
            if (explicitPort == 0 || explicitPort > 65535 || explicitPort < -1) return null
            uri.toASCIIString()
        } catch (_: Exception) {
            null
        }
    }
}
