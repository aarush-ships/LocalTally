package com.aarush.localtally.data

import com.aarush.localtally.parser.ParsedTransaction
import com.aarush.localtally.parser.PaymentMode
import com.aarush.localtally.parser.TransactionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeduplicationEngineTest {

    private val t0 = 1_733_300_000_000L
    private val minute = 60_000L

    private fun parsed(
        kind: TransactionKind = TransactionKind.DEBIT,
        amount: Long = 50_000L,
        merchant: String = "Swiggy",
        bank: String = "HDFC Bank",
        pkg: String = "com.google.android.apps.nbu.paisa.user",
        last4: String? = null,
        utr: String? = null,
        at: Long = t0
    ) = ParsedTransaction(
        amountMinor = amount, currency = "INR", kind = kind, paymentMode = PaymentMode.UPI,
        merchantDisplay = merchant, merchantRaw = merchant, category = "Uncategorized",
        bankOrIssuer = bank, accountLast4 = last4, utrRef = utr, confidence = 90,
        sourcePackage = pkg, sourceTitle = "", timestampMs = at, rawSnippet = "$merchant $amount"
    )

    private fun stored(p: ParsedTransaction, id: Long = 1L) = DeduplicationEngine.toEntity(p).copy(id = id)

    private val none = emptySet<String>()

    @Test
    fun sameUtrMerges() {
        val existing = stored(parsed(utr = "433912849102"))
        val res = DeduplicationEngine.decide(parsed(utr = "433912849102", pkg = "com.hdfc"), existing, emptyList(), none)
        assertTrue(res is DeduplicationEngine.Resolution.MergeIntoExisting)
    }

    @Test
    fun bankSmsAndUpiPushForSamePaymentMerge() {
        val sms = stored(parsed(merchant = "Unknown Merchant", pkg = "com.google.android.apps.messaging", last4 = "4821"))
        val push = parsed(merchant = "Swiggy", at = t0 + 2 * minute)
        val res = DeduplicationEngine.decide(push, null, listOf(sms), none)
        assertTrue(res is DeduplicationEngine.Resolution.MergeIntoExisting)
        assertEquals("Swiggy", (res as DeduplicationEngine.Resolution.MergeIntoExisting).updated.merchantDisplay)
    }

    @Test
    fun differentMerchantsAreNotMerged() {
        val coffee = stored(parsed(merchant = "Blue Tokai", pkg = "com.phonepe.app"))
        val res = DeduplicationEngine.decide(parsed(merchant = "Swiggy", at = t0 + 3 * minute), null, listOf(coffee), none)
        assertTrue(res is DeduplicationEngine.Resolution.InsertNew)
    }

    @Test
    fun differentUtrsOrAccountsAreNotMerged() {
        val a = stored(parsed(utr = "111", pkg = "com.hdfc"))
        assertTrue(DeduplicationEngine.decide(parsed(utr = "222"), null, listOf(a), none) is DeduplicationEngine.Resolution.InsertNew)
        val b = stored(parsed(last4 = "1111", pkg = "com.hdfc"))
        assertTrue(DeduplicationEngine.decide(parsed(last4 = "2222"), null, listOf(b), none) is DeduplicationEngine.Resolution.InsertNew)
    }

    @Test
    fun receivingThenSpendingSameAmountStaysTwoTransactions() {
        // Friend sends 500 to my SBI account; five minutes later I pay 500 at a shop from HDFC.
        val received = stored(parsed(kind = TransactionKind.CREDIT, merchant = "Rahul", bank = "SBI", pkg = "com.sbi", last4 = "1234"))
        val spent = parsed(kind = TransactionKind.DEBIT, merchant = "Shop", bank = "HDFC Bank", last4 = "5678", at = t0 + 5 * minute)
        val res = DeduplicationEngine.decide(spent, null, listOf(received), none)
        assertTrue(res is DeduplicationEngine.Resolution.InsertNew)
        assertEquals(false, (res as DeduplicationEngine.Resolution.InsertNew).entity.isExcluded)
    }

    @Test
    fun selfTransferNeedsBothAccountsRegisteredAsOwn() {
        val out = stored(parsed(kind = TransactionKind.DEBIT, bank = "HDFC Bank", pkg = "com.hdfc", last4 = "5678"))
        val inn = parsed(kind = TransactionKind.CREDIT, bank = "SBI", pkg = "com.sbi", last4 = "1234", at = t0 + minute)

        assertTrue(DeduplicationEngine.decide(inn, null, listOf(out), setOf("5678")) is DeduplicationEngine.Resolution.InsertNew)
        val linked = DeduplicationEngine.decide(inn, null, listOf(out), setOf("5678", "1234"))
        assertTrue(linked is DeduplicationEngine.Resolution.LinkSelfTransfer)
        linked as DeduplicationEngine.Resolution.LinkSelfTransfer
        assertTrue(linked.existingUpdated.isExcluded && linked.newEntity.isExcluded)
    }

    @Test
    fun candidatesOutsideTheWindowAreIgnored() {
        val old = stored(parsed(pkg = "com.hdfc", at = t0 - 11 * minute))
        assertTrue(DeduplicationEngine.decide(parsed(), null, listOf(old), none) is DeduplicationEngine.Resolution.InsertNew)
    }

    @Test
    fun sameAppTwiceIsNotMergedByTheWindowRule() {
        val first = stored(parsed(merchant = "Metro"))
        assertTrue(DeduplicationEngine.decide(parsed(merchant = "Metro", at = t0 + minute), null, listOf(first), none) is DeduplicationEngine.Resolution.InsertNew)
    }
}
