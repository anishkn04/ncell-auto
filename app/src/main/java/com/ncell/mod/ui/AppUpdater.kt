package com.ncell.mod.ui

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ncell.mod.core.Async
import com.ncell.mod.core.NepalTime
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ultra-fast, zero-dependency GitHub Releases updater & in-app PackageInstaller for ncell-lite.
 * - Conditional ETag (`If-None-Match`) checks cost 0 bytes & 0 rate-limit quota on 304.
 * - Single-pass HTTPS streaming directly into `PackageInstaller.Session` with on-the-fly
 *   SHA-256 verification against `SHA256SUMS` (zero temp APK copy on disk).
 * - Post-update "What's New" sheet shown once on first launch after upgrading.
 */
object AppUpdater {
    private const val REPO = "rohityadav-sas/ncell-lite"
    private const val WORKER_LATEST_API = "https://ncell-lite-stats.ncell-automation.workers.dev/latest"
    private const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val TAG_API_PREFIX = "https://api.github.com/repos/$REPO/releases/tags/"
    private const val RELEASES_URL = "https://github.com/$REPO/releases/latest"
    private const val PREFS_NAME = "ncell_mod_prefs"
    private const val KEY_ETAG = "upd_etag"
    private const val KEY_CHECKED_AT = "upd_checked_at"
    private const val KEY_CACHED_JSON = "upd_cached_json"
    private const val KEY_DISMISSED_TAG = "upd_dismissed_tag"
    private const val KEY_LAST_SEEN_VER = "upd_last_seen_ver"
    private const val KEY_PENDING_PERM_AT = "upd_pending_perm_at"
    private const val KEY_CLIENT_ID = "upd_client_id"
    private const val KEY_LAST_PING_DAY = "upd_last_ping_day"
    private const val KEY_LAST_PING_VER = "upd_last_ping_ver"
    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_APK_BYTES = 20L * 1024L * 1024L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val installBusy = AtomicBoolean(false)

    @Volatile
    private var activeStatusListener: ((Int, String?) -> Unit)? = null

    @Volatile
    private var pendingPermissionResume: (() -> Unit)? = null

