package com.ncell.mod.ui

import java.net.HttpURLConnection
import java.net.URL

internal const val REPO = "anishkn04/ncell-auto"
internal const val RELEASES_URL = "https://github.com/$REPO/releases/latest"
private val autoTag = Regex("""v[0-9]+\.[0-9]+\.[0-9]+-auto\.[1-9][0-9]*""")

internal fun releaseFromRedirect(status: Int, location: String?): AppUpdater.ReleaseInfo? {
    if (status !in listOf(301, 302, 303, 307, 308) || location.isNullOrBlank()) return null
    val prefix = "/$REPO/releases/tag/"
    val tag = when {
        location.startsWith("https://github.com$prefix") -> location.removePrefix("https://github.com$prefix")
        location.startsWith(prefix) -> location.removePrefix(prefix)
        else -> return null
    }
    if (!autoTag.matches(tag)) return null
    val base = "https://github.com/$REPO/releases/download/$tag"
    val apk = "ncell-auto-$tag.apk"
    return AppUpdater.ReleaseInfo(tag, "Ncell Auto ${tag.drop(1)}", "", "$base/$apk", apk,
        0L, "$base/SHA256SUMS", "https://github.com$prefix$tag")
}

// Read only the redirect. Both assets must stay on the same immutable version URL.
internal fun publicLatest(current: String): AppUpdater.ReleaseInfo? {
    val connection = URL(RELEASES_URL).openConnection() as HttpURLConnection
    return try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 6000
        connection.readTimeout = 6000
        connection.setRequestProperty("User-Agent", "ncell-auto/$current")
        releaseFromRedirect(connection.responseCode, connection.getHeaderField("Location"))
    } finally {
        connection.disconnect()
    }
}

internal fun useReleaseCache(force: Boolean, ageMs: Long) =
    !force && ageMs in 0L until 6L * 60 * 60 * 1000
