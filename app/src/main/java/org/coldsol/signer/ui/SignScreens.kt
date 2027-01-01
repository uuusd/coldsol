package org.coldsol.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sparrowwallet.hummingbird.UR
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.InstructionView
import org.coldsol.signer.solana.KnownAta
import org.coldsol.signer.solana.Pda
import org.coldsol.signer.solana.RecipientCheck
import org.coldsol.signer.solana.Headline
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.RecipientStatus
import org.coldsol.signer.solana.RENT_NOTE
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.solana.TxSummary
import org.coldsol.signer.vault.Review

private val SmallSize = 12.sp
private val AddressSize = 13.sp

/**
 * Compact review: what leaves the wallet, to whom, and every warning fit on one screen; the full instruction list
 * is one tap away (opened automatically when something is red). Sign and reject stay fixed at the bottom;
 * signing needs every recipient and key value to have been on the screen (see [MustSee]).
 */
@Composable
fun ReviewScreen(review: Review, walletName: String, preUnlocked: Boolean, onReject: () -> Unit, onSign: (manual: Map<String, KnownAta>) -> Unit) {
    var acknowledged by remember { mutableStateOf(false) }
    val mustSee = remember { MustSee() }
    // Destination token accounts the user has matched to a typed wallet address.
    val manual = remember { mutableStateMapOf<String, KnownAta>() }
    val summary = (review as? Review.Transaction)?.summary
    val binaryMessage = (review as? Review.OffchainMessage)?.binary == true
    val risk = summary?.worstRisk ?: if (binaryMessage) Risk.DANGER else Risk.WARN
    val needsAck = summary?.needsAcknowledgement(manual.keys) ?: binaryMessage
    var details by remember { mutableStateOf(risk == Risk.DANGER) }

    Page(
        if (summary != null) "审阅交易" else "审阅消息签名",
        onReject,
        bottomBar = { SignBar(mustSee, risk, needsAck, acknowledged, { acknowledged = it }, preUnlocked, onReject) { onSign(manual.toMap()) } },
    ) {
        if (summary != null) {
            if (!summary.usesDurableNonce) ExpiryTimer()
            // Warnings first: below several payments they would start off screen.
            RiskLines(summary)
            SummaryCard(summary, manual, mustSee)
            Small("$walletName · ${review.account.label} · 最高手续费 ${Describer.lamportsToSol(summary.estimatedMaxFeeLamports)} SOL · ${summary.instructions.size} 条指令")
        } else {
            review as Review.OffchainMessage
            Banner(Risk.WARN, "这是消息签名（不是交易）。只签署你能读懂且信任其来源的消息。")
            if (review.binary) Banner(Risk.DANGER, "消息不是可读文本，无法判断它的含义。除非你确切知道这串数据是什么，否则不要签名。")
            review.header?.let { header ->
                InfoCard {
                    Label("标准链下消息头")
                    header.forEach { (k, v) -> Label(k); Mono(v, groupAddresses = false, fontSize = SmallSize) }
                }
            }
            InfoCard {
                Label((if (review.text != null) "消息内容" else "消息内容（非文本，十六进制）") + " · 签名覆盖全部 ${review.size} 字节")
                Mono(review.text ?: review.hex, groupAddresses = false, fontSize = AddressSize)
            }
            Small("$walletName · ${review.account.label}")
        }
        review.origin?.let { Small("请求来源（由联网端声明，不可信）: ${Describer.visible(it)}") }

        TextButton(onClick = { details = !details }, modifier = Modifier.padding(0.dp)) {
            Text(if (details) "收起明细 ▲" else "查看全部明细 ▼", fontSize = 13.sp)
        }
        if (details) Details(review, summary)
    }
}

@Composable
private fun Small(text: String) {
    Text(text, fontSize = SmallSize, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
}

/** Fixed bottom bar: the acknowledgement (when needed) and side-by-side reject / sign buttons. */
@Composable
private fun ColumnScope.SignBar(
    mustSee: MustSee, risk: Risk, needsAck: Boolean, acknowledged: Boolean, onAck: (Boolean) -> Unit,
    preUnlocked: Boolean, onReject: () -> Unit, onSign: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    HorizontalDivider()
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (needsAck) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onAck(!acknowledged) }) {
                Checkbox(checked = acknowledged, onCheckedChange = onAck)
                Text(
                    if (risk == Risk.DANGER) "我已核对，理解上面的风险提示" else "无法离线核对收款人，我已通过其他方式确认",
                    color = if (risk == Risk.DANGER) DangerColor else WarnColor, fontSize = 13.sp,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onReject, modifier = Modifier.weight(1f)) { Text("拒绝") }
            if (mustSee.left > 0) Button(onClick = { scope.launch { mustSee.showNext() } }, modifier = Modifier.weight(2f)) { Text("还有 ${mustSee.left} 项没看到，点此查看") }
            else Button(
                onClick = onSign,
                enabled = !needsAck || acknowledged,
                colors = if (risk == Risk.DANGER) ButtonDefaults.buttonColors(containerColor = DangerColor) else ButtonDefaults.buttonColors(),
                modifier = Modifier.weight(2f),
            ) { Text(if (preUnlocked) "签名（已预先解锁）" else "验证身份并签名") }
        }
    }
}

