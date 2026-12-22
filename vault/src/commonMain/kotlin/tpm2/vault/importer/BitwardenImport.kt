package tpm2.vault.importer

import tpm2.vault.Totp
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.NewEntry
import tpm2.vault.PaymentCard
import tpm2.vault.Secret

/** What an import file yields: the entries to add, why anything was left out, and what it's an export of. */
data class ImportResult(val entries: List<NewEntry>, val skipped: List<String> = emptyList(), val source: String = "Bitwarden")

/**
 * Reads Bitwarden exports ("File > Export vault"): the unencrypted `.json` (preferred, it contains
 * every item type) or the `.csv` (logins and secure notes only).
 *
 * Mapping: name → title, URIs → URLs (one per line), folder → public note (so it's searchable),
 * the JSON's creation and revision dates → when the entry was created and changed (the CSV has none). Cards become
 * card items. Everything else that may be sensitive goes into the secret note: notes, TOTP seed,
 * custom fields, the details of identities, SSH keys and cards whose number isn't one.
 */
object BitwardenImport {
    /** Reads either export, telling them apart by [fileName]'s extension, or else by the content. */
    fun parse(text: String, fileName: String): ImportResult {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        val isJson = when (extension) {
            "json" -> true
            "csv" -> false
            else -> text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("{")
        }
        return if (isJson) parseJson(text) else parseCsv(text)
    }

    fun parseJson(text: String): ImportResult {
        val root = try {
            Json.parseToJsonElement(text).jsonObject
        } catch (e: SerializationException) {
            throw IllegalArgumentException("Not a Bitwarden JSON export: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Not a Bitwarden JSON export", e)
        }
        require(root["encrypted"]?.jsonPrimitive?.booleanOrNull != true) {
            "This export is encrypted. Export again from Bitwarden choosing \"File format: .json\" (not encrypted)."
        }
        val items = root["items"] as? JsonArray ?: throw IllegalArgumentException("Not a Bitwarden JSON export: no \"items\"")
        val folders = (root["folders"] as? JsonArray).orEmpty().associate { it.obj.string("id") to it.obj.string("name") }

        val entries = mutableListOf<NewEntry>()
        val skipped = mutableListOf<String>()
        for (element in items) {
            val item = element as? JsonObject ?: continue
            val name = item.string("name").trim()
            val notes = Notes()
            notes.text(item.string("notes"))

            var username = ""
            var url = ""
            var password = ""
            var totp = ""
            var kind = ItemKind.LOGIN
            var fields = emptyMap<String, String>()
            var secretFields = emptyMap<String, String>()
            when (val type = item["type"]?.jsonPrimitive?.intOrNull) {
                LOGIN -> {
                    val login = item["login"] as? JsonObject ?: JsonObject(emptyMap())
                    username = login.string("username")
                    password = login.string("password")
                    val uris = (login["uris"] as? JsonArray).orEmpty().map { it.obj.string("uri") }.filter { it.isNotBlank() }
                    url = uris.joinToString("\n")
                    totp = login.string("totp").trim()
                    // One tpm2 can't make codes for (e.g. steam://) stays in the note.
                    if (!Totp.isValid(totp)) notes.field("TOTP", totp).also { totp = "" }
                }
                SECURE_NOTE -> {}
                CARD -> {
                    val card = item["card"] as? JsonObject
                    val parsed = card?.let(::card)
                    if (parsed == null) {
                        notes.section("Card", card)
                    } else {
                        kind = ItemKind.CARD
                        fields = parsed.first
                        secretFields = parsed.second
                        // A code that isn't one (3 or 4 digits) stays readable in the note.
                        card.string("code").trim().takeIf { it.isNotEmpty() && ItemFields.CVV !in secretFields }?.let { notes.field("Security code", it) }
                    }
                }
                IDENTITY -> notes.section("Identity", item["identity"])
                SSH_KEY -> notes.section("SSH key", item["sshKey"])
                else -> {
                    skipped += "${name.ifEmpty { "(no name)" }}: unknown item type $type"
                    continue
                }
            }
            for (field in (item["fields"] as? JsonArray).orEmpty()) {
                notes.field(field.obj.string("name").ifBlank { "Field" }, field.obj.string("value"))
            }
            entries += NewEntry(
                title = name.ifEmpty { url.substringBefore('\n').ifEmpty { "(no name)" } },
                username = username,
                url = url,
                secret = Secret(password, notes.toString(), totp, secretFields),
                publicNote = folders[item.string("folderId")] ?: "",
                importId = item.string("id").ifEmpty { null }?.let { "bitwarden:$it" },
                kind = kind,
                fields = fields,
                created = time(item.string("creationDate")),
                modified = time(item.string("revisionDate")),
            )
        }
        return ImportResult(entries, skipped)
    }

