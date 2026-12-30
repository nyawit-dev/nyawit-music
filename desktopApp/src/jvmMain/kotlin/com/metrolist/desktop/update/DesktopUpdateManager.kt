/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.desktop.update

import com.metrolist.desktop.utils.startDesktopRestartHelper
import com.metrolist.shared.BuildConfig
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.update_not_published_stable
import com.metrolist.shared.network.sharedOkHttpClient
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.update.NIGHTLY_TAG
import com.metrolist.shared.update.ReleaseVersion
import com.metrolist.shared.update.checkNightly
import com.metrolist.shared.update.followsNightlyUpdates
import com.metrolist.shared.utils.OsUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Request
import org.jetbrains.compose.resources.getString
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

object DesktopUpdateManager {
    private const val API_BASE = "https://api.github.com/repos/nyawit-dev/nyawit-music"
    internal const val RELEASES_URL = "$API_BASE/releases?per_page=50"
    private const val MAX_INSTALLER_BYTES = 512L * 1024 * 1024

    private val client = sharedOkHttpClient
    private val json = Json { ignoreUnknownKeys = true }
    private val mutableDownloadProgress = MutableStateFlow<Int?>(null)
    val downloadProgress = mutableDownloadProgress.asStateFlow()

    @Volatile private var activeDownload: Call? = null

    data class RecoveryRelease(
        val tag: String,
        val assetDigest: String?,
        val version: String,
        val url: String,
        val inApp: Boolean,
    )

