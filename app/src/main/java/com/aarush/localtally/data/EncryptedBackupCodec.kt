package com.aarush.localtally.data

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class InvalidBackupPassphraseException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class BackupPayload(
    val exportedAtMs: Long,
    val transactions: List<TransactionEntity>,
    val merchantRules: List<MerchantRuleEntity>,
    val muteRules: List<MuteRuleEntity>,
    val ownAccounts: List<OwnAccountEntity>
)

data class RestoreSummary(
    val transactionsImported: Int,
    val merchantRulesImported: Int,
    val muteRulesImported: Int,
    val ownAccountsImported: Int
)

/**
 * Local password-encrypted JSON backup codec using PBKDF2WithHmacSHA256 (210,000 iterations)
 * + AES-256-GCM (128-bit auth tag, random 16-byte salt & 12-byte IV per export).
 * OTPs are strictly excluded because they are RAM-only and never persisted.
 */
object EncryptedBackupCodec {

    private const val FORMAT_ID = "localtally-backup"
    /** Backups made before the rename to LocalTally still restore. */
    private const val LEGACY_FORMAT_ID = "mono" + "spend-backup"
    private const val LEGACY_TALLY_FORMAT_ID = "tally-backup"
    private const val FORMAT_VERSION = 1
    private const val KDF_ALGO = "PBKDF2WithHmacSHA256"
    private const val KDF_ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val MIN_KDF_ITERATIONS = 10_000L
    private const val MAX_KDF_ITERATIONS = 1_000_000L
    private const val MIN_SALT_BYTES = 8
    private const val MAX_SALT_BYTES = 64

    fun encrypt(payload: BackupPayload, passphrase: String): String {
        require(passphrase.length >= 8) { "Passphrase must be at least 8 characters." }

        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }

