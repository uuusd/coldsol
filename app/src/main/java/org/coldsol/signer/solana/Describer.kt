package org.coldsol.signer.solana

import org.coldsol.signer.crypto.Base58
import java.math.BigDecimal
import java.math.BigInteger

enum class Risk { INFO, WARN, DANGER }

class Field(val label: String, val value: String, val highlight: Boolean = false)

/** A token account proven to belong to [owner] for [mint] under [tokenProgram]. */
data class KnownAta(val owner: String, val mint: String, val tokenProgram: String) {
    fun ata(): String = Pda.associatedTokenAccount(owner, mint, tokenProgram)
}

/** Lets the user type the intended recipient wallet and check it against the destination token account. */
class RecipientCheck(val mint: String, val tokenProgram: String, val destination: String)

/** How much the offline side knows about who receives the funds of a [Headline]. */
enum class RecipientStatus {
    /** One of this device's own accounts. */
    SELF,
    /** A token account proven (PDA derivation) to belong to the wallet shown. */
    PROVEN,
    /** The address itself is the recipient and is known exactly, but nothing says it is the right one: compare it. */
    DIRECT,
    /** Cannot be determined offline (lookup table, token account of unknown owner, account of unknown controller). */
    UNKNOWN,
}

/** One-line "what leaves the wallet" summary shown at the top of the review screen. */
class Headline(
    val amount: String,
    val to: String,
    val status: RecipientStatus,
    val alert: String? = null,
    /** How many transfers this device signed to the same recipient wallet before (DIRECT / PROVEN only). */
    val timesBefore: Int = 0,
    /**
     * The recipient comes from matching a classic SPL Token account address to a wallet's ATA. That proves who the
     * account was created for, not who owns it now: its owner can hand it over with SetAuthority. Token-2022 ATAs
     * are created with ImmutableOwner, and an ATA created or checked earlier in this transaction is proven.
     */
    val ownerMayChange: Boolean = false,
    /** Mint address (or lookup table entry) of a token without a built-in name: [amount] alone does not say what is sent. */
    val unknownToken: String? = null,
) {
    /** The recipient address is known exactly (it may still be the wrong one; see [status]). */
    val resolved: Boolean get() = status != RecipientStatus.UNKNOWN
}

/**
 * An associated token account this transaction creates. Its rent (about 0.002 SOL, returned when the account is
 * closed) is paid by [payer]; the idempotent form charges nothing when the account already exists.
 */
class AccountCreation(val payer: String, val owner: String, val idempotent: Boolean)

class InstructionView(
    val title: String,
    val fields: List<Field>,
    val risk: Risk = Risk.INFO,
    val note: String? = null,
    val recipientCheck: RecipientCheck? = null,
    val headline: Headline? = null,
    /** Funds stay where they are but cannot be moved (lockup under a stranger's custodian, data on a wallet account). */
    val freezes: Boolean = false,
    /** Set for an ATA creation: it spends SOL even though no payment headline describes it. */
    val creates: AccountCreation? = null,
)

class TxSummary(
    val instructions: List<InstructionView>,
    val warnings: List<Pair<Risk, String>>,
    val feePayer: String,
    val estimatedMaxFeeLamports: BigInteger,
    val usesDurableNonce: Boolean,
    val recentBlockhash: String,
    val version: String,
    /** Token accounts this transaction proves ownership of (from verified ATA creations), keyed by account. */
    val verifiedAtas: Map<String, KnownAta> = emptyMap(),
    /** Recipient wallets (not own) whose address is known exactly, remembered after signing for later checks. */
    val recipients: List<String> = emptyList(),
) {
    val headlines: List<Headline> get() = instructions.mapNotNull { it.headline }

    val freezesAssets: Boolean get() = instructions.any { it.freezes }

    /** Token accounts created here: their rent leaves the payer, so the summary must not claim nothing is spent. */
    val accountCreations: List<AccountCreation> get() = instructions.mapNotNull { it.creates }

    /**
     * Red instructions whose effect on assets is not captured by a payment headline or the freeze flag (unknown
     * programs, Approve, SetAuthority, …). With these present the summary must never claim "nothing leaves".
     */
    val unexplained: List<InstructionView> get() = instructions.filter { it.risk == Risk.DANGER && it.headline == null && !it.freezes }

    val worstRisk: Risk get() = (instructions.map { it.risk } + warnings.map { it.first }).maxOrNull() ?: Risk.INFO

    /**
     * Whether signing needs an explicit "I accept the risk" tick: any red item, or a payment whose recipient cannot
     * be determined offline and that the user has not matched by typing the wallet address ([matched] destinations).
     * A swapped destination token account is exactly what a compromised online phone would send, so a yellow card
     * alone is not enough.
     */
    fun needsAcknowledgement(matched: Set<String>): Boolean = worstRisk == Risk.DANGER || instructions.any { v ->
        val h = v.headline ?: return@any false
        h.status == RecipientStatus.UNKNOWN && v.recipientCheck?.destination !in matched
    }
}

