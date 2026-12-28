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
            "That's a $source page, not a direct file. Chonku doesn't pull from $source; paste a direct https:// file link instead.",
        )
    }
}

object SourceAdapterRegistry {
    private val adapters: List<SourceAdapter> = listOf(
        PageOnlyAdapter("YouTube", setOf("youtube.com", "youtu.be", "youtube-nocookie.com")),
        PageOnlyAdapter("Facebook", setOf("facebook.com", "fb.watch")),
        PageOnlyAdapter("Instagram", setOf("instagram.com")),
        PageOnlyAdapter("X", setOf("x.com", "twitter.com")),
        PageOnlyAdapter("Netflix", setOf("netflix.com")),
        PageOnlyAdapter("TikTok", setOf("tiktok.com")),
        PageOnlyAdapter("Vimeo", setOf("vimeo.com")),
        PageOnlyAdapter("Twitch", setOf("twitch.tv")),
        PageOnlyAdapter("Spotify", setOf("spotify.com", "open.spotify.com")),
    )

    fun resolve(input: String): SourceDecision {
        val url = input.trim().replace(" ", "%20")
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return SourceDecision.InvalidUrl("Enter a valid https:// link.")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT)
        if (scheme != "https" || host.isNullOrBlank()) {
            return SourceDecision.InvalidUrl("Chonku only fetches https:// links with a hostname.")
        }
        adapters.forEach { adapter ->
            adapter.resolve(url, uri, host)?.let { return it }
        }
        return SourceDecision.DirectHttp(url)
    }
}
