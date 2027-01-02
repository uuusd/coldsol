package org.coldsol.signer.ui

import android.os.SystemClock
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
import androidx.compose.ui.platform.LocalDensity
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
        if (summary != null) "Review transaction" else "Review message signing",
        onReject,
        bottomBar = { SignBar(mustSee, risk, needsAck, acknowledged, { acknowledged = it }, preUnlocked, onReject) { onSign(manual.toMap()) } },
    ) {
        if (summary != null) {
            if (!summary.usesDurableNonce) ExpiryTimer()
            // Warnings first: below several payments they would start off screen.
            RiskLines(summary)
            SummaryCard(summary, manual, mustSee)
            Small("$walletName · ${review.account.label} · maximum fee ${Describer.lamportsToSol(summary.estimatedMaxFeeLamports)} SOL · ${summary.instructions.size} instruction(s)")
        } else {
            review as Review.OffchainMessage
            Banner(Risk.WARN, "This signs a message (not a transaction). Sign only messages you can read and whose origin you trust.")
            if (review.binary) Banner(Risk.DANGER, "The message is not readable text, so its meaning cannot be judged. Do not sign unless you know exactly what this data is.")
            review.header?.let { header ->
                InfoCard {
                    Label("Standard off-chain message header")
                    header.forEach { (k, v) -> Label(k); Mono(v, groupAddresses = false, fontSize = SmallSize, modifier = mustSee.mark("header $k")) }
                }
            }
            InfoCard {
                Label((if (review.text != null) "Message" else "Message (not text, hexadecimal)") + " · the signature covers all ${review.size} bytes")
                Mono(review.text ?: review.hex, groupAddresses = false, fontSize = AddressSize, modifier = mustSee.mark("message"))
            }
            Small("$walletName · ${review.account.label}")
        }
        review.origin?.let { Small("Request origin (declared by the online device, not trustworthy): ${Describer.visible(it)}") }

        TextButton(onClick = { details = !details }, modifier = Modifier.padding(0.dp)) {
            Text(if (details) "Hide details ▲" else "Show all details ▼", fontSize = 13.sp)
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
    val step = with(LocalDensity.current) { 300.dp.toPx() }
    HorizontalDivider()
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (needsAck) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onAck(!acknowledged) }) {
                Checkbox(checked = acknowledged, onCheckedChange = onAck)
                Text(
                    if (risk == Risk.DANGER) "I have checked this and understand the warnings above" else "The recipient cannot be checked offline; I have confirmed it in another way",
                    color = if (risk == Risk.DANGER) DangerColor else WarnColor, fontSize = 13.sp,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onReject, modifier = Modifier.weight(1f)) { Text("Reject") }
            if (mustSee.left > 0) Button(onClick = { scope.launch { mustSee.showNext(step) } }, modifier = Modifier.weight(2f)) { Text("${mustSee.left} not seen yet, tap to view") }
            else Button(
                onClick = onSign,
                enabled = !needsAck || acknowledged,
                colors = if (risk == Risk.DANGER) ButtonDefaults.buttonColors(containerColor = DangerColor) else ButtonDefaults.buttonColors(),
                modifier = Modifier.weight(2f),
            ) { Text(if (preUnlocked) "Sign (already unlocked)" else "Authenticate and sign") }
        }
    }
}

/**
 * Elapsed time since the request was scanned. A recent blockhash is valid for 150 blocks: about 30 s since Solana's
 * block time went down to about 0.2 s. Scanning took some of that, and so will sending it, so the colours change early.
 */
@Composable
private fun ExpiryTimer() {
    var seconds by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        val start = SystemClock.elapsedRealtime()
        while (true) { delay(250); seconds = ((SystemClock.elapsedRealtime() - start) / 1000).toInt() }
    }
    val color = when { seconds >= EXPIRY_DANGER_S -> DangerColor; seconds >= EXPIRY_WARN_S -> WarnColor; else -> Green }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LinearProgressIndicator(progress = { (seconds / EXPIRY_S.toFloat()).coerceAtMost(1f) }, color = color, modifier = Modifier.weight(1f))
        Text(if (seconds < EXPIRY_S) "${seconds}s / ~${EXPIRY_S}s" else "It has probably expired; create it again in Solflare", color = color, fontSize = SmallSize)
    }
}

private const val EXPIRY_S = 30
private const val EXPIRY_WARN_S = 10
private const val EXPIRY_DANGER_S = 20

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
            Text(if (creations.isEmpty()) "No assets leave" else "No tokens leave, but account rent may be paid", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Small(s.instructions.map { it.title }.filterNot { it in COMPUTE_TITLES }.distinct().joinToString(", "))
        }
        payments.forEachIndexed { i, v -> if (i > 0) HorizontalDivider(); Payment(v, manual, i, mustSee) }
        if (unexplained.isNotEmpty()) {
            if (payments.isNotEmpty()) HorizontalDivider()
            Text(if (payments.isEmpty() && !s.freezesAssets) "Effect on assets cannot be determined" else "Also contains operations whose effect cannot be determined",
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = DangerColor)
            Small(unexplained.map { it.title }.distinct().joinToString(", "))
            // The fields that decide the effect (delegate, amount, new authority, program) belong on the first screen.
            unexplained.flatMap { v -> v.fields.filter { it.highlight } }.distinctBy { it.label to it.value }.forEachIndexed { i, f ->
                Label(f.label)
                Mono(f.value, fontSize = AddressSize, modifier = mustSee.mark("field $i"))
            }
        }
        if (s.freezesAssets) {
            if (payments.isNotEmpty()) HorizontalDivider()
            Text("Freezes assets", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = DangerColor)
            Small(s.instructions.filter { it.freezes }.map { it.title }.distinct().joinToString(", "))
        }
        creations.forEachIndexed { i, c ->
            HorizontalDivider()
            Text("New token account", fontWeight = FontWeight.SemiBold)
            Label("Account owner")
            Mono(c.owner, fontSize = AddressSize, modifier = mustSee.mark("owner $i"))
            Label("Payer")
            Mono(c.payer, fontSize = AddressSize)
            Small(RENT_NOTE + if (c.idempotent) "; nothing is charged if it exists." else "; the transaction fails if the account already exists.")
        }
    }
}

