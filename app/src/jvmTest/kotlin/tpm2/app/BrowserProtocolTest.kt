package tpm2.app

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import tpm2.vault.AppFolder
import tpm2.vault.BrowserLink
import tpm2.vault.DeviceHint
import tpm2.vault.SecureChannel
import tpm2.vault.Secret
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserProtocolTest {
    private class FakeTrezor : SessionDevice {
        var confirmations = 0
        override fun cipherKeyValue(path: String, label: String, value: ByteArray, encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean): ByteArray {
            if (if (encrypt) askOnEncrypt else askOnDecrypt) confirmations++
            val pad = "$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
        override fun deviceHint() = DeviceHint("dev1", "Black belt")
        override fun current() = deviceHint()
        override fun disconnect() {}
        override fun close() {}
    }

    private class Ports : Tasks, Notices, Clipboard, Progress, Questions, UiThread {
        override suspend fun <T> run(message: String, task: () -> T) = task()
        override fun info(text: String) {}
        override fun error(text: String) {}
        override fun problem(error: Throwable) {}
        val copied = mutableListOf<String>()
        override fun copy(text: String) = "Copied.".also { copied += text }
        override fun copySecret(text: String, what: String) = "Copied.".also { copied += text }
        override fun paste(): String? = null
        override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) {}
        override val isCancelled = false
        var answer = true
        val asked = mutableListOf<String>()
        override fun confirm(title: String, text: String) = answer.also { asked += text }
        override fun post(block: () -> Unit) = block()
    }

    private class MemoryLinks : BrowserLinks {
        override val links = mutableListOf<BrowserLink>()
        override fun add(link: BrowserLink) { links += link }
        override fun remove(id: String) { links.removeAll { it.id == id } }
    }

    private val dir = Files.createTempDirectory("tpm2-browser")
    private val trezor = FakeTrezor()
    private val ports = Ports()
    private val session = AppSession(AppPorts(ports, ports, ports, trezor, ports, ports, ports, DesktopFiles()))
    private val links = MemoryLinks()
    private var allowed = true
    private var askedFor: String? = null

    private fun newSession() = BrowserSession(links, { block -> session.block() }, { name -> askedFor = name; allowed }, { 1000L })

    @AfterTest
    fun cleanUp() {
        session.lock()
        dir.toFile().deleteRecursively()
    }

    private fun opened() = runBlocking {
        assertTrue(session.create("One", null, FolderVault.maker(AppFolder(dir.resolve("data"))) { emptyList() }))
        val vault = session.vault!!
        vault.add("GitHub", "pavel", "https://github.com", Secret("gh-pw", totp = "JBSWY3DPEHPK3PXP"))
        vault.add("Forum", "me", "forum.example.org", Secret("forum-pw"), protected = false)
        vault.add("Evil", "x", "https://github.com.evil.net", Secret("evil-pw"))
        session.refresh()
    }

    /** The extension's side: its key pair, the session key, the counters. */
    private inner class Client(private val send: suspend (String) -> String) {
        private var key: ByteArray? = null
        private var sent = 0L
        private var received = 0L

        suspend fun hello() {
            SecureChannel.keyPair().use { ours ->
                val answer = parse(send(buildJsonObject { put("type", "hello"); put("key", Base64.encode(ours.publicKey)) }.toString()))
                assertEquals("tpm2", answer.str("app"))
                assertEquals(BrowserProtocol.VERSION, answer["protocol"]!!.jsonPrimitive.content.toInt())
                val theirs = Base64.decode(answer.str("key"))
                key = SecureChannel.sharedKey(ours, theirs, ours.publicKey + theirs, BrowserProtocol.INFO)
            }
        }

        /** The encrypted request, as sent. */
        fun seal(action: String, fill: JsonObjectBuilder.() -> Unit = {}): String {
            val request = buildJsonObject { put("action", action); fill() }.toString().encodeToByteArray()
            val (iv, data) = SecureChannel.encrypt(key!!, request, "${BrowserProtocol.AAD} request $sent".encodeToByteArray())
            sent++
            return buildJsonObject { put("type", "message"); put("iv", Base64.encode(iv)); put("data", Base64.encode(data)) }.toString()
        }

        suspend fun ask(action: String, fill: JsonObjectBuilder.() -> Unit = {}): JsonObject = open(send(seal(action, fill)))

        fun open(answer: String): JsonObject {
            val outer = parse(answer)
            if (outer["type"] == null) return outer // a plain error
            val data = SecureChannel.decrypt(key!!, Base64.decode(outer.str("iv")), Base64.decode(outer.str("data")), "${BrowserProtocol.AAD} response $received".encodeToByteArray())
            received++
            return parse(data.decodeToString())
        }
    }

    private fun parse(text: String) = BrowserProtocol.json.parseToJsonElement(text).jsonObject
    private fun JsonObject.str(name: String) = get(name)!!.jsonPrimitive.content
    private fun JsonObject.ok() = get("ok")!!.jsonPrimitive.boolean

    private fun client(s: BrowserSession = newSession()) = Client { s.handle(it) }

    /** Paired and authenticated: the id and token kept. */
    private suspend fun paired(): Pair<String, String> {
        val c = client()
        c.hello()
        val answer = c.ask("associate") { put("name", "Firefox on thinkpad") }
        assertTrue(answer.ok(), answer.toString())
        return answer.str("id") to answer.str("token")
    }

    @Test
    fun pairingNeedsTheUsersYesAndKeepsOnlyTheTokensHash() = runBlocking {
        allowed = false
        val c = client()
        c.hello()
        assertEquals("denied", c.ask("associate") { put("name", "Chrome") }.str("code"))
        assertEquals("Chrome", askedFor)
        assertTrue(links.links.isEmpty())
        allowed = true
        val (id, token) = paired()
        assertEquals("Firefox on thinkpad", links.links.single().name)
        assertTrue(token !in links.links.single().tokenHash, "only the hash kept")
        // A new connection: it says who it is; a wrong token isn't taken.
        val again = client()
        again.hello()
        assertEquals("unauthenticated", again.ask("status").str("code"))
        assertEquals("unknown", again.ask("authenticate") { put("id", id); put("token", Base64.encode(ByteArray(32))) }.str("code"))
        assertTrue(again.ask("authenticate") { put("id", id); put("token", token) }.ok())
        assertFalse(again.ask("status")["open"]!!.jsonPrimitive.boolean, "no vault open")
        // Unpaired (in the settings): no more answers.
        links.remove(id)
        assertEquals("unknown", again.ask("status").str("code"))
    }

    @Test
    fun loginsForThePageOnlyAndTheirPasswordsThroughTheTrezor() = runBlocking {
        val (id, token) = paired()
        val c = client()
        c.hello()
        assertTrue(c.ask("authenticate") { put("id", id); put("token", token) }.ok())
        assertEquals("locked", c.ask("logins") { put("url", "https://github.com/login") }.str("code"))
        opened()
        val logins = c.ask("logins") { put("url", "https://www.github.com/login?x=1") }["logins"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("GitHub"), logins.map { it.str("title") }, "github.com.evil.net isn't github.com")
        assertEquals("pavel", logins.single().str("username"))
        assertEquals("https://github.com", logins.single().str("url"))
        val status = c.ask("status")
        assertEquals("One", status.str("vault"))
        assertTrue("Black belt" in status.str("device"), status.toString())
        assertTrue("password" !in logins.single(), "no secrets in the list")
        // Its password: for its own site only; protected, so the Trezor confirms.
        val gh = logins.single().str("id")
        assertEquals("mismatch", c.ask("secret") { put("id", gh); put("url", "https://github.com.evil.net/") }.str("code"))
        val before = trezor.confirmations
        val secret = c.ask("secret") { put("id", gh); put("url", "https://gist.github.com/") }
        assertEquals("gh-pw", secret.str("password"))
        assertEquals(6, secret.str("code").length, "the 2FA code too")
        assertEquals(before + 1, trezor.confirmations)
        // An address without a scheme in the login; not a web page asked for.
        val forum = c.ask("logins") { put("url", "http://forum.example.org/") }["logins"]!!.jsonArray
        assertEquals(1, forum.size)
        assertEquals("bad-request", c.ask("logins") { put("url", "file:///etc/passwd") }.str("code"))
    }

    @Test
    fun theLoginUsedLastComesFirst() = runBlocking {
        val (id, token) = paired()
        val c = client()
        c.hello()
        assertTrue(c.ask("authenticate") { put("id", id); put("token", token) }.ok())
        opened()
        val vault = session.vault!!
        vault.add("Forum work", "boss", "forum.example.org", Secret("w-pw"), protected = false)
        session.refresh()
        suspend fun titles() = c.ask("logins") { put("url", "https://forum.example.org/") }["logins"]!!.jsonArray.map { it.jsonObject.str("title") }
        assertEquals(listOf("Forum work", "Forum"), titles(), "the newer first while neither was used")
        val forum = vault.entries.single { it.title == "Forum" }.id
        assertEquals("forum-pw", c.ask("secret") { put("id", forum); put("url", "https://forum.example.org/") }.str("password"))
        assertEquals(listOf("Forum", "Forum work"), titles(), "filled: now it's the one used last")
        val work = vault.entries.single { it.title == "Forum work" }.id
        assertTrue(c.ask("used") { put("id", work); put("url", "https://forum.example.org/") }.ok())
        assertEquals(listOf("Forum work", "Forum"), titles(), "its username filled in: used last")
        assertEquals("mismatch", c.ask("used") { put("id", work); put("url", "https://example.com/") }.str("code"))
        // For this very site first, a site above it after, however recently used.
        vault.add("Example", "me", "example.org", Secret("e-pw"), protected = false)
        session.refresh()
        assertEquals(listOf("Forum work", "Forum", "Example"), titles())
        val listed = c.ask("logins") { put("url", "https://forum.example.org/") }["logins"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(true, true, false), listed.map { it["exact"]!!.jsonPrimitive.boolean }, "Example is a partial match")
        assertEquals(listOf("example.org"), listed.last()["urls"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(listed.last()["protected"]!!.jsonPrimitive.boolean, "unprotected: no Trezor to wait for")
    }

    @Test
    fun searchFindsAnyLoginAndOneForAnotherSiteIsLinkedOnlyIfTheUserSaysSo() = runBlocking {
        val (id, token) = paired()
        val c = client()
        c.hello()
        assertTrue(c.ask("authenticate") { put("id", id); put("token", token) }.ok())
        opened()
        suspend fun search(query: String, url: String = "https://example.org/") =
            c.ask("search") { put("query", query); put("url", url) }["logins"]!!.jsonArray.map { it.jsonObject }
        val found = search("github")
        assertEquals(setOf("GitHub", "Evil"), found.map { it.str("title") }.toSet(), "by any field, as the list's search")
        assertTrue(found.none { "password" in it }, "no secrets")
        assertEquals("GitHub", search("", "https://github.com/").first().str("title"), "the page's own first")
        assertEquals("bad-request", c.ask("search") { put("query", "color:red") }.str("code"))
        // Filling GitHub on example.org: tpm2 asks to add the site; no: still not for it.
        val gh = found.single { it.str("title") == "GitHub" }.str("id")
        ports.answer = false
        assertEquals("denied", c.ask("link") { put("id", gh); put("url", "https://example.org/login") }.str("code"))
        assertEquals("mismatch", c.ask("secret") { put("id", gh); put("url", "https://example.org/login") }.str("code"))
        ports.answer = true
        assertTrue(c.ask("link") { put("id", gh); put("url", "https://example.org/login") }.ok())
        assertTrue("example.org" in ports.asked.last())
        assertEquals(listOf("https://github.com", "https://example.org"), session.vault!!.entry(gh).urls)
        assertEquals("gh-pw", c.ask("secret") { put("id", gh); put("url", "https://example.org/login") }.str("password"))
        // Copied by tpm2 itself, for any login: nothing comes back.
        val evil = search("evil").single().str("id")
        val copied = c.ask("copy") { put("id", evil); put("what", "password") }
        assertTrue(copied.ok() && "password" !in copied)
        assertTrue(c.ask("copy") { put("id", evil); put("what", "username") }.ok())
        assertEquals(listOf("evil-pw", "x"), ports.copied)
        assertEquals("bad-request", c.ask("copy") { put("id", evil); put("what", "note") }.str("code"))
        val asked = ports.asked.size
        assertTrue(c.ask("link") { put("id", gh); put("url", "https://www.example.org/") }.ok())
        assertEquals(asked, ports.asked.size, "already for it: not asked again")
    }

    @Test
    fun aChangedOrReplayedMessageEndsTheConnection() = runBlocking {
        val s = newSession()
        val c = client(s)
        c.hello()
        val first = c.seal("status")
        c.open(s.handle(first))
        // The same message again: its counter is past, it doesn't decrypt.
        assertEquals("bad-request", parse(s.handle(first)).str("code"))
        // And the connection is done: no key any more.
        assertEquals("bad-request", parse(s.handle(c.seal("status"))).str("code"))
        assertEquals("bad-request", parse(newSession().handle("""{"type":"message","iv":"AA==","data":"AA=="}""")).str("code"), "no hello first")
        assertEquals("bad-request", parse(newSession().handle("not json")).str("code"))
    }

    @Test
    fun theSocketCarriesFramedMessagesForThisUserOnly() = runBlocking {
        val path = dir.resolve("run").resolve("browser.sock")
        BrowserSocket(path) { newSession() }.use { socket ->
            assertTrue(socket.start())
            assertFalse(BrowserSocket(path) { newSession() }.start(), "a second one leaves it to the first")
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
            SocketChannel.open(UnixDomainSocketAddress.of(path)).use { channel ->
                val c = Client { message ->
                    BrowserSocket.writeFrame(channel, message)
                    BrowserSocket.readFrame(channel)!!
                }
                c.hello()
                assertTrue(c.ask("associate") { put("name", "Chromium") }.ok())
            }
        }
        assertFalse(Files.exists(path), "closed: the socket file goes")
        // A file left by one that ended (not answering) is replaced.
        Files.createDirectories(path.parent)
        Files.writeString(path, "")
        BrowserSocket(path) { newSession() }.use { assertTrue(it.start()) }
    }

    @Test
    fun aLoginIsForItsSite() {
        assertTrue(BrowserMatch.matches("https://github.com", "https://github.com/x"))
        assertTrue(BrowserMatch.matches("https://accounts.google.com\nyoutube.com", "https://www.youtube.com/"), "any of its URLs")
        assertTrue(BrowserMatch.matches("https://accounts.google.com\nyoutube.com", "https://google.com/"), "partly: google.com's site")
        assertFalse(BrowserMatch.exact("https://accounts.google.com\nyoutube.com", "https://google.com/"))
        assertTrue(BrowserMatch.matches("github.com", "https://login.github.com/"))
        assertTrue(BrowserMatch.matches("https://www.github.com/login", "https://github.com"))
        assertFalse(BrowserMatch.matches("https://github.com", "https://github.com.evil.net/"))
        assertFalse(BrowserMatch.matches("https://github.com", "https://notgithub.com/"))
        assertTrue(BrowserMatch.matches("https://login.github.com", "https://gist.github.com/"), "partly: the same site")
        assertFalse(BrowserMatch.matches("", "https://github.com/"))
        assertNull(BrowserMatch.host("chrome://settings"))
        assertEquals("example.org", BrowserMatch.host("https://user:pw@example.org:8443/a"))
    }
}
