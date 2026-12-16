package tpm2.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import tpm2.vault.BrowserLink
import tpm2.vault.Entry
import tpm2.vault.EntryQuery
import tpm2.vault.ItemKind
import tpm2.vault.SecureChannel
import tpm2.vault.Totp
import tpm2.vault.Urls
import kotlin.io.encoding.Base64

/**
 * The browser extension's protocol (version 1), one [BrowserSession] per connection. Messages are
 * JSON; the transport (the socket, the native host) carries them as they are.
 *
 * 1. `{"type":"hello","key":<the extension's X25519 public key, base64>}` is answered with the
 *    app's: `{"type":"hello","key":…,"app":"tpm2","protocol":1}`. Both derive the session key:
 *    HKDF-SHA256 over the X25519 secret, salt = the extension's key then the app's, info
 *    [INFO]. A new key pair each connection, on both sides.
 * 2. Everything else is `{"type":"message","iv":…,"data":…}`: a JSON request or response,
 *    AES-256-GCM with the session key; the AAD names the direction and counts the messages
 *    ("tpm2-browser/1 request 0", "… response 0", "… request 1", …), so none can be replayed,
 *    reordered or sent back.
 *
 * Requests (`{"action":…, …}`); answers are `{"ok":true, …}` or `{"ok":false,"code":…,"error":…}`:
 * - `associate {name}`: pairs the extension, if the user allows it here; answers its `id` and a
 *   `token` (base64) to keep: only the token's hash is kept here.
 * - `authenticate {id, token}`: a paired extension says who it is; needed for the rest.
 * - `status`: whether a vault is open (`open`), its name (`vault`).
 * - `logins {url}`: the passwords whose URL matches the page's, the one used last first (`logins`: `id`, `title`, `used`,
 *   `username`), none of their secrets.
 * - `secret {id, url}`: the password (`username`, `password`, the 2FA `code` if it has a key), of
 *   a login matching the page only; a protected one asks the Trezor first.
 * - `search {query, url}`: the logins the search finds in the whole vault (`more` if it found more
 *   than it lists), each with `url` and whether it's `forPage`; no secrets.
 * - `link {id, url}`: adds the page's site to the login's URLs if the user says so in tpm2.
 * - `copy {id, what}`: tpm2 copies the login's `username` or `password` to the clipboard itself.
 *
 * Codes: `bad-request`, `unknown` (not paired, or no longer), `denied` (pairing not allowed),
 * `unauthenticated`, `locked` (no vault open), `not-found`, `mismatch` (the login isn't for that
 * page), `cancelled`, `failed`.
 */
object BrowserProtocol {
    const val VERSION = 1
    const val INFO = "tpm2 browser channel v1"
    internal const val AAD = "tpm2-browser/1"

    /** The longest message taken (a request is small; this keeps a bad one from using up memory). */
    const val MAX_MESSAGE = 64 * 1024

    internal val json = Json { ignoreUnknownKeys = true }
}

/** Where the paired browser extensions are kept (this computer's configuration, on the desktop). */
interface BrowserLinks {
    val links: List<BrowserLink>
    fun add(link: BrowserLink)
    fun remove(id: String)
}

/**
 * One connection from the browser extension (see [BrowserProtocol]). [handle] takes a message and
 * answers it; [onApp] runs what needs the open vault where the front end runs the session (its
 * app thread), [allow] asks the user whether to pair an extension.
 */
