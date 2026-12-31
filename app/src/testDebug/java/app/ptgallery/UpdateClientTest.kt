package app.ptgallery

import app.ptgallery.update.DownloadResult
import app.ptgallery.update.FetchResult
import app.ptgallery.update.ReleaseClient
import app.ptgallery.update.UrlPolicy
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The updater's network code against a local server that plays both GitHub's API and the file
 * server it redirects to. The two are reached under different host names (127.0.0.1 and
 * localhost), which is what "another host" means to the client.
 */
class UpdateClientTest {
    /** What the fake server was asked. */
    private class Asked(val path: String, val headers: Map<String, String>)

    private class Reply(val code: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap())

    /** A minimal HTTP/1.1 server on a socket: enough for one request per connection. */
    private class TinyServer {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port get() = socket.localPort
        val routes = ConcurrentHashMap<String, (Asked) -> Reply>()

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: java.io.IOException) {
                        break
                    }
                    thread(isDaemon = true) { client.use { answer(it) } }
                }
            }
        }

        private fun answer(client: Socket) {
            val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val path = input.readLine()?.split(' ')?.getOrNull(1)?.substringBefore('?') ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
            }
            val route = routes[path]
            val reply = route?.invoke(Asked(path, headers)) ?: Reply(404)
            val out = client.getOutputStream()
            val head = StringBuilder("HTTP/1.1 ${reply.code} X\r\nContent-Length: ${reply.body.size}\r\nConnection: close\r\n")
            reply.headers.forEach { (name, value) -> head.append("$name: $value\r\n") }
            out.write(head.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1))
            out.write(reply.body)
            out.flush()
        }

        fun stop() = socket.close()
    }

    @get:Rule val folder = TemporaryFolder()

    private lateinit var server: TinyServer
    private val port get() = server.port
    private val sentHeaders: MutableMap<String, Set<String>> = Collections.synchronizedMap(HashMap())
    private val requested: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val apk = ByteArray(2_000_000) { (it * 31).toByte() }
    private val apkHash = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    @Before fun start() {
        server = TinyServer()
    }

    @After fun stop() = server.stop()

    private fun route(path: String, handler: () -> Reply) {
        server.routes[path] = { asked ->
            requested += path
            sentHeaders[path] = asked.headers.keys
            handler()
        }
    }

    private fun send(code: Int, body: ByteArray = ByteArray(0), vararg headers: Pair<String, String>) =
        Reply(code, body, headers.toMap())

    private fun client(allowed: UrlPolicy = UrlPolicy { it.startsWith("http://127.0.0.1:$port") || it.startsWith("http://localhost:$port") }) =
        ReleaseClient("owner/repo", "test", allowed, "http://127.0.0.1:$port")

    private fun releaseJson(
        tag: String = "v1.8.0",
        assetUrl: String = "http://127.0.0.1:$port/asset/1",
        size: Long = apk.size.toLong(),
        digest: String? = "sha256:$apkHash",
        extra: String = "",
    ) = """
        {"tag_name":"$tag","name":"Cloud Gallery 1.8.0","body":"Notes\r\nmore","draft":false,"prerelease":false,
         "published_at":"2026-12-30T10:00:00Z", $extra
         "assets":[
           {"name":"CloudGallery-1.8.0.apk","size":$size,"url":"http://127.0.0.1:$port/api-only/1","browser_download_url":"$assetUrl","state":"uploaded"${digest?.let { ",\"digest\":\"$it\"" }.orEmpty()}},
           {"name":"CloudGallery-Windows-1.8.0-portable.zip","size":9000000,"url":"http://127.0.0.1:$port/api-only/2","browser_download_url":"http://127.0.0.1:$port/asset/2","state":"uploaded"}
         ]}
    """.trimIndent()

    private fun serveRelease(json: String) = route("/repos/owner/repo/releases/latest") { send(200, json.toByteArray()) }

    @Test fun `a release is read with its apk, checksum and notes`() = runBlocking {
        serveRelease(releaseJson())
        val found = client().latest() as FetchResult.Found
        assertEquals("1.8.0", found.release.version.toString())
        assertEquals("CloudGallery-1.8.0.apk", found.release.apk.name)
        assertEquals(apkHash, found.release.apk.sha256)
        assertEquals("2026-12-30", found.release.publishedAt)
        assertEquals("Notes\nmore", found.release.notes)
    }

    @Test fun `drafts, prereleases and odd tags are not offered`() = runBlocking {
        val c = client()
        assertEquals(FetchResult.NoRelease, c.parse(releaseJson().replace("\"draft\":false", "\"draft\":true")))
        assertEquals(FetchResult.NoRelease, c.parse(releaseJson().replace("\"prerelease\":false", "\"prerelease\":true")))
        assertTrue(c.parse(releaseJson(tag = "nightly")) is FetchResult.Failed)
        assertTrue(c.parse("not json") is FetchResult.Failed)
        assertTrue(c.parse(releaseJson().replace(".apk", ".txt")) is FetchResult.NoApk)
    }

    @Test fun `an asset address outside GitHub is refused`() {
        val strict = ReleaseClient("owner/repo", "test")
        val result = strict.parse(releaseJson(assetUrl = "https://evil.example/a.apk"))
        assertTrue(result is FetchResult.Failed)
    }

    @Test fun `error answers are told apart`() = runBlocking {
        route("/repos/owner/repo/releases/latest") { send(404) }
        assertEquals(FetchResult.NoRelease, client().latest())
        route("/repos/owner/repo/releases/latest") { send(403) }
        assertTrue(client().latest() is FetchResult.Failed)
        route("/repos/owner/repo/releases/latest") { send(403, ByteArray(0), "X-RateLimit-Remaining" to "0") }
        assertEquals(FetchResult.RateLimited, client().latest())
    }

    @Test fun `an unreachable server is reported, not thrown`() = runBlocking {
        server.stop()
        assertTrue(client().latest() is FetchResult.Failed)
    }

    private fun serveAsset(body: ByteArray = apk) {
        route("/asset/1") { send(302, ByteArray(0), "Location" to "http://localhost:$port/cdn/file.apk") }
        route("/cdn/file.apk") { send(200, body) }
    }

    private fun asset(client: ReleaseClient) = (client.parse(releaseJson()) as FetchResult.Found).release.apk

    @Test fun `a download follows the redirect and verifies the file`() = runBlocking {
        serveAsset()
        val c = client()
        val target = File(folder.root, "out/update.apk")
        var last = 0L
        val result = c.download(asset(c), target) { received, _ -> last = received }
        assertEquals(DownloadResult.Done(apkHash), result)
        assertTrue(apk.contentEquals(target.readBytes()))
        assertEquals(apk.size.toLong(), last)
        assertFalse(File(target.path + ".part").exists())
    }

    @Test fun `checking and downloading send no account, key or cookie to anyone`() = runBlocking {
        serveRelease(releaseJson())
        serveAsset()
        val c = client()
        val found = c.latest() as FetchResult.Found
        assertEquals(DownloadResult.Done(apkHash), c.download(found.release.apk, File(folder.root, "update.apk")) { _, _ -> })
        assertEquals(setOf("/repos/owner/repo/releases/latest", "/asset/1", "/cdn/file.apk"), sentHeaders.keys.toSet())
        sentHeaders.forEach { (path, names) ->
            assertEquals(path, emptySet<String>(), names intersect setOf("authorization", "cookie", "proxy-authorization"))
        }
    }

    @Test fun `a wrong checksum discards the file`() = runBlocking {
        serveAsset()
        val c = client()
        val wrong = asset(c).copy(sha256 = "0".repeat(64))
        val target = File(folder.root, "update.apk")
        assertTrue(c.download(wrong, target) { _, _ -> } is DownloadResult.Failed)
        assertFalse(target.exists())
        assertFalse(File(target.path + ".part").exists())
    }

    @Test fun `a file of another size than the release lists is refused`() = runBlocking {
        serveAsset(apk.copyOf(apk.size - 1000))
        val c = client()
        val target = File(folder.root, "update.apk")
        assertTrue(c.download(asset(c), target) { _, _ -> } is DownloadResult.Failed)
        assertFalse(target.exists())

        route("/cdn/file.apk") { send(200, apk + ByteArray(5000)) }
        assertTrue(c.download(asset(c), target) { _, _ -> } is DownloadResult.Failed)
        assertFalse(target.exists())
    }

    @Test fun `a redirect to an address the policy refuses stops the download`() = runBlocking {
        route("/asset/1") { send(302, ByteArray(0), "Location" to "http://localhost:$port/cdn/file.apk") }
        route("/cdn/file.apk") { send(200, apk) }
        val onlyApi = UrlPolicy { it.startsWith("http://127.0.0.1:$port") }
        val c = client(onlyApi)
        val target = File(folder.root, "update.apk")
        val result = c.download(asset(c), target) { _, _ -> }
        assertTrue(result is DownloadResult.Failed)
        assertFalse("the refused address must not even be contacted", "/cdn/file.apk" in requested)
        assertFalse(target.exists())
    }

    @Test fun `a redirect loop ends`() = runBlocking {
        route("/asset/1") { send(302, ByteArray(0), "Location" to "http://127.0.0.1:$port/asset/1") }
        val c = client()
        val target = File(folder.root, "update.apk")
        assertTrue(c.download(asset(c), target) { _, _ -> } is DownloadResult.Failed)
    }
}