    /** An ISO-8601 time ("2021-05-12T10:22:33.123Z") in ms; `null` if there's none or it isn't one. */
    @OptIn(kotlin.time.ExperimentalTime::class)
    private fun time(text: String): Long? = text.takeIf { it.isNotBlank() }
        ?.let { runCatching { kotlin.time.Instant.parse(it.trim()).toEpochMilliseconds() }.getOrNull() }

    /** A card's public and secret fields; `null` if its number isn't a card number (8 to 19 digits). */
    private fun card(card: JsonObject): Pair<Map<String, String>, Map<String, String>>? {
        val check = runCatching { PaymentCard.check(card.string("number")) }.getOrNull() ?: return null
        val number = check.digits
        val month = card.string("expMonth").trim()
        val year = card.string("expYear").trim()
        val expiry = runCatching { PaymentCard.expiry("$month/$year") }.getOrNull()
        val cvv = runCatching { PaymentCard.cvv(card.string("code")) }.getOrNull().orEmpty()
        val fields = buildMap {
            check.brand?.let { put(ItemFields.BRAND, it.name) }
            put(ItemFields.LAST4, number.takeLast(4))
            card.string("cardholderName").trim().takeIf { it.isNotEmpty() }?.let { put(ItemFields.HOLDER, it) }
            expiry?.let { put(ItemFields.EXPIRY, it) }
        }
        val secrets = buildMap {
            put(ItemFields.NUMBER, number)
            if (cvv.isNotEmpty()) put(ItemFields.CVV, cvv)
        }
        return fields to secrets
    }

    fun parseCsv(text: String): ImportResult {
        val rows = Csv.parseWithHeader(text)
        require(rows.isEmpty() || "name" in rows.first() && "login_password" in rows.first()) {
            "Not a Bitwarden CSV export: expected the columns name, login_uri, login_username, login_password…"
        }
        val entries = mutableListOf<NewEntry>()
        val skipped = mutableListOf<String>()
        for (row in rows) {
            val name = row["name"].orEmpty().trim()
            val type = row["type"].orEmpty()
            if (type.isNotEmpty() && type != "login" && type != "note") {
                skipped += "${name.ifEmpty { "(no name)" }}: unsupported type $type"
                continue
            }
            // Several URIs are separated by commas inside the field.
            val uris = row["login_uri"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val notes = Notes()
            notes.text(row["notes"].orEmpty())
            val totp = row["login_totp"].orEmpty().trim().takeIf { Totp.isValid(it) } ?: "".also { notes.field("TOTP", row["login_totp"].orEmpty()) }
            notes.text(row["fields"].orEmpty()) // already "name: value" lines
            val url = uris.joinToString("\n")
            entries += NewEntry(
                title = name.ifEmpty { uris.firstOrNull() ?: "(no name)" },
                username = row["login_username"].orEmpty(),
                url = url,
                secret = Secret(row["login_password"].orEmpty(), notes.toString(), totp),
                publicNote = row["folder"].orEmpty().trim(),
            )
        }
        return ImportResult(entries, skipped)
    }

    private const val LOGIN = 1
    private const val SECURE_NOTE = 2
    private const val CARD = 3
    private const val IDENTITY = 4
    private const val SSH_KEY = 5
}

/** Builds a secret note from paragraphs and "Name: value" lines. */
private class Notes {
    private val parts = mutableListOf<String>()

    fun text(value: String) {
        if (value.isNotBlank()) parts += value.trim()
    }

    fun field(name: String, value: String) {
        if (value.isBlank()) return
        parts += if ('\n' in value) "$name:\n${value.trim()}" else "$name: ${value.trim()}"
    }

    /** Every non-empty value of [obj], e.g. a card's number, expiry and code. */
    fun section(title: String, obj: JsonElement?) {
        val lines = (obj as? JsonObject).orEmpty().mapNotNull { (key, value) ->
            val text = (value as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content?.trim()
            if (text.isNullOrEmpty()) null else "${humanize(key)}: $text"
        }
        if (lines.isNotEmpty()) parts += "$title\n" + lines.joinToString("\n")
    }

    override fun toString() = parts.joinToString("\n\n")

    /** "cardholderName" → "Cardholder name". */
    private fun humanize(key: String) =
        key.replace(Regex("([a-z])([A-Z])")) { "${it.groupValues[1]} ${it.groupValues[2].lowercase()}" }
            .replaceFirstChar { it.uppercase() }
}

private val JsonElement.obj: JsonObject get() = this as? JsonObject ?: JsonObject(emptyMap())

private fun JsonObject.string(key: String): String =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content ?: ""
