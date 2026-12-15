package com.aarush.localtally.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aarush.localtally.parser.ParsedTransaction
import com.aarush.localtally.parser.PaymentMode
import com.aarush.localtally.parser.TransactionKind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * End-to-end checks against a real (in-memory) Room database: duplicate notifications
 * and encrypted backup restore, the two paths most likely to lose or corrupt money data.
 */
// Plain Application: the real LocalTallyApp schedules WorkManager jobs, which these database tests don't need.
@Config(application = android.app.Application::class)
@RunWith(AndroidJUnit4::class)
class SpendRepositoryTest {

    private lateinit var db: LocalTallyDatabase
    private lateinit var repo: SpendRepository

    private val t0 = 1_733_300_000_000L
    private val minute = 60_000L

    @Before
    fun setUp() {
        db = newDb()
        repo = SpendRepository(db)
    }

    @After
    fun tearDown() = db.close()

    private fun newDb() = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        LocalTallyDatabase::class.java
    ).allowMainThreadQueries().build()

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
        sourcePackage = pkg, sourceTitle = "", timestampMs = at, rawSnippet = "$merchant $amount at $at"
    )

    // ---- Duplicate transactions ----

    @Test
    fun receivingThenSpendingTheSameAmountIsStoredAsTwoTransactions() = runTest {
        repo.ingestParsedTransaction(parsed(kind = TransactionKind.CREDIT, merchant = "Rahul", bank = "SBI", pkg = "com.sbi", last4 = "1234"))
        repo.ingestParsedTransaction(parsed(kind = TransactionKind.DEBIT, merchant = "Shop", bank = "HDFC Bank", pkg = "com.hdfc", last4 = "5678", at = t0 + 5 * minute))

        val all = db.transactionDao().getAllSnapshot()
        assertEquals(2, all.size)
        assertTrue("neither should be hidden as a self-transfer", all.none { it.isExcluded })
    }

    @Test
    fun sameNotificationDeliveredTwiceIsStoredOnce() = runTest {
        val p = parsed(utr = "433912849102")
        repo.ingestParsedTransaction(p)
        repo.ingestParsedTransaction(p)
        assertEquals(1, db.transactionDao().getAllSnapshot().size)
    }

    @Test
    fun sameUtrFromBankAndUpiAppIsMergedIntoOne() = runTest {
        repo.ingestParsedTransaction(parsed(utr = "433912849102", pkg = "com.google.android.apps.messaging", merchant = "Unknown Merchant"))
        repo.ingestParsedTransaction(parsed(utr = "433912849102", at = t0 + minute))

        val all = db.transactionDao().getAllSnapshot()
        assertEquals(1, all.size)
        assertEquals(2, all.single().sourceCount)
    }

    @Test
    fun transferBetweenTwoRegisteredOwnAccountsIsLinkedAndExcluded() = runTest {
        repo.addOwnAccount("HDFC Bank", "5678")
        repo.addOwnAccount("SBI", "1234")
        repo.ingestParsedTransaction(parsed(kind = TransactionKind.DEBIT, bank = "HDFC Bank", pkg = "com.hdfc", last4 = "5678"))
        repo.ingestParsedTransaction(parsed(kind = TransactionKind.CREDIT, bank = "SBI", pkg = "com.sbi", last4 = "1234", at = t0 + minute))

        val all = db.transactionDao().getAllSnapshot()
        assertEquals(2, all.size)
        assertTrue(all.all { it.isExcluded })
    }

    // ---- Backup restore ----

    private suspend fun seed() {
        repo.ingestParsedTransaction(parsed(merchant = "Swiggy", utr = "1"))
        repo.ingestParsedTransaction(parsed(merchant = "Blue Tokai", utr = "2", at = t0 + 30 * minute))
        repo.saveMerchantRuleAndApply("blue tokai", "Blue Tokai Coffee", "Food")
        repo.addOwnAccount("HDFC Bank", "5678")
    }

    @Test
    fun backupRestoresEverythingIntoAFreshInstall() = runTest {
        seed()
        val backup = repo.exportEncryptedBackup("correct horse")
        val before = db.transactionDao().getAllSnapshot().map { it.contentHash }.toSet()

        val fresh = newDb()
        try {
            val summary = SpendRepository(fresh).importEncryptedBackup(backup, "correct horse")
            assertEquals(2, summary.transactionsImported)
            assertEquals(before, fresh.transactionDao().getAllSnapshot().map { it.contentHash }.toSet())
            assertEquals(1, fresh.merchantRuleDao().getAllSnapshot().size)
            assertEquals(listOf("5678"), fresh.ownAccountDao().getAllSnapshot().map { it.last4 })
        } finally {
            fresh.close()
        }
    }

    @Test
    fun restoringTheSameBackupTwiceDoesNotDuplicateTransactions() = runTest {
        seed()
        val backup = repo.exportEncryptedBackup("passphrase1")
        val summary = repo.importEncryptedBackup(backup, "passphrase1")
        assertEquals(0, summary.transactionsImported)
        assertEquals(2, db.transactionDao().getAllSnapshot().size)
        assertEquals(1, db.merchantRuleDao().getAllSnapshot().size)
        assertEquals(1, db.ownAccountDao().getAllSnapshot().size)
    }

    @Test
    fun wrongPassphraseChangesNothing() = runTest {
        seed()
        val backup = repo.exportEncryptedBackup("right-passphrase")
        val fresh = newDb()
        try {
            SpendRepository(fresh).importEncryptedBackup(backup, "wrong-passphrase")
            fail("restore with the wrong passphrase should fail")
        } catch (_: InvalidBackupPassphraseException) {
        } finally {
            assertTrue(fresh.transactionDao().getAllSnapshot().isEmpty())
            fresh.close()
        }
    }

    @Test
    fun tamperedBackupIsRejected() = runTest {
        seed()
        val backup = repo.exportEncryptedBackup("passphrase1")
        val m = Regex("\"ciphertext\"\\s*:\\s*\"(.)").find(backup)
            ?: error("test setup: backup has no ciphertext field")
        val i = m.groups[1]!!.range.first
        val tampered = backup.substring(0, i) + (if (backup[i] == 'A') 'B' else 'A') + backup.substring(i + 1)
        assertFalse("test setup: expected the ciphertext to change", tampered == backup)
        try {
            repo.importEncryptedBackup(tampered, "passphrase1")
            fail("a modified backup should not restore")
        } catch (_: InvalidBackupPassphraseException) {
        }
    }
}
