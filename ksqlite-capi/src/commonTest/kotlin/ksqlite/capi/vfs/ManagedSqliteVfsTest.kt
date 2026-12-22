package ksqlite.capi.vfs

import ksqlite.capi.memory.Int32OutputParam
import ksqlite.capi.runSqliteTest
import ksqlite.capi.sqlite3
import ksqlite.capi.sqlite3_close_v2
import ksqlite.capi.sqlite3_finalize
import ksqlite.capi.sqlite3_open_v2
import ksqlite.capi.sqlite3_prepare_v2
import ksqlite.capi.sqlite3_step
import ksqlite.capi.sqlite3_stmt
import ksqlite.capi.sqlite3_vfs_register
import ksqlite.capi.sqlite3_vfs_unregister
import ksqlite.capi.vfs.callbacks.SqliteVfsAccessResult
import ksqlite.capi.vfs.callbacks.SqliteVfsCallbacks
import ksqlite.capi.vfs.callbacks.SqliteVfsFile
import ksqlite.capi.vfs.callbacks.SqliteVfsOpenResult
import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode
import ksqlite.types.vfs.SqliteVfsVersion
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ManagedSqliteVfsTest {

    private class FakeCallbacks : SqliteVfsCallbacks {
        var nextAccessResult: SqliteVfsAccessResult = SqliteVfsAccessResult.Success(false)
        var lastError: Pair<Int, String?>? = null
        var currentTimeInt64Value: Long = 2_460_000L * 86_400_000L
        var currentTimeInt64Called: Boolean = false
        val openedFiles = mutableMapOf<String?, SqliteVfsFile>()

        override fun xOpen(
            name: String?,
            flags: SqliteOpenFlag.Vfs,
            outFlags: (SqliteOpenFlag.Vfs) -> Unit
        ): SqliteVfsOpenResult {
            val file = openedFiles[name]
                ?: return SqliteVfsOpenResult.Failure(SqliteResultCode.CANTOPEN)
            outFlags(flags)
            return SqliteVfsOpenResult.Success(file)
        }

        override fun xDelete(name: String, syncDir: Boolean): SqliteResultCode =
            SqliteResultCode.OK

        override fun xAccess(name: String, flags: SqliteAccessFlag): SqliteVfsAccessResult =
            nextAccessResult

        override fun xFullPathname(name: String): String = name

        override fun xRandomness(size: Int): ByteArray = ByteArray(size)

        override fun xSleep(microseconds: Int): Int = microseconds

        override fun xCurrentTime(): Double = 2_460_000.5

        override fun xGetLastError(maxBytes: Int): Pair<Int, String?>? = lastError

        override fun xCurrentTimeInt64(): Long {
            currentTimeInt64Called = true
            return currentTimeInt64Value
        }
    }

    private class ShortReadFile(private val partialBytes: ByteArray) : SqliteVfsFile {
        var readCalled: Boolean = false
            private set

        override fun xClose(): SqliteResultCode = SqliteResultCode.OK

        override fun xRead(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode {
            readCalled = true
            if (offset < 0L || offset >= partialBytes.size) {
                return SqliteResultCode.IOERR.SHORT_READ
            }
            val available = minOf((partialBytes.size - offset).toInt(), amount)
            partialBytes.copyInto(
                destination = buffer,
                destinationOffset = 0,
                startIndex = offset.toInt(),
                endIndex = offset.toInt() + available
            )
            return if (available < amount) SqliteResultCode.IOERR.SHORT_READ else SqliteResultCode.OK
        }

        override fun xWrite(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode = SqliteResultCode.READONLY
        override fun xTruncate(size: Long): SqliteResultCode = SqliteResultCode.READONLY
        override fun xSync(flags: Int): SqliteResultCode = SqliteResultCode.OK
        override fun xFileSize(): Long = partialBytes.size.toLong()
        override fun xLock(lockType: Int): SqliteResultCode = SqliteResultCode.OK
        override fun xUnlock(lockType: Int): SqliteResultCode = SqliteResultCode.OK
        override fun xCheckReservedLock(): Boolean = false
        override fun xFileControl(op: Int): SqliteResultCode = SqliteResultCode.NOTFOUND
        override fun xSectorSize(): Int = 4096
        override fun xDeviceCharacteristics(): Int = 0
    }

    @Test
    fun vfsVersion2AccessErrorAndShortReadZeroFill() = runSqliteTest {
        val callbacks = FakeCallbacks()
        ManagedSqliteVfs("test_managed_v2", 512, callbacks).use { managed ->
            assertEquals(SqliteVfsVersion.VERSION_2, managed.vfs.iVersion)

            val outRes = Int32OutputParam(-1)
            callbacks.nextAccessResult = SqliteVfsAccessResult.Success(true)
            assertEquals(SqliteResultCode.OK, managed.vfs.xAccess("ok.db", SqliteAccessFlag.EXISTS, outRes))
            assertEquals(1, outRes.value)

            callbacks.nextAccessResult = SqliteVfsAccessResult.Failure(SqliteResultCode.IOERR.ACCESS)
            assertEquals(SqliteResultCode.IOERR.ACCESS, managed.vfs.xAccess("err.db", SqliteAccessFlag.EXISTS, outRes))
            assertEquals(0, outRes.value)

            val vfsAddr = 123456789L
            VfsStates[vfsAddr] = VfsState(callbacks = callbacks, setIoMethodsOnFile = {})
            try {
                var outTime = 0L
                assertEquals(
                    SqliteResultCode.OK.code,
                    vfsCurrentTimeInt64(vfsAddr) { outTime = it }
                )
                assertEquals(callbacks.currentTimeInt64Value, outTime)

                callbacks.lastError = 42 to "disk error"
                var errBytes = ByteArray(0)
                val errCode = vfsGetLastError(vfsAddr, 64) { errBytes = it }
                assertEquals(42, errCode)
                assertEquals("disk error", errBytes.decodeToString())

                var truncatedBytes = ByteArray(0)
                val truncCode = vfsGetLastError(vfsAddr, 5) { truncatedBytes = it }
                assertEquals(42, truncCode)
                assertEquals("disk", truncatedBytes.decodeToString())

                callbacks.lastError = 42 to ""
                var emptyBytes: ByteArray? = null
                val emptyCode = vfsGetLastError(vfsAddr, 64) { emptyBytes = it }
                assertEquals(42, emptyCode)
                assertContentEquals(ByteArray(0), emptyBytes)
            } finally {
                VfsStates.remove(vfsAddr)
            }

            val fileAddress = 987654321L
            OpenFileStates[fileAddress] = ShortReadFile(byteArrayOf(10, 20, 30))
            try {
                var readBuf = ByteArray(0)
                val readRc = ioRead(fileAddress, 8, 0L) { readBuf = it }
                assertEquals(SqliteResultCode.IOERR.SHORT_READ.code, readRc)
                assertContentEquals(byteArrayOf(10, 20, 30, 0, 0, 0, 0, 0), readBuf)
            } finally {
                OpenFileStates.remove(fileAddress)
            }
        }
    }

    @Test
    fun endToEndSqliteReadAndCurrentTimeInt64ThroughRegisteredVfs() = runSqliteTest {
        val callbacks = FakeCallbacks()
        val shortFile = ShortReadFile(byteArrayOf(10, 20, 30))
        val emptyFile = ShortReadFile(ByteArray(0))
        callbacks.openedFiles["short.db"] = shortFile
        callbacks.openedFiles["empty.db"] = emptyFile

        ManagedSqliteVfs("test_managed_e2e", 512, callbacks).use { managed ->
            assertEquals(SqliteResultCode.OK, sqlite3_vfs_register(managed.vfs, 0))
            try {
                // 1. Short-read path through real SQLite header read (xOpen -> xFileSize -> xRead)
                val shortDbOut = sqlite3.OutputParam()
                assertEquals(
                    SqliteResultCode.OK,
                    sqlite3_open_v2("short.db", shortDbOut, SqliteOpenFlag.READONLY, "test_managed_e2e")
                )
                val shortDb = assertNotNull(shortDbOut.value)
                try {
                    val stmtOut = sqlite3_stmt.OutputParam()
                    val prepRc = sqlite3_prepare_v2(shortDb, "SELECT * FROM sqlite_master;", stmtOut)
                    stmtOut.value?.let { stmt ->
                        val _ = sqlite3_step(stmt)
                        assertEquals(SqliteResultCode.OK, sqlite3_finalize(stmt))
                    }
                    assertTrue(prepRc != SqliteResultCode.OK || shortFile.readCalled)
                    assertTrue(shortFile.readCalled, "Expected SQLite to invoke xRead on short.db")
                } finally {
                    assertEquals(SqliteResultCode.OK, sqlite3_close_v2(shortDb))
                }

                // 2. Empty DB path exercising xCurrentTimeInt64 via SELECT CURRENT_TIMESTAMP
                val emptyDbOut = sqlite3.OutputParam()
                assertEquals(
                    SqliteResultCode.OK,
                    sqlite3_open_v2("empty.db", emptyDbOut, SqliteOpenFlag.READONLY, "test_managed_e2e")
                )
                val emptyDb = assertNotNull(emptyDbOut.value)
                try {
                    val stmtOut = sqlite3_stmt.OutputParam()
                    assertEquals(
                        SqliteResultCode.OK,
                        sqlite3_prepare_v2(emptyDb, "SELECT CURRENT_TIMESTAMP;", stmtOut)
                    )
                    val stmt = assertNotNull(stmtOut.value)
                    try {
                        assertEquals(SqliteResultCode.ROW, sqlite3_step(stmt))
                        assertTrue(callbacks.currentTimeInt64Called, "Expected SQLite to invoke xCurrentTimeInt64")
                    } finally {
                        assertEquals(SqliteResultCode.OK, sqlite3_finalize(stmt))
                    }
                } finally {
                    assertEquals(SqliteResultCode.OK, sqlite3_close_v2(emptyDb))
                }
            } finally {
                assertEquals(SqliteResultCode.OK, sqlite3_vfs_unregister(managed.vfs))
            }
        }
    }
}