private val COMPUTE_TITLES = setOf("Compute unit limit", "Priority fee price", "Compute budget setting")

/** Classic SPL Token accounts can be handed to a new owner; an ATA address only says who it was created for. */
private const val OWNER_MAY_CHANGE = "The owner of a classic SPL Token account can be changed; its current owner cannot be confirmed offline."

@Composable
private fun muted() = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)

@Composable
private fun Payment(v: InstructionView, manual: MutableMap<String, KnownAta>, index: Int, mustSee: MustSee) {
    val h = v.headline!!
    val seen = mustSee.mark("to $index")
    val check = v.recipientCheck
    val matched = check?.let { manual[it.destination] }?.owner
    Text("Send ${h.amount}" + (if (h.unknownToken != null) " of an unknown token" else ""), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    h.unknownToken?.let {
        Label("Token address (not in the built-in list)")
        Mono(it, fontSize = AddressSize, modifier = mustSee.mark("token $index"))
        Label("Recipient")
    }
    when {
        h.alert != null -> {
            Mono(h.to, fontSize = AddressSize, modifier = seen)
            Text(h.alert, color = DangerColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        h.status == RecipientStatus.SELF && h.ownerMayChange -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("Address match: the recipient account is the standard token account (ATA) address of this wallet. $OWNER_MAY_CHANGE", muted()) }
        h.status == RecipientStatus.SELF -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("✓ An account on this device", Green) }
        h.status == RecipientStatus.PROVEN && h.ownerMayChange -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("Address match: the recipient account is the standard token account (ATA) address of this wallet. $OWNER_MAY_CHANGE Check the wallet address character by character", muted()); History(h) }
        h.status == RecipientStatus.PROVEN -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("✓ Checked offline: the recipient account belongs to this wallet (it is created/checked earlier in this transaction, or is a Token-2022 account whose owner cannot change). Check the wallet address character by character", Green); History(h) }
        h.status == RecipientStatus.DIRECT -> { Mono(h.to, highlight = true, fontSize = AddressSize, modifier = seen); Status("Check the recipient address character by character (not only its start and end)", MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)); History(h) }
        matched != null -> { Mono(matched, highlight = true, fontSize = AddressSize, modifier = seen)
            Status("Checked by hand: the recipient account is the standard token account (ATA) address of this wallet. " + if (check?.tokenProgram == Programs.TOKEN) OWNER_MAY_CHANGE else "", muted()) }
        else -> {
            Mono(h.to, fontSize = AddressSize, modifier = seen)
            Status(if (check != null) "⚠ This is the recipient's token account; whose it is cannot be determined offline. Enter the recipient's wallet address to check it (it is remembered afterwards):" else "⚠ The recipient cannot be determined offline", WarnColor)
        }
    }
    if (check != null && h.status == RecipientStatus.UNKNOWN) {
        RecipientCheckField(check) { wallet ->
            if (wallet != null) manual[check.destination] = KnownAta(wallet, check.mint, check.tokenProgram)
            else manual.remove(check.destination)
        }
        if (h.alert != null && matched != null) Status("The wallet you entered matches the recipient account, but the transaction also creates a suspicious account. Check carefully", WarnColor)
    }
}

/** Whether this device signed payments to the recipient wallet before. */
@Composable
private fun History(h: Headline) {
    if (h.timesBefore > 0) Status("✓ This device signed ${h.timesBefore} transfer(s) to this address before", Green)
    else Status("This device never signed a transfer to this address", WarnColor)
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
        .map { it.risk to (it.note?.let { note -> "${it.title}: $note" } ?: it.title) }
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
        Label("Signing account · ${review.account.path}")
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
        Label("Fee payer")
        Mono(s.feePayer, fontSize = SmallSize)
        Label("Transaction version · blockhash")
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
        placeholder = { Text("Recipient's wallet address", fontSize = 13.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier.fillMaxWidth(),
    )
    when {
        addr.isEmpty() -> {}
        result == null -> Status("Not a valid Solana address", WarnColor)
        result -> Status("✓ Match: the recipient account is the standard associated token account (ATA) address of this wallet", Green)
        else -> Text("✗ No match! The recipient token account does not belong to this wallet. Do not sign", color = DangerColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
    }
}

@Composable
fun SignatureScreen(ur: UR, onDone: () -> Unit) {
    Page("Signed") {
        Text("In Solflare tap Scan, scan the QR code below, and Solflare broadcasts the transaction.")
        AnimatedUrQr(ur)
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Done") }
    }
}