/** Elapsed time since the request was scanned: Solflare's recent blockhash expires after roughly 60–90 s. */
@Composable
private fun ExpiryTimer() {
    var seconds by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); seconds++ } }
    val color = when { seconds >= 75 -> DangerColor; seconds >= 45 -> WarnColor; else -> Green }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LinearProgressIndicator(progress = { (seconds / 90f).coerceAtMost(1f) }, color = color, modifier = Modifier.weight(1f))
        Text(if (seconds < 90) "${seconds}s / ~90s" else "可能已失效，请在 Solflare 重新发起", color = color, fontSize = SmallSize)
    }
}

/** The few facts that matter most, in large type: amount, recipient and how sure we are about the recipient. */
@Composable
private fun SummaryCard(s: TxSummary, manual: MutableMap<String, KnownAta>, mustSee: MustSee) {
    val payments = s.instructions.filter { it.headline != null }
    val color = when (s.worstRisk) { Risk.DANGER -> DangerColor; Risk.WARN -> WarnColor; Risk.INFO -> Green }
    InfoCard(color = color.copy(alpha = 0.12f)) {
        val unexplained = s.unexplained
        val creations = s.accountCreations
        if (payments.isEmpty() && !s.freezesAssets && unexplained.isEmpty()) {
            // Creating a token account spends the payer's SOL on rent: never call that "nothing leaves".
            Text(if (creations.isEmpty()) "不转出资产" else "不转出代币，但可能支付建户租金", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Small(s.instructions.map { it.title }.filterNot { it in COMPUTE_TITLES }.distinct().joinToString("、"))
        }
        payments.forEachIndexed { i, v -> if (i > 0) HorizontalDivider(); Payment(v, manual, i, mustSee) }
        if (unexplained.isNotEmpty()) {
            if (payments.isNotEmpty()) HorizontalDivider()
            Text(if (payments.isEmpty() && !s.freezesAssets) "无法确定资产影响" else "另有无法确定影响的操作",
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = DangerColor)
            Small(unexplained.map { it.title }.distinct().joinToString("、"))
            // The fields that decide the effect (delegate, amount, new authority, program) belong on the first screen.
            unexplained.flatMap { v -> v.fields.filter { it.highlight } }.distinctBy { it.label to it.value }.forEachIndexed { i, f ->
                Label(f.label)
                Mono(f.value, fontSize = AddressSize, modifier = mustSee.mark("field $i"))
            }
        }
        if (s.freezesAssets) {
            if (payments.isNotEmpty()) HorizontalDivider()
            Text("冻结资产", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = DangerColor)
            Small(s.instructions.filter { it.freezes }.map { it.title }.distinct().joinToString("、"))
        }
        creations.forEachIndexed { i, c ->
            HorizontalDivider()
            Text("新建代币账户", fontWeight = FontWeight.SemiBold)
            Label("账户所有者")
            Mono(c.owner, fontSize = AddressSize, modifier = mustSee.mark("owner $i"))
            Label("付款方")
            Mono(c.payer, fontSize = AddressSize)
            Small(RENT_NOTE + if (c.idempotent) "；已存在则不收取。" else "；账户已存在时这笔交易会失败。")
        }
    }
}

private val COMPUTE_TITLES = setOf("计算单元上限", "优先费单价", "计算预算设置")

/** Classic SPL Token accounts can be handed to a new owner; an ATA address only says who it was created for. */
private const val OWNER_MAY_CHANGE = "经典 SPL Token 账户的所有者可以被转让，离线无法确认它现在的所有者。"

@Composable
private fun muted() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)

@Composable
private fun Payment(v: InstructionView, manual: MutableMap<String, KnownAta>, index: Int, mustSee: MustSee) {
    val h = v.headline!!
    val seen = mustSee.mark("to $index")
    val check = v.recipientCheck
    val matched = check?.let { manual[it.destination] }?.owner
    Text("转出 ${h.amount}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    when {
        h.alert != null -> {
            Mono(h.to, fontSize = AddressSize, modifier = seen)
            Text(h.alert, color = DangerColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        h.status == RecipientStatus.SELF && h.ownerMayChange -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("地址匹配：收款账户是本钱包的标准代币账户（ATA）地址。$OWNER_MAY_CHANGE", muted()) }
        h.status == RecipientStatus.SELF -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("✓ 本机自己的账户", Green) }
        h.status == RecipientStatus.PROVEN && h.ownerMayChange -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("地址匹配：收款账户是这个钱包的标准代币账户（ATA）地址。$OWNER_MAY_CHANGE 请逐字核对钱包地址", muted()); History(h) }
        h.status == RecipientStatus.PROVEN -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("✓ 已离线核对：收款账户属于这个钱包（本交易中先创建/校验了该账户，或为所有者不可变的 Token-2022 账户）。请逐字核对钱包地址", Green); History(h) }
        h.status == RecipientStatus.DIRECT -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("请逐字核对收款地址（不要只看首尾）", MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)); History(h) }
        matched != null -> { Mono(matched, highlight = true, fontSize = AddressSize, modifier = seen)
            Status("已手动核对：收款账户是这个钱包的标准代币账户（ATA）地址。" + if (check?.tokenProgram == Programs.TOKEN) OWNER_MAY_CHANGE else "", muted()) }
        else -> {
            Mono(h.to, fontSize = AddressSize, modifier = seen)
            Status(if (check != null) "⚠ 这是对方的代币账户，离线无法确定属于谁。输入对方钱包地址核对（之后会记住）：" else "⚠ 离线无法确定收款人", WarnColor)
        }
    }
    if (check != null && h.status == RecipientStatus.UNKNOWN) {
        RecipientCheckField(check) { wallet ->
            if (wallet != null) manual[check.destination] = KnownAta(wallet, check.mint, check.tokenProgram)
            else manual.remove(check.destination)
        }
        if (h.alert != null && matched != null) Status("你输入的钱包与收款账户匹配，但交易中还有可疑的账户创建，请仔细核对", WarnColor)
    }
}

