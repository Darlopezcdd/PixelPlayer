package com.theveloper.pixelplay.data.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ReleaseUpdateInfo(
    val tagName: String,
    val releaseName: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long,
    val expectedSha256: String? = null,
    val publishedAt: String = "",
    val isPreRelease: Boolean = false
)

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val currentVersion: String) : AppUpdateState
    data class UpdateAvailable(val info: ReleaseUpdateInfo) : AppUpdateState
    data class Downloading(val info: ReleaseUpdateInfo, val progressPercent: Int) : AppUpdateState
    data class ReadyToInstall(val info: ReleaseUpdateInfo, val apkFile: File) : AppUpdateState
    data class Error(val message: String, val info: ReleaseUpdateInfo? = null) : AppUpdateState
}

object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    const val GITHUB_OWNER = "Darlopezcdd"
    const val GITHUB_REPO = "PixelPlayer"
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases"
    private const val RELEASES_ATOM_URL =
        "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases.atom"
    private const val PREFS_NAME = "pixelplay_ota_updater"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_DISMISSED_TAG = "dismissed_tag"
    private const val KEY_BETA_PROGRAM_ENABLED = "beta_program_enabled"
    private const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _updateState = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val updateState: StateFlow<AppUpdateState> = _updateState.asStateFlow()

    private val _betaProgramEnabled = MutableStateFlow(false)
    val betaProgramEnabled: StateFlow<Boolean> = _betaProgramEnabled.asStateFlow()

    fun isBetaProgramEnabled(context: Context): Boolean {
        val enabled = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_BETA_PROGRAM_ENABLED, false)
        _betaProgramEnabled.value = enabled
        return enabled
    }

    fun setBetaProgramEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BETA_PROGRAM_ENABLED, enabled)
            .remove(KEY_DISMISSED_TAG)
            .apply()
        _betaProgramEnabled.value = enabled
    }

    suspend fun joinBetaProgramAndCheck(context: Context): AppUpdateState {
        setBetaProgramEnabled(context, true)
        return checkForUpdates(context, force = true)
    }

    fun dismissUpdateDialog(context: Context, tagName: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DISMISSED_TAG, tagName)
            .apply()
        val currentVersion = getInstalledVersionName(context)
        _updateState.value = AppUpdateState.UpToDate(currentVersion)
    }

    fun getInstalledVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
        }.getOrDefault("0.0.0")
    }

    suspend fun checkForUpdates(
        context: Context,
        force: Boolean = false
    ): AppUpdateState = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val currentVersion = getInstalledVersionName(context)

        if (!force) {
            val lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
            if (now - lastCheck < AUTO_CHECK_INTERVAL_MS) {
                return@withContext _updateState.value
            }
        }

        _updateState.value = AppUpdateState.Checking

        val includeBetas = isBetaProgramEnabled(context)

        try {
            val releaseInfo = fetchLatestReleaseFromApi(currentVersion, includeBetas)
                ?: fetchLatestReleaseFromAtomFeed(currentVersion, includeBetas)

            prefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply()

            if (releaseInfo == null) {
                val state = AppUpdateState.UpToDate(currentVersion)
                _updateState.value = state
                return@withContext state
            }

            val dismissedTag = prefs.getString(KEY_DISMISSED_TAG, null)
            val isNewer = isRemoteVersionNewer(
                remoteTag = releaseInfo.tagName,
                localVersion = currentVersion
            )

            val newState = if (isNewer && (force || releaseInfo.tagName != dismissedTag)) {
                AppUpdateState.UpdateAvailable(releaseInfo)
            } else {
                AppUpdateState.UpToDate(currentVersion)
            }
            _updateState.value = newState
            newState
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to check for updates")
            val errState = if (force) {
                AppUpdateState.Error("No se pudo verificar actualizaciones: ${e.message ?: "Error de red"}")
            } else {
                AppUpdateState.Idle
            }
            _updateState.value = errState
            errState
        }
    }

    private fun fetchLatestReleaseFromApi(currentVersion: String, includeBetas: Boolean): ReleaseUpdateInfo? {
        val request = Request.Builder()
            .url("$RELEASES_API_URL?per_page=10")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PixelPlayer-Updater/$currentVersion")
            .build()

        return runCatching {
            val responseBody = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Timber.tag(TAG).w("GitHub API returned HTTP ${response.code}; falling back to releases.atom")
                    return@runCatching null
                }
                response.body?.string().orEmpty()
            }
            val releasesArray = JSONArray(responseBody)
            for (i in 0 until releasesArray.length()) {
                val candidate = releasesArray.getJSONObject(i)
                val isDraft = candidate.optBoolean("draft", false)
                val isPrerelease = candidate.optBoolean("prerelease", false)
                val tagName = candidate.optString("tag_name", "").trim()
                if (shouldIncludeRelease(isDraft, isPrerelease, tagName, includeBetas)) {
                    return@runCatching parseReleaseJson(candidate)
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Rate-limit-proof fallback using GitHub's public `releases.atom` feed (no 60/hr API limit).
     */
    private fun fetchLatestReleaseFromAtomFeed(currentVersion: String, includeBetas: Boolean): ReleaseUpdateInfo? {
        val request = Request.Builder()
            .url(RELEASES_ATOM_URL)
            .header("User-Agent", "PixelPlayer-Updater/$currentVersion")
            .build()

        val xml = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("GitHub Releases HTTP ${response.code}")
            }
            response.body?.string().orEmpty()
        }

        val entries = parseAtomReleaseEntries(xml)
        val matched = entries.firstOrNull { (tag, _) ->
            shouldIncludeRelease(
                isDraft = false,
                isPrerelease = isBetaTag(tag),
                tagName = tag,
                includeBetas = includeBetas
            )
        } ?: return null

        val (tagName, title) = matched
        val preferredAbis = Build.SUPPORTED_ABIS.orEmpty()
        val abiFileName = if (preferredAbis.any { it.contains("arm64", ignoreCase = true) } || preferredAbis.isEmpty()) {
            "app-arm64-v8a-release.apk"
        } else {
            "app-armeabi-v7a-release.apk"
        }
        val apkUrl = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/download/$tagName/$abiFileName"
        val htmlUrl = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/tag/$tagName"

        return ReleaseUpdateInfo(
            tagName = tagName,
            releaseName = title.ifBlank { "PixelPlayer $tagName" },
            releaseNotes = "Actualización OTA de PixelPlayer ($tagName).",
            htmlUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            apkFileName = abiFileName,
            apkSizeBytes = 0L,
            expectedSha256 = null,
            publishedAt = "",
            isPreRelease = isBetaTag(tagName)
        )
    }

    internal fun parseAtomReleaseEntries(atomXml: String): List<Pair<String, String>> {
        val entryRegex = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
        val linkRegex = Regex("""href="[^"]*/releases/tag/([^"?]+)""")
        val titleRegex = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
        return entryRegex.findAll(atomXml).mapNotNull { match ->
            val block = match.groupValues[1]
            val tag = linkRegex.find(block)?.groupValues?.getOrNull(1)?.trim() ?: return@mapNotNull null
            val title = titleRegex.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            tag to title
        }.toList()
    }

    suspend fun downloadAndInstallUpdate(
        context: Context,
        info: ReleaseUpdateInfo
    ): AppUpdateState = withContext(Dispatchers.IO) {
        _updateState.value = AppUpdateState.Downloading(info, 0)

        try {
            val updatesDir = File(context.cacheDir, "updates").apply {
                if (!exists()) mkdirs()
            }
            // Clean old APKs before downloading
            updatesDir.listFiles()?.forEach { runCatching { it.delete() } }

            val targetFile = File(updatesDir, info.apkFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_"))
            val request = Request.Builder()
                .url(info.apkDownloadUrl)
                .header("User-Agent", "PixelPlayer-Updater/${getInstalledVersionName(context)}")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("HTTP ${response.code} al descargar el APK")
                }
                val body = response.body ?: throw IllegalStateException("Respuesta vacía al descargar APK")
                val totalBytes = if (body.contentLength() > 0) body.contentLength() else info.apkSizeBytes

                val digest = MessageDigest.getInstance("SHA-256")
                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloadedBytes = 0L
                        var lastEmittedPercent = 0
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloadedBytes += read
                            if (totalBytes > 0L) {
                                val percent = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                if (percent != lastEmittedPercent) {
                                    lastEmittedPercent = percent
                                    _updateState.value = AppUpdateState.Downloading(info, percent)
                                }
                            }
                        }
                        output.flush()
                    }
                }

                // Verify SHA-256 digest if present on the GitHub release asset
                val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                val expectedSha256 = info.expectedSha256?.lowercase()?.removePrefix("sha256:")?.trim()
                if (!expectedSha256.isNullOrBlank() && !expectedSha256.equals(actualSha256, ignoreCase = true)) {
                    targetFile.delete()
                    throw SecurityException("Verificación SHA-256 fallida para el APK descargado.")
                }
            }

            // Verify that the downloaded APK is a valid archive for this exact package name
            val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    targetFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(targetFile.absolutePath, 0)
            }
            if (archiveInfo == null || archiveInfo.packageName != context.packageName) {
                targetFile.delete()
                throw SecurityException("El APK descargado no coincide con el paquete ${context.packageName}.")
            }

            val readyState = AppUpdateState.ReadyToInstall(info, targetFile)
            _updateState.value = readyState

            withContext(Dispatchers.Main) {
                launchApkInstaller(context, targetFile)
            }
            readyState
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to download or verify update APK")
            val errorState = AppUpdateState.Error(
                message = e.message ?: "Error al descargar la actualización",
                info = info
            )
            _updateState.value = errorState
            errorState
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        if (!apkFile.exists()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permissionIntent)
            return
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    private fun parseReleaseJson(releaseJson: JSONObject): ReleaseUpdateInfo? {
        val tagName = releaseJson.optString("tag_name", "").trim()
        if (tagName.isBlank()) return null

        val releaseName = releaseJson.optString("name", tagName).ifBlank { tagName }
        val releaseNotes = releaseJson.optString("body", "").trim()
        val htmlUrl = releaseJson.optString("html_url", "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases")
        val publishedAt = releaseJson.optString("published_at", "")

        val assets = releaseJson.optJSONArray("assets") ?: return null
        val preferredAbis = Build.SUPPORTED_ABIS.orEmpty()

        data class ApkAssetCandidate(
            val name: String,
            val downloadUrl: String,
            val sizeBytes: Long,
            val digest: String?,
            val score: Int
        )

        val candidates = mutableListOf<ApkAssetCandidate>()
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name", "")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (name.contains("wear", ignoreCase = true)) continue

            val downloadUrl = asset.optString("browser_download_url", "")
            if (downloadUrl.isBlank()) continue
            val sizeBytes = asset.optLong("size", 0L)
            val digest = asset.optString("digest", "").takeIf { it.startsWith("sha256:") }

            val abiMatchIndex = preferredAbis.indexOfFirst { abi ->
                name.contains(abi, ignoreCase = true)
            }
            val score = when {
                abiMatchIndex == 0 -> 100
                abiMatchIndex > 0 -> 80 - abiMatchIndex
                name.contains("universal", ignoreCase = true) -> 60
                !name.contains("armeabi", ignoreCase = true) && !name.contains("x86", ignoreCase = true) -> 50
                else -> 10
            }
            candidates.add(ApkAssetCandidate(name, downloadUrl, sizeBytes, digest, score))
        }

        val bestApk = candidates.maxByOrNull { it.score } ?: return null
        val isPre = releaseJson.optBoolean("prerelease", false) || isBetaTag(tagName)
        return ReleaseUpdateInfo(
            tagName = tagName,
            releaseName = releaseName,
            releaseNotes = releaseNotes,
            htmlUrl = htmlUrl,
            apkDownloadUrl = bestApk.downloadUrl,
            apkFileName = bestApk.name,
            apkSizeBytes = bestApk.sizeBytes,
            expectedSha256 = bestApk.digest,
            publishedAt = publishedAt,
            isPreRelease = isPre
        )
    }

    internal fun isBetaTag(tag: String): Boolean {
        val lower = tag.lowercase()
        return lower.contains("beta") || lower.contains("alpha") || Regex("(^|[-_.])rc(\\d|$)").containsMatchIn(lower)
    }

    internal fun shouldIncludeRelease(
        isDraft: Boolean,
        isPrerelease: Boolean,
        tagName: String,
        includeBetas: Boolean
    ): Boolean {
        if (isDraft) return false
        val isBeta = isPrerelease || isBetaTag(tagName)
        return includeBetas || !isBeta
    }

    private data class ParsedVersion(
        val baseNumbers: List<Int>,
        val isPreRelease: Boolean,
        val preNumbers: List<Int>
    )

    private fun parseVersion(raw: String): ParsedVersion {
        val clean = raw.trim().removePrefix("v").removePrefix("V")
        val preRegex = Regex("(?i)(?:[-_.\\s]|^)(alpha|beta|rc)(.*)")
        val match = preRegex.find(clean)
        val basePart = if (match != null) clean.substring(0, match.range.first) else clean
        val prePart = match?.groupValues?.getOrNull(2).orEmpty()
        val baseNums = Regex("\\d+").findAll(basePart).mapNotNull { it.value.toIntOrNull() }.toList()
        val preNums = Regex("\\d+").findAll(prePart).mapNotNull { it.value.toIntOrNull() }.toList()
        return ParsedVersion(
            baseNumbers = baseNums,
            isPreRelease = match != null,
            preNumbers = preNums
        )
    }

    internal fun isRemoteVersionNewer(remoteTag: String, localVersion: String): Boolean {
        val cleanRemote = remoteTag.trim().removePrefix("v").removePrefix("V")
        val cleanLocal = localVersion.trim().removePrefix("v").removePrefix("V")
        if (cleanRemote.isBlank() || cleanRemote.equals(cleanLocal, ignoreCase = true)) {
            return false
        }

        val remote = parseVersion(cleanRemote)
        val local = parseVersion(cleanLocal)

        val maxBase = maxOf(remote.baseNumbers.size, local.baseNumbers.size)
        for (i in 0 until maxBase) {
            val r = remote.baseNumbers.getOrElse(i) { 0 }
            val l = local.baseNumbers.getOrElse(i) { 0 }
            if (r != l) {
                return r > l
            }
        }

        // Same numeric base (e.g. 1.4.0 vs 1.4.0-beta.2): stable > prerelease
        if (!remote.isPreRelease && local.isPreRelease) return true
        if (remote.isPreRelease && !local.isPreRelease) return false

        // Both are prereleases of the same base: compare prerelease numbers (e.g. beta.2 > beta.1)
        val maxPre = maxOf(remote.preNumbers.size, local.preNumbers.size)
        for (i in 0 until maxPre) {
            val r = remote.preNumbers.getOrElse(i) { 0 }
            val l = local.preNumbers.getOrElse(i) { 0 }
            if (r != l) {
                return r > l
            }
        }
        return false
    }
}