class BrowserSession(
    private val links: BrowserLinks,
    private val onApp: suspend (suspend AppSession.() -> JsonObject) -> JsonObject,
    private val allow: suspend (name: String) -> Boolean,
    private val now: () -> Long,
) : AutoCloseable {
    private var key: ByteArray? = null
    private var received = 0L
    private var sent = 0L
    /** The paired extension this connection proved to be; `null`: not yet. */
    private var link: BrowserLink? = null

    /** The answer to [message] (a JSON object, as text). */
    suspend fun handle(message: String): String {
        val outer = try {
            BrowserProtocol.json.parseToJsonElement(message).jsonObject
        } catch (e: Exception) {
            return plain(error("bad-request", "Not a JSON object"))
        }
        return when (outer.string("type")) {
            "hello" -> hello(outer)
            "message" -> {
                val key = key ?: return plain(error("bad-request", "Say hello first"))
                val request = try {
                    val data = SecureChannel.decrypt(key, b64(outer.string("iv")), b64(outer.string("data")), aad("request", received))
                    BrowserProtocol.json.parseToJsonElement(data.decodeToString()).jsonObject
                } catch (e: Exception) {
                    appLog.warn { "browser: a message that doesn't decrypt; the connection ends" }
                    close()
                    return plain(error("bad-request", "Can't read the message"))
                }
                received++
                encrypted(key, answer(request))
            }
            else -> plain(error("bad-request", "Unknown message type"))
        }
    }

    private fun hello(outer: JsonObject): String {
        if (key != null) return plain(error("bad-request", "Hello once per connection"))
        val theirs = try {
            b64(outer.string("key")).also { require(it.size == 32) }
        } catch (e: Exception) {
            return plain(error("bad-request", "A hello needs the extension's public key"))
        }
        SecureChannel.keyPair().use { ours ->
            key = SecureChannel.sharedKey(ours, theirs, theirs + ours.publicKey, BrowserProtocol.INFO)
            return buildJsonObject {
                put("type", "hello")
                put("key", Base64.encode(ours.publicKey))
                put("app", "tpm2")
                put("protocol", BrowserProtocol.VERSION)
            }.toString()
        }
    }

    private suspend fun answer(request: JsonObject): JsonObject = when (request.string("action")) {
        "associate" -> associate(request)
        "authenticate" -> authenticate(request)
        "status" -> authenticated { onApp { status() } }
        "logins" -> authenticated { logins(request) }
        "secret" -> authenticated { secret(request) }
        "search" -> authenticated { search(request) }
        "link" -> authenticated { link(request) }
        "copy" -> authenticated { copy(request) }
        "used" -> authenticated { used(request) }
        else -> error("bad-request", "Unknown action")
    }

    private suspend fun associate(request: JsonObject): JsonObject {
        val name = request.string("name").trim().take(60).ifEmpty { "Browser" }
        if (!allow(name)) return error("denied", "Not allowed here")
        val token = SecureChannel.randomBytes(32)
        val id = hex(SecureChannel.randomBytes(8))
        val added = BrowserLink(id, name, hex(SecureChannel.sha256(token)), now())
        links.add(added)
        link = added
        appLog.info { "browser “$name” paired ($id)" }
        return ok { put("id", id); put("token", Base64.encode(token)) }
    }

    private fun authenticate(request: JsonObject): JsonObject {
        val known = links.links.find { it.id == request.string("id") }
        val token = runCatching { b64(request.string("token")) }.getOrNull()
        if (known == null || token == null || !sameBytes(hex(SecureChannel.sha256(token)), known.tokenHash)) {
            return error("unknown", "Not paired with this computer (any more): pair again")
        }
        link = known
        return ok {}
    }

    private suspend fun authenticated(action: suspend () -> JsonObject): JsonObject {
        val l = link ?: return error("unauthenticated", "Authenticate first")
        // Unpaired meanwhile (in the settings): it can't ask any more.
        if (links.links.none { it.id == l.id }) return error("unknown", "No longer paired with this computer")
        return action()
    }

    private fun AppSession.status(): JsonObject = ok {
        put("open", vault != null)
        vault?.let { put("vault", it.label) }
        opened.value.trezor.takeIf { it.isNotEmpty() }?.let { put("device", it) }
    }

    private suspend fun logins(request: JsonObject): JsonObject {
        val url = request.string("url")
        val host = BrowserMatch.host(url) ?: return error("bad-request", "Not a web page's address")
        return onApp {
            val vault = vault ?: return@onApp error("locked", "No vault open in tpm2")
            // For this very site first, then for another part of its site (google.com, mail.google.com on accounts.google.com);
            // in each, the one used last first: read (filled, shown, copied), or else changed.
            val found = vault.entries.filter { it.kind == ItemKind.LOGIN && !it.trashed && BrowserMatch.matches(it.url, url) }
                .sortedWith(compareByDescending<Entry> { BrowserMatch.exact(it.url, url) }.thenByDescending { maxOf(it.readAt, it.modified) })
            appLog.info { "browser “${link?.name}”: ${found.size} logins for $host" }
            ok {
                put("logins", buildJsonArray {
                    for (e in found) add(buildJsonObject {
                        put("id", e.id); put("title", e.title); put("username", e.username); put("used", maxOf(e.readAt, e.modified))
                        put("url", ItemText.urls(e.url))
                        put("urls", buildJsonArray { Urls.of(e.url).forEach { add(it) } })
                        put("exact", BrowserMatch.exact(e.url, url))
                        put("protected", e.protected)
                    })
                })
            }
        }
    }

    /**
     * The logins the search [request]'s `query` finds in the whole vault (as the list's search),
     * those for its `url` (the page) first, then the one used last; at most [SEARCH_LIMIT]. No
     * secrets; one not for the page is filled in only after [link].
     */
    private suspend fun search(request: JsonObject): JsonObject {
        val url = request.string("url")
        val query = try {
            EntryQuery.parse(request.string("query"))
        } catch (e: IllegalArgumentException) {
            return error("bad-request", e.message ?: "Can't read the search")
        }
        return onApp {
            val vault = vault ?: return@onApp error("locked", "No vault open in tpm2")
            val found = vault.entries.filter { it.kind == ItemKind.LOGIN && !it.trashed && query.matches(it) }
                .sortedWith(
                    compareByDescending<Entry> { BrowserMatch.exact(it.url, url) }
                        .thenByDescending { BrowserMatch.matches(it.url, url) }
                        .thenByDescending { maxOf(it.readAt, it.modified) },
                )
            ok {
                put("more", found.size > SEARCH_LIMIT)
                put("logins", buildJsonArray {
                    for (e in found.take(SEARCH_LIMIT)) add(buildJsonObject {
                        put("id", e.id); put("title", e.title); put("username", e.username); put("used", maxOf(e.readAt, e.modified))
                        put("url", ItemText.urls(e.url))
                        put("urls", buildJsonArray { Urls.of(e.url).forEach { add(it) } })
                        put("exact", BrowserMatch.exact(e.url, url))
                        put("protected", e.protected)
                        put("forPage", BrowserMatch.matches(e.url, url))
                    })
                })
            }
        }
    }

    /**
     * Adds the page's site (the [request]'s `url`) to login `id`'s URLs, if the user says so in
     * tpm2: a login found by searching is then filled in there, now and later. Asked in tpm2, not
     * the browser, so a page can't make it happen.
     */
    private suspend fun link(request: JsonObject): JsonObject {
        val id = request.string("id")
        val url = request.string("url")
        val host = BrowserMatch.host(url) ?: return error("bad-request", "Not a web page's address")
        return onApp {
            val vault = vault ?: return@onApp error("locked", "No vault open in tpm2")
            val entry = vault.entries.find { it.id == id && it.kind == ItemKind.LOGIN && !it.trashed }
                ?: return@onApp error("not-found", "No such login")
            if (BrowserMatch.matches(entry.url, url)) return@onApp ok {}
            val sure = questions.confirm(
                "Browser extension",
                "“${link?.name}” asks to fill in “${entry.title}” on $host.\n\nAdd $host to its URLs, so it's for that site?",
            )
            if (!sure) return@onApp error("denied", "Not added in tpm2")
            vault.edit(id, url = entry.url + "\nhttps://$host")
            refresh()
            appLog.info { "browser “${link?.name}”: $host added to ${id.take(8)}" }
            notices.info("$host added to “${entry.title}”")
            ok {}
        }
    }

    /**
     * tpm2 copies login `id`'s `what` (`username` or `password`) to the clipboard itself, as its own
     * copy does (a password is cleared after a while; a protected one asks the Trezor): the secret
     * never goes to the browser, so it's for any login, not only the page's.
     */
    private suspend fun copy(request: JsonObject): JsonObject {
        val id = request.string("id")
        val what = request.string("what")
        if (what != "username" && what != "password") return error("bad-request", "Copy the username or the password")
        return onApp {
            val vault = vault ?: return@onApp error("locked", "No vault open in tpm2")
            val entry = vault.entries.find { it.id == id && it.kind == ItemKind.LOGIN && !it.trashed }
                ?: return@onApp error("not-found", "No such login")
            appLog.info { "browser “${link?.name}”: copy the $what of ${id.take(8)}" }
            val copied = if (what == "username") copyUsername(id) else copySecret(id)
            if (copied) ok {} else error(if (what == "username") "failed" else "cancelled", if (what == "username") "Not copied (no username?)" else "Not copied (cancelled on the Trezor, or it failed)")
        }
    }

    /**
     * Records that login `id` was used on the page `url` without its password (its username filled
     * in, on the first page of a login in two steps): it comes first on the next page.
     */
    private suspend fun used(request: JsonObject): JsonObject {
        val id = request.string("id")
        val url = request.string("url")
        return onApp {
            val vault = vault ?: return@onApp error("locked", "No vault open in tpm2")
            val entry = vault.entries.find { it.id == id && it.kind == ItemKind.LOGIN && !it.trashed }
                ?: return@onApp error("not-found", "No such login")
            if (!BrowserMatch.matches(entry.url, url)) return@onApp error("mismatch", "That login isn't for this page")
            used(id)
            ok {}
        }
    }

    private suspend fun secret(request: JsonObject): JsonObject {
        val id = request.string("id")
        val url = request.string("url")
        return onApp {
            val vault = vault ?: return@onApp error("locked", "No vault open in tpm2")
            val entry = vault.entries.find { it.id == id && it.kind == ItemKind.LOGIN && !it.trashed }
                ?: return@onApp error("not-found", "No such login")
            // Only for its own site: a page elsewhere doesn't get it, whatever it asks.
            if (!BrowserMatch.matches(entry.url, url)) return@onApp error("mismatch", "That login isn't for this page")
            val revealed = reveal(id) ?: return@onApp error("cancelled", "Not revealed (cancelled on the Trezor, or it failed)")
            try {
                val secret = revealed.latest.secret
                appLog.info { "browser “${link?.name}”: the password of ${id.take(8)} filled in on ${BrowserMatch.host(url)}" }
                // Said where tpm2 shows messages: nothing goes to a browser unseen.
                notices.info("“${link?.name}” filled in “${entry.title}” on ${BrowserMatch.host(url)}")
                ok {
                    put("username", entry.username)
                    put("password", secret.password)
                    Totp.parse(secret.totp)?.let { put("code", it.code()) }
                }
            } finally {
                revealed.close()
            }
        }
    }

    private fun aad(direction: String, n: Long) = "${BrowserProtocol.AAD} $direction $n".encodeToByteArray()

    private fun encrypted(key: ByteArray, answer: JsonObject): String {
        val (iv, data) = SecureChannel.encrypt(key, answer.toString().encodeToByteArray(), aad("response", sent))
        sent++
        return buildJsonObject {
            put("type", "message")
            put("iv", Base64.encode(iv))
            put("data", Base64.encode(data))
        }.toString()
    }

    override fun close() {
        key?.fill(0)
        key = null
    }

    private companion object {
        const val SEARCH_LIMIT = 30

        fun JsonObject.string(name: String): String = (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()

        fun b64(text: String): ByteArray = Base64.decode(text)

        fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        /** Compared in constant time. */
        fun sameBytes(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var diff = 0
            for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
            return diff == 0
        }

        fun plain(answer: JsonObject) = answer.toString()

        fun ok(fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject { put("ok", true); fill() }

        fun error(code: String, text: String) = buildJsonObject { put("ok", false); put("code", code); put("error", text) }
    }
}

/**
 * Which logins are for which page: by site, "www." aside; only web pages (http, https). A login
 * is for exactly its host, and partly for any host of the same registrable domain (see
 * [PublicSuffixes]): facebook.com's and accountscenter.facebook.com's are both for
 * www.facebook.com. Not across a public suffix: one for example.github.io isn't for
 * other.github.io, and one for co.uk is for no page but co.uk.
 */
object BrowserMatch {
    /** The host of a web page's [url] (lowercase, "www." aside); `null` if it isn't one. */
    fun host(url: String): String? {
        val text = url.trim()
        val scheme = text.substringBefore("://", "").lowercase()
        if (scheme !in setOf("http", "https")) return null
        return hostOf(text.substringAfter("://"))
    }

    /**
     * Whether a login whose URLs are [entryUrl] (one per line, each with or without the scheme) is
     * for the page at [pageUrl]: one of them is.
     */
    fun matches(entryUrl: String, pageUrl: String): Boolean {
        val page = host(pageUrl) ?: return false
        return Urls.of(entryUrl).any { url ->
            val entry = (if ("://" in url) host(url) else hostOf(url)) ?: return@any false
            page == entry || sameSite(page, entry)
        }
    }

    /** Whether one of [entryUrl]'s URLs is for exactly the site of [pageUrl] (`www.` aside), not one above it. */
    fun exact(entryUrl: String, pageUrl: String): Boolean {
        val page = host(pageUrl) ?: return false
        return Urls.of(entryUrl).any { url -> ((if ("://" in url) host(url) else hostOf(url))) == page }
    }

    /** Both hosts of one registrable domain (never an IP address, nor a public suffix itself). */
    private fun sameSite(a: String, b: String): Boolean {
        val site = PublicSuffixes.shipped.registrable(a) ?: return false
        return site == PublicSuffixes.shipped.registrable(b)
    }

    private fun hostOf(rest: String): String? {
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val host = (if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')).lowercase().removePrefix("www.")
        return host.takeIf { it.isNotEmpty() && it.any { c -> c.isLetterOrDigit() } }
    }
}