    data class ReleaseInfo(
        val tag: String,
        val title: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val apkBytes: Long,
        val sha256Url: String,
        val htmlUrl: String,
    ) {
        val displayVersion: String
            get() = if (tag.startsWith("v", ignoreCase = true)) tag else "v$tag"

        val formattedSize: String
            get() = formatBytes(apkBytes)
    }

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo, val currentVersion: String) : CheckResult()
        data class UpToDate(val currentVersion: String, val latestTag: String) : CheckResult()
        data class Failed(val message: String) : CheckResult()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${(bytes + 512L) / 1024L} KB"
        bytes > 0L -> "$bytes B"
        else -> ""
    }

    fun currentVersion(ctx: Context): String = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty().ifEmpty { "1.0.0" }
    } catch (_: Throwable) {
        "1.0.0"
    }

    fun currentDisplayVersion(ctx: Context): String {
        val v = currentVersion(ctx)
        return if (v.startsWith("v", ignoreCase = true)) v else "v$v"
    }

    /** Returns cached update info synchronously (0ms, no network) if newer than installed version. */
    fun cachedAvailableUpdate(ctx: Context): ReleaseInfo? {
        val cached = readCachedRelease(ctx) ?: return null
        return if (isNewer(cached.tag, currentVersion(ctx))) cached else null
    }

    fun isDismissed(ctx: Context, tag: String): Boolean =
        prefs(ctx).getString(KEY_DISMISSED_TAG, null)?.equals(tag, ignoreCase = true) == true

    fun dismissTag(ctx: Context, tag: String) {
        prefs(ctx).edit().putString(KEY_DISMISSED_TAG, tag).apply()
    }

    fun isNewer(remoteTag: String, currentVersion: String): Boolean =
        compareSemver(remoteTag, currentVersion) > 0

    internal fun compareSemver(a: String, b: String): Int {
        fun parts(raw: String): List<Int> {
            val clean = raw.trim().removePrefix("v").removePrefix("V")
                .substringBefore('-').substringBefore('+')
            return clean.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        }
        val pa = parts(a)
        val pb = parts(b)
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    /** Called from MainActivity.onResume() to auto-continue download right after unknown-sources toggle. */
    fun onHostResume(ctx: Context) {
        val resumeAction = pendingPermissionResume ?: return
        if (canInstallPackages(ctx)) {
            pendingPermissionResume = null
            resumeAction()
        }
    }

    internal fun onInstallStatus(status: Int, message: String?) {
        mainHandler.post {
            if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
                installBusy.set(false)
            }
            activeStatusListener?.invoke(status, message)
        }
    }

    /**
     * Checks whether the installed app version just increased since last launch.
     * - First install: records current version silently without showing a popup.
     * - Upgraded: shows a crisp one-time "What's New" sheet (0ms from cache if updated in-app,
     *   or via a single lightweight tag lookup if updated externally).
     */
    fun checkAndShowWhatsNew(app: AppNavigator, isAlive: () -> Boolean = { true }): Boolean {
        if (app.ctx.packageName == "dev.anishkn.ncell.auto") return false
        val appCtx = app.ctx.applicationContext
        if (app.store.activeMsisdnHint() == null) return false
        val cur = currentVersion(appCtx)
        val p = prefs(appCtx)
        val lastSeen = p.getString(KEY_LAST_SEEN_VER, null)?.trim().orEmpty()
        if (lastSeen.isEmpty()) {
            val upgradedFromOlder = try {
                @Suppress("DEPRECATION")
                val pi = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
                pi.lastUpdateTime > pi.firstInstallTime
            } catch (_: Throwable) {
                false
            }
            if (!upgradedFromOlder) {
                p.edit().putString(KEY_LAST_SEEN_VER, cur).apply()
                return false
            }
        } else if (compareSemver(cur, lastSeen) <= 0) {
            if (lastSeen != cur) p.edit().putString(KEY_LAST_SEEN_VER, cur).apply()
            // If Android restarted the process right after the user enabled "Allow from this source",
            // automatically reopen the Update sheet so they don't have to hunt for it.
            val permAt = p.getLong(KEY_PENDING_PERM_AT, 0L)
            if (permAt > 0L && System.currentTimeMillis() - permAt < 120_000L && canInstallPackages(appCtx)) {
                p.edit().remove(KEY_PENDING_PERM_AT).apply()
                val cachedUpd = cachedAvailableUpdate(appCtx)
                if (cachedUpd != null && isAlive()) {
                    showUpdateSheet(app, cachedUpd)
                    return true
                }
            }
            return false
        }
        // Mark seen immediately so the dialog never repeats on subsequent launches.
        p.edit()
            .putString(KEY_LAST_SEEN_VER, cur)
            .remove(KEY_DISMISSED_TAG)
            .apply()

        val cached = readCachedRelease(appCtx)
        if (cached != null && compareSemver(cached.tag, cur) == 0) {
            if (isAlive()) showWhatsNewSheet(app, cached)
            return true
        }

        // Updated externally (e.g. browser/ADB): fetch release notes for this tag once in background.
        val tag = if (cur.startsWith("v", ignoreCase = true)) cur else "v$cur"
        Async.run(
            work = { fetchReleaseByTag(cur, tag) },
            onSuccess = { fetched ->
                if (!isAlive()) return@run
                val info = fetched ?: ReleaseInfo(
                    tag = tag,
                    title = tag,
                    notes = "",
                    apkUrl = RELEASES_URL,
                    apkName = "",
                    apkBytes = 0L,
                    sha256Url = "",
                    htmlUrl = "https://github.com/$REPO/releases/tag/$tag",
                )
                showWhatsNewSheet(app, info)
            },
            onError = {
                if (!isAlive()) return@run
                showWhatsNewSheet(
                    app,
                    ReleaseInfo(
                        tag = tag,
                        title = tag,
                        notes = "",
                        apkUrl = RELEASES_URL,
                        apkName = "",
                        apkBytes = 0L,
                        sha256Url = "",
                        htmlUrl = "https://github.com/$REPO/releases/tag/$tag",
                    ),
                )
            },
        )
        return true
    }

    /**
     * Checks latest release on a background thread via the edge-cached Worker (with silent fallback
     * to GitHub Releases API). Piggybacks one anonymous daily active ping per Nepal day (UTC+05:45)
     * or app version upgrade with zero extra round-trips.
     */
    fun check(ctx: Context, force: Boolean = false, onResult: (CheckResult) -> Unit) {
        if (ctx.packageName == "dev.anishkn.ncell.auto") return onResult(CheckResult.Failed("Local build. Update from your fork."))
        val appCtx = ctx.applicationContext
        val cur = currentVersion(appCtx)
        val p = prefs(appCtx)
        val now = System.currentTimeMillis()
        val lastChecked = p.getLong(KEY_CHECKED_AT, 0L)
        val cached = readCachedRelease(appCtx)
        val today = NepalTime.todayDate()
        val needsPing = p.getString(KEY_LAST_PING_DAY, null) != today ||
            p.getString(KEY_LAST_PING_VER, null) != cur

        if (!force && !needsPing && cached != null && (now - lastChecked) in 0L until CHECK_INTERVAL_MS) {
            val res = if (isNewer(cached.tag, cur)) {
                CheckResult.UpdateAvailable(cached, cur)
            } else {
                CheckResult.UpToDate(cur, cached.tag)
            }
            onResult(res)
            return
        }

        Async.run(
            work = { fetchLatest(appCtx, cur, cached, today, needsPing) },
            onSuccess = { onResult(it) },
            onError = { t -> onResult(CheckResult.Failed(t.message ?: "Could not check for updates")) },
        )
    }

    private fun clientId(ctx: Context): String {
        val p = prefs(ctx)
        p.getString(KEY_CLIENT_ID, null)?.takeIf { it.length == 36 }?.let { return it }
        synchronized(this) {
            p.getString(KEY_CLIENT_ID, null)?.takeIf { it.length == 36 }?.let { return it }
            val generated = UUID.randomUUID().toString()
            p.edit().putString(KEY_CLIENT_ID, generated).apply()
            return generated
        }
    }

    private fun fetchLatest(
        ctx: Context,
        currentVer: String,
        cached: ReleaseInfo?,
        today: String,
        sendPing: Boolean,
    ): CheckResult {
        try {
            fetchLatestFromEndpoint(
                ctx = ctx,
                url = WORKER_LATEST_API,
                currentVer = currentVer,
                cached = cached,
                today = today,
                sendPing = sendPing,
                isWorker = true,
            )?.let { return it }
        } catch (_: Throwable) {
            // Silent fallback to GitHub Releases API if Worker is unreachable or errors.
        }
        return fetchLatestFromEndpoint(
            ctx = ctx,
            url = LATEST_API,
            currentVer = currentVer,
            cached = cached,
            today = today,
            sendPing = false,
            isWorker = false,
        ) ?: CheckResult.Failed("Could not check for updates")
    }

    private fun fetchLatestFromEndpoint(
        ctx: Context,
        url: String,
        currentVer: String,
        cached: ReleaseInfo?,
        today: String,
        sendPing: Boolean,
        isWorker: Boolean,
    ): CheckResult? {
        val p = prefs(ctx)
        val etag = if (isWorker) p.getString(KEY_ETAG, null).orEmpty() else ""
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = 6_000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Accept", if (isWorker) "application/json" else "application/vnd.github+json")
            setRequestProperty("User-Agent", "ncell-lite/$currentVer")
            if (!isWorker) {
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            } else if (sendPing) {
                setRequestProperty("X-Ping", "1")
                setRequestProperty("X-Client-Id", clientId(ctx))
                setRequestProperty("X-App-Version", currentVer)
                setRequestProperty("X-Android-Sdk", Build.VERSION.SDK_INT.toString())
            }
            if (etag.isNotEmpty() && cached != null) {
                setRequestProperty("If-None-Match", etag)
            }
        }
        try {
            val status = conn.responseCode
            val now = System.currentTimeMillis()
            if (status == HttpURLConnection.HTTP_NOT_MODIFIED && cached != null) {
                p.edit().apply {
                    putLong(KEY_CHECKED_AT, now)
                    if (isWorker && sendPing) {
                        putString(KEY_LAST_PING_DAY, today)
                        putString(KEY_LAST_PING_VER, currentVer)
                    }
                }.apply()
                return if (isNewer(cached.tag, currentVer)) {
                    CheckResult.UpdateAvailable(cached, currentVer)
                } else {
                    CheckResult.UpToDate(currentVer, cached.tag)
                }
            }
            if (status !in 200..299) {
                if (isWorker) return null
                return CheckResult.Failed(
                    if (status == 403 || status == 429) "GitHub rate limit reached. Try again later."
                    else "Update check failed (HTTP $status)",
                )
            }
            val raw = conn.inputStream.use { stream ->
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).readText()
            }
            val info = parseRelease(JSONObject(raw))
                ?: return if (isWorker) null else CheckResult.Failed("Invalid release data from GitHub")
            val newEtag = conn.getHeaderField("ETag")?.trim().orEmpty()
            p.edit().apply {
                putLong(KEY_CHECKED_AT, now)
                putString(KEY_CACHED_JSON, serializeRelease(info).toString())
                if (isWorker) {
                    if (newEtag.isNotEmpty()) putString(KEY_ETAG, newEtag)
                    if (sendPing) {
                        putString(KEY_LAST_PING_DAY, today)
                        putString(KEY_LAST_PING_VER, currentVer)
                    }
                }
            }.apply()

            return if (isNewer(info.tag, currentVer)) {
                CheckResult.UpdateAvailable(info, currentVer)
            } else {
                CheckResult.UpToDate(currentVer, info.tag)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchReleaseByTag(currentVer: String, tag: String): ReleaseInfo? {
        val conn = (URL("$TAG_API_PREFIX$tag").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = 6_000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "ncell-lite/$currentVer")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val raw = conn.inputStream.use { stream ->
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).readText()
            }
            parseRelease(JSONObject(raw))
        } finally {
            conn.disconnect()
        }
    }

    private fun parseRelease(json: JSONObject): ReleaseInfo? {
        val tag = json.optString("tag_name").trim()
        if (tag.isEmpty()) return null
        val title = json.optString("name").trim().ifEmpty { tag }
        val body = json.optString("body").trim()
        val htmlUrl = json.optString("html_url").trim().ifEmpty { RELEASES_URL }
        var apkUrl = ""
        var apkName = ""
        var apkBytes = 0L
        var sha256Url = ""
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name").trim()
                val dl = a.optString("browser_download_url").trim()
                if (apkUrl.isEmpty() && name.endsWith(".apk", ignoreCase = true) && dl.isNotEmpty()) {
                    apkName = name
                    apkUrl = dl
                    apkBytes = a.optLong("size", 0L)
                } else if (sha256Url.isEmpty() && name.equals("SHA256SUMS", ignoreCase = true) && dl.isNotEmpty()) {
                    sha256Url = dl
                }
            }
        }
        return ReleaseInfo(
            tag = tag,
            title = title,
            notes = body,
            apkUrl = apkUrl.ifEmpty { htmlUrl },
            apkName = apkName,
            apkBytes = apkBytes,
            sha256Url = sha256Url,
            htmlUrl = htmlUrl,
        )
    }

    private fun serializeRelease(info: ReleaseInfo): JSONObject = JSONObject().apply {
        put("tag", info.tag)
        put("title", info.title)
        put("notes", info.notes)
        put("apkUrl", info.apkUrl)
        put("apkName", info.apkName)
        put("apkBytes", info.apkBytes)
        put("sha256Url", info.sha256Url)
        put("htmlUrl", info.htmlUrl)
    }

    private fun readCachedRelease(ctx: Context): ReleaseInfo? {
        val raw = prefs(ctx).getString(KEY_CACHED_JSON, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            val tag = obj.optString("tag").trim()
            if (tag.isEmpty()) return null
            ReleaseInfo(
                tag = tag,
                title = obj.optString("title", tag),
                notes = obj.optString("notes", ""),
                apkUrl = obj.optString("apkUrl", RELEASES_URL),
                apkName = obj.optString("apkName", ""),
                apkBytes = obj.optLong("apkBytes", 0L),
                sha256Url = obj.optString("sha256Url", ""),
                htmlUrl = obj.optString("htmlUrl", RELEASES_URL),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun canInstallPackages(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    private fun openUnknownSourcesSettings(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${ctx.packageName}"),
        )
        if (ctx !is android.app.Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            ctx.startActivity(intent)
        } catch (_: Throwable) {
            Ui.toast(ctx, "Enable 'Install unknown apps' for Ncell in Settings")
        }
    }

    /** Follows HTTPS-only redirects safely (rejecting any downgrade to HTTP). */
    private fun openHttpsGet(startUrl: String, userAgent: String): HttpURLConnection {
        var current = startUrl.trim()
        repeat(6) {
            val url = URL(current)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw IllegalStateException("Blocked insecure redirect")
            }
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", userAgent)
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (loc.isEmpty()) throw IllegalStateException("Empty redirect location")
                current = URL(url, loc).toString()
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                throw IllegalStateException("Download failed (HTTP $code)")
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun fetchExpectedSha256(url: String, apkName: String, userAgent: String): String? {
        if (url.isBlank()) return null
        val conn = openHttpsGet(url, userAgent)
        return try {
            val text = conn.inputStream.use { stream ->
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).readText()
            }
            var fallback: String? = null
            for (rawLine in text.lines()) {
                val parts = rawLine.trim().split(Regex("\\s+"))
                val hash = parts.firstOrNull()?.lowercase(Locale.US).orEmpty()
                if (hash.length != 64 || !hash.all { it in '0'..'9' || it in 'a'..'f' }) continue
                val file = parts.getOrNull(1)?.trimStart('*').orEmpty()
                if (apkName.isNotEmpty() && file.equals(apkName, ignoreCase = true)) return hash
                if (fallback == null) fallback = hash
            }
            fallback
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Streams the release APK directly from GitHub into a `PackageInstaller.Session`,
     * verifying SHA-256 on the fly with zero temp files on disk, then commits to pop up
     * Android's native system Update dialog.
     */
    private fun streamVerifyAndInstall(
        ctx: Context,
        info: ReleaseInfo,
        cancelled: AtomicBoolean,
        onStage: (phase: String, downloaded: Long, total: Long) -> Unit,
    ) {
        val appCtx = ctx.applicationContext
        val ua = "ncell-lite/${currentVersion(appCtx)}"
        if (!info.apkUrl.startsWith("https://", ignoreCase = true) || info.apkName.isEmpty()) {
            throw IllegalStateException("Direct APK asset unavailable for this release")
        }

        val installer = appCtx.packageManager.packageInstaller
        // Clean up any stale abandoned sessions from prior interrupted updates.
        for (old in installer.mySessions) {
            try {
                installer.abandonSession(old.sessionId)
            } catch (_: Throwable) {
            }
        }

        // Persist release metadata so "What's New" renders at 0ms right after upgrade.
        prefs(appCtx).edit().putString(KEY_CACHED_JSON, serializeRelease(info).toString()).apply()

        onStage("Checking integrity…", 0L, info.apkBytes)
        val expectedHash = try {
            fetchExpectedSha256(info.sha256Url, info.apkName, ua)
        } catch (_: Throwable) {
            null
        }
        if (cancelled.get()) return

        onStage("Downloading…", 0L, info.apkBytes)
        val conn = openHttpsGet(info.apkUrl, ua)
        var session: PackageInstaller.Session? = null
        var sessionId = -1
        try {
            val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: info.apkBytes
            if (contentLen > MAX_APK_BYTES) {
                throw IllegalStateException("APK size exceeds safety limit")
            }

            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(appCtx.packageName)
                if (contentLen > 0L) setSize(contentLen)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInstallReason(PackageManager.INSTALL_REASON_USER)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setPackageSource(PackageInstaller.PACKAGE_SOURCE_OTHER)
                }
            }
            sessionId = installer.createSession(params)
            val s = installer.openSession(sessionId)
            session = s

            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            var downloaded = 0L
            var lastEmit = 0L

            conn.inputStream.use { input ->
                s.openWrite("base.apk", 0L, if (contentLen > 0L) contentLen else -1L).use { out ->
                    while (true) {
                        if (cancelled.get()) {
                            s.abandon()
                            return
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        downloaded += n
                        if (downloaded > MAX_APK_BYTES) {
                            throw IllegalStateException("APK size exceeds safety limit")
                        }
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                        val now = SystemClock.uptimeMillis()
                        if (now - lastEmit >= 45L) {
                            lastEmit = now
                            onStage("Downloading…", downloaded, contentLen)
                        }
                    }
                    s.fsync(out)
                }
            }

            if (downloaded <= 0L) throw IllegalStateException("Downloaded APK is empty")
            onStage("Verifying SHA-256…", downloaded, downloaded)

            if (expectedHash != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedHash, ignoreCase = true)) {
                    throw IllegalStateException("APK integrity check failed (SHA-256 mismatch)")
                }
            }
            if (cancelled.get()) {
                s.abandon()
                return
            }

            onStage("Opening installer…", downloaded, downloaded)
            val callbackIntent = Intent(appCtx, UpdateInstallReceiver::class.java)
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(appCtx, sessionId, callbackIntent, piFlags)
            s.commit(pi.intentSender)
            s.close()
            session = null
        } catch (t: Throwable) {
            try {
                session?.abandon()
            } catch (_: Throwable) {
            }
            if (sessionId >= 0) {
                try {
                    installer.abandonSession(sessionId)
                } catch (_: Throwable) {
                }
            }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    /** Extracts clean, human-readable bullet lines from GitHub Markdown release notes. */
    private fun parseHighlightBullets(markdown: String): List<String> {
        if (markdown.isBlank()) return emptyList()
        val out = ArrayList<String>(8)
        var inCodeBlock = false
        val mdLink = Regex("\\[([^\\]]+)]\\([^)]+\\)")
        for (rawLine in markdown.lines()) {
            val line = rawLine.trim()
            if (line.startsWith("```")) {
                inCodeBlock = !inCodeBlock
                continue
            }
            if (inCodeBlock || line.isEmpty() || line.startsWith("#") || line.startsWith(">")) continue
            val stripped = when {
                line.startsWith("- ") -> line.substring(2)
                line.startsWith("* ") -> line.substring(2)
                line.startsWith("• ") -> line.substring(2)
                else -> continue
            }
                .replace(mdLink, "$1")
                .replace("**", "")
                .replace("`", "")
                .trim()
            if (stripped.isNotEmpty()) {
                out.add(stripped)
                if (out.size >= 8) break
            }
        }
        return out
    }

    private fun buildNotesCard(ctx: Context, bullets: List<String>, heading: String = "What's New"): LinearLayout =
        Ui.vBox(ctx).apply {
            background = Theme.roundRect(ctx, 0xFFFAF7FD.toInt(), 14f, 0xFFE9DCF7.toInt(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setPadding(Theme.dp(ctx, 16f), Theme.dp(ctx, 14f), Theme.dp(ctx, 16f), Theme.dp(ctx, 14f))
            addView(Ui.tv(ctx, heading, 13.5f, Theme.PURPLE, weight = FontWeight.SEMIBOLD))
            addView(Ui.spacer(ctx, 8f))
            for ((i, line) in bullets.withIndex()) {
                if (i > 0) addView(Ui.spacer(ctx, 6f))
                addView(
                    Ui.hBox(ctx, Gravity.TOP).apply {
                        addView(
                            View(ctx).apply {
                                val dot = Theme.dp(ctx, 5f)
                                layoutParams = LinearLayout.LayoutParams(dot, dot).apply {
                                    topMargin = Theme.dp(ctx, 6.5f)
                                    marginEnd = Theme.dp(ctx, 9f)
                                }
                                background = Theme.circle(ctx, Theme.PURPLE_LIGHT)
                            },
                        )
                        addView(
                            Ui.tv(ctx, line, 13f, Theme.TEXT_PRIMARY).apply {
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                setLineSpacing(Theme.dpF(ctx, 1.5f), 1f)
                            },
                        )
                    },
                )
            }
        }

    /** Clean, Ncell-themed Update Available bottom sheet with direct in-app download & install. */
    fun showUpdateSheet(app: AppNavigator, info: ReleaseInfo, onLater: (() -> Unit)? = null) {
        val ctx = app.ctx
        val curVer = currentDisplayVersion(ctx)
        val bullets = parseHighlightBullets(info.notes)
        val hasDirectApk = info.apkUrl.startsWith("https://", ignoreCase = true) && info.apkName.isNotEmpty()

        app.showBottomSheet("App Update") { dismiss ->
            val scroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = false }
            val cancelled = AtomicBoolean(false)
            var activeHandle: Async.CancelHandle? = null

            lateinit var progressWrap: LinearLayout
            lateinit var progressLabel: TextView
            lateinit var progressPct: TextView
            lateinit var progressBar: SlimProgressBar
            lateinit var leftBtn: TextView
            lateinit var primaryBtn: TextView

            fun cleanupListeners() {
                activeStatusListener = null
                pendingPermissionResume = null
            }

            fun setIdleUi(errorMsg: String? = null) {
                progressWrap.visibility = View.GONE
                leftBtn.text = "Later"
                primaryBtn.text = if (hasDirectApk) "Update Now" else "Download APK"
                primaryBtn.isEnabled = true
                primaryBtn.alpha = 1f
                if (!errorMsg.isNullOrEmpty()) Ui.toast(ctx, errorMsg)
            }

            fun startDirectInstall() {
                if (!hasDirectApk) {
                    cleanupListeners()
                    dismiss()
                    openUrl(ctx, info.apkUrl)
                    return
                }
                if (!canInstallPackages(ctx)) {
                    prefs(ctx).edit().putLong(KEY_PENDING_PERM_AT, System.currentTimeMillis()).apply()
                    pendingPermissionResume = {
                        prefs(ctx).edit().remove(KEY_PENDING_PERM_AT).apply()
                        startDirectInstall()
                    }
                    Ui.toast(ctx, "Enable 'Allow from this source' to install updates directly")
                    openUnknownSourcesSettings(ctx)
                    return
                }
                if (!installBusy.compareAndSet(false, true)) return
                cancelled.set(false)
                progressWrap.visibility = View.VISIBLE
                progressLabel.text = "Starting download…"
                progressPct.text = "0%"
                progressBar.setProgress(0f)
                leftBtn.text = "Cancel"
                primaryBtn.text = "Updating…"
                primaryBtn.isEnabled = false
                primaryBtn.alpha = 0.72f

                activeStatusListener = { status, message ->
                    when (status) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            progressLabel.text = "Confirm update in system prompt…"
                            progressPct.text = "100%"
                            progressBar.setProgress(1f)
                        }
                        PackageInstaller.STATUS_SUCCESS -> {
                            cleanupListeners()
                            dismiss()
                            Ui.toast(ctx, "Updated to ${info.displayVersion}")
                        }
                        PackageInstaller.STATUS_FAILURE_ABORTED -> {
                            activeStatusListener = null
                            setIdleUi()
                        }
                        else -> {
                            activeStatusListener = null
                            setIdleUi(message ?: "Update failed")
                        }
                    }
                }

                activeHandle = Async.run(
                    work = {
                        streamVerifyAndInstall(ctx, info, cancelled) { phase, done, total ->
                            mainHandler.post {
                                if (cancelled.get()) return@post
                                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                                progressBar.setProgress(frac)
                                progressPct.text = "${(frac * 100f).toInt()}%"
                                progressLabel.text = if (phase == "Downloading…" && done > 0L && total > 0L) {
                                    "Downloading… ${formatBytes(done)} / ${formatBytes(total)}"
                                } else {
                                    phase
                                }
                            }
                        }
                    },
                    onSuccess = {
                        activeHandle = null
                        if (cancelled.get()) {
                            installBusy.set(false)
                            setIdleUi()
                        }
                    },
                    onError = { err ->
                        activeHandle = null
                        installBusy.set(false)
                        activeStatusListener = null
                        if (!cancelled.get()) {
                            setIdleUi(err.message ?: "Download failed")
                        } else {
                            setIdleUi()
                        }
                    },
                )
            }

            val wrap = Ui.vBox(ctx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                val hp = Theme.dp(ctx, 20f)
                setPadding(hp, Theme.dp(ctx, 10f), hp, Theme.dp(ctx, 20f))

                // Layered Ncell purple download emblem
                val outerSz = Theme.dp(ctx, 64f)
                val innerSz = Theme.dp(ctx, 44f)
                val emblem = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(outerSz, outerSz)
                    background = Theme.circle(ctx, Theme.LAVENDER_BG)
                    addView(
                        FrameLayout(ctx).apply {
                            background = Theme.circle(ctx, Theme.PURPLE)
                            val isz = Theme.dp(ctx, 22f)
                            addView(
                                DownloadArrowGraphic(ctx, Theme.WHITE),
                                FrameLayout.LayoutParams(isz, isz, Gravity.CENTER),
                            )
                        },
                        FrameLayout.LayoutParams(innerSz, innerSz, Gravity.CENTER),
                    )
                }
                addView(emblem)
                Anim.pop(emblem, 0.72f)
                addView(Ui.spacer(ctx, 14f))

                addView(
                    Ui.tv(ctx, "Update Available", 19f, Theme.TEXT_PRIMARY, weight = FontWeight.SEMIBOLD).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    },
                )
                addView(Ui.spacer(ctx, 10f))

                // Version transition chips: v1.1.2 -> [v1.1.3] [305 KB]
                val verRow = Ui.hBox(ctx, Gravity.CENTER).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    addView(
                        Ui.tv(ctx, curVer, 12.5f, Theme.TEXT_SECONDARY, weight = FontWeight.MEDIUM, maxLines = 1).apply {
                            background = Theme.roundRect(ctx, 0xFFF2F2F6.toInt(), 8f)
                            setPadding(Theme.dp(ctx, 9f), Theme.dp(ctx, 3.5f), Theme.dp(ctx, 9f), Theme.dp(ctx, 3.5f))
                        },
                    )
                    addView(Ui.tv(ctx, "  →  ", 13f, Theme.TEXT_MUTED, weight = FontWeight.MEDIUM))
                    addView(
                        Ui.tv(ctx, info.displayVersion, 12.5f, Theme.PURPLE, weight = FontWeight.SEMIBOLD, maxLines = 1).apply {
                            background = Theme.roundRect(ctx, Theme.LAVENDER_BG, 8f, 0xFFD9C2F2.toInt(), 1f)
                            setPadding(Theme.dp(ctx, 9f), Theme.dp(ctx, 3.5f), Theme.dp(ctx, 9f), Theme.dp(ctx, 3.5f))
                        },
                    )
                    if (info.formattedSize.isNotEmpty()) {
                        addView(Ui.spacer(ctx, wDp = 7f))
                        addView(
                            Ui.tv(ctx, info.formattedSize, 12f, Theme.TEXT_SECONDARY, weight = FontWeight.MEDIUM, maxLines = 1).apply {
                                background = Theme.roundRect(ctx, Theme.WHITE, 8f, Theme.DIVIDER, 1f)
                                setPadding(Theme.dp(ctx, 8f), Theme.dp(ctx, 3.5f), Theme.dp(ctx, 8f), Theme.dp(ctx, 3.5f))
                            },
                        )
                    }
                }
                addView(verRow)
                addView(Ui.spacer(ctx, 16f))

                if (bullets.isNotEmpty()) {
                    addView(buildNotesCard(ctx, bullets))
                    addView(Ui.spacer(ctx, 16f))
                }

                // Inline download & verification progress strip (hidden until user taps Update Now)
                progressWrap = Ui.vBox(ctx).apply {
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = Theme.dp(ctx, 14f) }
                    addView(
                        Ui.hBox(ctx, Gravity.CENTER_VERTICAL).apply {
                            progressLabel = Ui.tv(ctx, "Downloading…", 12.5f, Theme.TEXT_SECONDARY, weight = FontWeight.MEDIUM, maxLines = 1).apply {
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            }
                            progressPct = Ui.tv(ctx, "0%", 12.5f, Theme.PURPLE, weight = FontWeight.SEMIBOLD, maxLines = 1)
                            addView(progressLabel)
                            addView(Ui.spacer(ctx, wDp = 8f))
                            addView(progressPct)
                        },
                    )
                    addView(Ui.spacer(ctx, 7f))
                    progressBar = SlimProgressBar(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Theme.dp(ctx, 6f))
                    }
                    addView(progressBar)
                }
                addView(progressWrap)

                // Balanced action buttons: Later (or Cancel) | Update Now
                val btnRow = Ui.hBox(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    leftBtn = Ui.tv(ctx, "Later", 14.5f, Theme.TEXT_PRIMARY, weight = FontWeight.MEDIUM).apply {
                        gravity = Gravity.CENTER
                        background = Theme.ripple(Theme.roundRect(ctx, Theme.WHITE, 12f, Theme.DIVIDER, 1f))
                        layoutParams = LinearLayout.LayoutParams(0, Theme.dp(ctx, 46f), 0.78f)
                        isClickable = true
                        Ui.attachPressScale(this)
                        setOnClickListener {
                            if (installBusy.get()) {
                                cancelled.set(true)
                                activeHandle?.cancel()
                                activeHandle = null
                                installBusy.set(false)
                                cleanupListeners()
                                setIdleUi()
                            } else {
                                cleanupListeners()
                                dismissTag(ctx, info.tag)
                                dismiss()
                                onLater?.invoke()
                            }
                        }
                    }
                    primaryBtn = Ui.primaryButton(
                        ctx,
                        if (hasDirectApk) "Update Now" else "Download APK",
                        Theme.PURPLE,
                        12f,
                        46f,
                    ) {
                        startDirectInstall()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, Theme.dp(ctx, 46f), 1.22f)
                    }
                    addView(leftBtn)
                    addView(Ui.spacer(ctx, wDp = 10f))
                    addView(primaryBtn)
                }
                addView(btnRow)

                if (info.htmlUrl.isNotEmpty()) {
                    addView(Ui.spacer(ctx, 12f))
                    addView(
                        Ui.tv(ctx, "View release on GitHub", 12.5f, Theme.TEXT_SECONDARY, weight = FontWeight.MEDIUM).apply {
                            gravity = Gravity.CENTER
                            setPadding(Theme.dp(ctx, 12f), Theme.dp(ctx, 4f), Theme.dp(ctx, 12f), Theme.dp(ctx, 4f))
                            isClickable = true
                            setOnClickListener {
                                cleanupListeners()
                                dismiss()
                                openUrl(ctx, info.htmlUrl)
                            }
                        },
                    )
                }
            }
            scroll.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) {
                    if (!installBusy.get()) {
                        activeStatusListener = null
                    }
                }
            })
            scroll.addView(wrap)
            scroll
        }
    }

    /** One-time celebratory post-update "What's New" bottom sheet. */
    fun showWhatsNewSheet(app: AppNavigator, info: ReleaseInfo) {
        val ctx = app.ctx
        val bullets = parseHighlightBullets(info.notes)

        app.showBottomSheet("What's New") { dismiss ->
            val scroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = false }
            val wrap = Ui.vBox(ctx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                val hp = Theme.dp(ctx, 20f)
                setPadding(hp, Theme.dp(ctx, 10f), hp, Theme.dp(ctx, 20f))

                // Layered Ncell purple check emblem
                val outerSz = Theme.dp(ctx, 64f)
                val innerSz = Theme.dp(ctx, 44f)
                val emblem = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(outerSz, outerSz)
                    background = Theme.circle(ctx, Theme.LAVENDER_BG)
                    addView(
                        FrameLayout(ctx).apply {
                            background = Theme.circle(ctx, Theme.PURPLE)
                            val isz = Theme.dp(ctx, 22f)
                            addView(
                                Ui.iconView(ctx, IconType.CHECK, Theme.WHITE, 22f),
                                FrameLayout.LayoutParams(isz, isz, Gravity.CENTER),
                            )
                        },
                        FrameLayout.LayoutParams(innerSz, innerSz, Gravity.CENTER),
                    )
                }
                addView(emblem)
                Anim.pop(emblem, 0.72f)
                addView(Ui.spacer(ctx, 14f))

                addView(
                    Ui.tv(ctx, "Updated to ${info.displayVersion}", 19f, Theme.TEXT_PRIMARY, weight = FontWeight.SEMIBOLD).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    },
                )
                addView(Ui.spacer(ctx, 6f))
                addView(
                    Ui.tv(
                        ctx,
                        if (bullets.isNotEmpty()) "Here's what changed in this release."
                        else "You're now running Ncell Lite ${info.displayVersion}.",
                        13f,
                        Theme.TEXT_SECONDARY,
                    ).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    },
                )
                addView(Ui.spacer(ctx, 16f))

                if (bullets.isNotEmpty()) {
                    addView(buildNotesCard(ctx, bullets, heading = "Highlights"))
                    addView(Ui.spacer(ctx, 18f))
                }

                addView(
                    Ui.primaryButton(ctx, "Got it", Theme.PURPLE, 12f, 46f) {
                        dismiss()
                    },
                )
            }
            scroll.addView(wrap)
            scroll
        }
    }

    private fun openUrl(ctx: Context, url: String) {
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            Ui.toast(ctx, "Could not open browser")
        }
    }

    /** Crisp pure-Kotlin download icon for the update banner & sheet. */
    fun createIconView(ctx: Context, tint: Int): View = DownloadArrowGraphic(ctx, tint)

    /** Lightweight rounded purple progress bar (zero allocations during updates). */
    private class SlimProgressBar(ctx: Context) : View(ctx) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.LAVENDER_BG }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.PURPLE }
        private var progress = 0f

        fun setProgress(value: Float) {
            val clamped = value.coerceIn(0f, 1f)
            if (clamped == progress) return
            progress = clamped
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h * 0.5f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
            val fillW = (w * progress).coerceAtLeast(if (progress > 0f) h else 0f)
            if (fillW > 0f) {
                canvas.drawRoundRect(0f, 0f, fillW.coerceAtMost(w), h, r, r, fillPaint)
            }
        }
    }

    private class DownloadArrowGraphic(ctx: Context, tint: Int) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val s = minOf(width, height) / 24f
            if (s <= 0f) return
            canvas.save()
            canvas.translate((width - 24f * s) / 2f, (height - 24f * s) / 2f)
            canvas.scale(s, s)
            paint.strokeWidth = 2.1f
            // Down arrow shaft + head
            canvas.drawLine(12f, 4f, 12f, 15.5f, paint)
            path.reset()
            path.moveTo(7.5f, 11.5f)
            path.lineTo(12f, 16f)
            path.lineTo(16.5f, 11.5f)
            canvas.drawPath(path, paint)
            // Tray base
            path.reset()
            path.moveTo(5f, 19.5f)
            path.lineTo(19f, 19.5f)
            canvas.drawPath(path, paint)
            canvas.restore()
        }
    }
}