    suspend fun checkForRecovery(): Result<RecoveryRelease?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val releasesJson = getReleaseJson(RELEASES_URL)
                // A crash offers the nightly even on the stable channel, since it may already carry the fix.
                (findUpdate(releasesJson, BuildConfig.APP_VERSION) ?: newNightly(parseReleases(releasesJson), confirm = false))
                    ?.let {
                        RecoveryRelease(
                            it.tagName,
                            it.installAsset?.digest,
                            it.version,
                            it.url,
                            it.canInstall(installation()),
                        )
                    }
            }
        }

    suspend fun check(): Result<List<GitHubDesktopRelease>> =
        withContext(Dispatchers.IO) {
            runCatching {
                Settings.shared.lastUpdateCheckAttemptTimestamp = System.currentTimeMillis()
                val releases = parseReleases(getReleaseJson(RELEASES_URL))
                currentCoroutineContext().ensureActive()
                Settings.shared.cachedUpdateReleasesJson = json.encodeToString(releases)
                Settings.shared.lastUpdateCheckTimestamp = System.currentTimeMillis()
                releases
            }.onFailure { if (it is CancellationException) throw it }
        }

    suspend fun cachedReleases(): List<GitHubDesktopRelease> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (Settings.shared.updateCacheSource != "desktop-github-releases-metrolist-v1") {
                    Settings.shared.cachedUpdateReleasesJson = ""
                    Settings.shared.lastUpdateCheckTimestamp = 0L
                    Settings.shared.lastUpdateCheckAttemptTimestamp = 0L
                    Settings.shared.updateCacheSource = "desktop-github-releases-metrolist-v1"
                }
                parseReleases(Settings.shared.cachedUpdateReleasesJson)
            }.getOrDefault(emptyList())
        }

    internal fun parseReleases(releasesJson: String): List<GitHubDesktopRelease> =
        json
            .decodeFromString<List<GitHubDesktopRelease>>(releasesJson)
            .filter { !it.draft && (ReleaseVersion.parse(it.version) != null || it.isNightly) }
            .sortedByDescending { ReleaseVersion.parse(it.version) }

    /** The nightly when it differs from the installed package and this platform has a build. */
    internal fun newNightly(
        releases: List<GitHubDesktopRelease>,
        confirm: Boolean,
        currentVersion: String = BuildConfig.APP_VERSION,
    ): GitHubDesktopRelease? {
        val nightly = releases.firstOrNull { it.isNightly } ?: return null
        val asset = nightly.nightlyAsset ?: return null
        val result = checkNightly(currentVersion, nightly.targetCommit, asset.digest, Settings.shared.installedNightlyDigest)
        if (confirm) Settings.shared.installedNightlyDigest = result.installedDigest
        return nightly.takeIf { result.available }
    }

    internal fun availableUpdate(releases: List<GitHubDesktopRelease>): GitHubDesktopRelease? =
        releases.firstOrNull { isNewerDesktopVersion(it.version, BuildConfig.APP_VERSION) }
            ?: newNightly(releases, confirm = true)
                ?.takeIf { followsNightlyUpdates(Settings.shared.updateChannel, BuildConfig.APP_VERSION) }

    internal fun findUpdate(
        releasesJson: String,
        currentVersion: String,
        includePrereleases: Boolean = true,
    ): GitHubDesktopRelease? =
        parseReleases(releasesJson)
            .firstOrNull { (includePrereleases || !it.prerelease) && isNewerDesktopVersion(it.version, currentVersion) }

    suspend fun canInstall(release: GitHubDesktopRelease): Boolean = withContext(Dispatchers.IO) { release.canInstall(installation()) }

    fun cancelDownload() {
        activeDownload?.cancel()
    }

    /**
     * Installs the release under [tag]. The nightly tag is rebuilt in place, so a nightly needs [assetDigest] to bind
     * the download to the package that was offered.
     */
    suspend fun downloadAndLaunch(
        tag: String,
        assetDigest: String?,
        onLaunched: suspend () -> Unit = {},
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutableDownloadProgress.value = null
            runCatching {
                val root = checkNotNull(installationRoot()) { "Nyawit Music installation was not found" }.root
                val version = tag.removePrefix("v")
                val release = getRelease("$API_BASE/releases/tags/$tag")
                val errorMsg = getString(Res.string.update_not_published_stable)
                check(release.tagName == tag && release.canInstall(registeredInstallation = true)) { errorMsg }
                val installerName = "NyawitMusic-$version-windows-x64.msi"
                val asset =
                    checkNotNull(release.assets.firstOrNull { it.name == installerName }) {
                        "Release v$version does not contain a Windows installer"
                    }
                check(asset.state == "uploaded") { "The Windows installer is not ready" }
                check(asset.size in 1..MAX_INSTALLER_BYTES) { "The Windows installer has an invalid size" }
                val expectedDigest = parseGitHubSHA256(asset.digest)

                val updatesDirectory = root.resolve("updates")
                Files.createDirectories(updatesDirectory)
                val partial = updatesDirectory.resolve("$installerName.part")
                val installer = updatesDirectory.resolve(installerName)
                Files.deleteIfExists(partial)
                try {
                    download(asset, partial, expectedDigest)
                    Files.move(
                        partial,
                        installer,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } finally {
                    Files.deleteIfExists(partial)
                }

                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                    ProcessBuilder(
                        "msiexec",
                        "/i",
                        installer.toString(),
                        "/qb",
                        "/norestart",
                    ).directory(root.toFile()).start()
                    onLaunched()
                }
                Unit
            }.onFailure { if (it is CancellationException) throw it }
                .also { activeDownload = null }
        }

    private suspend fun installWindowsUpdate(
        root: Path,
        asset: GitHubDesktopAsset,
        expectedDigest: ByteArray,
        onLaunched: suspend () -> Unit,
    ) {
        check(asset.size in 1..MAX_MANAGER_BYTES) { "The update manager has an invalid size" }
        val managerDirectory = root.resolve("manager")
        Files.createDirectories(managerDirectory)
        val partial = managerDirectory.resolve("MetrolistManager.new.exe")
        val destination = managerDirectory.resolve("MetrolistManager.exe")
        Files.deleteIfExists(partial)
        try {
            downloadVerified(asset, partial, expectedDigest)
            Files.move(
                partial,
                destination,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(partial)
        }

        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            ProcessBuilder(
                destination.toString(),
                "update",
                "--pid",
                ProcessHandle.current().pid().toString(),
            ).directory(managerDirectory.toFile()).start()
            onLaunched()
        }
    }

    private suspend fun installAppImageUpdate(
        installation: DesktopInstallation.AppImage,
        asset: GitHubDesktopAsset,
        expectedDigest: ByteArray,
        onLaunched: suspend () -> Unit,
    ) {
        check(asset.size in 1..MAX_APPIMAGE_BYTES) { "The AppImage has an invalid size" }
        val target = installation.path
        val parent = checkNotNull(target.parent)
        val partial = Files.createTempFile(parent, ".metrolist-", ".download")
        try {
            // Closing the crash window exits the process without unwinding this coroutine.
            partial.toFile().deleteOnExit()
            downloadVerified(asset, partial, expectedDigest)
            currentCoroutineContext().ensureActive()
            Files.setPosixFilePermissions(partial, Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS))
            check(Files.isExecutable(partial)) { "The updated AppImage cannot be executed" }
            FileChannel.open(partial, StandardOpenOption.WRITE).use { it.force(true) }
            val command =
                buildList {
                    add(target.toString())
                    // The AppImage runtime consumes this flag before launching Metrolist.
                    if (installation.extracted) add("--appimage-extract-and-run")
                }
            currentCoroutineContext().ensureActive()
            // Start the waiting helper before replacement so a launch failure leaves the old image intact.
            withContext(NonCancellable) {
                val helper = startDesktopRestartHelper(command)
                try {
                    check(RunningAppImage.current() == installation) { "The AppImage changed during the update" }
                    Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (error: Exception) {
                    helper.destroyForcibly()
                    throw error
                }
                syncDirectory(parent)
                onLaunched()
            }
        } finally {
            val _ = runCatching { Files.deleteIfExists(partial) }
        }
    }

    private fun syncDirectory(path: Path) {
        val _ =
            runCatching {
                FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
            }
    }

    private suspend fun getReleaseJson(
        url: String,
        installing: Boolean = false,
    ): String {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2026-03-10")
                .header("User-Agent", "NyawitMusic-Desktop/${BuildConfig.APP_VERSION}")
                .build()
        val call = client.newCall(request)
        if (installing) activeDownload = call
        currentCoroutineContext().ensureActive()
        return call.execute().use { response ->
            check(response.isSuccessful) { "GitHub returned ${response.code}" }
            checkNotNull(response.body).string()
        }
    }

    private suspend fun downloadVerified(
        asset: GitHubDesktopAsset,
        destination: Path,
        expectedDigest: ByteArray,
    ) {
        val request =
            Request
                .Builder()
                .url(asset.downloadUrl)
                .header("User-Agent", "NyawitMusic-Desktop/${BuildConfig.APP_VERSION}")
                .build()
        val call = client.newCall(request)
        activeDownload = call
        try {
            currentCoroutineContext().ensureActive()
            call.execute().use { response ->
                check(response.isSuccessful) { "Installer download returned ${response.code}" }
                val body = checkNotNull(response.body)
                check(body.contentLength() < 0 || body.contentLength() == asset.size) { "Installer download size mismatch" }
                body.byteStream().buffered().use { input ->
                    Files
                        .newOutputStream(
                            destination,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING,
                            LinkOption.NOFOLLOW_LINKS,
                        ).buffered()
                        .use { output ->
                            copyVerifiedUpdate(input, output, asset.size, expectedDigest) { mutableDownloadProgress.value = it }
                        }
                }
            }
        } finally {
            activeDownload = null
        }
    }

    private fun installation(): DesktopInstallation? =
        when {
            OsUtil.isWindows -> windowsInstallation()
            OsUtil.isLinux -> RunningAppImage.current()
            else -> null
        }

    private fun windowsInstallation(): DesktopInstallation.Windows? =
        runCatching {
            if (!OsUtil.isWindows) return null
            val command =
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElse(null) ?: return null
            val executable = Path.of(command)
            // Only an MSI installation runs from <root>/app; a portable ZIP keeps its launcher at the archive root.
            if (executable.fileName?.toString() != "NyawitMusic.exe") return null
            val appDirectory = executable.parent ?: return null
            if (appDirectory.fileName?.toString() != "app") return null
            val root = appDirectory.parent ?: return null
            check(Files.isRegularFile(appDirectory.resolve("NyawitMusic.exe"))) { "Nyawit Music installation is incomplete" }
            DesktopInstallation(root, BuildConfig.APP_VERSION)
        }.getOrNull()
}

