package com.aarush.localtally.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.room.withTransaction
import com.aarush.localtally.parser.OtpPayload
import com.aarush.localtally.parser.ParsedTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory-only OTP Vault: OTP codes are NEVER persisted to Room SQLite.
 * Automatically evicts expired OTPs and tracks Android 15+ OS redaction events.
 */
object OtpVaultStore {
    private val _activeOtps = MutableStateFlow<List<OtpPayload>>(emptyList())
    val activeOtps: StateFlow<List<OtpPayload>> = _activeOtps.asStateFlow()

    private val _redactedCount = MutableStateFlow(0)
    val redactedCount: StateFlow<Int> = _redactedCount.asStateFlow()

    fun pushOtp(otp: OtpPayload) {
        val now = System.currentTimeMillis()
        val updated = (_activeOtps.value.filter { it.expiresAtMs > now && it.code != otp.code } + otp)
            .sortedByDescending { it.receivedAtMs }
            .take(10)
        _activeOtps.value = updated
    }

    fun recordOsRedaction() {
        _redactedCount.value = _redactedCount.value + 1
    }

    fun pruneExpired(nowMs: Long = System.currentTimeMillis()) {
        _activeOtps.value = _activeOtps.value.filter { it.expiresAtMs > nowMs }
    }
}

