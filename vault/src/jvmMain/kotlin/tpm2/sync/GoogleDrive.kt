package tpm2.sync

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.*

/** Google's endpoints; replaced in tests. */
data class GoogleEndpoints(
    val auth: String = "https://accounts.google.com/o/oauth2/v2/auth",
    val token: String = "https://oauth2.googleapis.com/token",
    val api: String = "https://www.googleapis.com/drive/v3",
    val upload: String = "https://www.googleapis.com/upload/drive/v3",
)

/**
 * Signs in to Google (OAuth 2.0 for installed apps: the browser, a loopback redirect and PKCE) and
 * keeps the tokens in [tokenFile], readable only by the user. The scope is `drive.file`: tpm2 sees
 * only the files it made, nothing else in the Drive.
 */
class GoogleAuth(
    private val clientId: String,
    private val clientSecret: String?,
    private val tokenFile: Path,
    private val endpoints: GoogleEndpoints = GoogleEndpoints(),
    private val http: HttpClient = defaultHttpClient(),
) {
    private var tokens: Tokens? = null

    val signedIn: Boolean get() = load()?.refreshToken != null

    /**
     * Starts signing in: open [SignIn.url] in a browser. Google then sends the browser back to a
     * local port, which completes [SignIn.await]; if the browser runs on another computer, that page
     * doesn't load, and the address it shows can be given to [SignIn.complete] instead.
     */
    fun startSignIn(loginHint: String? = null): SignIn = SignIn(loginHint).also { syncLog.info { "Google: signing in (waiting on ${it.redirectAddress})" } }

    /** Signs in, waiting up to [timeout]: [openBrowser] gets the address to open. */
    fun signIn(openBrowser: (String) -> Unit, timeout: Duration = Duration.ofMinutes(5)) {
        startSignIn().use { session ->
            openBrowser(session.url)
            session.await(timeout)
        }
    }

    /** One attempt to sign in; see [startSignIn]. Close it when done (it stops the local server). */
    inner class SignIn internal constructor(private val loginHint: String? = null) : AutoCloseable {
        private val verifier = randomUrlSafe(32)
        private val state = randomUrlSafe(16)
        private val answer = CompletableFuture<Map<String, String>>()
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        private val redirect: String
        internal val redirectAddress: String get() = redirect

        init {
            server.createContext("/") { exchange ->
                val query = parseQuery(exchange.requestURI.rawQuery ?: "")
                val ok = query["state"] == state && query["code"] != null
                val page = if (ok) "Signed in. You can close this tab and go back to tpm2."
                else "Not signed in: ${query["error"] ?: "unexpected answer"}. Go back to tpm2."
                val bytes = "<!DOCTYPE html><html><body style=\"font-family:sans-serif\"><p>$page</p></body></html>".toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                if (query["state"] == state) answer.complete(query)
            }
            server.start()
            redirect = "http://127.0.0.1:${server.address.port}"
        }

        /** The address to open in a browser. */
        val url: String = endpoints.auth + "?" + form(
            *listOfNotNull(loginHint?.let { "login_hint" to it }).toTypedArray(), // the account expected, suggested
            "client_id" to clientId,
            "redirect_uri" to redirect,
            "response_type" to "code",
            "scope" to SCOPE,
            "code_challenge" to base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())),
            "code_challenge_method" to "S256",
            "state" to state,
            "access_type" to "offline",
            // Every time: the account to use (there may be several targets with different ones), and a refresh token.
            "prompt" to "select_account consent",
        )

        /**
         * Completes the sign-in with the address the browser ended on (`http://127.0.0.1:…/?state=…&code=…`),
         * pasted by the user. Fails if it isn't one from this attempt.
         */
        fun complete(pasted: String) {
            val query = parseQuery(pasted.trim().substringAfter('?', "").substringBefore('#'))
            if (query["state"] != state || (query["code"] == null && query["error"] == null)) {
                throw SyncException("That's not the address the browser ended on after signing in (it starts with $redirect)")
            }
            syncLog.info { "Google: the sign-in address was pasted" }
            answer.complete(query)
        }

        /** Stops waiting: [await] fails. */
        fun cancel() {
            syncLog.info { "Google: signing in cancelled" }
            answer.completeExceptionally(SyncCancelledException())
        }

        /** Waits for the answer (from the browser or [complete]), then gets and keeps the tokens. */
        fun await(timeout: Duration = Duration.ofMinutes(5)) {
            val answer = try {
                answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                throw SyncException("Signing in to Google took too long")
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
            val code = answer["code"] ?: throw SyncException("Google didn't sign in: ${answer["error"] ?: "no code"}")
            save(
                tokenRequest(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to redirect,
                    "code_verifier" to verifier,
                ),
            )
            syncLog.info { "Google: signed in" }
        }

        override fun close() = server.stop(0)
    }

    /** A valid access token, refreshed if needed. */
    fun accessToken(forceRefresh: Boolean = false): String {
        val current = load() ?: throw SignInRequiredException("Not signed in to Google Drive")
        if (!forceRefresh && current.accessToken != null && current.expires > System.currentTimeMillis() + 60_000) return current.accessToken
        val refresh = current.refreshToken ?: throw SignInRequiredException("Sign in to Google Drive again")
        syncLog.debug { "Google: refreshing the access token" }
        save(tokenRequest("grant_type" to "refresh_token", "refresh_token" to refresh), refresh)
        return load()!!.accessToken!!
    }

    fun signOut() {
        syncLog.info { "Google: signed out" }
        tokens = null
        tokenFile.deleteIfExists()
    }

    private fun tokenRequest(vararg fields: Pair<String, String>): JsonObject {
        val all = listOf("client_id" to clientId) + listOfNotNull(clientSecret?.let { "client_secret" to it }) + fields
        val request = HttpRequest.newBuilder(URI(endpoints.token))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(BodyPublishers.ofString(form(*all.toTypedArray())))
            .build()
        val response = http.send(request, BodyHandlers.ofString())
        val body = runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
        if (response.statusCode() != 200 || body == null) {
            val error = body?.get("error")?.jsonPrimitive?.contentOrNull
            syncLog.warn { "Google sign-in request failed: ${response.statusCode()} ${error ?: ""}" }
            if (error == "invalid_grant") throw SignInRequiredException("Google ended the sign-in; sign in to Google Drive again")
            throw SyncException("Google sign-in failed (${response.statusCode()}${error?.let { ": $it" } ?: ""})")
        }
        return body
    }

    private fun save(response: JsonObject, previousRefresh: String? = null) {
        val updated = Tokens(
            accessToken = response["access_token"]?.jsonPrimitive?.contentOrNull,
            expires = System.currentTimeMillis() + (response["expires_in"]?.jsonPrimitive?.longOrNull ?: 0) * 1000,
            refreshToken = response["refresh_token"]?.jsonPrimitive?.contentOrNull ?: previousRefresh,
        )
        tokens = updated
        tokenFile.toAbsolutePath().parent.createDirectories()
        val tmp = Files.createTempFile(tokenFile.toAbsolutePath().parent, ".token", ".tmp")
        try {
            runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
            tmp.writeText(json.encodeToString(Tokens.serializer(), updated))
            tmp.moveTo(tokenFile, overwrite = true)
        } finally {
            tmp.deleteIfExists()
        }
    }

    private fun load(): Tokens? = tokens ?: if (!tokenFile.exists()) null
    else runCatching { json.decodeFromString(Tokens.serializer(), tokenFile.readText()) }.getOrNull()?.also { tokens = it }

    @Serializable
    private data class Tokens(val accessToken: String? = null, val expires: Long = 0, val refreshToken: String? = null)

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.file"
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/**
 * Vaults in Google Drive, in a folder `tpm2` in My Drive: `tpm2/<vault id>/` with `vault.tpm2` and
 * the folders `changes`, `snapshots` and `files`, as on disk.
 */
