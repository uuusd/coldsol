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
            warnings += Risk.WARN to "此交易使用了地址查找表（ALT），部分账户地址无法离线解析，显示为“查找表 #n”。"
        }

        msg.instructions.forEachIndexed { i, ix ->
            val program = Base58.encode(msg.accountKeys[ix.programIdIndex])
            val acc = { n: Int -> ix.accounts.getOrNull(n)?.let { account(msg, it) } ?: "(缺失)" }
            val view = try {
                when (program) {
                    Programs.COMPUTE_BUDGET -> {
                        val d = Bytes(ix.data)
                        when (d.u8(0)) {
                            2 -> { cuLimit = d.u32(1); InstructionView("计算单元上限", listOf(Field("上限", "${d.u32(1)} CU"))) }
                            3 -> { cuPrice = d.u64(1); InstructionView("优先费单价", listOf(Field("单价", "${d.u64(1)} micro-lamports / CU"))) }
                            else -> InstructionView("计算预算设置", listOf(Field("数据", ix.data.toHexShort())))
                        }
                    }
                    Programs.SYSTEM -> { nonComputeIx++; system(msg, ix, acc, i, stake) }
                    Programs.STAKE -> { nonComputeIx++; stake(msg, ix, acc) }
                    Programs.TOKEN, Programs.TOKEN_2022 -> { nonComputeIx++; token(msg, ix, acc, program, created, reassigned) }
                    Programs.ASSOCIATED_TOKEN -> {
                        nonComputeIx++
                        val kind = when (ix.data.firstOrNull()?.toInt() ?: 0) { 0 -> "创建"; 1 -> "创建（若不存在）"; else -> null }
                        val c = created.firstOrNull { it.instruction === ix }
                        val fields = listOf(
                            Field("代币账户", acc(1)),
                            Field("所有者钱包", acc(2), highlight = true),
                            Field("代币", tokenLabel(acc(3))),
                            Field("付款方（支付租金）", acc(0), highlight = true),
                        )
                        val creation = AccountCreation(payer = acc(0), owner = acc(2), idempotent = kind == "创建（若不存在）")
                        when {
                            // RecoverNested and anything newer: not a creation, so treat it as unparsed.
                            kind == null -> unknown(program, ix, acc)
                            c == null -> InstructionView("$kind 代币账户 (ATA)", fields, Risk.DANGER, "账户在查找表中或参数缺失，无法离线校验", creates = creation)
                            !c.valid -> InstructionView("$kind 代币账户 (ATA)", fields, Risk.DANGER, "代币账户地址与所有者钱包不对应（不是标准 ATA）", creates = creation)
                            else -> InstructionView("$kind 代币账户 (ATA)", fields, note = "已离线核对：该代币账户地址是上面所有者钱包的标准 ATA。$RENT_NOTE", creates = creation)
                        }
                    }
                    Programs.MEMO, Programs.MEMO_V1 -> {
                        nonComputeIx++
                        InstructionView("备注 (Memo)", listOf(Field("内容", visible(String(ix.data, Charsets.UTF_8)))))
                    }
                    else -> { nonComputeIx++; unknown(program, ix, acc) }
                }
            } catch (e: Exception) {
                // Any decoding failure (short data, out-of-range values) marks only this instruction, never the whole request.
                InstructionView("格式异常的指令", listOf(Field("程序", program), Field("数据", ix.data.toHexShort())), Risk.DANGER, "指令数据格式不符，无法解析")
            }
            views += view
        }

        val recipients = checkRecipients(views)

        val token2022Transfer = msg.instructions.any { ix ->
            Base58.encode(msg.accountKeys[ix.programIdIndex]) == Programs.TOKEN_2022 && ix.data.firstOrNull()?.toInt() in setOf(3, 12)
        }
        if (token2022Transfer) {
            warnings += Risk.WARN to "Token-2022 代币转账：该代币可能设置了转账手续费（对方实际到账少于显示的数量）或转账钩子（Transfer Hook，转账时会调用代币发行方指定的程序）。这些离线无法确认。"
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
            warnings += Risk.DANGER to "手续费异常高：最高约 ${lamportsToSol(maxFee)} SOL"
        }

        val durable = msg.instructions.firstOrNull()?.let {
            Base58.encode(msg.accountKeys[it.programIdIndex]) == Programs.SYSTEM && it.data.size >= 4 && Bytes(it.data).u32(0) == 4L
        } ?: false

        if (durable) {
            warnings += Risk.WARN to "此交易使用 Durable Nonce：签名后不会过期，联网端可以在今后任何时间广播它。只有在你确实打算执行这笔交易时才签名。"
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
                InstructionView(v.title, v.fields, v.risk, v.note, v.recipientCheck, Headline(h.amount, h.to, h.status, timesBefore = count, ownerMayChange = h.ownerMayChange), v.freezes)
            } else {
                val text = "疑似地址投毒：与${alike.second} ${alike.first} 首尾相同，但不是同一个地址！"
                InstructionView(v.title, v.fields, Risk.DANGER, text + (v.note?.let { "（$it）" } ?: ""), v.recipientCheck,
                    Headline(h.amount, h.to, h.status, "⛔ $text", ownerMayChange = h.ownerMayChange), v.freezes)
            }
        }
        return recipients.distinct()
    }

    /** An own account or previous recipient with the same first and last [EDGE] characters as [a], but different. */
    private fun lookAlike(a: String): Pair<String, String>? {
        fun similar(b: String) = b != a && b.length >= EDGE && b.take(EDGE) == a.take(EDGE) && b.takeLast(EDGE) == a.takeLast(EDGE)
        ownAccounts.keys.firstOrNull(::similar)?.let { return it to "本机账户（${ownAccounts[it]}）" }
        history.keys.firstOrNull(::similar)?.let { return it to "你以前转过账的地址" }
        return null
    }

    private fun isAddress(s: String): Boolean = runCatching { Base58.decode(s).size == 32 }.getOrDefault(false)

    private fun system(msg: Message, ix: Message.Instruction, acc: (Int) -> String, index: Int, stake: StakeSetup): InstructionView {
        val d = Bytes(ix.data)
        return when (d.u32(0).toInt()) {
            0 -> createAccount(msg, ix, acc, "创建账户", d.u64(4), d.u64(12), Base58.encode(ix.data.copyOfRange(20, 52)), stake)
            3 -> {
                // CreateAccountWithSeed: base, seed (u64 length + bytes), lamports, space, owner.
                val off = 44 + seedLength(d, 36)
                createAccount(msg, ix, acc, "创建账户（带种子）", d.u64(off), d.u64(off + 8), Base58.encode(ix.data.copyOfRange(off + 16, off + 48)), stake)
            }
            1 -> InstructionView("变更账户所属程序 (Assign)", listOf(
                Field("账户", acc(0), true), Field("新所属程序", Base58.encode(ix.data.copyOfRange(4, 36)), true),
            ), Risk.DANGER, "账户控制权将交给该程序，若是你的钱包账户，资金可能被转走！")
            2 -> {
                val amount = "${lamportsToSol(d.u64(4))} SOL"
                val fields = listOf(Field("从", acc(0)), Field("到", acc(1), true), Field("金额", amount, true))
                val to = raw(msg, ix.accounts.getOrNull(1))
                when {
                    to == null -> InstructionView("转账 SOL", fields, Risk.DANGER, "收款地址在地址查找表中，离线无法知道钱转给了谁",
                        headline = Headline(amount, acc(1), RecipientStatus.UNKNOWN, alert = "⛔ 收款地址无法离线确认"))
                    // web3.js splitWithSeed funds the destination with the rent reserve only; more than that ends up
                    // under the source's withdrawer, which is not visible offline.
                    to in stake.splitDestinations && stake.fund(to, d.u64(4)) > SPLIT_FUNDING_LIMIT -> InstructionView("转账 SOL", fields, Risk.DANGER,
                        SPLIT_FUNDING_NOTE, headline = Headline(amount, "拆分出的质押账户 ${acc(1)}", RecipientStatus.UNKNOWN, SPLIT_FUNDING_ALERT))
                    else -> InstructionView("转账 SOL", fields, headline = Headline(amount, acc(1), directOrSelf(to)))
                }
            }
            4 -> InstructionView("推进 Nonce (Durable Nonce)", listOf(Field("Nonce 账户", acc(0)), Field("授权者", acc(2))),
                note = if (index == 0) null else "AdvanceNonce 不在第一条指令，交易可能无效")
            5 -> {
                val amount = "${lamportsToSol(d.u64(4))} SOL"
                InstructionView("从 Nonce 账户提取", listOf(
                    Field("Nonce 账户", acc(0)), Field("到", acc(1), true), Field("金额", amount, true),
                ), Risk.WARN, headline = Headline(amount, acc(1), raw(msg, ix.accounts.getOrNull(1))?.let(::directOrSelf) ?: RecipientStatus.UNKNOWN))
            }
            6 -> {
                val authority = Base58.encode(ix.data.copyOfRange(4, 36))
                if (authority in ownAccounts) InstructionView("初始化 Nonce 账户", listOf(Field("Nonce 账户", acc(0)), Field("授权者", label(authority))))
                else InstructionView("初始化 Nonce 账户", listOf(Field("Nonce 账户", acc(0)), Field("授权者", authority, true)), Risk.WARN,
                    "授权者不是本机的账户：对方可以随时提取这个 Nonce 账户里的全部 SOL")
            }
            7 -> {
                val authority = Base58.encode(ix.data.copyOfRange(4, 36))
                if (authority in ownAccounts) InstructionView("变更 Nonce 授权者", listOf(Field("Nonce 账户", acc(0)), Field("新授权者", label(authority), true)),
                    note = "新授权者是本机钱包的账户")
                else InstructionView("变更 Nonce 授权者", listOf(Field("Nonce 账户", acc(0)), Field("新授权者", authority, true)), Risk.DANGER,
                    "新授权者不是本机的账户：对方可以随时提取这个 Nonce 账户里的全部 SOL")
            }
            8 -> if (isOwn(msg, ix.accounts.getOrNull(0))) {
                InstructionView("分配空间 (Allocate)", listOf(Field("账户", acc(0), true), Field("空间", "${d.u64(4)} 字节")), Risk.DANGER,
                    "会在你的钱包账户上分配数据空间。之后这个账户既不能再转出 SOL，也不能支付手续费，其中的资金将被永久冻结！", freezes = true)
            } else InstructionView("分配空间 (Allocate)", listOf(Field("账户", acc(0)), Field("空间", "${d.u64(4)} 字节")), Risk.WARN,
                "为一个不属于本机的账户分配数据空间")
            9 -> {
                // AllocateWithSeed: base, seed, space, owner. web3.js uses it to prepare a stake split destination.
                val off = 44 + seedLength(d, 36)
                val owner = Base58.encode(ix.data.copyOfRange(off + 8, off + 40))
                val fields = listOf(Field("账户", acc(0)), Field("空间", "${d.u64(off)} 字节"), Field("所属程序", programName(owner)))
                if (owner == Programs.STAKE && raw(msg, ix.accounts.getOrNull(0)) in stake.splitDestinations) {
                    InstructionView("分配空间（带种子）", fields, note = "为拆分质押准备的新账户")
                } else InstructionView("分配空间（带种子）", fields, Risk.WARN, "为派生账户分配空间，并把它交给上面的所属程序")
            }
            else -> InstructionView("系统指令 #${d.u32(0)}", ix.accounts.indices.map { Field("账户 #$it", acc(it)) } + Field("数据", ix.data.toHexShort()),
                Risk.DANGER, "未专门解析的系统指令（例如 TransferWithSeed），可能转走 SOL 或改变账户归属")
        }
    }

    /** CreateAccount and CreateAccountWithSeed: SOL moves into a new account whose controller decides who owns it. */
    private fun createAccount(
        msg: Message, ix: Message.Instruction, acc: (Int) -> String, title: String,
        lamports: BigInteger, space: BigInteger, owner: String, stake: StakeSetup,
    ): InstructionView {
        val amount = "${lamportsToSol(lamports)} SOL"
        val fields = listOf(
            Field("付款方", acc(0)), Field("新账户", acc(1), true),
            Field("存入", amount, true),
            Field("空间", "$space 字节"),
            Field("所属程序", programName(owner)),
        )
        val created = raw(msg, ix.accounts.getOrNull(1))
        if (owner == Programs.STAKE && created != null) {
            val init = stake.initialized[created]
            when {
                init != null && init.withdrawer in ownAccounts -> return InstructionView("$title · 质押账户",
                    fields + Field("提取权限", label(init.withdrawer!!), true),
                    note = "已离线验证：这是你自己的新质押账户，提取权限属于本机钱包",
                    headline = Headline(amount, "你的新质押账户 ${acc(1)}", RecipientStatus.SELF))
                init != null -> return InstructionView("$title · 质押账户",
                    fields + Field("提取权限", init.withdrawer ?: "(在查找表中)", true), Risk.DANGER,
                    "这个新质押账户的提取权限不属于本机钱包，对方可以提走存入的全部 SOL！",
                    headline = Headline(amount, "质押账户 ${acc(1)}", RecipientStatus.UNKNOWN, "⛔ 质押账户的提取权限属于他人"))
                // Split needs only the staker's signature; the new account copies the source's withdrawer, which is
                // not visible offline, so this is "known address", not "proven ours".
                // A split needs only the rent reserve in its destination. A larger deposit is the attack where the
                // "source" is a stranger's stake account naming us as staker: the deposit goes to their withdrawer.
                created in stake.splitDestinations && stake.fund(created, lamports) > SPLIT_FUNDING_LIMIT -> return InstructionView("$title · 质押账户", fields,
                    Risk.DANGER, SPLIT_FUNDING_NOTE,
                    headline = Headline(amount, "拆分出的质押账户 ${acc(1)}", RecipientStatus.UNKNOWN, SPLIT_FUNDING_ALERT))
                created in stake.splitDestinations -> return InstructionView("$title · 质押账户", fields,
                    note = "拆分质押用的新账户，权限（含提取权限）继承自原质押账户。离线无法看到原账户的提取权限，请确认原质押账户是你自己创建的",
                    headline = Headline(amount, "拆分出的质押账户 ${acc(1)}", RecipientStatus.DIRECT))
            }
        }
        return InstructionView(title, fields, Risk.WARN, "存入的 SOL 会进入新账户。若新账户由他人控制（例如所属程序是系统程序），这等同于转账给对方。",
            headline = Headline(amount, "新账户 ${acc(1)}", RecipientStatus.UNKNOWN))
    }

    private fun stake(msg: Message, ix: Message.Instruction, acc: (Int) -> String): InstructionView {
        val d = Bytes(ix.data)
        val stakeField = Field("质押账户", acc(0))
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
                    Field("提取权限 (withdrawer)", withdrawer?.let(::label) ?: "(在查找表中)", true),
                    Field("委托权限 (staker)", staker?.let(::label) ?: "(在查找表中)")) +
                    (if (locked) listOf(Field("锁定至", lockupText(lockupTs, lockupEpoch), true), Field("托管人", label(custodian!!))) else emptyList())
                when {
                    withdrawer == null || withdrawer !in ownAccounts -> InstructionView("初始化质押账户", fields, Risk.DANGER,
                        "提取权限不属于本机钱包：对方可以提走这个质押账户里的全部 SOL")
                    // Only the custodian can lift a lockup early; a stranger's lockup can freeze the SOL for decades.
                    locked && custodian !in ownAccounts -> InstructionView("初始化质押账户", fields, Risk.DANGER,
                        "设置了锁定期，且托管人不是本机账户：到期前你无法提取这些 SOL，只有对方能解除锁定", freezes = true)
                    staker == null || staker !in ownAccounts -> InstructionView("初始化质押账户", fields, Risk.WARN,
                        "委托权限不属于本机钱包：对方可以更改委托或解除质押（但不能提取）")
                    locked -> InstructionView("初始化质押账户", fields, Risk.WARN, "设置了锁定期：到期前无法提取（托管人是本机账户，可以解除）")
                    else -> InstructionView("初始化质押账户", fields, note = "已离线验证：提取和委托权限都属于本机钱包")
                }
            }
            1, 10 -> {
                val checked = d.u32(0) == 10L
                val newAuthority = if (checked) raw(msg, ix.accounts.getOrNull(3)) else Base58.encode(ix.data.copyOfRange(4, 36))
                val withdrawer = d.u32(if (checked) 4 else 36) == 1L
                val kind = if (withdrawer) "提取权限 (withdrawer)" else "委托权限 (staker)"
                val fields = listOf(stakeField, Field("变更", kind), Field("新权限人", newAuthority?.let(::label) ?: "(在查找表中)", true))
                when {
                    newAuthority != null && newAuthority in ownAccounts -> InstructionView("变更质押权限", fields, note = "新权限人是本机钱包的账户")
                    withdrawer -> InstructionView("变更质押权限", fields, Risk.DANGER, "提取权限将交给不属于本机的地址：对方可以提走这个质押账户里的全部 SOL！")
                    else -> InstructionView("变更质押权限", fields, Risk.WARN, "委托权限将交给不属于本机的地址：对方可以更改委托或解除质押（但不能提取）")
                }
            }
            2 -> InstructionView("委托质押 (Delegate)", listOf(stakeField, Field("验证者投票账户", acc(1), true), Field("委托权限", acc(5))),
                note = "SOL 仍留在你的质押账户里，只是委托给这个验证者赚取收益。从下一个 epoch（约 2–3 天）开始生效。请核对验证者投票账户与 Solflare 中选择的一致。")
            3 -> InstructionView("拆分质押 (Split)", listOf(stakeField, Field("拆出到", acc(1), true), Field("金额", "${lamportsToSol(d.u64(4))} SOL", true), Field("权限", acc(2))),
                note = "拆出的部分进入新质押账户，权限与原账户相同")
            4 -> {
                val amount = "${lamportsToSol(d.u64(4))} SOL"
                val to = raw(msg, ix.accounts.getOrNull(1))
                val fields = listOf(stakeField, Field("提取到", acc(1), true), Field("金额", amount, true), Field("提取权限", acc(4)))
                when {
                    to == null -> InstructionView("从质押账户提取 (Withdraw)", fields, Risk.DANGER, "收款地址在地址查找表中，离线无法知道 SOL 转给了谁",
                        headline = Headline(amount, acc(1), RecipientStatus.UNKNOWN, "⛔ 收款地址无法离线确认"))
                    to in ownAccounts -> InstructionView("从质押账户提取 (Withdraw)", fields, note = "提取到本机钱包的账户",
                        headline = Headline(amount, acc(1), RecipientStatus.SELF))
                    else -> InstructionView("从质押账户提取 (Withdraw)", fields, Risk.WARN, "提取到一个不属于本机的地址，等同于转账给对方",
                        headline = Headline(amount, acc(1), RecipientStatus.DIRECT))
                }
            }
            5 -> InstructionView("解除质押 (Deactivate)", listOf(stakeField, Field("委托权限", acc(2))),
                note = "在当前 epoch 结束后生效（约 2–3 天），之后才能提取")
            7 -> InstructionView("合并质押 (Merge)", listOf(Field("合并到", acc(0)), Field("被合并（将关闭）", acc(1)), Field("权限", acc(4))),
                note = "两个质押账户的权限必须相同，否则交易会失败")
            13 -> InstructionView("查询最小委托额", emptyList())
            14 -> InstructionView("解除失效验证者的委托", listOf(stakeField, Field("失效验证者", acc(1))))
            16, 17 -> InstructionView(if (d.u32(0) == 16L) "转移质押 (MoveStake)" else "转移质押账户余额 (MoveLamports)",
                listOf(Field("从", acc(0)), Field("到", acc(1), true), Field("金额", "${lamportsToSol(d.u64(4))} SOL", true), Field("委托权限", acc(2))),
                note = "两个质押账户的权限必须相同，否则交易会失败")
            6, 12 -> setLockup(msg, ix, stakeField, checked = d.u32(0) == 12L)
            else -> InstructionView("质押指令 #${d.u32(0)}", ix.accounts.indices.map { Field("账户 #$it", acc(it)) } + Field("数据", ix.data.toHexShort()),
                Risk.DANGER, "未专门解析的质押指令（例如带种子的权限变更），可能改变质押账户的控制权")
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
            Field("锁定到期时间", when { ts == null -> "不变"; ts == 0L -> "0（取消按时间锁定）"; else -> lockupText(ts, BigInteger.ZERO) }, ts != null),
            Field("锁定到期 epoch", when { epoch == null -> "不变"; epoch.signum() == 0 -> "0（取消按 epoch 锁定）"; else -> "epoch $epoch" }, epoch != null),
            Field("托管人", if (!custodianChanged) "不变" else custodian?.let(::label) ?: "(在查找表中)", custodianChanged),
        )
        val title = "修改质押锁定期"
        return when {
            custodianChanged && !ownCustodian -> InstructionView(title, fields, Risk.DANGER,
                "托管人将变为不属于本机的地址：锁定期内只有对方能解除锁定，你的 SOL 可能被长期冻结！", freezes = true)
            extends && !ownCustodian -> InstructionView(title, fields, Risk.DANGER,
                "会把这个质押账户锁定到上面的时间，而托管人离线无法确认是你（未设置托管人时无人能解除）：到期前你可能无法提取这些 SOL！", freezes = true)
            else -> InstructionView(title, fields, Risk.WARN, "会改变什么时候可以提取这个质押账户")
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
        if (unixTimestamp != 0L) runCatching { java.time.Instant.ofEpochSecond(unixTimestamp).toString().substringBefore('T') + "（UTC）" }
            .getOrElse { "时间戳 $unixTimestamp（超出可显示范围）" } else null,
        if (epoch.signum() != 0) "epoch $epoch" else null,
    ).joinToString(" 且 ")

    /** "✓" only where the owner at transfer time is proven; an address match says what it is. */
    private fun walletField(owner: String, addressMatchOnly: Boolean) =
        Field(if (addressMatchOnly) "收款钱包（地址匹配）" else "收款钱包 ✓", label(owner), true)

    private fun programName(program: String): String = when (program) {
        Programs.SYSTEM -> "系统程序 $program"
        Programs.STAKE -> "质押程序 $program"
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
        val ownerChangeNote = "同一笔交易里有变更代币账户权限（SetAuthority）的指令：收款账户在转账时的所有者无法离线确认"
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
                val base = listOf(Field("从代币账户", acc(0)), Field("到代币账户", acc(1)), Field("数量（原始单位）", d.u64(1).toString(), true), Field("签名者", acc(2)))
                val rawAmount = "${d.u64(1)} 最小单位"
                when {
                    dst == null -> InstructionView("转账代币 ($prog)", base, Risk.DANGER, "收款账户在地址查找表中，离线无法知道代币转给了谁",
                        headline = Headline(rawAmount, acc(1), RecipientStatus.UNKNOWN))
                    ownerChanging(dst) -> InstructionView("转账代币 ($prog)", base, Risk.DANGER, ownerChangeNote,
                        headline = Headline(rawAmount, "代币账户 ${acc(1)}", RecipientStatus.UNKNOWN))
                    c != null -> InstructionView("转账代币 ($prog)", listOf(walletField(c.owner, mayChange), Field("代币", tokenLabel(c.mint))) + base,
                        Risk.WARN, "旧式 Transfer 指令不含小数位，数量为最小单位" + if (mayChange) "。$ADDRESS_MATCH_ONLY" else "",
                        headline = Headline("$rawAmount ${KnownTokens.symbol(c.mint) ?: ""}".trim(), label(c.owner), provenOrSelf(c.owner), ownerMayChange = mayChange))
                    else -> InstructionView("转账代币 ($prog)", base, Risk.WARN,
                        "旧式 Transfer 指令不包含代币种类，无法离线确认收款钱包",
                        headline = Headline(rawAmount, "代币账户 ${acc(1)}", RecipientStatus.UNKNOWN))
                }
            }
            12 -> {
                val mint = raw(msg, ix.accounts.getOrNull(1))
                val dst = raw(msg, ix.accounts.getOrNull(2))
                val decimals = d.u8(9)
                val amount = Field("金额", "${scale(d.u64(1), decimals)} ${mint?.let { KnownTokens.symbol(it) } ?: ""}".trim(), true)
                val tail = listOf(Field("从代币账户", acc(0)), Field("到代币账户", acc(2)), Field("签名者", acc(3)))
                val title = "转账代币 ($prog)"
                if (mint == null || dst == null) {
                    return InstructionView(title, listOf(Field("代币", acc(1), true), amount) + tail, Risk.DANGER,
                        "代币或收款账户在地址查找表中，离线无法确认转给了谁",
                        headline = Headline(amount.value, acc(2), RecipientStatus.UNKNOWN))
                }
                val unverified = Headline(amount.value, "代币账户 ${acc(2)}", RecipientStatus.UNKNOWN)
                val head = listOf(Field("代币", tokenLabel(mint), true), amount)
                val viaCreate = created.firstOrNull { it.valid && it.ata == dst && it.mint == mint && it.tokenProgram == program && before(it) }
                val ownOwner = ownAccounts.keys.firstOrNull { Pda.associatedTokenAccount(it, mint, program) == dst }
                val decoy = created.firstOrNull { it.mint == mint && it.ata != dst && it.owner !in ownAccounts }
                val remembered = known[dst]?.takeIf { it.mint == mint && it.tokenProgram == program && it.ata() == dst }
                if (viaCreate != null && !ownerChanging(dst)) provenInTx += viaCreate.ata
                when {
                    ownerChanging(dst) -> InstructionView(title, head + tail, Risk.DANGER, ownerChangeNote,
                        headline = Headline(amount.value, "代币账户 ${acc(2)}", RecipientStatus.UNKNOWN))
                    viaCreate != null -> InstructionView(title, head + walletField(viaCreate.owner, false) + tail,
                        note = "已离线核对：本交易先创建/校验了这个钱包的标准关联代币账户（ATA），之后才转账，中间没有能改动它的程序",
                        headline = Headline(amount.value, label(viaCreate.owner), provenOrSelf(viaCreate.owner)))
                    ownOwner != null -> InstructionView(title, head + walletField(ownOwner, classic) + tail,
                        note = "地址匹配：收款账户是本钱包自己的关联代币账户（ATA）地址" + if (classic) "。$ADDRESS_MATCH_ONLY" else "",
                        headline = Headline(amount.value, label(ownOwner), RecipientStatus.SELF, ownerMayChange = classic))
                    decoy != null -> InstructionView(title, head + tail, Risk.DANGER,
                        "交易为 ${decoy.owner} 创建了代币账户，但代币实际转入另一个账户！这是典型的替换收款人攻击。",
                        RecipientCheck(mint, program, dst), Headline(amount.value, "代币账户 ${acc(2)}", RecipientStatus.UNKNOWN, "⛔ 疑似替换收款人攻击：收款账户与交易中创建的账户不一致"))
                    remembered != null -> InstructionView(title, head + walletField(remembered.owner, classic) + tail,
                        note = "地址匹配：与之前核对过的收款人 ATA 地址一致（地址簿）" + if (classic) "。$ADDRESS_MATCH_ONLY" else "",
                        headline = Headline(amount.value, label(remembered.owner), provenOrSelf(remembered.owner), ownerMayChange = classic))
                    else -> InstructionView(title, head + tail, Risk.WARN,
                        "“到”是对方的代币账户，不是钱包地址。交易里没有能证明它属于谁的信息，请输入对方钱包地址核对（核对一次后会记住）。",
                        RecipientCheck(mint, program, dst), unverified)
                }
            }
            4, 13 -> InstructionView("授权他人动用代币 (Approve)", listOf(
                Field("代币账户", acc(0)), Field("被授权者", acc(if (d.u8(0) == 13) 2 else 1), true), Field("数量（原始单位）", d.u64(1).toString(), true),
            ), Risk.DANGER, "被授权者可以在额度内转走你的代币")
            5 -> InstructionView("撤销授权 (Revoke)", listOf(Field("代币账户", acc(0))))
            6 -> {
                val kind = when (d.u8(1)) { 0 -> "铸币权限"; 1 -> "冻结权限"; 2 -> "账户所有者"; 3 -> "关闭账户权限"; else -> "权限类型 #${d.u8(1)}" }
                val newAuthority = when (d.u8(2)) {
                    0 -> "无（撤销该权限）"
                    1 -> label(Base58.encode(ix.data.copyOfRange(3, 35)))
                    else -> throw IllegalArgumentException("SetAuthority 参数格式异常")
                }
                InstructionView("变更代币账户权限 (SetAuthority)",
                    listOf(Field("账户", acc(0), true), Field("变更的权限", kind, true), Field("新权限人", newAuthority, true)),
                    Risk.DANGER, "可能把代币账户（或代币）的控制权交给他人")
            }
            9 -> if (isOwn(msg, ix.accounts.getOrNull(1))) {
                InstructionView("关闭代币账户", listOf(Field("代币账户", acc(0)), Field("余额退回到", acc(1), true)),
                    note = "账户的租金（如果是 wSOL 账户，还包括其中的全部 SOL）退回到你自己的账户")
            } else InstructionView("关闭代币账户", listOf(Field("代币账户", acc(0)), Field("余额转给", acc(1), true)), Risk.DANGER,
                "租金会转给上面这个不属于本机的地址；如果这是 wSOL 账户，其中的全部 SOL 也会一起转给对方！",
                headline = Headline("账户中的全部 SOL 余额", acc(1), RecipientStatus.UNKNOWN, alert = "⛔ 关闭账户，余额转给他人"))
            8, 15 -> {
                // Burn carries only the raw amount; BurnChecked adds the decimals.
                val mint = raw(msg, ix.accounts.getOrNull(1))
                val amount = if (d.u8(0) == 15) "${scale(d.u64(1), d.u8(9))} ${mint?.let { KnownTokens.symbol(it) } ?: ""}".trim()
                    else "${d.u64(1)} 最小单位"
                InstructionView("销毁代币 (Burn)", listOf(Field("代币账户", acc(0)), Field("代币", tokenLabel(acc(1))), Field("数量", amount, true)),
                    Risk.DANGER, "代币会被永久销毁，无法找回",
                    headline = Headline(amount, "销毁（永久消失）", RecipientStatus.UNKNOWN, alert = "⛔ 代币将被永久销毁"))
            }
            17 -> InstructionView("同步 wSOL 余额 (SyncNative)", listOf(Field("账户", acc(0))))
            1, 16, 18 -> {
                // InitializeAccount passes the owner as an account; InitializeAccount2/3 carry it in the data.
                val owner = if (d.u8(0) == 1) acc(2) else label(Base58.encode(ix.data.copyOfRange(1, 33)))
                InstructionView("初始化代币账户", listOf(Field("账户", acc(0)), Field("代币", tokenLabel(acc(1))), Field("所有者", owner)))
            }
            else -> InstructionView("$prog 指令 #${d.u8(0)}", ix.accounts.indices.map { Field("账户 #$it", acc(it)) } + Field("数据", ix.data.toHexShort()),
                Risk.DANGER, "未专门解析的代币指令（例如带手续费转账、铸币等），可能转走代币")
        }
    }

    private fun unknown(program: String, ix: Message.Instruction, acc: (Int) -> String) = InstructionView(
        "未知程序调用",
        listOf(Field("程序", program, true)) +
            ix.accounts.indices.map { Field("账户 #$it", acc(it)) } +
            Field("数据", ix.data.toHexShort()),
        Risk.DANGER,
        "无法解析此程序的指令，它可能执行任何操作（包括转走资产）。只有在你完全清楚这笔交易来源时才签名。",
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

    private fun label(addr: String): String = ownAccounts[addr]?.let { "$addr（$it）" } ?: addr

    private fun account(msg: Message, index: Int): String {
        if (index < msg.accountKeys.size) {
            val addr = Base58.encode(msg.accountKeys[index])
            return ownAccounts[addr]?.let { "$addr（$it）" } ?: addr
        }
        var i = index - msg.accountKeys.size
        for (pass in 0..1) for (l in msg.lookups) {
            val list = if (pass == 0) l.writable else l.readonly
            if (i < list.size) return "查找表 #${list[i]} @ ${Base58.encode(l.table).take(8)}…"
            i -= list.size
        }
        return "(无效索引)"
    }

    private fun tokenLabel(mintField: String): String {
        val mint = mintField.substringBefore('（')
        return KnownTokens.symbol(mint)?.let { "$it  $mint" } ?: "$mint（未知代币，请核对地址）"
    }

    companion object {
        /** Marker in the reassigned set: a SetAuthority whose account is in a lookup table (could be any). */
        private const val ANY = "*"
        /** Number of leading and trailing base58 characters compared for look-alike addresses. */
        private const val EDGE = 3

        /** Above a stake account's rent reserve (0.00228288 SOL for 200 bytes), with headroom for rent changes. */
        private val SPLIT_FUNDING_LIMIT: BigInteger = BigInteger.valueOf(3_000_000)
        private const val SPLIT_FUNDING_NOTE = "存入拆分目标账户的 SOL 远超拆分所需的租金。拆分后这个账户的提取权限继承自原质押账户，" +
            "离线无法确认原账户属于你：如果原账户的提取权限是他人，存入的 SOL 会被对方提走！"
        private const val SPLIT_FUNDING_ALERT = "⛔ 存入金额远超拆分所需租金，提取权限无法离线确认"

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
    return if (hex.length > 160) hex.take(160) + "…（共 $size 字节）" else hex.ifEmpty { "(空)" }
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

private const val ADDRESS_MATCH_ONLY = "经典 SPL Token 账户的所有者可以被转让，离线无法确认它现在的所有者"

/** Rent of a token account: 165 bytes (SPL Token) ≈ 0.00204 SOL, slightly more for Token-2022 with extensions. */
const val RENT_NOTE = "若该代币账户尚不存在，付款方要支付约 0.002 SOL 租金（关闭账户时可取回）"