/** Turns a parsed message into what the user must see before signing. */
class Describer(
    private val ownAccounts: Map<String, String>,
    /** Address book of token accounts verified earlier; entries are re-derived before being trusted. */
    private val known: Map<String, KnownAta> = emptyMap(),
    /** How many transfers were signed to each recipient wallet before (look-alike / first-time checks). */
    private val history: Map<String, Int> = emptyMap(),
) {

    /** ATAs whose owner at transfer time this transaction proves (see token()); only these are remembered. */
    private val provenInTx = mutableSetOf<String>()

    fun describe(msg: Message): TxSummary {
        provenInTx.clear()
        val warnings = mutableListOf<Pair<Risk, String>>()
        val views = mutableListOf<InstructionView>()
        var cuLimit: Long? = null
        var cuPrice: BigInteger = BigInteger.ZERO
        var nonComputeIx = 0

        val created = createdAtas(msg)
        val reassigned = reassignedAccounts(msg)
        val stake = stakeSetup(msg)

        if (msg.lookups.isNotEmpty()) {
            warnings += Risk.WARN to "This transaction uses an address lookup table (ALT). Some account addresses cannot be resolved offline and are shown as “lookup table #n”."
        }

        msg.instructions.forEachIndexed { i, ix ->
            val program = Base58.encode(msg.accountKeys[ix.programIdIndex])
            val acc = { n: Int -> ix.accounts.getOrNull(n)?.let { account(msg, it) } ?: "(missing)" }
            val view = try {
                when (program) {
                    Programs.COMPUTE_BUDGET -> {
                        val d = Bytes(ix.data)
                        when (d.u8(0)) {
                            2 -> { cuLimit = d.u32(1); InstructionView("Compute unit limit", listOf(Field("Limit", "${d.u32(1)} CU"))) }
                            3 -> { cuPrice = d.u64(1); InstructionView("Priority fee price", listOf(Field("Price", "${d.u64(1)} micro-lamports / CU"))) }
                            else -> InstructionView("Compute budget setting", listOf(Field("Data", ix.data.toHexShort())))
                        }
                    }
                    Programs.SYSTEM -> { nonComputeIx++; system(msg, ix, acc, i, stake) }
                    Programs.STAKE -> { nonComputeIx++; stake(msg, ix, acc) }
                    Programs.TOKEN, Programs.TOKEN_2022 -> { nonComputeIx++; token(msg, ix, acc, program, created, reassigned) }
                    Programs.ASSOCIATED_TOKEN -> {
                        nonComputeIx++
                        val kind = when (ix.data.firstOrNull()?.toInt() ?: 0) { 0 -> "Create"; 1 -> "Create (if missing)"; else -> null }
                        val c = created.firstOrNull { it.instruction === ix }
                        val fields = listOf(
                            Field("Token account", acc(1)),
                            Field("Owner wallet", acc(2), highlight = true),
                            Field("Token", tokenLabel(acc(3))),
                            Field("Payer (pays the rent)", acc(0), highlight = true),
                        )
                        val creation = AccountCreation(payer = acc(0), owner = acc(2), idempotent = kind == "Create (if missing)")
                        when {
                            // RecoverNested and anything newer: not a creation, so treat it as unparsed.
                            kind == null -> unknown(program, ix, acc)
                            c == null -> InstructionView("$kind token account (ATA)", fields, Risk.DANGER, "An account is in a lookup table or an argument is missing; it cannot be checked offline", creates = creation)
                            !c.valid -> InstructionView("$kind token account (ATA)", fields, Risk.DANGER, "The token account address does not belong to the owner wallet (not the standard ATA)", creates = creation)
                            else -> InstructionView("$kind token account (ATA)", fields, note = "Checked offline: this token account address is the standard ATA of the owner wallet above. $RENT_NOTE", creates = creation)
                        }
                    }
                    Programs.MEMO, Programs.MEMO_V1 -> {
                        nonComputeIx++
                        InstructionView("Memo", listOf(Field("Content", visible(String(ix.data, Charsets.UTF_8)))))
                    }
                    else -> { nonComputeIx++; unknown(program, ix, acc) }
                }
            } catch (e: Exception) {
                // Any decoding failure (short data, out-of-range values) marks only this instruction, never the whole request.
                InstructionView("Malformed instruction", listOf(Field("Program", program), Field("Data", ix.data.toHexShort())), Risk.DANGER, "The instruction data has the wrong format and cannot be decoded")
            }
            views += view
        }

        val recipients = checkRecipients(views)
        views.mapNotNull { it.headline?.unknownToken }.distinct().forEach {
            warnings += Risk.WARN to "Unknown token $it: its name cannot be confirmed offline, and a fake token can use any name. Compare this token address with the one you mean to send."
        }

        val token2022Transfer = msg.instructions.any { ix ->
            Base58.encode(msg.accountKeys[ix.programIdIndex]) == Programs.TOKEN_2022 && ix.data.firstOrNull()?.toInt() in setOf(3, 12)
        }
        if (token2022Transfer) {
            warnings += Risk.WARN to "Token-2022 transfer: the token may have a transfer fee (the recipient gets less than shown) or a transfer hook (a program chosen by the token issuer runs on every transfer). This cannot be confirmed offline."
        }

        // Precompile instructions start with the number of signatures they verify; each costs 5000 lamports too.
        val precompileSigs = msg.instructions.sumOf { ix ->
            if (Base58.encode(msg.accountKeys[ix.programIdIndex]) in Programs.PRECOMPILES) (ix.data.firstOrNull()?.toLong()?.and(0xff) ?: 0L) else 0L
        }
        val signatures = msg.numRequiredSignatures.toLong() + precompileSigs
        // Without a SetComputeUnitLimit the runtime grants up to 200k CU per instruction: an upper bound (built-in
        // programs get less), so the fee shown is a maximum, never an underestimate.
        val limit = cuLimit ?: (200_000L * nonComputeIx).coerceAtMost(1_400_000L)
        val priority = cuPrice.multiply(BigInteger.valueOf(limit)).add(BigInteger.valueOf(999_999)).divide(BigInteger.valueOf(1_000_000))
        val maxFee = BigInteger.valueOf(5000L * signatures).add(priority)
        if (maxFee > BigInteger.valueOf(10_000_000)) {
            warnings += Risk.DANGER to "Abnormally high fee: up to about ${lamportsToSol(maxFee)} SOL"
        }

        val durable = msg.instructions.firstOrNull()?.let {
            Base58.encode(msg.accountKeys[it.programIdIndex]) == Programs.SYSTEM && it.data.size >= 4 && Bytes(it.data).u32(0) == 4L
        } ?: false

        if (durable) {
            warnings += Risk.WARN to "This transaction uses a Durable Nonce: once signed it never expires, and the online device can broadcast it at any time in the future. Sign only if you really intend to carry it out."
        }

        return TxSummary(
            instructions = views,
            warnings = warnings,
            feePayer = account(msg, 0),
            estimatedMaxFeeLamports = maxFee,
            usesDurableNonce = durable,
            recentBlockhash = Base58.encode(msg.recentBlockhash),
            version = msg.version?.let { "v$it" } ?: "legacy",
            // Only accounts this transaction actually pays: an unrelated ATA creation bundled in by the online
            // side must not make that wallet look like a verified, previously used recipient later.
            verifiedAtas = created.filter { it.valid && it.ata in provenInTx && it.ata in tokenDestinations(msg) && it.ata !in reassigned && ANY !in reassigned }.associate { it.ata to KnownAta(it.owner, it.mint, it.tokenProgram) },
            recipients = recipients,
        )
    }

    /**
     * For every payment whose recipient wallet is known exactly (and not one of ours): attach how often it was paid
     * before and, for a first-time recipient, flag an address that shares its first and last characters with one of
     * this device's accounts or a previous recipient (address poisoning). A flagged payment is red, so it needs the
     * explicit acknowledgement. Returns the recipient wallets to remember after signing.
     */
    private fun checkRecipients(views: MutableList<InstructionView>): List<String> {
        val recipients = mutableListOf<String>()
        views.replaceAll { v ->
            val h = v.headline ?: return@replaceAll v
            if (h.alert != null || (h.status != RecipientStatus.DIRECT && h.status != RecipientStatus.PROVEN)) return@replaceAll v
            // Split-stake headlines describe a new stake account, not a wallet address.
            val addr = h.to.takeIf(::isAddress) ?: return@replaceAll v
            recipients += addr
            val count = history[addr] ?: 0
            val alike = if (count == 0) lookAlike(addr) else null
            if (alike == null) {
                InstructionView(v.title, v.fields, v.risk, v.note, v.recipientCheck, Headline(h.amount, h.to, h.status, timesBefore = count, ownerMayChange = h.ownerMayChange, unknownToken = h.unknownToken), v.freezes)
            } else {
                val text = "Possible address poisoning: same start and end as ${alike.second} ${alike.first}, but not the same address!"
                InstructionView(v.title, v.fields, Risk.DANGER, text + (v.note?.let { " ($it)" } ?: ""), v.recipientCheck,
                    Headline(h.amount, h.to, h.status, "⛔ $text", ownerMayChange = h.ownerMayChange, unknownToken = h.unknownToken), v.freezes)
            }
        }
        return recipients.distinct()
    }

    /** An own account or previous recipient with the same first and last [EDGE] characters as [a], but different. */
    private fun lookAlike(a: String): Pair<String, String>? {
        fun similar(b: String) = b != a && b.length >= EDGE && b.take(EDGE) == a.take(EDGE) && b.takeLast(EDGE) == a.takeLast(EDGE)
        ownAccounts.keys.firstOrNull(::similar)?.let { return it to "the account on this device (${ownAccounts[it]})" }
        history.keys.firstOrNull(::similar)?.let { return it to "the address you sent to before" }
        return null
    }

    private fun isAddress(s: String): Boolean = runCatching { Base58.decode(s).size == 32 }.getOrDefault(false)

    private fun system(msg: Message, ix: Message.Instruction, acc: (Int) -> String, index: Int, stake: StakeSetup): InstructionView {
        val d = Bytes(ix.data)
        return when (d.u32(0).toInt()) {
            0 -> createAccount(msg, ix, acc, "Create account", d.u64(4), d.u64(12), Base58.encode(ix.data.copyOfRange(20, 52)), stake)
            3 -> {
                // CreateAccountWithSeed: base, seed (u64 length + bytes), lamports, space, owner.
                val off = 44 + seedLength(d, 36)
                createAccount(msg, ix, acc, "Create account (with seed)", d.u64(off), d.u64(off + 8), Base58.encode(ix.data.copyOfRange(off + 16, off + 48)), stake)
            }
            1 -> InstructionView("Change the owner program of an account (Assign)", listOf(
                Field("Account", acc(0), true), Field("New owner program", Base58.encode(ix.data.copyOfRange(4, 36)), true),
            ), Risk.DANGER, "Control of the account goes to this program. If it is your wallet account, the funds may be taken!")
            2 -> {
                val amount = "${lamportsToSol(d.u64(4))} SOL"
                val fields = listOf(Field("From", acc(0)), Field("To", acc(1), true), Field("Amount", amount, true))
                val to = raw(msg, ix.accounts.getOrNull(1))
                when {
                    to == null -> InstructionView("Transfer SOL", fields, Risk.DANGER, "The recipient is in an address lookup table; who gets the money cannot be known offline",
                        headline = Headline(amount, acc(1), RecipientStatus.UNKNOWN, alert = "⛔ The recipient cannot be confirmed offline"))
                    // web3.js splitWithSeed funds the destination with the rent reserve only; more than that ends up
                    // under the source's withdrawer, which is not visible offline.
                    to in stake.splitDestinations && stake.fund(to, d.u64(4)) > SPLIT_FUNDING_LIMIT -> InstructionView("Transfer SOL", fields, Risk.DANGER,
                        SPLIT_FUNDING_NOTE, headline = Headline(amount, "split-off stake account ${acc(1)}", RecipientStatus.UNKNOWN, SPLIT_FUNDING_ALERT))
                    else -> InstructionView("Transfer SOL", fields, headline = Headline(amount, acc(1), directOrSelf(to)))
                }
            }
            4 -> InstructionView("Advance nonce (Durable Nonce)", listOf(Field("Nonce account", acc(0)), Field("Authority", acc(2))),
                note = if (index == 0) null else "AdvanceNonce is not the first instruction; the transaction may be invalid")
            5 -> {
                val amount = "${lamportsToSol(d.u64(4))} SOL"
                InstructionView("Withdraw from nonce account", listOf(
                    Field("Nonce account", acc(0)), Field("To", acc(1), true), Field("Amount", amount, true),
                ), Risk.WARN, headline = Headline(amount, acc(1), raw(msg, ix.accounts.getOrNull(1))?.let(::directOrSelf) ?: RecipientStatus.UNKNOWN))
            }
            6 -> {
                val authority = Base58.encode(ix.data.copyOfRange(4, 36))
                if (authority in ownAccounts) InstructionView("Initialize nonce account", listOf(Field("Nonce account", acc(0)), Field("Authority", label(authority))))
                else InstructionView("Initialize nonce account", listOf(Field("Nonce account", acc(0)), Field("Authority", authority, true)), Risk.WARN,
                    "The authority is not an account on this device: it can withdraw all SOL in this nonce account at any time")
            }
            7 -> {
                val authority = Base58.encode(ix.data.copyOfRange(4, 36))
                if (authority in ownAccounts) InstructionView("Change nonce authority", listOf(Field("Nonce account", acc(0)), Field("New authority", label(authority), true)),
                    note = "The new authority is an account of a wallet on this device")
                else InstructionView("Change nonce authority", listOf(Field("Nonce account", acc(0)), Field("New authority", authority, true)), Risk.DANGER,
                    "The new authority is not an account on this device: it can withdraw all SOL in this nonce account at any time")
            }
            8 -> if (isOwn(msg, ix.accounts.getOrNull(0))) {
                InstructionView("Allocate space (Allocate)", listOf(Field("Account", acc(0), true), Field("Space", "${d.u64(4)} bytes")), Risk.DANGER,
                    "Allocates data space on your wallet account. After that the account can neither send SOL nor pay fees, and its funds are frozen forever!", freezes = true)
            } else InstructionView("Allocate space (Allocate)", listOf(Field("Account", acc(0)), Field("Space", "${d.u64(4)} bytes")), Risk.WARN,
                "Allocates data space for an account that is not on this device")
            9 -> {
                // AllocateWithSeed: base, seed, space, owner. web3.js uses it to prepare a stake split destination.
                val off = 44 + seedLength(d, 36)
                val owner = Base58.encode(ix.data.copyOfRange(off + 8, off + 40))
                val fields = listOf(Field("Account", acc(0)), Field("Space", "${d.u64(off)} bytes"), Field("Owner program", programName(owner)))
                if (owner == Programs.STAKE && raw(msg, ix.accounts.getOrNull(0)) in stake.splitDestinations) {
                    InstructionView("Allocate space (with seed)", fields, note = "New account prepared for splitting a stake")
                } else InstructionView("Allocate space (with seed)", fields, Risk.WARN, "Allocates space for a derived account and hands it to the owner program above")
            }
            else -> InstructionView("System instruction #${d.u32(0)}", ix.accounts.indices.map { Field("Account #$it", acc(it)) } + Field("Data", ix.data.toHexShort()),
                Risk.DANGER, "A system instruction that is not decoded (for example TransferWithSeed); it may move SOL or change who owns an account")
        }
    }

    /** CreateAccount and CreateAccountWithSeed: SOL moves into a new account whose controller decides who owns it. */
    private fun createAccount(
        msg: Message, ix: Message.Instruction, acc: (Int) -> String, title: String,
        lamports: BigInteger, space: BigInteger, owner: String, stake: StakeSetup,
    ): InstructionView {
        val amount = "${lamportsToSol(lamports)} SOL"
        val fields = listOf(
            Field("Payer", acc(0)), Field("New account", acc(1), true),
            Field("Deposit", amount, true),
            Field("Space", "$space bytes"),
            Field("Owner program", programName(owner)),
        )
        val created = raw(msg, ix.accounts.getOrNull(1))
        if (owner == Programs.STAKE && created != null) {
            val init = stake.initialized[created]
            when {
                init != null && init.withdrawer in ownAccounts -> return InstructionView("$title · stake account",
                    fields + Field("Withdraw authority", label(init.withdrawer!!), true),
                    note = "Verified offline: this is your own new stake account, and the withdraw authority belongs to a wallet on this device",
                    headline = Headline(amount, "your new stake account ${acc(1)}", RecipientStatus.SELF))
                init != null -> return InstructionView("$title · stake account",
                    fields + Field("Withdraw authority", init.withdrawer ?: "(in a lookup table)", true), Risk.DANGER,
                    "The withdraw authority of this new stake account does not belong to a wallet on this device. It can take all SOL you deposit!",
                    headline = Headline(amount, "stake account ${acc(1)}", RecipientStatus.UNKNOWN, "⛔ The withdraw authority of the stake account belongs to someone else"))
                // Split needs only the staker's signature; the new account copies the source's withdrawer, which is
                // not visible offline, so this is "known address", not "proven ours".
                // A split needs only the rent reserve in its destination. A larger deposit is the attack where the
                // "source" is a stranger's stake account naming us as staker: the deposit goes to their withdrawer.
                created in stake.splitDestinations && stake.fund(created, lamports) > SPLIT_FUNDING_LIMIT -> return InstructionView("$title · stake account", fields,
                    Risk.DANGER, SPLIT_FUNDING_NOTE,
                    headline = Headline(amount, "split-off stake account ${acc(1)}", RecipientStatus.UNKNOWN, SPLIT_FUNDING_ALERT))
                created in stake.splitDestinations -> return InstructionView("$title · stake account", fields,
                    note = "New account for splitting a stake. Its authorities (including the withdraw authority) come from the original stake account. They cannot be seen offline; make sure you created the original stake account yourself",
                    headline = Headline(amount, "split-off stake account ${acc(1)}", RecipientStatus.DIRECT))
            }
        }
        return InstructionView(title, fields, Risk.WARN, "The deposited SOL goes to the new account. If someone else controls it (for example when the owner program is the System Program), this is the same as a transfer to them.",
            headline = Headline(amount, "new account ${acc(1)}", RecipientStatus.UNKNOWN))
    }

    private fun stake(msg: Message, ix: Message.Instruction, acc: (Int) -> String): InstructionView {
        val d = Bytes(ix.data)
        val stakeField = Field("Stake account", acc(0))
        return when (d.u32(0).toInt()) {
            0, 9 -> {
                // Initialize carries the authorities and lockup in its data; InitializeChecked passes them as accounts.
                val checked = d.u32(0) == 9L
                val staker = if (checked) raw(msg, ix.accounts.getOrNull(2)) else Base58.encode(ix.data.copyOfRange(4, 36))
                val withdrawer = if (checked) raw(msg, ix.accounts.getOrNull(3)) else Base58.encode(ix.data.copyOfRange(36, 68))
                val lockupTs = if (checked) 0L else d.i64(68)
                val lockupEpoch = if (checked) BigInteger.ZERO else d.u64(76)
                val custodian = if (checked) null else Base58.encode(ix.data.copyOfRange(84, 116))
                val locked = lockupTs != 0L || lockupEpoch.signum() != 0
                val fields = listOf(stakeField,
                    Field("Withdraw authority (withdrawer)", withdrawer?.let(::label) ?: "(in a lookup table)", true),
                    Field("Stake authority (staker)", staker?.let(::label) ?: "(in a lookup table)")) +
                    (if (locked) listOf(Field("Locked until", lockupText(lockupTs, lockupEpoch), true), Field("Custodian", label(custodian!!))) else emptyList())
                when {
                    withdrawer == null || withdrawer !in ownAccounts -> InstructionView("Initialize stake account", fields, Risk.DANGER,
                        "The withdraw authority does not belong to a wallet on this device: it can take all SOL in this stake account")
                    // Only the custodian can lift a lockup early; a stranger's lockup can freeze the SOL for decades.
                    locked && custodian !in ownAccounts -> InstructionView("Initialize stake account", fields, Risk.DANGER,
                        "A lockup is set and the custodian is not an account on this device: until it expires you cannot withdraw this SOL, and only the custodian can lift the lockup", freezes = true)
                    staker == null || staker !in ownAccounts -> InstructionView("Initialize stake account", fields, Risk.WARN,
                        "The stake authority does not belong to a wallet on this device: it can change the delegation or unstake (but not withdraw)")
                    locked -> InstructionView("Initialize stake account", fields, Risk.WARN, "A lockup is set: no withdrawal until it expires (the custodian is an account on this device and can lift it)")
                    else -> InstructionView("Initialize stake account", fields, note = "Verified offline: the withdraw and stake authorities both belong to a wallet on this device")
                }
            }
            1, 10 -> {
                val checked = d.u32(0) == 10L
                val newAuthority = if (checked) raw(msg, ix.accounts.getOrNull(3)) else Base58.encode(ix.data.copyOfRange(4, 36))
                val withdrawer = d.u32(if (checked) 4 else 36) == 1L
                val kind = if (withdrawer) "Withdraw authority (withdrawer)" else "Stake authority (staker)"
                val fields = listOf(stakeField, Field("Change", kind), Field("New authority holder", newAuthority?.let(::label) ?: "(in a lookup table)", true))
                when {
                    newAuthority != null && newAuthority in ownAccounts -> InstructionView("Change stake authority", fields, note = "The new authority holder is an account of a wallet on this device")
                    withdrawer -> InstructionView("Change stake authority", fields, Risk.DANGER, "The withdraw authority goes to an address that is not on this device: it can take all SOL in this stake account!")
                    else -> InstructionView("Change stake authority", fields, Risk.WARN, "The stake authority goes to an address that is not on this device: it can change the delegation or unstake (but not withdraw)")
                }
            }
            2 -> InstructionView("Delegate stake (Delegate)", listOf(stakeField, Field("Validator vote account", acc(1), true), Field("Stake authority", acc(5))),
                note = "The SOL stays in your stake account and is only delegated to this validator to earn rewards. It takes effect from the next epoch (about 2–3 days). Check that the vote account matches the validator chosen in Solflare.")
            3 -> InstructionView("Split stake (Split)", listOf(stakeField, Field("Split into", acc(1), true), Field("Amount", "${lamportsToSol(d.u64(4))} SOL", true), Field("Authority", acc(2))),
                note = "The split-off part goes to a new stake account with the same authorities as the original")
            4 -> {
                val amount = "${lamportsToSol(d.u64(4))} SOL"
                val to = raw(msg, ix.accounts.getOrNull(1))
                val fields = listOf(stakeField, Field("Withdraw to", acc(1), true), Field("Amount", amount, true), Field("Withdraw authority", acc(4)))
                when {
                    to == null -> InstructionView("Withdraw from stake account (Withdraw)", fields, Risk.DANGER, "The recipient is in an address lookup table; who gets the SOL cannot be known offline",
                        headline = Headline(amount, acc(1), RecipientStatus.UNKNOWN, "⛔ The recipient cannot be confirmed offline"))
                    to in ownAccounts -> InstructionView("Withdraw from stake account (Withdraw)", fields, note = "Withdraws to an account of a wallet on this device",
                        headline = Headline(amount, acc(1), RecipientStatus.SELF))
                    else -> InstructionView("Withdraw from stake account (Withdraw)", fields, Risk.WARN, "Withdraws to an address that is not on this device, the same as a transfer to someone else",
                        headline = Headline(amount, acc(1), RecipientStatus.DIRECT))
                }
            }
            5 -> InstructionView("Unstake (Deactivate)", listOf(stakeField, Field("Stake authority", acc(2))),
                note = "Takes effect at the end of the current epoch (about 2–3 days); you can withdraw only after that")
            7 -> InstructionView("Merge stakes (Merge)", listOf(Field("Merge into", acc(0)), Field("Merged (will be closed)", acc(1)), Field("Authority", acc(4))),
                note = "Both stake accounts must have the same authorities, otherwise the transaction fails")
            13 -> InstructionView("Query the minimum delegation", emptyList())
            14 -> InstructionView("Deactivate a delinquent validator's delegation", listOf(stakeField, Field("Delinquent validator", acc(1))))
            16, 17 -> InstructionView(if (d.u32(0) == 16L) "Move stake (MoveStake)" else "Move stake account balance (MoveLamports)",
                listOf(Field("From", acc(0)), Field("To", acc(1), true), Field("Amount", "${lamportsToSol(d.u64(4))} SOL", true), Field("Stake authority", acc(2))),
                note = "Both stake accounts must have the same authorities, otherwise the transaction fails")
            6, 12 -> setLockup(msg, ix, stakeField, checked = d.u32(0) == 12L)
            else -> InstructionView("Stake instruction #${d.u32(0)}", ix.accounts.indices.map { Field("Account #$it", acc(it)) } + Field("Data", ix.data.toHexShort()),
                Risk.DANGER, "A stake instruction that is not decoded (for example an authority change with seed); it may change who controls the stake account")
        }
    }

    /**
     * SetLockup (LockupArgs: three bincode Options - unix_timestamp, epoch, custodian) and SetLockupChecked
     * (timestamp and epoch in the data, the new custodian as optional account #2, which must sign).
     * Only the custodian can lift a lockup early, so a lockup whose custodian is not ours can freeze the SOL.
     */
    private fun setLockup(msg: Message, ix: Message.Instruction, stakeField: Field, checked: Boolean): InstructionView {
        val d = Bytes(ix.data)
        var off = 4
        fun option(size: Int): Int? {
            val tag = d.u8(off)
            require(tag == 0 || tag == 1)
            val at = off + 1
            off = at + if (tag == 1) size else 0
            return if (tag == 1) at else null
        }
        val ts = option(8)?.let { d.i64(it) }
        val epoch = option(8)?.let { d.u64(it) }
        val custodianChanged: Boolean
        val custodian: String?
        if (checked) {
            custodianChanged = ix.accounts.size > 2
            custodian = if (custodianChanged) raw(msg, ix.accounts[2]) else null
        } else {
            val at = option(32)
            custodianChanged = at != null
            custodian = at?.let { Base58.encode(ix.data.copyOfRange(it, it + 32)) }
        }
        val extends = (ts != null && ts != 0L) || (epoch != null && epoch.signum() != 0)
        val ownCustodian = custodianChanged && custodian != null && custodian in ownAccounts
        val fields = listOf(stakeField,
            Field("Lockup end time", when { ts == null -> "unchanged"; ts == 0L -> "0 (removes the time lockup)"; else -> lockupText(ts, BigInteger.ZERO) }, ts != null),
            Field("Lockup end epoch", when { epoch == null -> "unchanged"; epoch.signum() == 0 -> "0 (removes the epoch lockup)"; else -> "epoch $epoch" }, epoch != null),
            Field("Custodian", if (!custodianChanged) "unchanged" else custodian?.let(::label) ?: "(in a lookup table)", custodianChanged),
        )
        val title = "Change stake lockup"
        return when {
            custodianChanged && !ownCustodian -> InstructionView(title, fields, Risk.DANGER,
                "The custodian becomes an address that is not on this device: during the lockup only they can lift it, and your SOL may be frozen for a long time!", freezes = true)
            extends && !ownCustodian -> InstructionView(title, fields, Risk.DANGER,
                "Locks this stake account until the time above, and it cannot be confirmed offline that you are the custodian (without a custodian nobody can lift it): you may be unable to withdraw this SOL until it expires!", freezes = true)
            else -> InstructionView(title, fields, Risk.WARN, "Changes when this stake account can be withdrawn")
        }
    }

    private class StakeInit(val staker: String?, val withdrawer: String?)

    private class StakeSetup(val initialized: Map<String, StakeInit>, val splitDestinations: Set<String>) {
        private val funded = mutableMapOf<String, BigInteger>()

        /**
         * Adds a deposit into a split destination and returns the running total, so several deposits that are each
         * below the limit cannot together move a large amount under a stranger's withdrawer.
         */
        fun fund(destination: String, lamports: BigInteger): BigInteger =
            (funded[destination] ?: BigInteger.ZERO).add(lamports).also { funded[destination] = it }
    }

    /**
     * Stake accounts this message initialises (with their authorities) and the destinations of splits
     * authorised by one of our accounts, so SOL moving into them can be recognised as staying ours.
     */
    private fun stakeSetup(msg: Message): StakeSetup {
        val initialized = mutableMapOf<String, StakeInit>()
        val splits = mutableSetOf<String>()
        for (ix in msg.instructions) {
            if (Base58.encode(msg.accountKeys[ix.programIdIndex]) != Programs.STAKE || ix.data.size < 4) continue
            val stake = raw(msg, ix.accounts.getOrNull(0)) ?: continue
            when (Bytes(ix.data).u32(0).toInt()) {
                0 -> if (ix.data.size >= 68) initialized[stake] = StakeInit(Base58.encode(ix.data.copyOfRange(4, 36)), Base58.encode(ix.data.copyOfRange(36, 68)))
                9 -> initialized[stake] = StakeInit(raw(msg, ix.accounts.getOrNull(2)), raw(msg, ix.accounts.getOrNull(3)))
                3 -> if (isOwn(msg, ix.accounts.getOrNull(2))) raw(msg, ix.accounts.getOrNull(1))?.let(splits::add)
            }
        }
        return StakeSetup(initialized, splits)
    }

    /** Length of a bincode string (u64 length prefix) at [offset]; Solana seeds are at most 32 bytes. */
    private fun seedLength(d: Bytes, offset: Int): Int {
        val len = d.u64(offset)
        if (len > BigInteger.valueOf(32)) throw IndexOutOfBoundsException()
        return len.toInt()
    }

    private fun lockupText(unixTimestamp: Long, epoch: BigInteger): String = listOfNotNull(
        if (unixTimestamp != 0L) runCatching { java.time.Instant.ofEpochSecond(unixTimestamp).toString().substringBefore('T') + " (UTC)" }
            .getOrElse { "timestamp $unixTimestamp (outside the displayable range)" } else null,
        if (epoch.signum() != 0) "epoch $epoch" else null,
    ).joinToString(" and ")

    /** "✓" only where the owner at transfer time is proven; an address match says what it is. */
    private fun walletField(owner: String, addressMatchOnly: Boolean) =
        Field(if (addressMatchOnly) "Recipient wallet (address match)" else "Recipient wallet ✓", label(owner), true)

    private fun programName(program: String): String = when (program) {
        Programs.SYSTEM -> "System Program $program"
        Programs.STAKE -> "Stake Program $program"
        else -> program
    }

    private fun token(
        msg: Message, ix: Message.Instruction, acc: (Int) -> String, program: String, created: List<CreatedAta>, reassigned: Set<String>,
    ): InstructionView {
        val d = Bytes(ix.data)
        val prog = if (program == Programs.TOKEN_2022) "Token-2022" else "SPL Token"
        // An ATA address proves who the account was created for, not who owns it now: a classic SPL Token account's
        // owner can be changed with SetAuthority. One changed in this very transaction is never shown as verified.
        fun ownerChanging(dst: String?) = dst != null && (dst in reassigned || ANY in reassigned)
        val ownerChangeNote = "The same transaction contains an instruction that changes token account authorities (SetAuthority): who owns the recipient account at the time of the transfer cannot be confirmed offline"
        // Only an ATA created / checked by an instruction before this transfer proves its owner at execution time:
        // Create fails on an existing account and CreateIdempotent fails when the existing account's owner differs.
        val here = msg.instructions.indexOfFirst { it === ix }
        // Between that check and the transfer, any program other than these could change the account through a CPI
        // (e.g. SetAuthority signed by a wallet it was given); then the check proves nothing at transfer time.
        fun before(c: CreatedAta): Boolean {
            val at = msg.instructions.indexOfFirst { it === c.instruction }
            if (at !in 0 until here) return false
            return msg.instructions.subList(at + 1, here).all { between ->
                val id = between.programIdIndex
                id < msg.accountKeys.size && cannotReassign(Base58.encode(msg.accountKeys[id]), between.data)
            }
        }
        val classic = program == Programs.TOKEN
        return when (d.u8(0)) {
            3 -> {
                val dst = raw(msg, ix.accounts.getOrNull(1))
                val createdHere = created.firstOrNull { it.valid && it.ata == dst && before(it) }
                val c = createdHere
                    ?: dst?.let { d -> known[d]?.takeIf { it.ata() == d }?.let { k -> CreatedAta(ix, d, k.owner, k.mint, k.tokenProgram, true) } }
                val mayChange = classic && createdHere == null
                if (createdHere != null && !ownerChanging(dst)) provenInTx += createdHere.ata
                val base = listOf(Field("From token account", acc(0)), Field("To token account", acc(1)), Field("Amount (raw units)", d.u64(1).toString(), true), Field("Signer", acc(2)))
                val rawAmount = "${d.u64(1)} smallest units"
                when {
                    dst == null -> InstructionView("Transfer token ($prog)", base, Risk.DANGER, "The recipient account is in an address lookup table; who gets the tokens cannot be known offline",
                        headline = Headline(rawAmount, acc(1), RecipientStatus.UNKNOWN))
                    ownerChanging(dst) -> InstructionView("Transfer token ($prog)", base, Risk.DANGER, ownerChangeNote,
                        headline = Headline(rawAmount, "token account ${acc(1)}", RecipientStatus.UNKNOWN))
                    c != null -> InstructionView("Transfer token ($prog)", listOf(walletField(c.owner, mayChange), Field("Token", tokenLabel(c.mint))) + base,
                        Risk.WARN, "The old Transfer instruction has no decimals; the amount is in smallest units" + if (mayChange) ". $ADDRESS_MATCH_ONLY" else "",
                        headline = Headline("$rawAmount ${KnownTokens.symbol(c.mint) ?: ""}".trim(), label(c.owner), provenOrSelf(c.owner), ownerMayChange = mayChange, unknownToken = unlisted(c.mint)))
                    else -> InstructionView("Transfer token ($prog)", base, Risk.WARN,
                        "The old Transfer instruction does not name the token, so the recipient wallet cannot be confirmed offline",
                        headline = Headline(rawAmount, "token account ${acc(1)}", RecipientStatus.UNKNOWN))
                }
            }
            12 -> {
                val mint = raw(msg, ix.accounts.getOrNull(1))
                val dst = raw(msg, ix.accounts.getOrNull(2))
                val decimals = d.u8(9)
                val amount = Field("Amount", "${scale(d.u64(1), decimals)} ${mint?.let { KnownTokens.symbol(it) } ?: ""}".trim(), true)
                val sent = unlisted(mint ?: acc(1))
                val tail = listOf(Field("From token account", acc(0)), Field("To token account", acc(2)), Field("Signer", acc(3)))
                val title = "Transfer token ($prog)"
                if (mint == null || dst == null) {
                    return InstructionView(title, listOf(Field("Token", acc(1), true), amount) + tail, Risk.DANGER,
                        "The token or the recipient account is in an address lookup table; who gets it cannot be confirmed offline",
                        headline = Headline(amount.value, acc(2), RecipientStatus.UNKNOWN, unknownToken = sent))
                }
                val unverified = Headline(amount.value, "token account ${acc(2)}", RecipientStatus.UNKNOWN, unknownToken = sent)
                val head = listOf(Field("Token", tokenLabel(mint), true), amount)
                val viaCreate = created.firstOrNull { it.valid && it.ata == dst && it.mint == mint && it.tokenProgram == program && before(it) }
                val ownOwner = ownAccounts.keys.firstOrNull { Pda.associatedTokenAccount(it, mint, program) == dst }
                val decoy = created.firstOrNull { it.mint == mint && it.ata != dst && it.owner !in ownAccounts }
                val remembered = known[dst]?.takeIf { it.mint == mint && it.tokenProgram == program && it.ata() == dst }
                if (viaCreate != null && !ownerChanging(dst)) provenInTx += viaCreate.ata
                when {
                    ownerChanging(dst) -> InstructionView(title, head + tail, Risk.DANGER, ownerChangeNote,
                        headline = unverified)
                    viaCreate != null -> InstructionView(title, head + walletField(viaCreate.owner, false) + tail,
                        note = "Checked offline: this transaction first creates/checks the standard associated token account (ATA) of this wallet and then transfers, with no program in between that could change it",
                        headline = Headline(amount.value, label(viaCreate.owner), provenOrSelf(viaCreate.owner), unknownToken = sent))
                    ownOwner != null -> InstructionView(title, head + walletField(ownOwner, classic) + tail,
                        note = "Address match: the recipient account is the address of this wallet's own associated token account (ATA)" + if (classic) ". $ADDRESS_MATCH_ONLY" else "",
                        headline = Headline(amount.value, label(ownOwner), RecipientStatus.SELF, ownerMayChange = classic, unknownToken = sent))
                    decoy != null -> InstructionView(title, head + tail, Risk.DANGER,
                        "The transaction creates a token account for ${decoy.owner}, but the tokens go to a different account! This is a typical recipient-swap attack.",
                        RecipientCheck(mint, program, dst), Headline(amount.value, "token account ${acc(2)}", RecipientStatus.UNKNOWN, "⛔ Possible recipient-swap attack: the recipient account is not the account created in the transaction", unknownToken = sent))
                    remembered != null -> InstructionView(title, head + walletField(remembered.owner, classic) + tail,
                        note = "Address match: same as the ATA address of a recipient checked before (address book)" + if (classic) ". $ADDRESS_MATCH_ONLY" else "",
                        headline = Headline(amount.value, label(remembered.owner), provenOrSelf(remembered.owner), ownerMayChange = classic, unknownToken = sent))
                    else -> InstructionView(title, head + tail, Risk.WARN,
                        "“To” is the recipient's token account, not a wallet address. Nothing in the transaction proves whose it is. Enter the recipient's wallet address to check it (it is remembered afterwards).",
                        RecipientCheck(mint, program, dst), unverified)
                }
            }
            4, 13 -> InstructionView("Let others use your tokens (Approve)", listOf(
                Field("Token account", acc(0)), Field("Delegate", acc(if (d.u8(0) == 13) 2 else 1), true), Field("Amount (raw units)", d.u64(1).toString(), true),
            ), Risk.DANGER, "The delegate can take your tokens up to the allowance")
            5 -> InstructionView("Revoke approval (Revoke)", listOf(Field("Token account", acc(0))))
            6 -> {
                val kind = when (d.u8(1)) { 0 -> "Mint authority"; 1 -> "Freeze authority"; 2 -> "Account owner"; 3 -> "Close authority"; else -> "Authority type #${d.u8(1)}" }
                val newAuthority = when (d.u8(2)) {
                    0 -> "none (removes this authority)"
                    1 -> label(Base58.encode(ix.data.copyOfRange(3, 35)))
                    else -> throw IllegalArgumentException("Malformed SetAuthority arguments")
                }
                InstructionView("Change token account authority (SetAuthority)",
                    listOf(Field("Account", acc(0), true), Field("Authority changed", kind, true), Field("New authority holder", newAuthority, true)),
                    Risk.DANGER, "May hand control of the token account (or the token) to someone else")
            }
            9 -> if (isOwn(msg, ix.accounts.getOrNull(1))) {
                InstructionView("Close token account", listOf(Field("Token account", acc(0)), Field("Balance returned to", acc(1), true)),
                    note = "The rent of the account (and all SOL in it, if it is a wSOL account) returns to your own account")
            } else InstructionView("Close token account", listOf(Field("Token account", acc(0)), Field("Balance sent to", acc(1), true)), Risk.DANGER,
                "The rent goes to the address above, which is not on this device; if this is a wSOL account, all SOL in it goes there too!",
                headline = Headline("the whole SOL balance of the account", acc(1), RecipientStatus.UNKNOWN, alert = "⛔ Closes the account and sends the balance to someone else"))
            8, 15 -> {
                // Burn carries only the raw amount; BurnChecked adds the decimals.
                val mint = raw(msg, ix.accounts.getOrNull(1))
                val amount = if (d.u8(0) == 15) "${scale(d.u64(1), d.u8(9))} ${mint?.let { KnownTokens.symbol(it) } ?: ""}".trim()
                    else "${d.u64(1)} smallest units"
                InstructionView("Burn tokens (Burn)", listOf(Field("Token account", acc(0)), Field("Token", tokenLabel(acc(1))), Field("Amount", amount, true)),
                    Risk.DANGER, "The tokens are destroyed permanently and cannot be recovered",
                    headline = Headline(amount, "burned (gone forever)", RecipientStatus.UNKNOWN, alert = "⛔ The tokens will be destroyed permanently", unknownToken = unlisted(mint ?: acc(1))))
            }
            17 -> InstructionView("Sync wSOL balance (SyncNative)", listOf(Field("Account", acc(0))))
            1, 16, 18 -> {
                // InitializeAccount passes the owner as an account; InitializeAccount2/3 carry it in the data.
                val owner = if (d.u8(0) == 1) acc(2) else label(Base58.encode(ix.data.copyOfRange(1, 33)))
                InstructionView("Initialize token account", listOf(Field("Account", acc(0)), Field("Token", tokenLabel(acc(1))), Field("Owner", owner)))
            }
            else -> InstructionView("$prog instruction #${d.u8(0)}", ix.accounts.indices.map { Field("Account #$it", acc(it)) } + Field("Data", ix.data.toHexShort()),
                Risk.DANGER, "A token instruction that is not decoded (for example a transfer with fee, or minting); it may move tokens")
        }
    }

    private fun unknown(program: String, ix: Message.Instruction, acc: (Int) -> String) = InstructionView(
        "Unknown program call",
        listOf(Field("Program", program, true)) +
            ix.accounts.indices.map { Field("Account #$it", acc(it)) } +
            Field("Data", ix.data.toHexShort()),
        Risk.DANGER,
        "The instruction of this program cannot be decoded. It may do anything, including moving assets. Sign only if you know exactly where this transaction comes from.",
    )

    private class CreatedAta(val instruction: Message.Instruction, val ata: String, val owner: String, val mint: String, val tokenProgram: String, val valid: Boolean)

    /** Every associated-token-account creation in the message whose accounts are statically known. */
    private fun createdAtas(msg: Message): List<CreatedAta> = msg.instructions.mapNotNull { ix ->
        if (Base58.encode(msg.accountKeys[ix.programIdIndex]) != Programs.ASSOCIATED_TOKEN) return@mapNotNull null
        if (ix.data.isNotEmpty() && ix.data[0].toInt() !in 0..1) return@mapNotNull null
        val ata = raw(msg, ix.accounts.getOrNull(1)) ?: return@mapNotNull null
        val owner = raw(msg, ix.accounts.getOrNull(2)) ?: return@mapNotNull null
        val mint = raw(msg, ix.accounts.getOrNull(3)) ?: return@mapNotNull null
        val program = raw(msg, ix.accounts.getOrNull(5)) ?: return@mapNotNull null
        val valid = program in setOf(Programs.TOKEN, Programs.TOKEN_2022) && Pda.associatedTokenAccount(owner, mint, program) == ata
        CreatedAta(ix, ata, owner, mint, program, valid)
    }

    /**
     * Token accounts whose authority a SetAuthority instruction in this message changes; [ANY] when such an
     * instruction names its account through a lookup table.
     */
    private fun reassignedAccounts(msg: Message): Set<String> = msg.instructions.mapNotNull { ix ->
        val program = Base58.encode(msg.accountKeys[ix.programIdIndex])
        if (program != Programs.TOKEN && program != Programs.TOKEN_2022) return@mapNotNull null
        if (ix.data.firstOrNull()?.toInt() != 6) return@mapNotNull null
        raw(msg, ix.accounts.getOrNull(0)) ?: ANY
    }.toSet()

    /** Destination accounts of the token transfers (Transfer, TransferChecked) in the message. */
    private fun tokenDestinations(msg: Message): Set<String> = msg.instructions.mapNotNull { ix ->
        val program = Base58.encode(msg.accountKeys[ix.programIdIndex])
        if (program != Programs.TOKEN && program != Programs.TOKEN_2022) return@mapNotNull null
        when (ix.data.firstOrNull()?.toInt()) {
            3 -> raw(msg, ix.accounts.getOrNull(1))
            12 -> raw(msg, ix.accounts.getOrNull(2))
            else -> null
        }
    }.toSet()

    private fun directOrSelf(addr: String) = if (addr in ownAccounts) RecipientStatus.SELF else RecipientStatus.DIRECT

    private fun provenOrSelf(owner: String) = if (owner in ownAccounts) RecipientStatus.SELF else RecipientStatus.PROVEN

    private fun isOwn(msg: Message, index: Int?): Boolean = raw(msg, index)?.let { it in ownAccounts } ?: false

    /** Base58 address of a statically known account, or null when it comes from a lookup table. */
    private fun raw(msg: Message, index: Int?): String? =
        if (index != null && index < msg.accountKeys.size) Base58.encode(msg.accountKeys[index]) else null

    private fun label(addr: String): String = ownAccounts[addr]?.let { "$addr ($it)" } ?: addr

    private fun account(msg: Message, index: Int): String {
        if (index < msg.accountKeys.size) {
            val addr = Base58.encode(msg.accountKeys[index])
            return ownAccounts[addr]?.let { "$addr ($it)" } ?: addr
        }
        var i = index - msg.accountKeys.size
        for (pass in 0..1) for (l in msg.lookups) {
            val list = if (pass == 0) l.writable else l.readonly
            if (i < list.size) return "lookup table #${list[i]} @ ${Base58.encode(l.table).take(8)}…"
            i -= list.size
        }
        return "(invalid index)"
    }

    private fun unlisted(mint: String): String? = mint.takeIf { KnownTokens.symbol(it) == null }

    private fun tokenLabel(mintField: String): String {
        val mint = mintField.substringBefore(" (")
        return KnownTokens.symbol(mint)?.let { "$it  $mint" } ?: "$mint (unknown token, check the address)"
    }

    companion object {
        /** Marker in the reassigned set: a SetAuthority whose account is in a lookup table (could be any). */
        private const val ANY = "*"
        /** Number of leading and trailing base58 characters compared for look-alike addresses. */
        private const val EDGE = 3

        /** Above a stake account's rent reserve (0.00228288 SOL for 200 bytes), with headroom for rent changes. */
        private val SPLIT_FUNDING_LIMIT: BigInteger = BigInteger.valueOf(3_000_000)
        private const val SPLIT_FUNDING_NOTE = "The SOL deposited into the split target account is far more than the rent a split needs. After the split the withdraw authority of this account comes from the original stake account, " +
            "and it cannot be confirmed offline that the original account is yours: if its withdraw authority is someone else, they can take the deposited SOL!"
        private const val SPLIT_FUNDING_ALERT = "⛔ The deposit is far more than the rent a split needs, and the withdraw authority cannot be confirmed offline"

        /** Shows control and invisible formatting characters (bidi overrides, zero-width) as escapes. */
        fun visible(text: String): String = buildString {
            for (c in text) {
                if ((c.isISOControl() && c != '\n') || Character.getType(c) == Character.FORMAT.toInt()) append("\\u%04X".format(c.code))
                else append(c)
            }
        }

        fun lamportsToSol(lamports: BigInteger): String = scale(lamports, 9)

        fun scale(raw: BigInteger, decimals: Int): String =
            BigDecimal(raw).movePointLeft(decimals).stripTrailingZeros().toPlainString()
    }
}