        val secretKey = deriveKey(passphrase, salt, KDF_ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))

        val plaintextBytes = serializePayload(payload).toByteArray(Charsets.UTF_8)
        val cipherBytes = cipher.doFinal(plaintextBytes)

        val b64 = Base64.getEncoder()
        return buildString {
            append("{")
            append("\"format\":\"$FORMAT_ID\",")
            append("\"version\":$FORMAT_VERSION,")
            append("\"kdf\":\"$KDF_ALGO\",")
            append("\"iterations\":$KDF_ITERATIONS,")
            append("\"salt\":\"${b64.encodeToString(salt)}\",")
            append("\"iv\":\"${b64.encodeToString(iv)}\",")
            append("\"ciphertext\":\"${b64.encodeToString(cipherBytes)}\"")
            append("}")
        }
    }

    fun decrypt(envelopeJson: String, passphrase: String): BackupPayload {
        if (passphrase.isEmpty()) throw InvalidBackupPassphraseException("Passphrase cannot be empty.")

        val format = extractJsonString(envelopeJson, "format")
        if (format != FORMAT_ID && format != LEGACY_FORMAT_ID && format != LEGACY_TALLY_FORMAT_ID) {
            throw InvalidBackupPassphraseException("Not a valid LocalTally encrypted backup file.")
        }
        val iterationsRaw = extractJsonLong(envelopeJson, "iterations") ?: KDF_ITERATIONS.toLong()
        // Reject (rather than clamp) out-of-range work factors: clamping only guarantees a slow,
        // pointless KDF run followed by a confusing "wrong passphrase" error.
        if (iterationsRaw < MIN_KDF_ITERATIONS || iterationsRaw > MAX_KDF_ITERATIONS) {
            throw InvalidBackupPassphraseException("Unsupported key-derivation iteration count in backup file.")
        }
        val iterations = iterationsRaw.toInt()
        val saltB64 = extractJsonString(envelopeJson, "salt")
            ?: throw InvalidBackupPassphraseException("Missing encryption salt.")
        val ivB64 = extractJsonString(envelopeJson, "iv")
            ?: throw InvalidBackupPassphraseException("Missing encryption IV.")
        val ctB64 = extractJsonString(envelopeJson, "ciphertext")
            ?: throw InvalidBackupPassphraseException("Missing encrypted payload.")

        val dec = Base64.getDecoder()
        val salt = try { dec.decode(saltB64) } catch (e: Exception) { throw InvalidBackupPassphraseException("Corrupted salt.", e) }
        val iv = try { dec.decode(ivB64) } catch (e: Exception) { throw InvalidBackupPassphraseException("Corrupted IV.", e) }
        val ciphertext = try { dec.decode(ctB64) } catch (e: Exception) { throw InvalidBackupPassphraseException("Corrupted ciphertext.", e) }
        // Malformed lengths would otherwise surface as raw IllegalArgumentException / crypto errors.
        if (salt.size < MIN_SALT_BYTES || salt.size > MAX_SALT_BYTES) throw InvalidBackupPassphraseException("Corrupted salt.")
        if (iv.size != IV_BYTES) throw InvalidBackupPassphraseException("Corrupted IV.")
        if (ciphertext.size < GCM_TAG_BITS / 8) throw InvalidBackupPassphraseException("Corrupted ciphertext.")

        val secretKey = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))

        val plainBytes = try {
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw InvalidBackupPassphraseException("Wrong passphrase or tampered backup file.", e)
        } catch (e: Exception) {
            throw InvalidBackupPassphraseException("Failed to decrypt backup file.", e)
        }

        return deserializePayload(String(plainBytes, Charsets.UTF_8))
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BITS)
        val factory = SecretKeyFactory.getInstance(KDF_ALGO)
        return try {
            SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun serializePayload(p: BackupPayload): String = buildString {
        append("{\"exportedAtMs\":${p.exportedAtMs},\"transactions\":[")
        p.transactions.forEachIndexed { i, t ->
            if (i > 0) append(",")
            append("{")
            append("\"amountMinor\":${t.amountMinor},")
            append("\"currency\":\"${esc(t.currency)}\",")
            append("\"kind\":\"${esc(t.kind)}\",")
            append("\"paymentMode\":\"${esc(t.paymentMode)}\",")
            append("\"merchantDisplay\":\"${esc(t.merchantDisplay)}\",")
            append("\"merchantRaw\":\"${esc(t.merchantRaw)}\",")
            append("\"category\":\"${esc(t.category)}\",")
            append("\"bankOrIssuer\":\"${esc(t.bankOrIssuer)}\",")
            append("\"accountLast4\":${t.accountLast4?.let { "\"${esc(it)}\"" } ?: "null"},")
            append("\"utrRef\":${t.utrRef?.let { "\"${esc(it)}\"" } ?: "null"},")
            append("\"confidence\":${t.confidence},")
            append("\"isReviewed\":${t.isReviewed},")
            append("\"isExcluded\":${t.isExcluded},")
            append("\"sourceCount\":${t.sourceCount},")
            append("\"mergedSources\":\"${esc(t.mergedSources)}\",")
            append("\"sourcePackage\":\"${esc(t.sourcePackage)}\",")
            append("\"timestampMs\":${t.timestampMs},")
            append("\"rawSnippet\":\"${esc(t.rawSnippet)}\",")
            append("\"contentHash\":\"${esc(t.contentHash)}\"")
            append("}")
        }
        append("],\"merchantRules\":[")
        p.merchantRules.forEachIndexed { i, r ->
            if (i > 0) append(",")
            append("{\"matchPattern\":\"${esc(r.matchPattern)}\",\"displayName\":\"${esc(r.displayName)}\",\"category\":\"${esc(r.category)}\",\"updatedAtMs\":${r.updatedAtMs}}")
        }
        append("],\"muteRules\":[")
        p.muteRules.forEachIndexed { i, m ->
            if (i > 0) append(",")
            append("{\"packageName\":\"${esc(m.packageName)}\",\"appLabel\":\"${esc(m.appLabel)}\",\"keyword\":\"${esc(m.keyword)}\",\"autoDismiss\":${m.autoDismiss},\"dismissedCount\":${m.dismissedCount},\"createdAtMs\":${m.createdAtMs}}")
        }
        append("],\"ownAccounts\":[")
        p.ownAccounts.forEachIndexed { i, a ->
            if (i > 0) append(",")
            append("{\"bankName\":\"${esc(a.bankName)}\",\"last4\":\"${esc(a.last4)}\"}")
        }
        append("]}")
    }

    private fun deserializePayload(json: String): BackupPayload {
        val exportedAt = extractJsonLong(json, "exportedAtMs") ?: System.currentTimeMillis()
        val txns = extractArrayObjects(json, "transactions").map { obj ->
            TransactionEntity(
                amountMinor = extractJsonLong(obj, "amountMinor")
                    ?: extractJsonLong(obj, "amount" + "Paise") // backups made before the rename
                    ?: 0L,
                currency = extractJsonString(obj, "currency") ?: AppCurrency.code,
                kind = extractJsonString(obj, "kind") ?: "DEBIT",
                paymentMode = extractJsonString(obj, "paymentMode") ?: "UNKNOWN",
                merchantDisplay = extractJsonString(obj, "merchantDisplay") ?: "Unknown",
                merchantRaw = extractJsonString(obj, "merchantRaw") ?: "",
                category = extractJsonString(obj, "category") ?: "Uncategorized",
                bankOrIssuer = extractJsonString(obj, "bankOrIssuer") ?: "Unknown",
                accountLast4 = extractJsonString(obj, "accountLast4"),
                utrRef = extractJsonString(obj, "utrRef"),
                confidence = (extractJsonLong(obj, "confidence") ?: 100L).toInt(),
                isReviewed = extractJsonBool(obj, "isReviewed") ?: true,
                isExcluded = extractJsonBool(obj, "isExcluded") ?: false,
                sourceCount = (extractJsonLong(obj, "sourceCount") ?: 1L).toInt(),
                mergedSources = extractJsonString(obj, "mergedSources") ?: "",
                sourcePackage = extractJsonString(obj, "sourcePackage") ?: "backup",
                timestampMs = extractJsonLong(obj, "timestampMs") ?: 0L,
                rawSnippet = extractJsonString(obj, "rawSnippet") ?: "",
                contentHash = extractJsonString(obj, "contentHash") ?: DeduplicationEngine.sha256(obj)
            )
        }
        val rules = extractArrayObjects(json, "merchantRules").map { obj ->
            MerchantRuleEntity(
                matchPattern = extractJsonString(obj, "matchPattern").orEmpty(),
                displayName = extractJsonString(obj, "displayName").orEmpty(),
                category = extractJsonString(obj, "category") ?: "Uncategorized",
                updatedAtMs = extractJsonLong(obj, "updatedAtMs") ?: System.currentTimeMillis()
            )
        }.filter { it.matchPattern.isNotBlank() }

        val mutes = extractArrayObjects(json, "muteRules").map { obj ->
            MuteRuleEntity(
                packageName = extractJsonString(obj, "packageName") ?: "*",
                appLabel = extractJsonString(obj, "appLabel") ?: "Any App",
                keyword = extractJsonString(obj, "keyword").orEmpty(),
                autoDismiss = extractJsonBool(obj, "autoDismiss") ?: true,
                dismissedCount = (extractJsonLong(obj, "dismissedCount") ?: 0L).toInt(),
                createdAtMs = extractJsonLong(obj, "createdAtMs") ?: System.currentTimeMillis()
            )
        }

        val accounts = extractArrayObjects(json, "ownAccounts").map { obj ->
            OwnAccountEntity(
                bankName = extractJsonString(obj, "bankName") ?: "Bank",
                last4 = extractJsonString(obj, "last4").orEmpty()
            )
        }.filter { it.last4.length == 4 }

        return BackupPayload(exportedAt, txns, rules, mutes, accounts)
    }

    private fun esc(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun unesc(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> sb.append('\\')
                    '"' -> sb.append('"')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun extractJsonString(json: String, key: String): String? {
        // Unrolled, possessive form: `(?:\\.|[^"\\])*` recurses once per character on the JVM
        // and overflows the stack on long values such as a backup's base64 ciphertext.
        val regex = Regex(""""${Regex.escape(key)}"\s*:\s*(?:null|"([^"\\]*+(?:\\.[^"\\]*+)*+)")""")
        val m = regex.find(json) ?: return null
        val g = m.groups[1]?.value ?: return null
        return unesc(g)
    }

    private fun extractJsonLong(json: String, key: String): Long? {
        val regex = Regex(""""${Regex.escape(key)}"\s*:\s*(-?\d+)""")
        return regex.find(json)?.groupValues?.get(1)?.toLongOrNull()
    }

    private fun extractJsonBool(json: String, key: String): Boolean? {
        val regex = Regex(""""${Regex.escape(key)}"\s*:\s*(true|false)""")
        return regex.find(json)?.groupValues?.get(1)?.toBooleanStrictOrNull()
    }

    private fun extractArrayObjects(json: String, arrayKey: String): List<String> {
        val marker = "\"$arrayKey\":["
        val start = json.indexOf(marker)
        if (start < 0) return emptyList()
        var i = start + marker.length
        val out = mutableListOf<String>()
        var inStr = false
        var escape = false
        var objDepth = 0
        var objStart = -1

        while (i < json.length) {
            val c = json[i]
            if (inStr) {
                if (escape) escape = false
                else if (c == '\\') escape = true
                else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{' -> {
                        if (objDepth == 0) objStart = i
                        objDepth++
                    }
                    '}' -> {
                        objDepth--
                        if (objDepth == 0 && objStart >= 0) {
                            out.add(json.substring(objStart, i + 1))
                            objStart = -1
                        }
                    }
                    ']' -> if (objDepth == 0) break
                }
            }
            i++
        }
        return out
    }
}
