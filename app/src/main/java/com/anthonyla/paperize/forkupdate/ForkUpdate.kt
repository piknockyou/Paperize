package com.anthonyla.paperize.forkupdate

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/**
 * Fork-local self-update: the fork publishes signed release APKs as GitHub Releases and this
 * code offers them in-app. Upstream cannot take this (Google Play forbids the install
 * permission to an app whose core job is not installing packages), so it lives only here.
 *
 * The gate is a stored timestamp, not a counter: a successful check stamps the time, automatic
 * checks are due only once that stamp is at least [ForkUpdatePolicy.CHECK_INTERVAL_MS] old, and
 * a long absence therefore triggers exactly one check, never a catch-up burst. A version the
 * user declined is stored by build number and never offered automatically again; the next
 * higher build has a different number and is offered normally.
 */
object ForkUpdatePolicy {

    const val CHECK_INTERVAL_MS: Long = 172_800_000L // 48 hours

    data class LatestForkRelease(
        val versionName: String,
        val versionCode: Int,
        val apkUrl: String,
        val releaseName: String,
        val publishedAtMs: Long = 0L,
    )

    data class UpstreamRelease(
        val versionName: String,
        val publishedAtMs: Long,
    )

    sealed interface Decision {
        data object NotDue : Decision
        data object UpToDate : Decision
        data class Offer(val release: LatestForkRelease, val skippedByUser: Boolean) : Decision
    }

    private val FORK_TAG_REGEX = Regex("""fork-v(.+)-(\d+)""")

    /** Parses a fork release tag (`fork-v4.3.1-6100010850`) into display name and build number. */
    fun parseForkTag(tag: String): Pair<String, Int>? {
        val match = FORK_TAG_REGEX.matchEntire(tag) ?: return null
        val versionCode = match.groupValues[2].toIntOrNull() ?: return null
        return match.groupValues[1] to versionCode
    }

    fun decide(
        nowMs: Long,
        installedVersionCode: Int,
        lastCheckMs: Long,
        skippedVersionCode: Int,
        latest: LatestForkRelease?,
        force: Boolean,
    ): Decision {
        if (latest == null || latest.versionCode <= installedVersionCode) {
            return Decision.UpToDate
        }
        val due = force || lastCheckMs <= 0L || nowMs - lastCheckMs >= CHECK_INTERVAL_MS
        if (!due) {
            return Decision.NotDue
        }
        return Decision.Offer(
            release = latest,
            skippedByUser = skippedVersionCode == latest.versionCode,
        )
    }

    /** Numeric dotted comparison, so 4.10.0 sorts after 4.9.9; leading `v` is ignored. */
    fun compareVersionNames(a: String, b: String): Int {
        fun parts(version: String): List<Int> = version.trim().removePrefix("v")
            .substringBefore("-").substringBefore("+")
            .split(".")
            .map { segment -> segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val left = parts(a)
        val right = parts(b)
        for (index in 0 until maxOf(left.size, right.size)) {
            val diff = (left.getOrElse(index) { 0 } - right.getOrElse(index) { 0 })
            if (diff != 0) {
                return diff
            }
        }
        return 0
    }

    /**
     * A stuck build: upstream has published a newer version, at least one full gate interval
     * ago, and the newest fork Release still predates that upstream release — the automatic
     * merge/build therefore almost certainly failed, instead of merely not having run yet.
     */
    fun isUpstreamStuck(
        nowMs: Long,
        upstream: UpstreamRelease?,
        forkLatestVersionName: String?,
        forkLatestPublishedAtMs: Long,
    ): Boolean {
        if (upstream == null || upstream.publishedAtMs <= 0L) {
            return false
        }
        if (nowMs - upstream.publishedAtMs < CHECK_INTERVAL_MS) {
            return false
        }
        if (forkLatestVersionName != null &&
            compareVersionNames(upstream.versionName, forkLatestVersionName) <= 0
        ) {
            return false
        }
        return forkLatestPublishedAtMs < upstream.publishedAtMs
    }
}

@Serializable
private data class GhRelease(
    val tag_name: String,
    val name: String? = null,
    val published_at: String? = null,
    val assets: List<GhAsset> = emptyList(),
)

@Serializable
private data class GhAsset(
    val name: String,
    val browser_download_url: String,
)

object ForkUpdateChecker {

    private const val PREFS_NAME = "fork_update"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_SKIPPED_VERSION_CODE = "skipped_version_code"
    private const val KEY_DOWNLOADED_VERSION_CODE = "downloaded_version_code"
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/piknockyou/Paperize/releases/latest"
    private const val UPSTREAM_LATEST_RELEASE_URL =
        "https://api.github.com/repos/Anthonyy232/Paperize/releases/latest"
    private const val USER_AGENT = "Paperize-ForkUpdater"

    private val json = Json { ignoreUnknownKeys = true }

    sealed interface CheckResult {
        data object NotDue : CheckResult
        data object UpToDate : CheckResult
        data class Offer(
            val release: ForkUpdatePolicy.LatestForkRelease,
            val skippedByUser: Boolean,
        ) : CheckResult
        data class Stuck(val upstreamVersionName: String) : CheckResult
        data class Failed(val message: String?) : CheckResult
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun markSkipped(context: Context, versionCode: Int) {
        prefs(context).edit()
            .putInt(KEY_SKIPPED_VERSION_CODE, versionCode)
            .apply()
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(context: Context): Int {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        return info.longVersionCode.toInt()
    }

    private fun parsePublishedAtMs(value: String?): Long =
        value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrDefault(0L) } ?: 0L

    private fun openGet(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", USER_AGENT)
        }