/** Whether this device signed payments to the recipient wallet before. */
@Composable
private fun History(h: Headline) {
    if (h.timesBefore > 0) Status("✓ 本机以前签过 ${h.timesBefore} 笔给这个地址的转账", Green)
    else Status("本机从未签过给这个地址的转账", WarnColor)
}

@Composable
private fun Status(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(text, color = color, fontSize = 13.sp)
}

/**
 * Global warnings and every yellow / red instruction, one short line each. The details are collapsed by default,
 * so an instruction missing here would not be seen at all.
 */
@Composable
private fun RiskLines(s: TxSummary) {
    val lines = s.warnings + s.instructions
        // Payment cards already explain an unknown token recipient.
        .filter { it.risk != Risk.INFO && !(it.recipientCheck != null && it.headline?.alert == null) }
        .map { it.risk to (it.note?.let { note -> "${it.title}：$note" } ?: it.title) }
    if (lines.isEmpty()) return
    InfoCard {
        lines.forEach { (r, text) ->
            Text((if (r == Risk.DANGER) "⛔ " else "⚠ ") + text, color = if (r == Risk.DANGER) DangerColor else WarnColor, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Details(review: Review, s: TxSummary?) {
    InfoCard {
        Label("签名账户 · ${review.account.path}")
        Mono(review.account.address, fontSize = SmallSize)
    }
    if (s == null) return
    s.instructions.forEachIndexed { i, ix ->
        val riskColor = when (ix.risk) { Risk.DANGER -> DangerColor; Risk.WARN -> WarnColor; Risk.INFO -> Green }
        InfoCard(color = when (ix.risk) {
            Risk.DANGER -> DangerColor.copy(alpha = 0.12f)
            Risk.WARN -> WarnColor.copy(alpha = 0.10f)
            Risk.INFO -> MaterialTheme.colorScheme.surfaceVariant
        }) {
            Text("${i + 1}. ${ix.title}", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            ix.fields.forEach { f ->
                Label(f.label)
                // Highlighted values take the card's colour: a lockup date in a red card must not look reassuring.
                Mono(f.value, f.highlight, fontSize = SmallSize, highlightColor = riskColor)
            }
            ix.note?.let {
                Text(it, fontSize = SmallSize, color = when (ix.risk) { Risk.DANGER -> DangerColor; Risk.WARN -> WarnColor; Risk.INFO -> Green })
            }
        }
    }
    InfoCard {
        Label("手续费付款方")
        Mono(s.feePayer, fontSize = SmallSize)
        Label("交易版本 · 区块哈希")
        Mono("${s.version} · ${s.recentBlockhash}", fontSize = SmallSize)
    }
}

/** Offline check: does the destination token account belong to the wallet the user meant to pay? */
@Composable
private fun RecipientCheckField(check: RecipientCheck, onMatched: (wallet: String?) -> Unit) {
    var input by remember { mutableStateOf("") }
    val addr = input.trim()
    val result: Boolean? = remember(addr) {
        runCatching { Base58.decode(addr) }.getOrNull()?.takeIf { it.size == 32 }?.let {
            Pda.associatedTokenAccount(addr, check.mint, check.tokenProgram) == check.destination
        }
    }
    LaunchedEffect(addr, result) { onMatched(if (result == true) addr else null) }
    OutlinedTextField(
        value = input,
        onValueChange = { input = it.filterNot(Char::isWhitespace) },
        placeholder = { Text("对方钱包地址", fontSize = 13.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier.fillMaxWidth(),
    )
    when {
        addr.isEmpty() -> {}
        result == null -> Status("不是有效的 Solana 地址", WarnColor)
        result -> Status("✓ 匹配：收款账户是这个钱包的标准关联代币账户（ATA）地址", Green)
        else -> Text("✗ 不匹配！收款代币账户不属于这个钱包，不要签名", color = DangerColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
    }
}

@Composable
fun SignatureScreen(ur: UR, onDone: () -> Unit) {
    Page("签名完成") {
        Text("在 Solflare 中点击扫描，扫描下面的二维码，然后由 Solflare 广播交易。")
        AnimatedUrQr(ur)
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("完成") }
    }
}