@Serializable
data class GitHubDesktopRelease(
    @SerialName("tag_name") val tagName: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val body: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    val assets: List<GitHubDesktopAsset>,
    @SerialName("target_commitish") val targetCommit: String? = null,
) {
    val version: String get() = tagName.removePrefix("v")
    val isNightly: Boolean get() = tagName == NIGHTLY_TAG

    /** Nightlies share one tag, so their package digest tells them apart. */
    val updateKey: String get() = if (isNightly) "$NIGHTLY_TAG:${nightlyAsset?.digest}" else version

    // Nightly assets keep fixed names so their download links never change.
    val nightlyAsset: GitHubDesktopAsset?
        get() =
            assets.firstOrNull { asset ->
                asset.state == "uploaded" &&
                    when {
                        OsUtil.isWindows -> asset.name.endsWith("-windows.zip")
                        OsUtil.isMac -> asset.name.endsWith("-macos-${desktopArchitecture()}.dmg", ignoreCase = true)
                        else -> asset.name.endsWith("-linux-${desktopArchitecture()}.AppImage")
                    }
            }
    val installer: GitHubDesktopAsset?
        get() =
            assets.firstOrNull { it.name == "NyawitMusic-$version-windows-x64.msi" }
    val url: String get() =
        nightlyAsset?.takeIf { isNightly }?.downloadUrl
            ?: "https://github.com/nyawit-dev/nyawit-music/releases/tag/$tagName"

    internal fun canInstall(installation: DesktopInstallation?): Boolean {
        if (draft || installation == null) return false
        val stable = !prerelease && ReleaseVersion.parse(version)?.prerelease?.isEmpty() == true
        return when (installation) {
            is DesktopInstallation.Windows -> {
                if (isNightly) prerelease && installer?.digest != null else stable
            }

            is DesktopInstallation.AppImage -> {
                val asset = appImage ?: return false
                val digestValid = runCatching { parseGitHubSHA256(asset.digest) }.isSuccess
                if (isNightly) prerelease && digestValid else stable && digestValid
            }
        }
    }
}

