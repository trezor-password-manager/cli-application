package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tpm2.vault.Entry
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.PaymentCard
import tpm2.vault.Revealed
import tpm2.vault.Secret
import tpm2.vault.seed.SeedPhrase

/**
 * A card's or a seed's form, new or editing [entry] (revealed first: editing starts from its
 * secrets): what [CardFormModel] and [SeedFormModel] share. A front end draws [state] and sends it
 * what's typed and pressed, as with [EntryFormModel]. Values are by the field names in
 * [ItemFields] and [TITLE], [PUBLIC_NOTE], [NOTE].
 */
sealed class ItemFormModel(
    protected val session: AppSession,
    /** The item edited; `null`: a new one. */
    val entry: Entry?,
    private val kind: ItemKind,
    private val privacy: Boolean,
    protect: Boolean,
    private val already: Revealed?,
) {
    enum class Action { HELP, SAVE, SHOW, HIDE, DELETE, CANCEL }

    data class State(
        val isNew: Boolean,
        val values: Map<String, String> = emptyMap(),
        val protect: Boolean,
        /** The secrets are masked (privacy mode, until shown). */
        val masked: Boolean,
        val privacy: Boolean,
        /** Why saving didn't happen; `null`: nothing wrong. */
        val error: String? = null,
        /** Saved (or deleted): the front end closes it. */
        val done: Boolean = false,
    ) {
        fun value(field: String) = values[field].orEmpty()

        /** The note's name: secret when protected, else a second note (not secret: searchable). */
        val noteLabel: String get() = if (protect) "Secret note" else "Second note"

        val keys: List<FormKey<Action>> get() = listOfNotNull(
            FormKey(Action.HELP, 1, "Help"),
            FormKey(Action.SAVE, 2, "Save"),
            if (privacy) (if (masked) FormKey(Action.SHOW, 4, "Show") else FormKey(Action.HIDE, 4, "Hide")) else null,
            if (!isNew) FormKey(Action.DELETE, 8, "Delete", danger = true) else null,
            FormKey(Action.CANCEL, 10, "Cancel"),
        )
    }

    protected val stateFlow = MutableStateFlow(State(isNew = entry == null, protect = protect, masked = privacy, privacy = privacy))
    val state: StateFlow<State> = stateFlow.asStateFlow()
    protected val now get() = stateFlow.value

    /** Revealed here (to edit); closed by [close]. */
    private var revealed: Revealed? = null

    /** Gets it ready (call once, before showing it): editing, its values from the revealed secrets. `false` if it can't be. */
    suspend fun start(): Boolean {
        val entry = entry
        if (entry == null) {
            stateFlow.value = now.copy(values = initial(emptyMap(), emptyMap(), ""))
            return true
        }
        val secrets = already ?: session.reveal(entry.id)?.also { revealed = it } ?: return false
        val secret = secrets.latest.secret
        stateFlow.value = now.copy(
            values = initial(entry.fields, secret.fields, secret.note) +
                mapOf(TITLE to entry.title, PUBLIC_NOTE to entry.publicNote, NOTE to secret.note),
        )
        return true
    }

    /** The values the form starts with: from the item's public and secret fields, and its note. */
    protected abstract fun initial(fields: Map<String, String>, secrets: Map<String, String>, note: String): Map<String, String>

    /**
     * What to save, from the form's values: the title, the public and secret fields. Throws
     * [IllegalArgumentException] with what's wrong.
     */
    protected abstract fun result(values: State): Triple<String, Map<String, String>, Map<String, String>>

    fun set(field: String, text: String) {
        if (now.value(field) == text) return
        stateFlow.value = now.copy(values = now.values + (field to text), error = null)
    }

    fun setProtect(on: Boolean) {
        stateFlow.value = now.copy(protect = on)
    }

    /** In privacy mode: shows the secrets, or hides them again. */
    fun toggleMask() {
        if (privacy) stateFlow.value = now.copy(masked = !now.masked)
    }

    /** Checks the form and saves it: a new item, or a new version. Whether it did ([State.done] then). */
    suspend fun save(): Boolean {
        val s = now
        val (title, fields, secretFields) = try {
            result(s)
        } catch (e: IllegalArgumentException) {
            stateFlow.value = now.copy(error = e.message ?: "Check the details.")
            return false
        }
        val note = s.value(NOTE)
        val publicNote = s.value(PUBLIC_NOTE).trim()
        val saved = if (entry == null) {
            session.add(NewItem(kind, title, Secret("", note, fields = secretFields), publicNote = publicNote, protect = s.protect, fields = fields)) != null
        } else {
            session.edit(
                entry.id,
                ItemChanges(title = title, note = note, publicNote = publicNote, protect = s.protect, fields = fields, secretFields = secretFields),
                already ?: revealed,
            )
        }
        if (saved) stateFlow.value = now.copy(done = true)
        return saved
    }

    /** Deletes the item (asking first is the front end's). */
    fun delete(): Boolean {
        val entry = entry ?: return false
        val deleted = session.delete(entry.id)
        if (deleted) stateFlow.value = now.copy(done = true)
        return deleted
    }

    /** Done with it: wipes the secrets revealed here. */
    fun close() {
        revealed?.close()
        revealed = null
    }

    companion object {
        const val TITLE = "title"
        const val PUBLIC_NOTE = "publicNote"
        const val NOTE = "note"
    }
}

