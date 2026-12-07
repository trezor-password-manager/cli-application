package tpm2.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import tpm2.vault.*
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.io.path.*
import kotlin.test.*

/** The Google Drive client against a small fake of Google's OAuth and Drive v3 endpoints. */
class GoogleDriveTest {
    private val dir: Path = Files.createTempDirectory("tpm2-gdrive")
    private val drive = FakeDrive()
    private val endpoints = drive.start()
    private val auth = GoogleAuth("client-1", "secret-1", dir.resolve("token.json"), endpoints)

    @AfterTest
    fun cleanUp() {
        drive.stop()
        dir.toFile().deleteRecursively()
    }

    private fun signIn() = auth.signIn({ url ->
        // Stands in for the browser: Google redirects back with a code.
        val query = parseQuery(URI(url).rawQuery)
        drive.challenge = query.getValue("code_challenge")
        assertEquals(GoogleAuth.SCOPE, query["scope"])
        val back = query.getValue("redirect_uri") + "/?code=the-code&state=" + query.getValue("state")
        Thread { HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI(back)).build(), HttpResponse.BodyHandlers.discarding()) }.start()
    })

    @Test
    fun signsInWithPkceAndKeepsTheTokensPrivate() {
        assertFalse(auth.signedIn)
        signIn()
        assertTrue(auth.signedIn)
        assertEquals("access-1", auth.accessToken())
        val perms = runCatching { Files.getPosixFilePermissions(dir.resolve("token.json")) }.getOrNull()
        if (perms != null) assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(perms))
        // A new process reads the saved tokens.
        val again = GoogleAuth("client-1", "secret-1", dir.resolve("token.json"), endpoints)
        assertEquals("access-1", again.accessToken())
    }

    @Test
    fun signsInWithTheAddressPastedFromABrowserElsewhere() {
        auth.startSignIn().use { session ->
            val query = parseQuery(URI(session.url).rawQuery)
            drive.challenge = query.getValue("code_challenge")
            assertTrue("select_account" in query.getValue("prompt"), "lets the user pick the account")
            // The browser ran elsewhere: its last page didn't load, but its address is pasted.
            val wrong = assertFailsWith<SyncException> { session.complete("http://127.0.0.1:1/?code=x&state=other") }
            assertTrue("address" in wrong.message!!)
            session.complete(query.getValue("redirect_uri") + "/?state=" + query.getValue("state") + "&code=the-code&scope=x")
            session.await()
        }
        assertEquals("access-1", auth.accessToken())
    }

    @Test
    fun cancellingStopsWaiting() {
        auth.startSignIn().use { session ->
            Thread { Thread.sleep(100); session.cancel() }.start()
            assertFailsWith<SyncCancelledException> { session.await() }
        }
        assertFalse(auth.signedIn)
    }

    @Test
    fun theSameAccountIsNotSetUpTwice() {
        val first = tpm2.vault.SyncTarget("gdrive", tpm2.vault.SyncTarget.GOOGLE_DRIVE, "Google Drive (a@example.com)", account = "a@example.com", vaults = listOf("v1"))
        val fresh = tpm2.vault.SyncTarget("gdrive2", tpm2.vault.SyncTarget.GOOGLE_DRIVE)
        val config = dir.resolve("config")
        SyncTargets.tokenFile(fresh, config).apply { parent.toFile().mkdirs(); toFile().writeText("new tokens") }
        // Another account: a target of its own.
        val other = SyncTargets.settleGoogleTarget(fresh, "b@example.com", listOf(first), config)
        assertEquals("gdrive2", other.id)
        assertEquals("Google Drive (b@example.com)", other.name)
        // The same account: the existing target, with the new sign-in.
        val same = SyncTargets.settleGoogleTarget(fresh, "a@example.com", listOf(first), config)
        assertEquals(first, same)
        assertEquals("new tokens", SyncTargets.tokenFile(first, config).toFile().readText())
        assertFalse(SyncTargets.tokenFile(fresh, config).toFile().exists())
        assertEquals("gdrive3", SyncTargets.newId("gdrive", listOf("gdrive", "gdrive2")))
    }

    @Test
    fun syncsAVaultThroughDrive() {
        signIn()
        val provider = GoogleDriveProvider(auth, endpoints)
        assertEquals("pavel@example.com", provider.account())
        assertEquals(emptyList(), provider.vaults())

        val device = FakeDevice()
        val home = AppFolder(dir.resolve("home"))
        val (id, entry) = home.createVault(device, "Drive").use { it.id to it.add("GitHub", "pavel", "", Secret("one")).id }
        val source = dir.resolve("a.txt").apply { writeText("hello") }
        Vault.open(home.vault(id).storage(), device).use { it.importFile(home.vault(id), source) }
        val up = VaultSync(home.vault(id), "g", provider.store(id)).run()
        assertEquals(4, up.uploaded, "three records (created, added, file added) and the file") // the header goes separately
        assertEquals(listOf(id), provider.vaults())
        assertEquals(listOf("tpm2"), drive.namesIn("root"))
        // Listed by name from a fresh provider (no IDs cached: the header is found by listing).
        val fresh = GoogleDriveProvider(GoogleAuth("client-1", "secret-1", dir.resolve("token.json"), endpoints), endpoints)
        assertEquals(listOf("Drive"), remoteVaults(fresh, "g").map { it.label })

        // Another computer, another provider instance (no cached IDs).
        val work = AppFolder(dir.resolve("work"))
        val other = GoogleDriveProvider(GoogleAuth("client-1", "secret-1", dir.resolve("token.json"), endpoints), endpoints)
        drive.failNext(401) // the access token expired: refreshed and retried
        drive.failNext(503) // a hiccup: retried
        assertEquals(4, VaultSync(work.vault(id), "g", other.store(id)).run().downloaded)
        assertTrue(drive.refreshed > 0)
        Vault.open(work.vault(id).storage(), device).use { vault ->
            assertEquals("one", vault.reveal(entry).latest.secret.password)
            vault.rename("Renamed at work") // a new record, and the header changes
            assertTrue(vault.squash())
        }
        val squashed = VaultSync(work.vault(id), "g", other.store(id)).run()
        assertEquals(SyncResult(uploaded = 1, deletedThere = 3), squashed, "the rename never left: squashed before syncing")

        val back = VaultSync(home.vault(id), "g", provider.store(id)).run()
        assertEquals(SyncResult(downloaded = 1, deletedHere = 3), back)
        assertEquals("Renamed at work", home.vault(id).info().label, "the header was overwritten in Drive")
        Vault.open(home.vault(id).storage(), device).use { assertEquals("Renamed at work", it.label) }
    }

    @Test
    fun anEndedSignInAsksToSignInAgain() {
        signIn()
        drive.revoked = true
        assertFailsWith<SignInRequiredException> { auth.accessToken(forceRefresh = true) }
    }

    /** Just enough of Google's endpoints for the client: files are kept in memory. */
    private class FakeDrive {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private data class File(val id: String, val name: String, val parent: String, val folder: Boolean, var content: ByteArray = ByteArray(0))
        private val files = mutableListOf<File>()
        private var nextId = 1
        private val failures = ArrayDeque<Int>()
        var challenge: String? = null
        var refreshed = 0
        var revoked = false
        private var token = "access-1"

        fun failNext(status: Int) = failures.addLast(status)

        fun namesIn(parent: String) = synchronized(this) { files.filter { it.parent == parent }.map { it.name } }

        fun start(): GoogleEndpoints {
            server.createContext("/") { ex ->
                try {
                    synchronized(this) { handle(ex) }
                } catch (e: Throwable) {
                    e.printStackTrace()
                    respond(ex, 500, """{"error":{"message":"${e.message}"}}""")
                }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"
            return GoogleEndpoints("$base/auth", "$base/token", "$base/api", "$base/upload")
        }

        fun stop() = server.stop(0)

        private fun handle(ex: HttpExchange) {
            val path = ex.requestURI.path
            val query = parseQuery(ex.requestURI.rawQuery ?: "")
            val body = ex.requestBody.readBytes()
            if (path == "/token") return token(ex, parseQuery(body.decodeToString()))
            if (ex.requestHeaders.getFirst("Authorization") != "Bearer $token") return respond(ex, 401, """{"error":{"message":"Invalid Credentials"}}""")
            failures.removeFirstOrNull()?.let { status ->
                if (status == 401) token = "access-expired"
                return respond(ex, status, """{"error":{"message":"try again"}}""")
            }
            val id = path.substringAfter("/files/", "").takeIf { it.isNotEmpty() }
            when {
                path == "/api/about" -> respond(ex, 200, """{"user":{"emailAddress":"pavel@example.com"}}""")
                path == "/api/files" && ex.requestMethod == "GET" -> list(ex, query.getValue("q"))
                path == "/api/files" && ex.requestMethod == "POST" -> {
                    val meta = Json.parseToJsonElement(body.decodeToString()).jsonObject
                    assertEquals("application/vnd.google-apps.folder", meta["mimeType"]!!.jsonPrimitive.content)
                    respond(ex, 200, """{"id":"${add(meta, folder = true, content = ByteArray(0))}"}""")
                }
                path == "/upload/files" && ex.requestMethod == "POST" -> {
                    assertEquals("multipart", query["uploadType"])
                    val boundary = ex.requestHeaders.getFirst("Content-Type").substringAfter("boundary=")
                    val text = String(body, Charsets.ISO_8859_1)
                    val parts = text.split("--$boundary").drop(1).dropLast(1).map { it.substringAfter("\r\n\r\n").removeSuffix("\r\n") }
                    val meta = Json.parseToJsonElement(parts[0]).jsonObject
                    respond(ex, 200, """{"id":"${add(meta, folder = false, content = parts[1].toByteArray(Charsets.ISO_8859_1))}"}""")
                }
                path.startsWith("/upload/files/") && ex.requestMethod == "PATCH" -> {
                    files.first { it.id == id }.content = body
                    respond(ex, 200, "{}")
                }
                path.startsWith("/api/files/") && ex.requestMethod == "GET" && query["alt"] == "media" -> {
                    val file = files.firstOrNull { it.id == id } ?: return respond(ex, 404, "{}")
                    ex.sendResponseHeaders(200, file.content.size.toLong().coerceAtLeast(1).let { if (file.content.isEmpty()) -1 else it })
                    ex.responseBody.use { it.write(file.content) }
                }
                path.startsWith("/api/files/") && ex.requestMethod == "DELETE" -> {
                    if (files.removeIf { it.id == id }) respond(ex, 204, null) else respond(ex, 404, "{}")
                }
                else -> respond(ex, 404, """{"error":{"message":"no route $path"}}""")
            }
        }

        private fun token(ex: HttpExchange, form: Map<String, String>) {
            assertEquals("client-1", form["client_id"])
            assertEquals("secret-1", form["client_secret"])
            when (form["grant_type"]) {
                "authorization_code" -> {
                    assertEquals("the-code", form["code"])
                    val expected = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(MessageDigest.getInstance("SHA-256").digest(form.getValue("code_verifier").toByteArray()))
                    assertEquals(challenge, expected, "PKCE")
                    token = "access-1"
                    respond(ex, 200, """{"access_token":"access-1","expires_in":3600,"refresh_token":"refresh-1"}""")
                }
                "refresh_token" -> {
                    if (revoked) return respond(ex, 400, """{"error":"invalid_grant"}""")
                    assertEquals("refresh-1", form["refresh_token"])
                    refreshed++
                    token = "access-${refreshed + 1}"
                    respond(ex, 200, """{"access_token":"$token","expires_in":3600}""")
                }
                else -> respond(ex, 400, """{"error":"unsupported_grant_type"}""")
            }
        }

        private fun add(meta: JsonObject, folder: Boolean, content: ByteArray): String {
            val id = "f${nextId++}"
            files += File(id, meta["name"]!!.jsonPrimitive.content, meta["parents"]!!.jsonArray[0].jsonPrimitive.content, folder, content)
            return id
        }

        private fun list(ex: HttpExchange, q: String) {
            val parent = Regex("'([^']+)' in parents").find(q)!!.groupValues[1]
            val name = Regex("name = '([^']+)'").find(q)?.groupValues?.get(1)
            val foldersOnly = "mimeType = " in q
            val matches = files.filter { it.parent == parent && (name == null || it.name == name) && (!foldersOnly || it.folder) }
            val json = buildJsonObject {
                putJsonArray("files") {
                    for (f in matches) addJsonObject {
                        put("id", f.id)
                        put("name", f.name)
                        if (!f.folder) put("size", f.content.size.toString())
                        put("mimeType", if (f.folder) "application/vnd.google-apps.folder" else "application/octet-stream")
                    }
                }
            }
            respond(ex, 200, json.toString())
        }

        private fun respond(ex: HttpExchange, status: Int, body: String?) {
            val bytes = body?.toByteArray() ?: ByteArray(0)
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.use { if (bytes.isNotEmpty()) it.write(bytes) }
        }
    }
}