@Serializable
data class GitHubDesktopAsset(
    val name: String,
    val state: String,
    val size: Long,
    val digest: String? = null,
    @SerialName("browser_download_url") val downloadUrl: String,
)

internal fun parseGitHubSHA256(value: String?): ByteArray {
    val digest = value?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
    require(digest != null && digest.length == 64 && digest.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
        "The GitHub asset is missing a valid SHA-256 digest"
    }
    return digest.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

internal fun isNewerDesktopVersion(
    candidate: String,
    current: String,
): Boolean {
    val candidateVersion = ReleaseVersion.parse(candidate) ?: return false
    val currentVersion = ReleaseVersion.parse(current) ?: return false
    return candidateVersion > currentVersion
}

internal sealed interface DesktopInstallation {
    data class Windows(
        val root: Path,
    ) : DesktopInstallation

    data class AppImage(
        val path: Path,
        val fileKey: Any,
        val modified: Long,
        val size: Long,
        val extracted: Boolean,
    ) : DesktopInstallation
}

internal suspend fun copyVerifiedUpdate(
    input: InputStream,
    output: OutputStream,
    expectedSize: Long,
    expectedDigest: ByteArray,
    onProgress: (Int) -> Unit,
) {
    require(expectedSize > 0)
    val digest = MessageDigest.getInstance("SHA-256")
    var downloaded = 0L
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    onProgress(0)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = input.read(buffer)
        if (count < 0) break
        check(downloaded + count <= expectedSize) { "Installer download exceeded its expected size" }
        output.write(buffer, 0, count)
        digest.update(buffer, 0, count)
        downloaded += count
        onProgress(((downloaded * 100) / expectedSize).toInt())
    }
    currentCoroutineContext().ensureActive()
    check(downloaded == expectedSize) { "Installer download was incomplete" }
    check(MessageDigest.isEqual(digest.digest(), expectedDigest)) { "Installer SHA-256 verification failed" }
}

internal fun desktopUpdateCheckIsDue(
    lastAttempt: Long,
    now: Long,
): Boolean = lastAttempt !in 1..now || now - lastAttempt >= 60 * 60 * 1_000L

private const val NIGHTLY_WINDOWS_INSTALLER = "Metrolist-Installer-windows-x64.exe"

// Each manager installs only its own architecture's portable ZIP, so updates keep the installed architecture.
private fun windowsInstallerName(version: String): String = "metrolist-installer-windows-${desktopArchitecture()}-$version.exe"

private fun desktopArchitecture(): String =
    when (System.getProperty("os.arch").lowercase()) {
        "aarch64", "arm64" -> "arm64"
        else -> "x64"
    }