object Programs {
    const val SYSTEM = "11111111111111111111111111111111"
    const val COMPUTE_BUDGET = "ComputeBudget111111111111111111111111111111"
    const val TOKEN = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
    const val TOKEN_2022 = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
    const val ASSOCIATED_TOKEN = "ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL"
    const val MEMO = "MemoSq4gqABAXKb96qnH8TysNcWxMyWCqXgDLGmfcHr"
    const val MEMO_V1 = "Memo1UhkJRfHyvLMcVucJwxXeuD728EqVDDwQDxFMNo"
    const val STAKE = "Stake11111111111111111111111111111111111111"

    /** Signature-verification precompiles: each signature they verify is charged like a transaction signature. */
    val PRECOMPILES = setOf(
        "Ed25519SigVerify111111111111111111111111111",
        "KeccakSecp256k11111111111111111111111111111",
        "Secp256r1SigVerify1111111111111111111111111",
    )
}

object KnownTokens {
    private val tokens = mapOf(
        "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v" to "USDC",
        "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB" to "USDT",
        "So11111111111111111111111111111111111111112" to "wSOL",
        "2b1kV6DkPAnxd5ixfnxCpjxmKwqjjaYmCZfHsFu24GXo" to "PYUSD",
        "JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN" to "JUP",
        "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263" to "BONK",
    )

