package com.aarush.localtally.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * The parser decides what counts as money in or out, so a wrong answer here is a
 * wrong balance. These tests pin the cases most likely to go wrong. Tests marked
 * @Ignore record real messages the parser gets wrong today; remove @Ignore once fixed.
 */
class PaymentParsingRiskTest {

    private val engine = NotificationParserEngine()
    private val sms = "com.google.android.apps.messaging"

    private fun txn(body: String, title: String = "VM-HDFCBK-S", pkg: String = sms): ParsedTransaction {
        val out = engine.parse(pkg, title, body, 1_700_000_000_000L)
        assertTrue("expected a transaction, got $out", out is ParseOutcome.Transaction)
        return (out as ParseOutcome.Transaction).txn
    }

    // --- Amounts -----------------------------------------------------------

    @Test
    fun `indian lakh grouping parses to exact paise`() {
        assertEquals(15_000_000L, txn("Rs.1,50,000.00 debited from A/c XX1234 on 01-12-26").amountMinor)
    }

    @Test
    fun `thousands comma is not read as a decimal comma`() {
        assertEquals(129_900L, txn("Rs 1,299 spent on HDFC Bank Card at AMAZON on 01-12-26").amountMinor)
    }

    @Test
    fun `sub-rupee amounts are kept`() {
        assertEquals(50L, txn("Rs.0.50 debited from a/c **1234").amountMinor)
    }

    @Test
    fun `available balance is never taken as the amount, even when it comes first`() {
        val t = txn("Avl Bal Rs.45,890.00. Rs.120.00 debited from A/c XX1234 at UBER")
        assertEquals(12_000L, t.amountMinor)
    }

    @Test
    fun `balance written with a colon is scrubbed too`() {
        assertEquals(250_000L, txn("INR 2,500.00 debited from Acct XX4321 for UPI txn. Bal: INR 10,000").amountMinor)
    }

    @Test
    fun `european decimal comma with euro symbol`() {
        val t = txn("You paid €9,99 at Spotify", title = "Revolut", pkg = "com.revolut.revolut")
        assertEquals(999L, t.amountMinor)
        assertEquals("EUR", t.currency)
    }

    @Test
    fun `scoped amount helper rejects zero and missing amounts`() {
        assertNull(ClauseSemanticScoper.extractPrimaryAmount("Rs 0.00 debited"))
        assertNull(ClauseSemanticScoper.extractPrimaryAmount("Your account was debited"))
    }

    @Test
    fun `minor unit conversion handles padding and grouping`() {
        assertEquals(1_250L, ClauseSemanticScoper.parseToMinorUnits("12.5"))
        assertEquals(123_456L, ClauseSemanticScoper.parseToMinorUnits("1.234,56"))
        assertEquals(10_000_000L, ClauseSemanticScoper.parseToMinorUnits("1,00,000"))
    }

    // --- Direction ---------------------------------------------------------

    @Test
    fun `bank credit is money in`() {
        val t = txn(
            "Your A/C XXXXX1234 Credited INR 500.00 on 01/12/26 -Deposit by transfer from RAVI. Avl Bal INR 4,000",
            title = "VM-SBIINB-S"
        )
        assertEquals(TransactionKind.CREDIT, t.kind)
        assertEquals(50_000L, t.amountMinor)
    }

    @Ignore("bug: 'transferred to A/c XX9876' is not matched as a merchant, so own-account transfers count as spending")
    @Test
    fun `transfer to own account is a self transfer, not spending`() {
        val out = engine.parse(
            sms, "VM-HDFCBK-S", "Rs 5,000 transferred to A/c XX9876 on 01-12-26 Ref 123456789012", 0L,
            ownAccountLast4s = setOf("9876")
        )
        val t = (out as ParseOutcome.Transaction).txn
        assertEquals(TransactionKind.SELF_TRANSFER, t.kind)
    }