class GoogleDriveProvider(
    private val auth: GoogleAuth,
    private val endpoints: GoogleEndpoints = GoogleEndpoints(),
    private val http: HttpClient = defaultHttpClient(),
) : SyncProvider {
    private var rootId: String? = null

    /** Who's signed in, e.g. for the target's name; `null` if Google doesn't tell. */
    fun account(): String? = runCatching {
        val about = getJson("${endpoints.api}/about?fields=user(emailAddress,displayName)")
        about["user"]?.jsonObject?.let { it["emailAddress"]?.jsonPrimitive?.contentOrNull ?: it["displayName"]?.jsonPrimitive?.contentOrNull }
    }.getOrNull()

    override fun vaults(): List<String> {
        val root = root(create = false) ?: return emptyList()
        return children(root, foldersOnly = true).map { it.name }.filter { it.matches(VAULT_ID) }.distinct().sorted()
    }

    override fun store(vaultId: String): RemoteStore {
        require(vaultId.matches(VAULT_ID)) { "Invalid vault ID" }
        return DriveStore(vaultId)
    }

    /** Deletes the vault's folder (with what's in it; tpm2 made all of it). */
    override fun remove(vaultId: String) {
        require(vaultId.matches(VAULT_ID)) { "Invalid vault ID" }
        val root = root(create = false) ?: return
        for (folder in children(root, foldersOnly = true).filter { it.name == vaultId }) {
            send({ HttpRequest.newBuilder(URI("${endpoints.api}/files/${folder.id}")).DELETE() }, BodyHandlers.discarding(), allow404 = true)
        }
    }

    private inner class DriveStore(private val vaultId: String) : RemoteStore {
        private var folderId: String? = null
        private val subfolders = mutableMapOf<String, String>()
        /** Blob name → its files' IDs (the same name can be uploaded twice at the same time). */
        private val ids = mutableMapOf<String, List<String>>()

        private var listed = false

        override fun list(): Map<String, Long> {
            ids.clear()
            listed = true
            val folder = folder(create = false) ?: return emptyMap()
            val sizes = mutableMapOf<String, Long>()
            for (child in children(folder, foldersOnly = false)) {
                if (child.folder) {
                    subfolders.putIfAbsent(child.name, child.id)
                    for (file in children(child.id, foldersOnly = false).filter { !it.folder }) {
                        val name = "${child.name}/${file.name}"
                        ids[name] = ids[name].orEmpty() + file.id
                        sizes[name] = file.size
                    }
                } else {
                    ids[child.name] = ids[child.name].orEmpty() + child.id
                    sizes[child.name] = child.size
                }
            }
            return sizes
        }

        override fun download(name: String, target: Path) {
            if (!listed) list() // the file IDs come from the listing
            val id = ids[name]?.first() ?: throw SyncException("$name isn't in Google Drive")
            send({ HttpRequest.newBuilder(URI("${endpoints.api}/files/$id?alt=media")).GET() }, BodyHandlers.ofFile(target))
        }

        override fun upload(name: String, source: Path) {
            val existing = ids[name]?.firstOrNull()
            if (existing != null) {
                send({
                    HttpRequest.newBuilder(URI("${endpoints.upload}/files/$existing?uploadType=media"))
                        .header("Content-Type", "application/octet-stream")
                        .method("PATCH", BodyPublishers.ofFile(source))
                }, BodyHandlers.discarding())
                return
            }
            val parts = name.split('/')
            val parent = if (parts.size == 1) folder(create = true)!! else subfolder(parts[0])
            val boundary = "tpm2-" + randomUrlSafe(12)
            val metadata = buildJsonObject {
                put("name", parts.last())
                putJsonArray("parents") { add(parent) }
            }
            val response = send({
                HttpRequest.newBuilder(URI("${endpoints.upload}/files?uploadType=multipart&fields=id"))
                    .header("Content-Type", "multipart/related; boundary=$boundary")
                    .POST(
                        BodyPublishers.concat(
                            BodyPublishers.ofString(
                                "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
                                    "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n",
                            ),
                            BodyPublishers.ofFile(source),
                            BodyPublishers.ofString("\r\n--$boundary--\r\n"),
                        ),
                    )
            }, BodyHandlers.ofString())
            val id = Json.parseToJsonElement(response.body()).jsonObject["id"]!!.jsonPrimitive.content
            ids[name] = listOf(id)
        }

        override fun delete(name: String) {
            for (id in ids.remove(name).orEmpty()) {
                send({ HttpRequest.newBuilder(URI("${endpoints.api}/files/$id")).DELETE() }, BodyHandlers.discarding(), allow404 = true)
            }
        }

        private fun folder(create: Boolean): String? {
            folderId?.let { return it }
            val root = root(create) ?: return null
            folderId = find(root, vaultId, folder = true) ?: if (create) createFolder(root, vaultId) else null
            return folderId
        }

        private fun subfolder(name: String): String = subfolders.getOrPut(name) {
            val parent = folder(create = true)!!
            find(parent, name, folder = true) ?: createFolder(parent, name)
        }
    }

    private fun root(create: Boolean): String? {
        rootId?.let { return it }
        rootId = find("root", ROOT_FOLDER, folder = true) ?: if (create) createFolder("root", ROOT_FOLDER) else null
        return rootId
    }

    /** The oldest matching item: should two computers make the same folder at once, both use the same one. */
    private fun find(parent: String, name: String, folder: Boolean): String? {
        val q = "'$parent' in parents and name = '${name.replace("'", "\\'")}' and trashed = false" +
            if (folder) " and mimeType = '$FOLDER_TYPE'" else ""
        val result = getJson("${endpoints.api}/files?" + form("q" to q, "orderBy" to "createdTime", "fields" to "files(id)", "pageSize" to "10"))
        return result["files"]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
    }

    private fun createFolder(parent: String, name: String): String {
        val body = buildJsonObject {
            put("name", name)
            put("mimeType", FOLDER_TYPE)
            putJsonArray("parents") { add(parent) }
        }
        val response = send({
            HttpRequest.newBuilder(URI("${endpoints.api}/files?fields=id"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(body.toString()))
        }, BodyHandlers.ofString())
        return Json.parseToJsonElement(response.body()).jsonObject["id"]!!.jsonPrimitive.content
    }

    private data class Item(val id: String, val name: String, val size: Long, val folder: Boolean)

    private fun children(parent: String, foldersOnly: Boolean): List<Item> {
        val items = mutableListOf<Item>()
        var page: String? = null
        do {
            val q = "'$parent' in parents and trashed = false" + if (foldersOnly) " and mimeType = '$FOLDER_TYPE'" else ""
            val result = getJson(
                "${endpoints.api}/files?" + form(
                    *listOfNotNull(
                        "q" to q,
                        "fields" to "nextPageToken,files(id,name,size,mimeType)",
                        "pageSize" to "1000",
                        "orderBy" to "createdTime",
                        page?.let { "pageToken" to it },
                    ).toTypedArray(),
                ),
            )
            result["files"]?.jsonArray?.forEach { element ->
                val o = element.jsonObject
                items += Item(
                    o["id"]!!.jsonPrimitive.content,
                    o["name"]!!.jsonPrimitive.content,
                    o["size"]?.jsonPrimitive?.longOrNull ?: 0,
                    o["mimeType"]?.jsonPrimitive?.contentOrNull == FOLDER_TYPE,
                )
            }
            page = result["nextPageToken"]?.jsonPrimitive?.contentOrNull
        } while (page != null)
        return items
    }

    private fun getJson(url: String): JsonObject =
        Json.parseToJsonElement(send({ HttpRequest.newBuilder(URI(url)).GET() }, BodyHandlers.ofString()).body()).jsonObject

    /**
     * Sends a request with the access token. An expired token is refreshed once; rate limits and
     * server errors are retried a few times, waiting longer each time.
     */
    private fun <T> send(build: () -> HttpRequest.Builder, handler: HttpResponse.BodyHandler<T>, allow404: Boolean = false): HttpResponse<T> {
        var refreshed = false
        var attempt = 0
        while (true) {
            val request = build().header("Authorization", "Bearer ${auth.accessToken()}")
                .timeout(Duration.ofMinutes(2)).build()
            val response = try {
                http.send(request, handler)
            } catch (e: java.io.IOException) {
                if (++attempt > RETRIES) throw SyncException("Can't reach Google Drive: ${e.message ?: e.javaClass.simpleName}", e)
                syncLog.info { "Google Drive unreachable (${e.message ?: e.javaClass.simpleName}); retry $attempt of $RETRIES" }
                Thread.sleep(500L shl attempt)
                continue
            }
            val status = response.statusCode()
            when {
                status in 200..299 || (allow404 && status == 404) -> return response
                status == 401 && !refreshed -> {
                    refreshed = true
                    auth.accessToken(forceRefresh = true)
                }
                (status == 429 || status == 403 && isRateLimit(response) || status >= 500) && attempt < RETRIES -> {
                    attempt++
                    syncLog.info { "Google Drive answered $status; retry $attempt of $RETRIES" }
                    Thread.sleep(500L shl attempt)
                }
                status == 401 -> throw SignInRequiredException("Google Drive refused the sign-in; sign in again")
                else -> throw SyncException("Google Drive answered $status${errorMessage(response)?.let { ": $it" } ?: ""}")
            }
        }
    }

    private fun isRateLimit(response: HttpResponse<*>) = errorMessage(response)?.contains("rate", ignoreCase = true) == true

    private fun errorMessage(response: HttpResponse<*>): String? = (response.body() as? String)?.let { body ->
        runCatching { Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }.getOrNull()
    }

    companion object {
        const val ROOT_FOLDER = "tpm2"
        private const val FOLDER_TYPE = "application/vnd.google-apps.folder"
        private const val RETRIES = 4
    }
}

internal fun defaultHttpClient(): HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build()

private val random = SecureRandom()

private fun randomUrlSafe(bytes: Int) = base64Url(ByteArray(bytes).also(random::nextBytes))

private fun base64Url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun form(vararg fields: Pair<String, String>) =
    fields.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

internal fun parseQuery(raw: String): Map<String, String> = raw.split('&').filter { it.isNotEmpty() }.associate { part ->
    val (k, v) = part.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
    java.net.URLDecoder.decode(k, Charsets.UTF_8) to java.net.URLDecoder.decode(v, Charsets.UTF_8)
}