/**
 * A payment card's form: the number (any card's; its brand shown, and a warning if it doesn't look
 * right, though any number is kept), the expiry (MM/YY), the holder, the security code and the PIN.
 * [year] and [month]: today, to tell an expired card.
 */
class CardFormModel(
    session: AppSession, entry: Entry?, privacy: Boolean, protectNew: Boolean,
    private val year: Int, private val month: Int, already: Revealed? = null,
) : ItemFormModel(session, entry, ItemKind.CARD, privacy, entry?.protected ?: protectNew, already) {
    /** What the number looks like: its brand, and a warning if it doesn't look right; [ok]: all well. */
    data class NumberCheck(val text: String, val ok: Boolean)

    override fun initial(fields: Map<String, String>, secrets: Map<String, String>, note: String) = mapOf(
        ItemFields.NUMBER to secrets[ItemFields.NUMBER]?.let(PaymentCard::grouped).orEmpty(),
        ItemFields.EXPIRY to fields[ItemFields.EXPIRY].orEmpty(),
        ItemFields.HOLDER to fields[ItemFields.HOLDER].orEmpty(),
        ItemFields.CVV to secrets[ItemFields.CVV].orEmpty(),
        ItemFields.PIN to secrets[ItemFields.PIN].orEmpty(),
    )

    /** The number's brand, and what looks wrong (only a warning: any number is kept). */
    fun numberCheck(): NumberCheck {
        val digits = now.value(ItemFields.NUMBER).filter { it.isDigit() }
        val result = if (digits.length < PaymentCard.MIN_DIGITS) null else runCatching { PaymentCard.check(digits) }.getOrNull()
        val brand = (result?.brand ?: PaymentCard.brand(digits))?.title
        val ok = result != null && result.warnings.isEmpty()
        return NumberCheck(
            when {
                digits.isEmpty() -> ""
                result == null -> brand.orEmpty()
                result.warnings.isEmpty() -> "✓ $brand"
                else -> listOfNotNull(brand, result.warnings.first()).joinToString(" · ")
            },
            ok,
        )
    }

    /** Under the expiry: "MM/YY" while it's empty, "expired" once it has. */
    fun expiryHint(): String {
        val text = now.value(ItemFields.EXPIRY)
        val normalized = runCatching { PaymentCard.expiry(text) }.getOrNull()
        return when {
            text.isEmpty() -> "MM/YY"
            normalized == null -> ""
            runCatching { PaymentCard.expired(normalized, year, month) }.getOrDefault(false) -> "expired"
            else -> ""
        }
    }

    override fun result(values: State): Triple<String, Map<String, String>, Map<String, String>> {
        val card = PaymentCard.check(values.value(ItemFields.NUMBER))
        val exp = values.value(ItemFields.EXPIRY).takeIf { it.isNotBlank() }?.let(PaymentCard::expiry)
        val code = PaymentCard.cvv(values.value(ItemFields.CVV))
        val pin = PaymentCard.pin(values.value(ItemFields.PIN))
        val last4 = card.digits.takeLast(4)
        val title = values.value(TITLE).trim().ifEmpty { "${card.brand?.title ?: "Card"} ${PaymentCard.masked(last4)}" }
        val fields = buildMap {
            card.brand?.let { put(ItemFields.BRAND, it.name) }
            put(ItemFields.LAST4, last4)
            exp?.let { put(ItemFields.EXPIRY, it) }
            values.value(ItemFields.HOLDER).trim().takeIf { it.isNotEmpty() }?.let { put(ItemFields.HOLDER, it) }
        }
        val secrets = buildMap {
            put(ItemFields.NUMBER, card.digits)
            if (code.isNotEmpty()) put(ItemFields.CVV, code)
            if (pin.isNotEmpty()) put(ItemFields.PIN, pin)
        }
        return Triple(title, fields, secrets)
    }
}

