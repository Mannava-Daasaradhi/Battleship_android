package com.battleship.fleetcommand.di

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.random.Random

/** What happens to the player's saved data when the app starts. */
class DatabaseModuleTest {

    @TempDir
    lateinit var folder: File

    private val databaseFile get() = File(folder, "battleship_db")

    /**
     * A phone opens any file read-only without an error, encrypted or not, because SQLite has not
     * read it yet. So "it opened" must never be taken to mean "it is not encrypted".
     */
    @BeforeEach
    fun `opening a file read-only always works, as on a phone`() {
        mockkStatic(SQLiteDatabase::class)
        every {
            SQLiteDatabase.openDatabase(any<String>(), any(), SQLiteDatabase.OPEN_READONLY)
        } returns mockk(relaxed = true)
    }

    @AfterEach
    fun restore() = unmockkStatic(SQLiteDatabase::class)

    @Test
    fun `starting the app keeps the encrypted database`() {
        val saved = Random(seed = 1).nextBytes(4096)
        databaseFile.writeBytes(saved)

        startApp()

        assertTrue(databaseFile.exists(), "the saved data was deleted")
        assertArrayEquals(saved, databaseFile.readBytes())
    }

    @Test
    fun `starting the app removes a database from before encryption`() {
        databaseFile.writeBytes("SQLite format 3\u0000".toByteArray() + ByteArray(4080))

        startApp()

        assertFalse(databaseFile.exists())
    }

    @Test
    fun `the first start works without a database`() {
        assertDoesNotThrow { startApp() }
    }

    @Test
    fun `an empty database file does not stop the app from starting`() {
        databaseFile.createNewFile()

        assertDoesNotThrow { startApp() }
    }

    private fun startApp() {
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this@mockk
            every { getDatabasePath("battleship_db") } returns databaseFile
            every { deleteDatabase("battleship_db") } answers { databaseFile.delete() }
        }
        val prefs = mockk<SharedPreferences>(relaxed = true) {
            every { getString("db_passphrase", null) } returns "a password from an earlier start"
        }
        DatabaseModule.provideDatabase(context, prefs)
    }
}
