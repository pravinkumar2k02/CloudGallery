package app.ptgallery.update

import app.ptgallery.common.update.AppVersion
import app.ptgallery.common.update.ReleaseAsset
import app.ptgallery.common.update.ReleaseInfo
import app.ptgallery.common.update.UpdateRules
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What asking GitHub for the newest release came to. */
sealed interface FetchResult {
    data class Found(val release: ReleaseInfo) : FetchResult

    /** No published release; a private repository answers the same way to a caller without access. */
    data object NoRelease : FetchResult

    /** A release exists but has no APK this app can install. */
    data class NoApk(val tag: String) : FetchResult
    data object BadToken : FetchResult
    data object RateLimited : FetchResult
    data class Failed(val message: String) : FetchResult
}

sealed interface DownloadResult {
    data class Done(val sha256: String) : DownloadResult
    data class Failed(val message: String) : DownloadResult
}

/** Which addresses may be contacted; the default allows GitHub over HTTPS only. */
fun interface UrlPolicy {
    fun allows(url: String): Boolean
}

val GitHubOnly = UrlPolicy { UpdateRules.isTrustedUrl(it) }

@Serializable
private data class ReleaseJson(
    @SerialName("tag_name") val tagName: String,
    val name: String? = null,
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String? = null,
    val assets: List<AssetJson> = emptyList(),
)

@Serializable
private data class AssetJson(
    val name: String,
    val size: Long = 0,
    val url: String,
    val state: String? = null,
    val digest: String? = null,
)

/**
 * Talks to the GitHub Releases API with nothing but the standard library. The optional access
 * token is sent only to the host the request started at: a redirect to another host (GitHub's
 * file servers) is followed without it, because those addresses are already signed.
 */