    @Ignore("bug: 'Ravi sent you ₹500' is money in, but 'sent' matches the debit words first")
    @Test
    fun `money someone sent you is a credit`() {
        val t = txn("Ravi sent you ₹500", title = "Google Pay", pkg = "com.google.android.apps.nbu.paisa.user")
        assertEquals(TransactionKind.CREDIT, t.kind)
    }

    @Ignore("bug: 'Received ... Sent via UPI' is booked as a debit")
    @Test
    fun `received with sent-via footer is a credit`() {
        val t = txn("Received ₹500 from Ravi Kumar. Sent via UPI", title = "PhonePe", pkg = "com.phonepe.app")
        assertEquals(TransactionKind.CREDIT, t.kind)
    }

    @Ignore("bug: 'Alex paid you' is booked as a debit")
    @Test
    fun `someone paid you is a credit`() {
        val t = txn("Alex paid you $25.00", title = "Venmo", pkg = "com.venmo")
        assertEquals(TransactionKind.CREDIT, t.kind)
    }

    @Ignore("bug: a debit that mentions a separate refund is booked as a 2,500 reversal")
    @Test
    fun `debit mentioning an unrelated refund stays a debit`() {
        val t = txn("INR 2,500.00 debited from Acct XX4321 for UPI txn. Refund of INR 50 initiated", title = "VM-ICICIB-S")
        assertEquals(TransactionKind.DEBIT, t.kind)
    }

    // --- Things that must never book money --------------------------------

    @Test
    fun `failed and declined payments are ignored`() {
        for (body in listOf(
            "Payment of ₹320 to Zomato failed due to insufficient funds.",
            "Txn of Rs 999 on card XX1234 declined",
            "Ravi has sent you a collect request for ₹500"
        )) {
            assertEquals(body, ParseOutcome.Ignored, engine.parse(sms, "VM-HDFCBK-S", body, 0L))
        }
    }

    @Test
    fun `os-hidden content is flagged, not parsed`() {
        val out = engine.parse(sms, "VM-HDFCBK-S", "Rs 500 debited. Notification content hidden", 0L)
        assertTrue(out is ParseOutcome.RedactedByOs)
    }

    @Test
    fun `user mute keyword wins over a real-looking transaction`() {
        val out = engine.parse(sms, "VM-HDFCBK-S", "Rs 500 debited for Dream11 entry", 0L, customMuteKeywords = listOf("dream11"))
        assertTrue(out is ParseOutcome.Promo)
    }

    @Ignore("bug: OTPs that say 'payment of Rs 500' skip the OTP gate and book a 500 debit")
    @Test
    fun `otp mentioning a payment amount never books spend`() {
        val out = engine.parse(sms, "VM-HDFCBK-S", "Your OTP for payment of Rs 500 is 123456. Valid for 3 min", 0L)
        assertTrue("got $out", out is ParseOutcome.Otp)
    }

    @Ignore("bug: a real payment is dropped as promo when the app adds 'Get cashback' to it")
    @Test
    fun `real payment with a cashback footer is still booked`() {
        val t = txn("Paid ₹250 to Zomato. Get cashback on your next order", title = "Paytm", pkg = "net.one97.paytm")
        assertEquals(25_000L, t.amountMinor)
    }

    // --- Details -----------------------------------------------------------

    @Ignore("bug: merchant at the very end of the message is missed ('at Spotify')")
    @Test
    fun `merchant at end of message is extracted`() {
        val t = txn("You paid €9,99 at Spotify", title = "Revolut", pkg = "com.revolut.revolut")
        assertEquals("Spotify", t.merchantRaw)
    }

    @Ignore("bug: 'Card ending 1234' does not yield the last four digits")
    @Test
    fun `card ending without 'in' yields last four`() {
        assertEquals("1234", txn("Rs 1,299 spent on HDFC Bank Card ending 1234 at AMAZON on 01-12-26").accountLast4)
    }
}