    fun symbol(mint: String): String? = tokens[mint]
}

private class Bytes(private val b: ByteArray) {
    fun u8(o: Int): Int = b[o].toInt() and 0xff
    fun u32(o: Int): Long = (0 until 4).fold(0L) { acc, i -> acc or ((b[o + i].toLong() and 0xff) shl (8 * i)) }
    fun i64(o: Int): Long {
        if (o + 8 > b.size) throw IndexOutOfBoundsException()
        return (0 until 8).fold(0L) { acc, i -> acc or ((b[o + i].toLong() and 0xff) shl (8 * i)) }
    }
    fun u64(o: Int): BigInteger {
        if (o + 8 > b.size) throw IndexOutOfBoundsException()
        return BigInteger(1, b.copyOfRange(o, o + 8).reversedArray())
    }
}

private fun ByteArray.toHexShort(): String {
    val hex = joinToString("") { "%02x".format(it) }
    return if (hex.length > 160) hex.take(160) + "… ($size bytes in total)" else hex.ifEmpty { "(empty)" }
}

/**
 * Instructions that run no code outside these programs and cannot change a classic token account's owner
 * (SetAuthority at top level is caught separately; classic Token is judged per instruction). Token-2022 is excluded: its transfers can invoke a Transfer
 * Hook program with extra accounts. Of the ATA program only Create / CreateIdempotent qualify: RecoverNested
 * transfers tokens (and so, for Token-2022 mints, can invoke a hook too).
 */