/**
 * A recovery seed's form: BIP-39 words or SLIP-39 (Shamir) shares, checked as they're typed; a
 * passphrase, and which wallet it's of. Seeds start protected; one that doesn't check out is saved
 * all the same, marked not valid.
 */
class SeedFormModel(
    session: AppSession, entry: Entry?, privacy: Boolean, already: Revealed? = null,
) : ItemFormModel(session, entry, ItemKind.SEED, privacy, entry?.protected ?: true, already) {
    /** What the words are: [valid] ("✓ BIP39 · 12 words"), or what's wrong; [empty]: none typed yet. */
    data class SeedCheck(val text: String, val valid: Boolean, val empty: Boolean)

    override fun initial(fields: Map<String, String>, secrets: Map<String, String>, note: String) = mapOf(
        ItemFields.WALLET to fields[ItemFields.WALLET].orEmpty(),
        ItemFields.MNEMONIC to secrets[ItemFields.MNEMONIC].orEmpty(),
        ItemFields.PASSPHRASE to secrets[ItemFields.PASSPHRASE].orEmpty(),
    )

    fun seedCheck(): SeedCheck {
        val words = now.value(ItemFields.MNEMONIC)
        if (words.isBlank()) return SeedCheck("12, 18 or 24 words, or Shamir shares. Tab completes a word.", valid = false, empty = true)
        return runCatching { SeedPhrase.parse(words) }.fold(
            { SeedCheck("✓ ${it.summary}", valid = true, empty = false) },
            { SeedCheck(it.message.orEmpty(), valid = false, empty = false) },
        )
    }

    override fun result(values: State): Triple<String, Map<String, String>, Map<String, String>> {
        val words = values.value(ItemFields.MNEMONIC)
        require(words.isNotBlank()) { "Enter the seed's words." }
        // A seed that doesn't check out is kept all the same (the check says what's wrong), marked not valid.
        val seed = runCatching { SeedPhrase.parse(words) }.getOrNull()
        val unchecked = if (seed == null) SeedPhrase.unchecked(words) else null
        val wallet = values.value(ItemFields.WALLET).trim()
        val title = values.value(TITLE).trim().ifEmpty { wallet.ifEmpty { "Seed" } }
        val fields = buildMap {
            (seed?.scheme ?: unchecked?.scheme)?.let { put(ItemFields.SCHEME, it.id) }
            put(ItemFields.WORDS, (seed?.words ?: unchecked!!.words).toString())
            if (seed != null && seed.shares.size > 1) put(ItemFields.SHARES, seed.shares.size.toString())
            if (seed == null) put(ItemFields.INVALID, "true")
            wallet.takeIf { it.isNotEmpty() }?.let { put(ItemFields.WALLET, it) }
        }
        val secrets = buildMap {
            put(ItemFields.MNEMONIC, seed?.text ?: unchecked!!.text)
            values.value(ItemFields.PASSPHRASE).takeIf { it.isNotEmpty() }?.let { put(ItemFields.PASSPHRASE, it) }
        }
        return Triple(title, fields, secrets)
    }
}
