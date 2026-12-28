package com.dm.app

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** One candidate found by the generic page scan. */
data class PageLink(
    val url: String,
    val name: String,
    val typeLabel: String,
    val size: Long = -1L,
    val resumable: Boolean = false,
)

/** Result of a generic public-page HTML scan; refusal is shown verbatim when non-null. */
data class PageScanResult(
    val pageUrl: String,
    val files: List<PageLink> = emptyList(),
    val other: List<PageLink> = emptyList(),
    val refusal: String? = null,
    val streamLinksSkipped: Int = 0,
)

/**
 * Generic HTTPS page scan (M4A): reads HTML, collects ordinary links and media src
 * attributes, resolves relative URLs, dedupes and caps results. No per-site scrapers,
 * no platform extraction, no bot-check or login bypass, no HLS/DASH stitching.
 */
object LinkFinder {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_PAGE_BYTES = 5 * 1024 * 1024
    private const val MAX_REDIRECTS = 5
    private const val MAX_LINKS = 50
    private const val MAX_PROBES = 6

    private val fileExtensions = setOf(
        "mp4", "mkv", "webm", "mov", "avi", "m4v", "flv", "wmv", "mpeg", "mpg", "3gp",
        "mp3", "m4a", "ogg", "wav", "flac", "aac", "opus", "mid", "midi",
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "svg", "tif", "tiff", "heic",
        "pdf", "epub", "mobi", "azw3", "cbr", "cbz", "txt", "csv", "json", "xml", "log",
        "zip", "rar", "7z", "gz", "tgz", "tar", "xz", "zst", "bz2",
        "apk", "ipa", "exe", "dmg", "iso", "deb", "rpm", "msi", "bin", "img",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp",
        "jar", "dll", "so", "whl", "crx", "xpi", "sqlite", "db", "sql", "parquet", "avro",
        "yaml", "yml", "toml", "ini", "conf", "sh", "py",
    )
    private val streamExtensions = setOf("m3u8", "mpd")
    private val extensionLabels = mapOf(
        "mp4" to "MP4 video", "mkv" to "MKV video", "webm" to "WebM video", "mov" to "MOV video",
        "avi" to "AVI video", "mp3" to "MP3 audio", "m4a" to "M4A audio", "ogg" to "OGG audio",
        "wav" to "WAV audio", "flac" to "FLAC audio", "png" to "PNG image", "jpg" to "JPEG image",
        "jpeg" to "JPEG image", "webp" to "WebP image", "gif" to "GIF image", "pdf" to "PDF document",
        "epub" to "EPUB book", "zip" to "ZIP archive", "rar" to "RAR archive", "7z" to "7Z archive",
        "apk" to "Android app (APK)", "exe" to "Windows app (EXE)", "iso" to "Disk image (ISO)",
        "txt" to "Text file", "csv" to "CSV file", "json" to "JSON file",
    )
    private val blockedPageMarkers = listOf(
        "just a moment", "checking your browser", "verify you are human",
        "are you a robot", "enable javascript and cookies", "captcha",
        "access denied", "sign in to continue", "log in to download",
        "please log in", "authentication required", "bot detection",
    )
    private val linkPattern = Regex(
        """<(?:a|video|audio|source)\b[^>]*?(?:href|src)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val entityPattern = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|quot|apos|lt|gt|nbsp);")

    /** Entry point: fetch one public HTTPS page and return its two link buckets. */
    fun scan(rawInput: String): PageScanResult {
        val initial = normalizePageUrl(rawInput)
            ?: return PageScanResult(rawInput, refusal = "Enter a public https:// page link to scan.")
        val platform = SourceAdapterRegistry.resolve(initial)
        if (platform is SourceDecision.UnsupportedPage || platform is SourceDecision.InvalidUrl) {
            val msg = when (platform) {
                is SourceDecision.UnsupportedPage -> platform.message
                is SourceDecision.InvalidUrl -> platform.message
                else -> "That link cannot be scanned."
            }
            return PageScanResult(initial, refusal = msg)
        }
        var current = initial
        for (hop in 0..MAX_REDIRECTS) {
            if (!isPublicHttps(current)) {
                return PageScanResult(initial, refusal = "Chonku only scans public HTTPS pages.")
            }
            val connection = try {
                URL(current).openConnection() as HttpsURLConnection
            } catch (_: Exception) {
                return PageScanResult(initial, refusal = "Could not open that page. Check the link and try again.")
            }
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            connection.setRequestProperty("User-Agent", "ChonkyFetch/0.1 (generic link scan)")
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location").orEmpty()
                    val next = resolve(current, location) ?: return PageScanResult(
                        initial, refusal = "That page redirected to an unsupported link."
                    )
                    if (hop == MAX_REDIRECTS) {
                        return PageScanResult(initial, refusal = "That page redirected too many times.")
                    }
                    current = next
                    continue
                }
                if (code != 200) {
                    return PageScanResult(
                        initial,
                        refusal = "That page answered with HTTP $code. Paste a direct file link instead.",
                    )
                }
                val contentType = connection.contentType.orEmpty().lowercase(Locale.ROOT)
                if (!contentType.contains("text/html") && !contentType.contains("application/xhtml")) {
                    return PageScanResult(
                        initial,
                        refusal = "That link is a file, not a webpage. Use Check link to fetch it.",
                    )
                }
                val html = readCapped(connection)
                if (looksLikeGate(html)) {
                    return PageScanResult(
                        initial,
                        refusal = "This page asks for a browser check or sign-in. Chonku does not bypass those; paste a direct file link instead.",
                    )
                }
                return extractLinks(initial, html)
            } catch (_: Exception) {
                return PageScanResult(initial, refusal = "Could not read that page within 15 seconds.")
            } finally {
                try { connection.disconnect() } catch (_: Exception) { }
            }
        }
        return PageScanResult(initial, refusal = "That page redirected too many times.")
    }

    /** Lazy enrichment of one candidate using the existing probe path. */
    fun probeCandidate(link: PageLink): PageLink = try {
        val result = org.json.JSONObject(NativeEngine.probe(link.url))
        if (!result.optBoolean("ok")) link
        else {
            val mime = normalizeContentType(result.safeString("content_type"))
            val size = result.optLong("size", -1L)
            val decision = chooseDownloadName(link.name, result.safeString("filename"), link.name, mime)
            link.copy(
                name = decision.name,
                typeLabel = decision.typeLabel,
                size = if (size > 0) size else link.size,
                resumable = result.optBoolean("ranges"),
            )
        }
    } catch (_: Exception) {
        link
    }

    /** Probe a bounded subset of visible direct candidates so data cost stays predictable. */
    fun probeVisible(links: List<PageLink>): List<PageLink> =
        links.take(MAX_PROBES).map { probeCandidate(it) } + links.drop(MAX_PROBES)

    private fun normalizePageUrl(input: String): String? {
        val trimmed = input.trim().replace(" ", "%20")
        val uri = try { URI(trimmed) } catch (_: Exception) { return null }
        if (uri.scheme?.lowercase(Locale.ROOT) != "https" || uri.host.isNullOrBlank()) return null
        return uri.fragment?.let { trimmed.substringBefore('#') } ?: trimmed
    }

    private fun resolve(base: String, href: String): String? {
        if (href.isBlank()) return null
        return try {
            val resolved = URI(base).resolve(href.trim()).normalize()
            if (resolved.scheme?.lowercase(Locale.ROOT) != "https") return null
            if (resolved.host.isNullOrBlank()) return null
            val clean = URI(resolved.scheme, resolved.authority, resolved.path, resolved.query, null).toString()
            if (isPublicHttps(clean)) clean else null
        } catch (_: Exception) {
            null
        }
    }

    private fun isPublicHttps(raw: String): Boolean {
        val uri = try { URI(raw) } catch (_: Exception) { return false }
        if (uri.scheme?.lowercase(Locale.ROOT) != "https") return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (host.isBlank() || host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".home.arpa")
        ) return false
        val literal = host.removePrefix("[").removeSuffix("]")
        val byAddress = try {
            InetAddress.getAllByName(literal).all { isPublicAddress(it) }
        } catch (_: Exception) {
            true // DNS failure is handled by the connection step
        }
        return byAddress
    }

    private fun isPublicAddress(addr: InetAddress): Boolean =
        !addr.isAnyLocalAddress && !addr.isLoopbackAddress && !addr.isLinkLocalAddress &&
            !addr.isSiteLocalAddress && !addr.isMulticastAddress

    private fun readCapped(connection: HttpURLConnection): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        connection.inputStream.use { input ->
            while (out.size() < MAX_PAGE_BYTES) {
                val read = input.read(buffer, 0, minOf(buffer.size, MAX_PAGE_BYTES - out.size()))
                if (read < 0) break
                out.write(buffer, 0, read)
            }
        }
        return out.toString("UTF-8")
    }

    private fun looksLikeGate(html: String): Boolean {
        val lower = html.take(24_000).lowercase(Locale.ROOT)
        val title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
        val hits = blockedPageMarkers.count { lower.contains(it) }
        val titleHit = blockedPageMarkers.any { title.contains(it) }
        return titleHit || hits >= 2 || (html.length < 4000 && hits >= 1)
    }

    private fun extractLinks(pageUrl: String, html: String): PageScanResult {
        val seen = LinkedHashSet<String>()
        val files = mutableListOf<PageLink>()
        val other = mutableListOf<PageLink>()
        var streams = 0
        for (match in linkPattern.findAll(html)) {
            if (seen.size >= MAX_LINKS) break
            val raw = unescape(match.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty())
            val absolute = resolve(pageUrl, raw) ?: continue
            val normalized = absolute.substringBefore('#')
            if (!seen.add(normalized)) continue
            if (SourceAdapterRegistry.resolve(normalized) !is SourceDecision.DirectHttp) continue
            val path = try { URI(normalized).path.orEmpty() } catch (_: Exception) { "" }
            val ext = path.substringAfterLast('.').lowercase(Locale.ROOT)
            if (ext in streamExtensions) { streams++; continue }
            val name = decodeSegment(path.substringAfterLast('/')) ?: "file"
            if (isDirectCandidate(ext, match.value)) {
                files += PageLink(
                    url = normalized,
                    name = name.ifBlank { "download" },
                    typeLabel = extensionLabels[ext] ?: ext.uppercase(Locale.ROOT) + " file",
                )
            } else {
                other += PageLink(
                    url = normalized,
                    name = name.ifBlank { normalized.substringAfter("://").substringBefore('/') },
                    typeLabel = "Page link",
                )
            }
        }
        return PageScanResult(
            pageUrl = pageUrl,
            files = files,
            other = other,
            streamLinksSkipped = streams,
        )
    }

    private fun isDirectCandidate(ext: String, tag: String): Boolean {
        if (ext in fileExtensions) return true
        val typeHint = Regex("""type\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
        return typeHint.contains('/') && !typeHint.startsWith("text/html") &&
            !typeHint.startsWith("application/xhtml")
    }

    private fun unescape(raw: String): String = entityPattern.replace(raw) { m ->
        when (val code = m.groupValues[1]) {
            "amp" -> "&"; "quot" -> "\""; "apos" -> "'"; "lt" -> "<"; "gt" -> ">"; "nbsp" -> " "
            else -> try {
                val value = if (code.startsWith("&#x")) code.substring(3).toInt(16) else code.substring(2).toInt(10)
                if (value in 0..0x10FFFF) Char(value).toString() else ""
            } catch (_: Exception) { "" }
        }
    }

    private fun decodeSegment(raw: String): String = try {
        java.net.URLDecoder.decode(raw, "UTF-8")
    } catch (_: Exception) {
        raw
    }
}
