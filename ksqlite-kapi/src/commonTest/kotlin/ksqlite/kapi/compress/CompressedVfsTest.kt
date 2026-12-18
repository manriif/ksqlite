package ksqlite.kapi.compress

import ksqlite.kapi.SQLite
import ksqlite.types.SqliteOpenFlag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CompressedVfsTest {

    @Test
    fun readOnlyCompressedPageVfsServesQueriesAndCachesPages() {
        val sqlite = SQLite.initialize()
        try {
            val pageSize = 4096
            val codec = CountingFakeCodec()

            // 1. Build a source database in memory and pack it into an outer SQLite database
            val outerDb = sqlite.open(":memory:")
            sqlite.open(":memory:").use { sourceDb ->
                sourceDb.execute("PRAGMA page_size = $pageSize;")
                sourceDb.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT NOT NULL);")
                sourceDb.prepare("INSERT INTO items (id, label) VALUES (?, ?);").use { stmt ->
                    for (i in 1..200) {
                        stmt.parameters.bindLong(1, i.toLong())
                        stmt.parameters.bindString(2, "Compressed item #$i")
                        stmt.step()
                        stmt.reset()
                    }
                }
                CompressedPagePacker.pack(
                    sourceDb = sourceDb,
                    outerDb = outerDb,
                    pageSize = pageSize,
                    codec = codec
                )
            }

            // 2. Register CompressedPageVfs backed by the outer in-memory database
            val vfsName = "kotlin_compressed_ro"
            val compressedVfs = CompressedPageVfs(
                name = vfsName,
                codec = codec,
                cacheCapacity = 32,
                ownsOuterConnection = false,
                outerOpener = { outerDb }
            )
            sqlite.virtualFileSystems.register(compressedVfs, makeDefault = false)

            // 3. Open the inner database read-only through CompressedPageVfs and query it
            try {
                sqlite.open(
                    fileName = "virtual_packed.db",
                    flags = SqliteOpenFlag.READONLY,
                    vfs = vfsName,
                ).use { innerDb ->
                    innerDb.prepare("SELECT COUNT(*) FROM items;").use { countStmt ->
                        val row = assertNotNull(countStmt.step())
                        assertEquals(200L, row.getLong(0))
                    }

                    val decompressAfterCount = codec.decompressCount

                    innerDb.prepare("SELECT label FROM items WHERE id = ?;").use { selectStmt ->
                        selectStmt.parameters.bindLong(1, 142L)
                        val row = assertNotNull(selectStmt.step())
                        assertEquals("Compressed item #142", row.getString(0))
                    }

                    // Querying again should hit the in-memory page LRU cache without extra decompressions
                    val decompressBeforeRepeat = codec.decompressCount
                    innerDb.prepare("SELECT label FROM items WHERE id = ?;").use { selectStmt ->
                        selectStmt.parameters.bindLong(1, 142L)
                        val row = assertNotNull(selectStmt.step())
                        assertEquals("Compressed item #142", row.getString(0))
                    }
                    assertTrue(decompressAfterCount > 0)
                    assertEquals(decompressBeforeRepeat, codec.decompressCount)
                }
            } finally {
                sqlite.virtualFileSystems.unregister(compressedVfs)
                compressedVfs.close()
                outerDb.close()
            }
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun dictionaryBackedOuterTableDecompressesImplicitly() {
        val sqlite = SQLite.initialize()
        try {
            val pageSize = 4096
            val codec = CountingFakeCodec()
            val dictionary = byteArrayOf(0x3C, 0x11, 0x22)
            val outerDb = sqlite.open(":memory:")

            sqlite.open(":memory:").use { sourceDb ->
                sourceDb.execute("PRAGMA page_size = $pageSize;")
                sourceDb.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT NOT NULL);")
                sourceDb.execute("INSERT INTO items (id, label) VALUES (1, 'Dict item #1');")
                CompressedPagePacker.pack(
                    sourceDb = sourceDb,
                    outerDb = outerDb,
                    pageSize = pageSize,
                    codec = codec,
                    dictionary = dictionary,
                    dictId = 7L
                )
            }

            val vfsName = "kotlin_compressed_dict_ro"
            val compressedVfs = CompressedPageVfs(
                name = vfsName,
                codec = codec,
                cacheCapacity = 16,
                ownsOuterConnection = false,
                outerOpener = { outerDb }
            )
            sqlite.virtualFileSystems.register(compressedVfs, makeDefault = false)
            try {
                sqlite.open(
                    fileName = "virtual_dict_packed.db",
                    flags = SqliteOpenFlag.READONLY,
                    vfs = vfsName
                ).use { innerDb ->
                    innerDb.prepare("SELECT label FROM items WHERE id = 1;").use { stmt ->
                        val row = assertNotNull(stmt.step())
                        assertEquals("Dict item #1", row.getString(0))
                    }
                }
            } finally {
                sqlite.virtualFileSystems.unregister(compressedVfs)
                compressedVfs.close()
                outerDb.close()
            }
        } finally {
            sqlite.close()
        }
    }
}

private class CountingFakeCodec : PageCodec {
    private val magic: Byte = 0x5A
    var decompressCount: Int = 0
        private set

    override fun compress(input: ByteArray, dictionary: ByteArray?): ByteArray =
        ByteArray(input.size + 1).also { out ->
            out[0] = magic
            val xorKey = dictionary?.firstOrNull()?.toInt() ?: 0
            for (i in input.indices) {
                out[i + 1] = (input[i].toInt() xor xorKey).toByte()
            }
        }

    override fun decompress(input: ByteArray, dictionary: ByteArray?): ByteArray {
        require(input.isNotEmpty() && input[0] == magic) { "Invalid compressed block header" }
        decompressCount++
        val xorKey = dictionary?.firstOrNull()?.toInt() ?: 0
        return ByteArray(input.size - 1) { i ->
            (input[i + 1].toInt() xor xorKey).toByte()
        }
    }
}
