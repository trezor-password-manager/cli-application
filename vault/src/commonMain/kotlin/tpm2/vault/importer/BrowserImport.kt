package tpm2.vault.importer

import tpm2.vault.NewEntry
import tpm2.vault.Secret

/**
 * Reads the passwords browsers export, as .csv:
 *
 * - Firefox (about:logins › ⋯ › Export passwords): `url, username, password, httpRealm,
 *   formActionOrigin, guid, timeCreated, timeLastUsed, timePasswordChanged`. Its `guid` is the
 *   import ID (importing it again updates them); the times are when it was created and changed.
 * - Chrome, Edge, Brave… (Google Password Manager › Settings › Export passwords): `name, url,
 *   username, password, note`. The note goes to the secret note.
 *
 * The title is the site's host (`github.com`; Chrome's name if it has one); logins without a
 * password are left out.
 */
object BrowserImport {
    /** Whether the CSV's [header] (lowercased) is Firefox's. */
    fun isFirefox(header: Set<String>) = "url" in header && "password" in header && ("guid" in header || "formactionorigin" in header)

    /** Whether the CSV's [header] (lowercased) is Chrome's (and other Chromium browsers'). */
    fun isChrome(header: Set<String>) = "url" in header && "password" in header && "username" in header && "name" in header

    fun parseFirefox(text: String): ImportResult = parse(text, "Firefox") { row ->
        val url = row["url"].orEmpty().trim()
        NewEntry(
            title = titleOf(url),
            username = row["username"].orEmpty(),
            url = url,
            secret = Secret(row["password"].orEmpty()),
            importId = row["guid"].orEmpty().trim().takeIf { it.isNotEmpty() }?.let { "firefox:$it" },
            created = time(row["timecreated"]),
            modified = time(row["timepasswordchanged"]) ?: time(row["timecreated"]),
        )
    }

    fun parseChrome(text: String): ImportResult = parse(text, "Chrome") { row ->
        val url = row["url"].orEmpty().trim()
        NewEntry(
            title = row["name"].orEmpty().trim().ifEmpty { titleOf(url) },
            username = row["username"].orEmpty(),
            url = url,
            secret = Secret(row["password"].orEmpty(), row["note"].orEmpty().trim()),
        )
    }

    private fun parse(text: String, source: String, entry: (Map<String, String>) -> NewEntry): ImportResult {
        val rows = Csv.parseWithHeader(text.removePrefix("\uFEFF"))
        val header = rows.firstOrNull()?.keys.orEmpty()
        require(rows.isEmpty() || (if (source == "Firefox") isFirefox(header) else isChrome(header))) {
            "Not $source's passwords export: expected the columns " + if (source == "Firefox") "url, username, password, …, guid" else "name, url, username, password, note"
        }
        val entries = mutableListOf<NewEntry>()
        val skipped = mutableListOf<String>()
        for (row in rows) {
            val e = entry(row)
            if (e.secret.password.isEmpty()) {
                skipped += "${e.title.ifEmpty { "(no site)" }}${if (e.username.isEmpty()) "" else " (${e.username})"}: no password"
                continue
            }
            entries += e
        }
        return ImportResult(entries, skipped, source)
    }

    /** Epoch milliseconds, as Firefox writes them; `null`: none. */
    private fun time(text: String?): Long? = text?.trim()?.toLongOrNull()?.takeIf { it > 0 }

    /**
     * A title for a login of [url]: its host without `www.` (`https://www.github.com/login` →
     * `github.com`); an app's (`android://…@com.example.app/`) package; else the URL itself.
     */
    fun titleOf(url: String): String {
        val rest = url.substringAfter("://", url)
        val host = rest.substringAfter('@').substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
        return host.removePrefix("www.").ifEmpty { url.ifEmpty { "(no site)" } }
    }
}

/**
 * Reads an export of any kind tpm2 imports: Bitwarden's .json or .csv, Firefox's or Chrome's .csv;
 * told apart by the content (a CSV by its columns).
 */
object Imports {
    fun parse(text: String, fileName: String): ImportResult {
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (extension == "json" || trimmed.startsWith("{")) return BitwardenImport.parseJson(text)
        val header = Csv.parse(text.removePrefix("\uFEFF")).firstOrNull().orEmpty().map { it.trim().lowercase() }.toSet()
        return when {
            "login_password" in header -> BitwardenImport.parseCsv(text)
            BrowserImport.isFirefox(header) -> BrowserImport.parseFirefox(text)
            BrowserImport.isChrome(header) -> BrowserImport.parseChrome(text)
            else -> throw IllegalArgumentException(
                "Not an export tpm2 knows: Bitwarden's .json or .csv, or a browser's passwords .csv (Firefox, Chrome).",
            )
        }
    }
}