class ReleaseClient(
    private val repository: String,
    private val userAgent: String,
    private val policy: UrlPolicy = GitHubOnly,
    private val apiBase: String = "https://api.github.com",
) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    suspend fun latest(token: String?): FetchResult = withContext(Dispatchers.IO) {
        try {
            open("$apiBase/repos/$repository/releases/latest", token, "application/vnd.github+json").use { response ->
                when (response.code) {
                    HttpURLConnection.HTTP_OK -> parse(response.readText(MAX_JSON_BYTES))
                    HttpURLConnection.HTTP_NOT_FOUND -> FetchResult.NoRelease
                    HttpURLConnection.HTTP_UNAUTHORIZED -> FetchResult.BadToken
                    HttpURLConnection.HTTP_FORBIDDEN, TOO_MANY_REQUESTS ->
                        if (response.header("X-RateLimit-Remaining") == "0" || response.code == TOO_MANY_REQUESTS) {
                            FetchResult.RateLimited
                        } else {
                            FetchResult.BadToken
                        }

                    else -> FetchResult.Failed("GitHub answered with error ${response.code}.")
                }
            }
        } catch (e: BlockedAddress) {
            FetchResult.Failed("The update address is not one this app trusts.")
        } catch (e: IOException) {
            FetchResult.Failed("Couldn't reach GitHub. Check the connection and try again.")
        }
    }

    internal fun parse(text: String): FetchResult {
        val release = runCatching { json.decodeFromString(ReleaseJson.serializer(), text) }.getOrNull()
            ?: return FetchResult.Failed("GitHub sent a reply this app can't read.")
        if (release.draft || release.prerelease) return FetchResult.NoRelease
        val version = AppVersion.parse(release.tagName)
            ?: return FetchResult.Failed("The newest release has a version name this app can't read.")
        val assets = release.assets
            .filter { it.state == null || it.state == "uploaded" }
            .map { ReleaseAsset(it.name, it.size, it.url, UpdateRules.digestOf(it.digest)) }
        val apk = UpdateRules.pickApk(assets, version) ?: return FetchResult.NoApk(release.tagName.take(40))
        if (!policy.allows(apk.apiUrl)) return FetchResult.Failed("The update address is not one this app trusts.")
        return FetchResult.Found(
            ReleaseInfo(
                tag = release.tagName,
                version = version,
                title = release.name?.takeIf { it.isNotBlank() } ?: release.tagName,
                notes = UpdateRules.shortNotes(release.body),
                publishedAt = release.publishedAt.orEmpty().take(10),
                apk = apk,
            ),
        )
    }

    /**
     * Downloads [asset] to [target] through a temporary file, so a half-finished download never has
     * the final name. The size must match what the release says and, when GitHub reports a SHA-256,
     * so must the hash.
     */
    suspend fun download(
        asset: ReleaseAsset,
        token: String?,
        target: File,
        onProgress: (received: Long, total: Long) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val partial = File(target.parentFile, target.name + ".part")
        try {
            target.parentFile?.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            open(asset.apiUrl, token, "application/octet-stream").use { response ->
                if (response.code != HttpURLConnection.HTTP_OK) {
                    return@withContext DownloadResult.Failed(
                        when (response.code) {
                            HttpURLConnection.HTTP_NOT_FOUND -> "GitHub no longer has this file. Check again for updates."
                            HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN -> "GitHub refused the download. Check the access token."
                            else -> "GitHub answered with error ${response.code}."
                        },
                    )
                }
                val announced = response.contentLength()
                if (announced >= 0 && announced != asset.sizeBytes) {
                    return@withContext DownloadResult.Failed("The file on GitHub is not the size the release lists.")
                }
                partial.outputStream().buffered(BUFFER_BYTES).use { out ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    response.stream().use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            received += count
                            if (received > asset.sizeBytes) {
                                return@withContext DownloadResult.Failed("The download is larger than the release lists.")
                            }
                            digest.update(buffer, 0, count)
                            out.write(buffer, 0, count)
                            onProgress(received, asset.sizeBytes)
                        }
                    }
                }
            }
            if (received != asset.sizeBytes) return@withContext DownloadResult.Failed("The download stopped early. Try again.")
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (asset.sha256 != null && asset.sha256 != hash) {
                return@withContext DownloadResult.Failed("The downloaded file doesn't match the checksum GitHub lists, so it was discarded.")
            }
            target.delete()
            if (!partial.renameTo(target)) return@withContext DownloadResult.Failed("The downloaded file could not be saved.")
            DownloadResult.Done(hash)
        } catch (e: BlockedAddress) {
            DownloadResult.Failed("The download address is not one this app trusts.")
        } catch (e: IOException) {
            DownloadResult.Failed("The download was interrupted. Check the connection and try again.")
        } finally {
            partial.delete()
        }
    }

    private class BlockedAddress : IOException("address not allowed")

    private class Response(val code: Int, private val connection: HttpURLConnection) : Closeable {
        fun header(name: String): String? = connection.getHeaderField(name)
        fun contentLength(): Long = connection.contentLengthLong
        fun stream(): InputStream = connection.inputStream

        fun readText(limit: Int): String {
            val out = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > limit) throw IOException("reply too large")
                    out.write(buffer, 0, count)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }

        override fun close() = connection.disconnect()
    }

    /** Opens [start], following redirects by hand so that every hop is checked and the token stays home. */
    private fun open(start: String, token: String?, accept: String): Response {
        var url = start
        var sendToken = token != null
        repeat(MAX_REDIRECTS + 1) {
            if (!policy.allows(url)) throw BlockedAddress()
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (sendToken && token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            val code = try {
                connection.responseCode
            } catch (e: IOException) {
                connection.disconnect()
                throw e
            }
            if (code !in REDIRECTS) return Response(code, connection)
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            if (location.isNullOrBlank()) throw IOException("redirect without an address")
            val next = URL(URL(url), location).toString()
            if (URL(next).host != URL(url).host) sendToken = false
            url = next
        }
        throw IOException("too many redirects")
    }

    private companion object {
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        const val TOO_MANY_REQUESTS = 429
        const val MAX_REDIRECTS = 5
        const val MAX_JSON_BYTES = 2 * 1024 * 1024
        const val BUFFER_BYTES = 64 * 1024
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
    }
}
