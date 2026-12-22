package ksqlite.kapi.vfs

import ksqlite.capi.vfs.callbacks.SqliteVfsAccessResult
import ksqlite.kapi.SQLiteException
import ksqlite.kapi.compress.CompressedPageVfs
import ksqlite.kapi.compress.PageCodec
import ksqlite.kapi.net.RemoteRangeClient
import ksqlite.kapi.net.RemoteRangeVfs
import ksqlite.kapi.runSqliteTest
import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ManagedVirtualFileSystemTest {

    @Test
    fun openExceptionsPreserveSqliteResultCodeAndFallbackToCantOpen() = runSqliteTest { sqlite ->
        val vfs = object : ManagedVirtualFileSystem("test_open_exc_vfs") {
            override fun open(fileName: String?, flags: SqliteOpenFlag.Vfs): VirtualFile {
                when (fileName) {
                    "perm.db" -> throw SQLiteException(SqliteResultCode.PERM, "permission denied")
                    else -> throw IllegalStateException("unexpected failure")
                }
            }
        }

        sqlite.virtualFileSystems.register(vfs, makeDefault = false)
        try {
            val permEx = assertFailsWith<SQLiteException> {
                sqlite.open("perm.db", SqliteOpenFlag.READONLY, "test_open_exc_vfs")
            }
            assertEquals(SqliteResultCode.PERM, permEx.result)

            val otherEx = assertFailsWith<SQLiteException> {
                sqlite.open("other.db", SqliteOpenFlag.READONLY, "test_open_exc_vfs")
            }
            assertEquals(SqliteResultCode.CANTOPEN, otherEx.result)
        } finally {
            sqlite.virtualFileSystems.unregister(vfs)
            vfs.close()
        }
    }

    @Test
    fun remoteRangeAndCompressedVfsAccessChecksHandleSidecarsAndErrors() = runSqliteTest { sqlite ->
        val remoteVfs = RemoteRangeVfs(
            name = "test_remote_access_vfs",
            client = object : RemoteRangeClient {
                override fun contentLength(uri: String): Long = when (uri) {
                    "https://example.com/ok.db" -> 4096L
                    "https://example.com/err.db" -> error("network down")
                    else -> -1L
                }

                override fun readRange(uri: String, startInclusive: Long, endInclusive: Long): ByteArray = ByteArray(0)
            }
        )
        val compressedVfs = CompressedPageVfs(
            name = "test_compressed_access_vfs",
            sqlite = sqlite,
            codec = object : PageCodec {
                override fun compress(input: ByteArray, dictionary: ByteArray?): ByteArray = input
                override fun decompress(input: ByteArray, dictionary: ByteArray?): ByteArray = input
            }
        )

        try {
            val walRes = assertIs<SqliteVfsAccessResult.Success>(
                remoteVfs.accessResult("https://example.com/ok.db-wal", SqliteAccessFlag.EXISTS)
            )
            assertFalse(walRes.accessible)

            val rwRes = assertIs<SqliteVfsAccessResult.Success>(
                remoteVfs.accessResult("https://example.com/ok.db", SqliteAccessFlag.READWRITE)
            )
            assertFalse(rwRes.accessible)

            val okRes = assertIs<SqliteVfsAccessResult.Success>(
                remoteVfs.accessResult("https://example.com/ok.db", SqliteAccessFlag.EXISTS)
            )
            assertTrue(okRes.accessible)

            val errRes = assertIs<SqliteVfsAccessResult.Failure>(
                remoteVfs.accessResult("https://example.com/err.db", SqliteAccessFlag.EXISTS)
            )
            assertEquals(SqliteResultCode.IOERR.ACCESS, errRes.code)

            val cWalRes = assertIs<SqliteVfsAccessResult.Success>(
                compressedVfs.accessResult("test.db-journal", SqliteAccessFlag.EXISTS)
            )
            assertFalse(cWalRes.accessible)

            val cOkRes = assertIs<SqliteVfsAccessResult.Success>(
                compressedVfs.accessResult("test.db", SqliteAccessFlag.EXISTS)
            )
            assertTrue(cOkRes.accessible)
        } finally {
            remoteVfs.close()
            compressedVfs.close()
        }
    }
}