    private suspend fun fetchLatest(): ForkUpdatePolicy.LatestForkRelease? =
        withContext(Dispatchers.IO) {
            val connection = openGet(LATEST_RELEASE_URL)
            try {
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return@withContext null
                }
                if (code !in 200..299) {
                    throw IOException("HTTP $code")
                }
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val release = json.decodeFromString<GhRelease>(body)
                val (versionName, versionCode) = ForkUpdatePolicy.parseForkTag(release.tag_name)
                    ?: throw IOException("Unrecognized release tag: ${release.tag_name}")
                val asset = release.assets.firstOrNull {
                    it.name.contains("arm64") && it.name.endsWith(".apk")
                } ?: release.assets.firstOrNull { it.name.endsWith(".apk") }
                    ?: throw IOException("Release has no APK asset")
                ForkUpdatePolicy.LatestForkRelease(
                    versionName = versionName,
                    versionCode = versionCode,
                    apkUrl = asset.browser_download_url,
                    releaseName = release.name ?: release.tag_name,
                    publishedAtMs = parsePublishedAtMs(release.published_at),
                )
            } finally {
                connection.disconnect()
            }
        }

    private suspend fun fetchUpstreamLatest(): ForkUpdatePolicy.UpstreamRelease? =
        withContext(Dispatchers.IO) {
            val connection = openGet(UPSTREAM_LATEST_RELEASE_URL)
            try {
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                    return@withContext null
                }
                if (code !in 200..299) {
                    throw IOException("HTTP $code")
                }
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val release = json.decodeFromString<GhRelease>(body)
                ForkUpdatePolicy.UpstreamRelease(
                    versionName = release.tag_name.removePrefix("v"),
                    publishedAtMs = parsePublishedAtMs(release.published_at),
                )
            } finally {
                connection.disconnect()
            }
        }

    suspend fun check(context: Context, force: Boolean): CheckResult {
        val nowMs = System.currentTimeMillis()
        val stored = prefs(context)
        val lastCheckMs = stored.getLong(KEY_LAST_CHECK_MS, 0L)
        val skippedVersionCode = stored.getInt(KEY_SKIPPED_VERSION_CODE, 0)
        // The throttle applies before any network traffic: inside the interval an automatic
        // check is free, and only a due (or forced) check touches the network at all.
        if (!force && lastCheckMs > 0L && nowMs - lastCheckMs < ForkUpdatePolicy.CHECK_INTERVAL_MS) {
            return CheckResult.NotDue
        }
        val latest = try {
            fetchLatest()
        } catch (e: Exception) {
            return CheckResult.Failed(e.message)
        }
        val decision = ForkUpdatePolicy.decide(
            nowMs = nowMs,
            installedVersionCode = installedVersionCode(context),
            lastCheckMs = lastCheckMs,
            skippedVersionCode = skippedVersionCode,
            latest = latest,
            force = force,
        )
        if (decision is ForkUpdatePolicy.Decision.Offer) {
            stored.edit().putLong(KEY_LAST_CHECK_MS, nowMs).apply()
            return CheckResult.Offer(
                release = decision.release,
                skippedByUser = decision.skippedByUser,
            )
        }
        if (decision is ForkUpdatePolicy.Decision.NotDue) {
            return CheckResult.NotDue
        }
        // Nothing to offer: before calling it "up to date", ask whether upstream has already
        // moved on without a fork build following — the stuck-build alarm.
        val upstream = try {
            fetchUpstreamLatest()
        } catch (e: Exception) {
            return CheckResult.Failed(e.message)
        }
        // Only a completed check stamps the time; a failure leaves the next open free to retry.
        stored.edit().putLong(KEY_LAST_CHECK_MS, nowMs).apply()
        return if (
            ForkUpdatePolicy.isUpstreamStuck(
                nowMs = nowMs,
                upstream = upstream,
                forkLatestVersionName = latest?.versionName,
                forkLatestPublishedAtMs = latest?.publishedAtMs ?: 0L,
            )
        ) {
            // isUpstreamStuck returned true only for a non-null upstream release.
            CheckResult.Stuck(upstreamVersionName = upstream?.versionName.orEmpty())
        } else {
            CheckResult.UpToDate
        }
    }

    fun hasInstallPermission(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /**
     * Downloads the release APK, reporting progress as a 0..1 fraction (null while the total
     * size is unknown). A completed download for exactly this build is reused as-is, so
     * returning from the system install-permission setting never costs a second download.
     * A failed download deletes the partial file and records nothing.
     */
    suspend fun downloadApk(
        context: Context,
        release: ForkUpdatePolicy.LatestForkRelease,
        onProgress: (Float?) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "paperize-update.apk")
        val stored = prefs(context)
        if (apkFile.isFile && apkFile.length() > 0L &&
            stored.getInt(KEY_DOWNLOADED_VERSION_CODE, 0) == release.versionCode
        ) {
            onProgress(1f)
            return@withContext apkFile
        }
        val connection = openGet(release.apkUrl)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("Download failed: HTTP $code")
            }
            val total = connection.contentLengthLong
            var downloaded = 0L
            var lastReportNs = 0L
            connection.inputStream.use { input ->
                apkFile.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val nowNs = System.nanoTime()
                        if (nowNs - lastReportNs >= 100_000_000L) {
                            lastReportNs = nowNs
                            onProgress(if (total > 0) downloaded.toFloat() / total else null)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            apkFile.delete()
            throw e
        } finally {
            connection.disconnect()
        }
        stored.edit().putInt(KEY_DOWNLOADED_VERSION_CODE, release.versionCode).apply()
        onProgress(1f)
        apkFile
    }

    fun installDownloadedApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider.file",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
