package win.tshm.signalims.updates

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import win.tshm.signalims.BuildConfig
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

private const val REPO = "/tsenilov/signal-ims/releases"
private const val RELEASES = "https://github.com$REPO"
internal const val LATEST = "$RELEASES/latest/download/latest.txt"
internal fun releasePage(version: String) = "$RELEASES/tag/v$version"
internal fun Release.assetUrl() = "$RELEASES/download/v$version/$filename"

// The metadata contains no URLs. GitHub redirects the latest link to a tagged
// asset and then to a short-lived URL on its download service.
internal fun redirect(from: URI, location: String): URI {
    require(location.length in 1..8192)
    val next = from.resolve(location)
    require(next.scheme == "https" && next.rawUserInfo == null && next.rawFragment == null)
    require(next.rawAuthority == next.host && next.port == -1)
    when (next.host) {
        "github.com" -> {
            require(from.toString() == LATEST && next.rawQuery == null)
            require(next.rawPath.matches(Regex("$REPO/download/v[0-9]+[.][0-9]+[.][0-9]+/latest[.]txt")))
        }
        "release-assets.githubusercontent.com", "objects.githubusercontent.com" ->
            require(next.rawPath.startsWith("/github-production-release-asset/") ||
                next.rawPath.startsWith("/github-production-release-asset-"))
        else -> throw IllegalArgumentException("Unexpected release host")
    }
    return next
}

internal fun readMetadata(input: InputStream, source: URI): Release {
    val bytes = ByteArray(257)
    var size = 0
    while (size < bytes.size) {
        val n = input.read(bytes, size, bytes.size - size)
        if (n == -1) break
        require(n > 0)
        size += n
    }
    require(size in 1..256)
    val release = Release.parse(bytes.decodeToString(0, size, throwOnInvalidSequence = true))
    // A stale latest.txt copied into a new release must not select an older APK.
    require(source.toString() == LATEST ||
        source.toString() == "$RELEASES/download/v${release.version}/latest.txt")
    return release
}

// Only an explicit tap may spend metered data. Opening the panel can
// automatically fetch an entire APK, so it follows the worker's rules.
internal enum class UpdateTrigger {
    MANUAL, PANEL, BACKGROUND;

    fun allows(caps: NetworkCapabilities?): Boolean {
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        return this == MANUAL || (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
}

internal class GitHubFeed(private val app: Context, private val trigger: UpdateTrigger) {
    private val cm = app.getSystemService(ConnectivityManager::class.java) ?: throw IOException()
    // Pin metadata, redirects and APK to the same Android network. Check its
    // policy again before each request, including redirects on a VPN.
    private val network: Network? by lazy { cm.activeNetwork }

    internal fun availableNetwork(): Network? = network?.takeIf {
        it == cm.activeNetwork && trigger.allows(cm.getNetworkCapabilities(it))
    }

    private fun <T> read(address: String, max: Long, consume: (InputStream, URI) -> T): T {
        var url = URI(address)
        var source = url
        repeat(5) {
            if (url.host == "github.com") source = url
            val net = availableNetwork() ?: throw NoUpdateNetwork()
            val conn = net.openConnection(url.toURL()) as HttpsURLConnection
            try {
                conn.connectTimeout = 10000
                conn.readTimeout = 30000
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("User-Agent", "signal-ims")
                when (val status = conn.responseCode) {
                    301, 302, 303, 307, 308 ->
                        url = redirect(url, conn.getHeaderField("Location") ?: throw IOException())
                    200 -> {
                        val length = conn.contentLengthLong
                        require(length == -1L || length in 1..max)
                        return conn.inputStream.use { consume(it, source) }
                    }
                    404, 410 -> throw MissingRelease()
                    else -> throw HttpFailure(status)
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException()
    }

    fun latest(): Release = read(LATEST, 256, ::readMetadata)

    fun download(release: Release, progress: (Int) -> Unit) {
        val target = release.file(app)
        val part = File(app.cacheDir, "update-download.apk")
        try {
            read(release.assetUrl(), release.size) { input, _ ->
                val out = localFile { part.outputStream() }
                java.io.Closeable { localFile { out.close() } }.use {
                    release.stream(input, out, progress)
                    localFile { out.fd.sync() }
                }
            }
            localFile { release.verify(app, part) }
            publishDownload(part, target)
        } finally { part.delete() }
    }
}

internal fun Release.file(app: Context) = File(File(app.cacheDir, "updates"), filename)

@Suppress("DEPRECATION")
internal fun Release.verify(app: Context, apk: File = file(app)) {
    require(apk.length() == size)
    apk.inputStream().use { stream(it, null) }
    val pm = app.packageManager
    val current = pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val next = requireNotNull(pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES))
    require(current.packageName == PACKAGE && current.longVersionCode == BuildConfig.VERSION_CODE.toLong())
    validateArchive(next.packageName, next.longVersionCode, next.versionName, BuildConfig.VERSION_CODE,
        current.signingInfo?.apkContentsSigners?.map { it.toByteArray().sha256() }.orEmpty(),
        next.signingInfo?.apkContentsSigners?.map { it.toByteArray().sha256() }.orEmpty())
}
