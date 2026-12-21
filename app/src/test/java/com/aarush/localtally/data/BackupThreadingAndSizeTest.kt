package com.aarush.localtally.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Regression tests: PBKDF2 (210k+ iterations) must not run on the caller's (main) thread, and
 * restoring a backup must not read an arbitrarily large picked file fully into memory.
 */
@Config(application = android.app.Application::class)
@RunWith(AndroidJUnit4::class)
class BackupThreadingAndSizeTest {

    private class CountingDispatcher : CoroutineDispatcher() {
        val dispatches = AtomicInteger(0)
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            Dispatchers.Default.dispatch(context, block)
        }
    }

    private lateinit var db: LocalTallyDatabase
    private val crypto = CountingDispatcher()
    private lateinit var repo: SpendRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            LocalTallyDatabase::class.java
        ).allowMainThreadQueries().build()
        repo = SpendRepository(db, cryptoDispatcher = crypto)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `backup encryption and decryption run on the crypto dispatcher`() = runBlocking {
        val env = repo.exportEncryptedBackup("correct horse battery")
        val afterExport = crypto.dispatches.get()
        assertTrue("export ran KDF on the caller thread", afterExport > 0)
        repo.importEncryptedBackup(env, "correct horse battery")
        assertTrue("import ran KDF on the caller thread", crypto.dispatches.get() > afterExport)
    }

    @Test
    fun `backup file reader rejects files above the cap and closes the stream`() {
        var closed = false
        val big = object : ByteArrayInputStream(ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() }) {
            override fun close() { closed = true; super.close() }
        }
        try {
            BackupFileReader.readCapped(big, maxBytes = 1024 * 1024)
            fail("oversized backup accepted")
        } catch (e: BackupTooLargeException) {
            // expected
        }
        assertTrue("stream left open", closed)
    }

    @Test
    fun `backup file reader returns content at or under the cap`() {
        val text = "{\"format\":\"localtally-backup\"}"
        assertEquals(text, BackupFileReader.readCapped(ByteArrayInputStream(text.toByteArray()), maxBytes = text.length.toLong()))
    }
}
