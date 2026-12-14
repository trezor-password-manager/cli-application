package tpm2.app

import kotlinx.coroutines.runBlocking
import tpm2.vault.AppDirs
import tpm2.vault.BrowserLink
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * Where the running app takes the browser extension's messages: a Unix socket only this user can
 * open (its folder 0700, the socket 0600; Windows 10 and newer have them too). Each message is
 * framed as the browser's native messaging frames it: a 4-byte little-endian length, then the JSON
 * (UTF-8), so the native host just passes them on. A connection is a [BrowserSession] of its own,
 * [newSession] makes it.
 */
class BrowserSocket(
    val path: Path = defaultPath(),
    private val newSession: () -> BrowserSession,
) : AutoCloseable {
    private var server: ServerSocketChannel? = null
    private val connections = java.util.concurrent.ConcurrentHashMap.newKeySet<SocketChannel>()

    /**
     * Starts listening. Another app listening there already (a second tpm2): `false`, it answers.
     * A socket file left by one that ended is replaced.
     */
    fun start(): Boolean {
        val dir = path.parent
        Files.createDirectories(dir)
        runCatching { Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")) }
        if (Files.exists(path)) {
            if (inUse(path)) return false.also { appLog.info { "browser: another tpm2 answers on $path" } }
            Files.deleteIfExists(path)
        }
        val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        channel.bind(UnixDomainSocketAddress.of(path))
        runCatching { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")) }
        server = channel
        Thread({ accept(channel) }, "tpm2-browser-socket").apply { isDaemon = true }.start()
        appLog.info { "browser: listening on $path" }
        return true
    }

    private fun accept(channel: ServerSocketChannel) {
        while (channel.isOpen) {
            val client = try {
                channel.accept()
            } catch (e: IOException) {
                break // closed
            }
            connections += client
            Thread({ serve(client) }, "tpm2-browser-connection").apply { isDaemon = true }.start()
        }
    }

    private fun serve(client: SocketChannel) {
        val session = newSession()
        try {
            while (true) {
                val message = readFrame(client) ?: break
                val answer = runBlocking { session.handle(message) }
                writeFrame(client, answer)
            }
        } catch (e: IOException) {
            appLog.debug { "browser: a connection ended: ${e.message}" }
        } catch (e: Exception) {
            appLog.warn(e) { "browser: a connection failed: ${e.message}" }
        } finally {
            session.close()
            connections -= client
            runCatching { client.close() }
        }
    }

    override fun close() {
        server?.let { s ->
            runCatching { s.close() }
            runCatching { Files.deleteIfExists(path) }
        }
        server = null
        connections.forEach { runCatching { it.close() } }
        connections.clear()
    }

    companion object {
        /** `$XDG_RUNTIME_DIR/tpm2/browser.sock` (Linux), else `<config>/run/browser.sock`. */
        fun defaultPath(): Path =
            System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotEmpty() }?.let { Path.of(it, "tpm2", "browser.sock") }
                ?: AppDirs.config().resolve("run").resolve("browser.sock")

        /** Whether something answers on [path] (a running tpm2). */
        fun inUse(path: Path): Boolean = runCatching {
            SocketChannel.open(UnixDomainSocketAddress.of(path)).close()
            true
        }.getOrDefault(false)

        /** A message, its length first (4 bytes, little-endian); `null` at the end of the stream. */
        fun readFrame(channel: SocketChannel): String? {
            val header = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            if (!readFully(channel, header)) return null
            val length = header.flip().int
            if (length < 0 || length > BrowserProtocol.MAX_MESSAGE) throw IOException("A message of $length bytes: too long")
            val body = ByteBuffer.allocate(length)
            if (!readFully(channel, body)) throw IOException("The connection ended within a message")
            return String(body.array(), Charsets.UTF_8)
        }

        fun writeFrame(channel: SocketChannel, message: String) {
            val body = message.toByteArray(Charsets.UTF_8)
            val buffer = ByteBuffer.allocate(4 + body.size).order(ByteOrder.LITTLE_ENDIAN).putInt(body.size).put(body).flip()
            while (buffer.hasRemaining()) channel.write(buffer)
        }

        private fun readFully(channel: SocketChannel, buffer: ByteBuffer): Boolean {
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return false
            return true
        }
    }
}

/** The paired browsers, kept in this computer's configuration. */
fun Workspace.asBrowserLinks(): BrowserLinks = object : BrowserLinks {
    override val links: List<BrowserLink> get() = this@asBrowserLinks.browsers
    override fun add(link: BrowserLink) = addBrowser(link)
    override fun remove(id: String) = removeBrowser(id)
}
