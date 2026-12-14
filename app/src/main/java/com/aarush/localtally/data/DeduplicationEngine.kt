package com.aarush.localtally.data

import com.aarush.localtally.parser.ParsedTransaction
import com.aarush.localtally.parser.TransactionKind
import java.security.MessageDigest

/**
 * Decides whether a parsed notification is new, a duplicate, or half of a self-transfer.
 *
 * Checks, in order:
 * 1. Same UTR / bank reference as a stored transaction -> merge.
 * 2. Same amount and direction from a different app within 10 minutes, with no conflicting
 *    evidence (different UTR, different account, or clearly different merchant) -> merge.
 *    This is the bank SMS + UPI push case.
 * 3. Opposite direction, same amount, within 10 minutes, where BOTH sides name a different
 *    account that the user registered as their own -> link as a self-transfer.
 *
 * Anything else is inserted. Matching is deliberately conservative: hiding a real payment is
 * worse than showing a duplicate the user can merge by hand. Receiving 500 from a friend and
 * paying 500 at a shop five minutes later must stay two transactions.
 *
 * Exact re-deliveries of the same notification are dropped at insert time: [toEntity] sets a
 * content hash, and the transactions table has a unique index on it with OnConflictStrategy.IGNORE.
 */
object DeduplicationEngine {

    const val MERGE_WINDOW_MS = 10L * 60L * 1000L
    private const val UNKNOWN_MERCHANT = "Unknown Merchant"

    sealed class Resolution {
        data class InsertNew(val entity: TransactionEntity) : Resolution()
        data class MergeIntoExisting(val updated: TransactionEntity) : Resolution()
        data class LinkSelfTransfer(val existingUpdated: TransactionEntity, val newEntity: TransactionEntity) : Resolution()
    }

    suspend fun resolve(
        parsed: ParsedTransaction,
        dao: TransactionDao,
        ownAccountLast4s: Set<String> = emptySet()
    ): Resolution {
        val byUtr = parsed.utrRef?.takeIf { it.isNotBlank() }?.let { dao.findByUtr(it) }
        val nearby = if (byUtr == null) {
            dao.findRecentByAmount(parsed.amountMinor, parsed.timestampMs - MERGE_WINDOW_MS, parsed.timestampMs + MERGE_WINDOW_MS)
        } else {
            emptyList()
        }
        return decide(parsed, byUtr, nearby, ownAccountLast4s)
    }

    /** Pure decision logic, separated from the DAO so it can be unit-tested. */
    fun decide(
        parsed: ParsedTransaction,
        existingWithSameUtr: TransactionEntity?,
        nearbySameAmount: List<TransactionEntity>,
        ownAccountLast4s: Set<String>
    ): Resolution {
        if (existingWithSameUtr != null) {
            return Resolution.MergeIntoExisting(mergeEntities(existingWithSameUtr, parsed))
        }

        val candidates = nearbySameAmount
            .filter { it.amountMinor == parsed.amountMinor && kotlin.math.abs(it.timestampMs - parsed.timestampMs) <= MERGE_WINDOW_MS }
            .sortedBy { kotlin.math.abs(it.timestampMs - parsed.timestampMs) }

        for (candidate in candidates) {
            if (isSameEvent(candidate, parsed)) {
                return Resolution.MergeIntoExisting(mergeEntities(candidate, parsed))
            }
        }

        for (candidate in candidates) {
            if (isSelfTransferPair(candidate, parsed, ownAccountLast4s)) {
                val updatedCandidate = candidate.copy(
                    kind = TransactionKind.SELF_TRANSFER.name,
                    category = "Transfer",
                    isExcluded = true
                )
                val newEntity = toEntity(parsed).copy(
                    kind = TransactionKind.SELF_TRANSFER.name,
                    category = "Transfer",
                    isExcluded = true
                )
                return Resolution.LinkSelfTransfer(updatedCandidate, newEntity)
            }
        }

        return Resolution.InsertNew(toEntity(parsed))
    }

    /** Two notifications from different apps describing the same payment. */
    internal fun isSameEvent(candidate: TransactionEntity, parsed: ParsedTransaction): Boolean {
        if (candidate.kind != parsed.kind.name) return false
        if (candidate.sourcePackage == parsed.sourcePackage) return false
        if (conflicts(candidate.utrRef, parsed.utrRef)) return false
        if (conflicts(candidate.accountLast4, parsed.accountLast4)) return false
        if (!merchantsCompatible(candidate.merchantDisplay, parsed.merchantDisplay)) return false
        return true
    }