/** SPL Token instructions 0–24 (InitializeMint … UiAmountToAmount) except 6 = SetAuthority. */
private val CLASSIC_TOKEN_SAFE = (0..24).toSet() - 6

private fun cannotReassign(program: String, data: ByteArray): Boolean = when (program) {
    Programs.SYSTEM, Programs.COMPUTE_BUDGET, Programs.MEMO, Programs.MEMO_V1, Programs.STAKE -> true
    // Only the original SPL Token instructions other than SetAuthority. The mainnet program (P-Token) adds more,
    // among them Batch (255), which can run SetAuthority inside it: anything unlisted voids the proof.
    Programs.TOKEN -> data.isNotEmpty() && data[0].toInt() and 0xff in CLASSIC_TOKEN_SAFE
    Programs.ASSOCIATED_TOKEN -> data.isEmpty() || data[0].toInt() == 0 || data[0].toInt() == 1
    in Programs.PRECOMPILES -> true
    else -> false
}

private const val ADDRESS_MATCH_ONLY = "The owner of a classic SPL Token account can be changed; its current owner cannot be confirmed offline"

/** Rent of a token account: 165 bytes (SPL Token) ≈ 0.00204 SOL, slightly more for Token-2022 with extensions. */
const val RENT_NOTE = "If this token account does not exist yet, the payer pays about 0.002 SOL of rent (returned when the account is closed)"
