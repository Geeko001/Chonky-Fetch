package com.dm.app

private val knownExtensions = mapOf(
    "image/png" to ".png",
    "image/jpeg" to ".jpg",
    "image/jpg" to ".jpg",
    "image/webp" to ".webp",
    "image/gif" to ".gif",
    "image/bmp" to ".bmp",
    "image/svg+xml" to ".svg",
    "video/mp4" to ".mp4",
    "video/webm" to ".webm",
    "video/quicktime" to ".mov",
    "audio/mpeg" to ".mp3",
    "audio/mp3" to ".mp3",
    "audio/ogg" to ".ogg",
    "audio/wav" to ".wav",
    "application/pdf" to ".pdf",
    "application/zip" to ".zip",
    "application/gzip" to ".gz",
    "application/x-7z-compressed" to ".7z",
    "application/x-rar-compressed" to ".rar",
    "application/json" to ".json",
    "text/plain" to ".txt",
    "text/csv" to ".csv",
    "application/vnd.android.package-archive" to ".apk",
    "application/vnd.microsoft.portable-executable" to ".exe",
)

data class DownloadNameDecision(
    val name: String,
    val mimeType: String,
    val typeLabel: String,
    val warning: String?,
)

fun normalizeContentType(raw: String?): String {
    val value = raw.orEmpty().substringBefore(';').trim().lowercase()
    return if (value.contains('/') && value.length <= 128) value else "application/octet-stream"
}

fun isGenericContentType(raw: String?): Boolean {
    val mime = normalizeContentType(raw)
    return mime == "application/octet-stream" || mime == "binary/octet-stream"
}

private fun extensionOf(name: String): String? {
    val clean = name.trimEnd('.')
    val dot = clean.lastIndexOf('.')
    if (dot <= 0 || dot == clean.lastIndex) return null
    return clean.substring(dot).lowercase()
}

private fun replaceExtension(name: String, extension: String): String {
    val clean = name.trim().trimEnd('.')
    val dot = clean.lastIndexOf('.')
    val base = if (dot > 0) clean.substring(0, dot) else clean
    return (if (base.isBlank()) "download" else base) + extension
}

private fun labelForMime(mime: String): String = when (mime) {
    "image/png" -> "PNG image"
    "image/jpeg", "image/jpg" -> "JPEG image"
    "image/webp" -> "WebP image"
    "image/gif" -> "GIF image"
    "video/mp4" -> "MP4 video"
    "video/webm" -> "WebM video"
    "audio/mpeg", "audio/mp3" -> "MP3 audio"
    "application/pdf" -> "PDF document"
    "application/zip" -> "ZIP archive"
    "application/vnd.android.package-archive" -> "Android app (APK)"
    "application/octet-stream", "binary/octet-stream" -> "Unknown type"
    else -> mime.substringAfter('/').replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercase() }
}

fun chooseDownloadName(
    requestedName: String,
    serverName: String,
    fallbackName: String,
    rawContentType: String?,
): DownloadNameDecision {
    val mime = normalizeContentType(rawContentType)
    val expectedExtension = knownExtensions[mime]
    val requested = requestedName.trim()
    val server = serverName.trim()
    val fallback = fallbackName.trim().ifBlank { "download" }
    val baseName = requested.ifBlank { server.ifBlank { fallback } }
    val originalExtension = extensionOf(baseName)
    val finalName = if (expectedExtension != null) {
        replaceExtension(baseName, expectedExtension)
    } else {
        baseName.trimEnd('.').ifBlank { "download" }
    }
    val warning = if (expectedExtension != null && originalExtension != null && !originalExtension.equals(expectedExtension, true)) {
        if (requested.isNotBlank()) {
            "This is ${labelForMime(mime)}, so it will be saved as $expectedExtension."
        } else {
            "Server called this $originalExtension but it is actually a ${labelForMime(mime)}."
        }
    } else null
    return DownloadNameDecision(finalName, mime, labelForMime(mime), warning)
}