class SpendRepository(
    private val db: LocalTallyDatabase,
    // PBKDF2 at 210k+ iterations takes seconds on low-end phones; callers launch from
    // viewModelScope (the main thread), so the key derivation must hop off it.
    private val cryptoDispatcher: CoroutineDispatcher = Dispatchers.Default
) {

    fun observeTransactions(): Flow<List<TransactionEntity>> = db.transactionDao().observeAll()
    fun observeUnreviewed(): Flow<List<TransactionEntity>> = db.transactionDao().observeUnreviewed()
    fun observeAlerts(): Flow<List<AlertLogEntity>> = db.alertLogDao().observeRecent()
    fun observeMuteRules(): Flow<List<MuteRuleEntity>> = db.muteRuleDao().observeAll()
    fun observeOwnAccounts(): Flow<List<OwnAccountEntity>> = db.ownAccountDao().observeAll()

    fun searchAlerts(query: String): Flow<List<AlertLogEntity>> {
        val tokens = Regex("[A-Za-z0-9]+").findAll(query)
            .map { it.value }
            .filter { it.isNotBlank() }
            .toList()
        if (tokens.isEmpty()) return observeAlerts()
        val safeFts = tokens.joinToString(" ") { "\"$it\"*" }
        return db.alertLogDao().searchFts(safeFts)
    }

    /**
     * Read-decide-write runs in one transaction, so two notifications arriving together
     * cannot both miss each other, and a self-transfer link is never half-written.
     */
    suspend fun ingestParsedTransaction(parsed: ParsedTransaction): Unit = db.withTransaction {
        val ownLast4s = db.ownAccountDao().getAllSnapshot().map { it.last4 }.toSet()
        when (val res = DeduplicationEngine.resolve(parsed, db.transactionDao(), ownLast4s)) {
            is DeduplicationEngine.Resolution.InsertNew -> { db.transactionDao().insert(res.entity) }
            is DeduplicationEngine.Resolution.MergeIntoExisting -> db.transactionDao().update(res.updated)
            is DeduplicationEngine.Resolution.LinkSelfTransfer -> {
                db.transactionDao().update(res.existingUpdated)
                db.transactionDao().insert(res.newEntity)
            }
        }
        Unit
    }

    suspend fun addManualTransaction(
        amountMinor: Long,
        merchant: String,
        category: String,
        kind: String = "DEBIT",
        paymentMode: String = "UPI"
    ) {
        val now = System.currentTimeMillis()
        val entity = TransactionEntity(
            amountMinor = amountMinor,
            kind = kind,
            paymentMode = paymentMode,
            currency = AppCurrency.code,
            merchantDisplay = merchant.trim().ifBlank { "Manual Entry" },
            merchantRaw = merchant.trim(),
            category = category,
            bankOrIssuer = "Manual",
            confidence = 100,
            isReviewed = true,
            isExcluded = false,
            sourceCount = 1,
            mergedSources = "Manual",
            sourcePackage = "manual",
            timestampMs = now,
            rawSnippet = "Manual entry",
            contentHash = DeduplicationEngine.sha256("manual|$amountMinor|$merchant|$now")
        )
        db.transactionDao().insert(entity)
    }

    suspend fun updateTransaction(entity: TransactionEntity) = db.transactionDao().update(entity)
    suspend fun markAllReviewed() = db.transactionDao().markAllReviewed()
    suspend fun deleteTransaction(id: Long) = db.transactionDao().deleteById(id)

    suspend fun saveMerchantRuleAndApply(rawPattern: String, displayName: String, category: String): Int {
        val norm = rawPattern.trim().lowercase()
        if (norm.isBlank()) return 0
        db.merchantRuleDao().upsert(
            MerchantRuleEntity(matchPattern = norm, displayName = displayName.trim(), category = category)
        )
        return db.transactionDao().applyMerchantRuleRetroactively(norm, displayName.trim(), category)
    }

    suspend fun getUserMerchantRuleMap(): Map<String, Pair<String, String>> =
        db.merchantRuleDao().getAllSnapshot().associate { it.matchPattern to (it.displayName to it.category) }

    suspend fun getOwnAccountLast4s(): Set<String> =
        db.ownAccountDao().getAllSnapshot().map { it.last4 }.toSet()

    suspend fun addOwnAccount(bankName: String, last4: String) {
        val clean = last4.filter { it.isDigit() }.takeLast(4)
        if (clean.length == 4) {
            db.ownAccountDao().upsert(OwnAccountEntity(bankName = bankName.trim().ifBlank { "Bank" }, last4 = clean))
        }
    }

    suspend fun removeOwnAccount(id: Long) = db.ownAccountDao().deleteById(id)

    suspend fun logAlert(entity: AlertLogEntity) = db.alertLogDao().insert(entity)
    suspend fun toggleStarAlert(id: Long, starred: Boolean) = db.alertLogDao().setStarred(id, starred)

    suspend fun addMuteRuleAndSweep(packageName: String, appLabel: String, keyword: String) {
        db.muteRuleDao().upsert(
            MuteRuleEntity(packageName = packageName, appLabel = appLabel, keyword = keyword.trim())
        )
        db.alertLogDao().sweepMatching(packageName, keyword.trim())
    }

    suspend fun deleteMuteRule(id: Long) = db.muteRuleDao().deleteById(id)
    suspend fun getMuteRulesSnapshot(): List<MuteRuleEntity> = db.muteRuleDao().getAllSnapshot()
    suspend fun incrementMuteHit(id: Long) = db.muteRuleDao().incrementDismissed(id)

    suspend fun purgeOldAlerts(retentionDays: Int): Int {
        val cutoff = System.currentTimeMillis() - (retentionDays * 24L * 60L * 60L * 1000L)
        return db.alertLogDao().purgeOlderThan(cutoff)
    }

    suspend fun sumSpendInRange(startMs: Long, endMs: Long): Long =
        db.transactionDao().sumSpendInRange(startMs, endMs)

    suspend fun exportCsv(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val rows = db.transactionDao().getAllSnapshot()
        val sb = StringBuilder("Date,Merchant,Category,Kind,Mode,Amount,Currency,Issuer,Last4,UTR,MergedSources,Excluded\n")
        for (t in rows) {
            val amt = "%.2f".format(Locale.US, t.amountMinor / 100.0)
            sb.append(csvCell(fmt.format(Date(t.timestampMs)))).append(',')
                .append(csvCell(t.merchantDisplay)).append(',')
                .append(csvCell(t.category)).append(',')
                .append(t.kind).append(',')
                .append(t.paymentMode).append(',')
                .append(amt).append(',')
                .append(t.currency).append(',')
                .append(csvCell(t.bankOrIssuer)).append(',')
                .append(csvCell(t.accountLast4.orEmpty())).append(',')
                .append(csvCell(t.utrRef.orEmpty())).append(',')
                .append(t.sourceCount).append(',')
                .append(t.isExcluded).append('\n')
        }
        return sb.toString()
    }

    suspend fun exportEncryptedBackup(passphrase: String): String {
        val payload = BackupPayload(
            exportedAtMs = System.currentTimeMillis(),
            transactions = db.transactionDao().getAllSnapshot(),
            merchantRules = db.merchantRuleDao().getAllSnapshot(),
            muteRules = db.muteRuleDao().getAllSnapshot(),
            ownAccounts = db.ownAccountDao().getAllSnapshot()
        )
        return withContext(cryptoDispatcher) { EncryptedBackupCodec.encrypt(payload, passphrase) }
    }

    suspend fun importEncryptedBackup(encryptedEnvelope: String, passphrase: String): RestoreSummary {
        val payload = withContext(cryptoDispatcher) { EncryptedBackupCodec.decrypt(encryptedEnvelope, passphrase) }
        // All-or-nothing: a failure part-way through must not leave a half-restored ledger.
        return db.withTransaction { restorePayload(payload) }
    }

    private suspend fun restorePayload(payload: BackupPayload): RestoreSummary {
        var txnCount = 0
        for (t in payload.transactions) {
            val insertedId = db.transactionDao().insert(t.copy(id = 0L))
            if (insertedId != -1L) txnCount++
        }
        for (r in payload.merchantRules) {
            db.merchantRuleDao().upsert(r.copy(id = 0L))
        }
        for (m in payload.muteRules) {
            db.muteRuleDao().upsert(m.copy(id = 0L))
        }
        for (a in payload.ownAccounts) {
            db.ownAccountDao().upsert(a.copy(id = 0L))
        }
        return RestoreSummary(
            transactionsImported = txnCount,
            merchantRulesImported = payload.merchantRules.size,
            muteRulesImported = payload.muteRules.size,
            ownAccountsImported = payload.ownAccounts.size
        )
    }
}

/**
 * Quotes one CSV cell. Merchant, category and bank text comes from other apps' notifications, so a
 * leading =, +, -, @, tab or CR is prefixed with an apostrophe to stop spreadsheet apps from
 * evaluating it as a formula (CSV/formula injection), and embedded quotes are doubled.
 */
internal fun csvCell(value: String): String {
    val safe = if (value.isNotEmpty() && value[0] in "=+-@\t\r") "'$value" else value
    return "\"" + safe.replace("\"", "\"\"") + "\""
}
