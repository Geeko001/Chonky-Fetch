package com.dm.app

import java.net.URI
import java.util.Locale

/** A source decision keeps webpage integrations separate from the generic HTTP engine. */
sealed class SourceDecision {
    data class DirectHttp(val url: String) : SourceDecision()
    data class UnsupportedPage(val source: String, val message: String) : SourceDecision()
    data class InvalidUrl(val message: String) : SourceDecision()
}

interface SourceAdapter {
    fun resolve(url: String, uri: URI, host: String): SourceDecision?
}

private class PageOnlyAdapter(
    private val source: String,
    private val domains: Set<String>,
) : SourceAdapter {
    override fun resolve(url: String, uri: URI, host: String): SourceDecision? {
        val matches = domains.any { host == it || host.endsWith(".$it") }
        if (!matches) return null
        return SourceDecision.UnsupportedPage(
            source,
            "$source page URLs are not direct media files. xDM has no authorized $source media resolver in this build; use a direct file URL you are allowed to download.",
        )
    }
}

object SourceAdapterRegistry {
    private val adapters: List<SourceAdapter> = listOf(
        PageOnlyAdapter("YouTube", setOf("youtube.com", "youtu.be", "youtube-nocookie.com")),
        PageOnlyAdapter("Facebook", setOf("facebook.com", "fb.watch")),
        PageOnlyAdapter("Instagram", setOf("instagram.com")),
        PageOnlyAdapter("X", setOf("x.com", "twitter.com")),
    )

    fun resolve(input: String): SourceDecision {
        val url = input.trim().replace(" ", "%20")
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return SourceDecision.InvalidUrl("Enter a valid HTTP or HTTPS URL.")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || host.isNullOrBlank()) {
            return SourceDecision.InvalidUrl("Enter a valid HTTP or HTTPS URL with a hostname.")
        }
        adapters.forEach { adapter ->
            adapter.resolve(url, uri, host)?.let { return it }
        }
        return SourceDecision.DirectHttp(url)
    }
}
