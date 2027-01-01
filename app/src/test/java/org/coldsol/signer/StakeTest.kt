package org.coldsol.signer

import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.hexToBytes
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.solana.TxSummary
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stake transactions built by @solana/web3.js's StakeProgram (tools/interop/stake_fixtures.js), so the
 * parser is checked against the reference encoder. The signer is account 1 of "abandon … about".
 */
class StakeTest {
    private val own = AccountDeriver.derive(Bip39.toSeed(ABANDON, ""), PathScheme.BIP44_CHANGE).associate { it.address to "this wallet ${it.label}" }
    private val fixtures = javaClass.classLoader!!.getResource("stake_fixtures.txt")!!.readText().lines()
        .filter { it.isNotBlank() }.associate { it.substringBefore(' ') to it.substringAfter(' ') }

    private fun describe(name: String): TxSummary {
        val s = Describer(own).describe(Message.parse(fixtures.getValue(name).hexToBytes()))
        // Every instruction of these standard transactions must be understood.
        s.instructions.forEach { assertTrue(it.title, !it.title.startsWith("Unknown") && !it.title.startsWith("Malformed") && !it.title.contains("#")) }
        return s
    }

    @Test fun stakingIntoOwnAccountIsVerified() {
        for ((name, amount) in listOf("create_delegate" to "5 SOL", "create_seed_delegate" to "2.5 SOL")) {
            val s = describe(name)
            assertEquals(name, Risk.INFO, s.worstRisk)
            val h = s.headlines.single()
            assertEquals(amount, h.amount)
            assertTrue(h.resolved)
            assertTrue(s.instructions.any { it.title.startsWith("Delegate stake") && it.fields.any { f -> f.value == "CertusDeBmqN8ZawdkxK5kFGMwBXdudvWHYwtNgNhvLu" } })
        }
    }

    @Test fun foreignWithdrawerIsDanger() {
        val s = describe("create_foreign_withdrawer")
        assertEquals(Risk.DANGER, s.worstRisk)
        assertNotNull(s.headlines.single().alert)
    }

    @Test fun lockupIsShown() {
        // The fixture's custodian is someone else: only they could lift the lockup, so the SOL is frozen until 2030.
        val s = describe("create_lockup")
        assertEquals(Risk.DANGER, s.worstRisk)
        assertTrue(s.instructions.flatMap { it.fields }.any { it.label == "Locked until" && it.value.startsWith("2030-01-01") })
    }

    @Test fun deactivateMergeAndSplitAreSafe() {
        for (name in listOf("deactivate", "merge", "split", "split_seed")) assertEquals(name, Risk.INFO, describe(name).worstRisk)
        assertTrue(describe("deactivate").headlines.isEmpty())
        assertTrue(describe("split").headlines.single().resolved)
    }

    @Test fun withdrawals() {
        val self = describe("withdraw_self")
        assertEquals(Risk.INFO, self.worstRisk)
        assertEquals("5.00228288 SOL", self.headlines.single().amount)
        val other = describe("withdraw_other")
        assertEquals(Risk.WARN, other.worstRisk)
        assertEquals("1 SOL", other.headlines.single().amount)
    }

    @Test fun handingOverAuthority() {
        assertEquals(Risk.DANGER, describe("authorize_withdrawer_other").worstRisk)
        assertEquals(Risk.WARN, describe("authorize_staker_other").worstRisk)
    }
}