    /** A debit from one of the user's own accounts and a credit to another of their own accounts. */
    internal fun isSelfTransferPair(
        candidate: TransactionEntity,
        parsed: ParsedTransaction,
        ownAccountLast4s: Set<String>
    ): Boolean {
        if (candidate.kind == TransactionKind.SELF_TRANSFER.name || candidate.isExcluded) return false
        val opposing =
            (candidate.kind == TransactionKind.DEBIT.name && parsed.kind == TransactionKind.CREDIT) ||
                (candidate.kind == TransactionKind.CREDIT.name && parsed.kind == TransactionKind.DEBIT)
        if (!opposing) return false
        val a = candidate.accountLast4?.takeIf { it.length == 4 } ?: return false
        val b = parsed.accountLast4?.takeIf { it.length == 4 } ?: return false
        return a != b && a in ownAccountLast4s && b in ownAccountLast4s
    }

    private fun conflicts(a: String?, b: String?): Boolean =
        !a.isNullOrBlank() && !b.isNullOrBlank() && a.trim() != b.trim()

    private fun normalizeMerchant(m: String): String? {
        if (m.isBlank() || m == UNKNOWN_MERCHANT) return null
        val norm = m.lowercase().filter { it.isLetterOrDigit() }
        // A "merchant" made only of digits is usually a reference number, not a name.
        return norm.takeIf { n -> n.any { it.isLetter() } }
    }

    internal fun merchantsCompatible(a: String, b: String): Boolean {
        val na = normalizeMerchant(a) ?: return true
        val nb = normalizeMerchant(b) ?: return true
        return na.contains(nb) || nb.contains(na)
    }

    private fun mergeEntities(existing: TransactionEntity, incoming: ParsedTransaction): TransactionEntity {
        // UPI apps usually carry a cleaner merchant name than the raw bank SMS.
        val betterMerchant = when {
            existing.merchantDisplay == "Unknown Merchant" && incoming.merchantDisplay != "Unknown Merchant" -> incoming.merchantDisplay
            incoming.merchantDisplay.length > existing.merchantDisplay.length && existing.category == "Uncategorized" -> incoming.merchantDisplay
            else -> existing.merchantDisplay
        }
        val betterCategory = if (existing.category == "Uncategorized" && incoming.category != "Uncategorized") {
            incoming.category
        } else {
            existing.category
        }
        val sources = (existing.mergedSources.split("|").filter { it.isNotBlank() } + incoming.bankOrIssuer)
            .distinct()
            .joinToString("|")

        return existing.copy(
            merchantDisplay = betterMerchant,
            category = betterCategory,
            utrRef = existing.utrRef ?: incoming.utrRef,
            accountLast4 = existing.accountLast4 ?: incoming.accountLast4,
            sourceCount = existing.sourceCount + 1,
            mergedSources = sources,
            confidence = maxOf(existing.confidence, incoming.confidence)
        )
    }

    fun toEntity(parsed: ParsedTransaction): TransactionEntity {
        val autoExcluded = parsed.kind in setOf(
            TransactionKind.CARD_BILL,
            TransactionKind.UPCOMING,
            TransactionKind.SELF_TRANSFER
        )
        return TransactionEntity(
            amountMinor = parsed.amountMinor,
            currency = parsed.currency,
            kind = parsed.kind.name,
            paymentMode = parsed.paymentMode.name,
            merchantDisplay = parsed.merchantDisplay,
            merchantRaw = parsed.merchantRaw,
            category = parsed.category,
            bankOrIssuer = parsed.bankOrIssuer,
            accountLast4 = parsed.accountLast4,
            utrRef = parsed.utrRef,
            confidence = parsed.confidence,
            isReviewed = parsed.confidence >= 90,
            isExcluded = autoExcluded,
            sourceCount = 1,
            mergedSources = parsed.bankOrIssuer,
            sourcePackage = parsed.sourcePackage,
            timestampMs = parsed.timestampMs,
            rawSnippet = parsed.rawSnippet,
            contentHash = sha256("${parsed.sourcePackage}|${parsed.amountMinor}|${parsed.timestampMs / 60000}|${parsed.rawSnippet.take(64)}")
        )
    }

    fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
