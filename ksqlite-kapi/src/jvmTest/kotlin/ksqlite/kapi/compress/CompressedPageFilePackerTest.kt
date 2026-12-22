package ksqlite.kapi.compress

import ksqlite.kapi.SQLite
import ksqlite.types.SqliteOpenFlag
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CompressedPageFilePackerTest {

    @Test
    fun packFileAndReadThroughCompressedPageVfsWithDeflate() {
        val tempDir = Files.createTempDirectory("ksqlite-compressed-vfs-test")
        val sourceFile = tempDir.resolve("source.db")
        val outerFile = tempDir.resolve("source.packed.db")

        val sqlite = SQLite.initialize()
        try {
            val pageSize = 8192

            // 1. Create and populate a real SQLite file on disk
            sqlite.open(sourceFile.toString()).use { sourceDb ->
                sourceDb.execute("PRAGMA page_size = $pageSize;")
                sourceDb.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT NOT NULL);")
                sourceDb.prepare("INSERT INTO items (id, label) VALUES (?, ?);").use { stmt ->
                    for (i in 1..500) {
                        stmt.parameters.bindLong(1, i.toLong())
                        stmt.parameters.bindString(2, "Packed item #$i with repetitive text for compression")
                        stmt.step()
                        stmt.reset()
                    }
                }
            }

            // 2. Pack the on-disk database into an outer page-table SQLite file
            val codec = DeflatePageCodec()
            CompressedPagePacker.packFile(
                sqlite = sqlite,
                sourceFile = sourceFile,
                outerFile = outerFile,
                pageSize = pageSize,
                codec = codec
            )

            assertTrue(Files.size(outerFile) < Files.size(sourceFile))

            // 3. Register CompressedPageVfs using default OS VFS to open outerFile
            val vfsName = "compressed_page_os_vfs"
            val vfs = CompressedPageVfs(
                name = vfsName,
                sqlite = sqlite,
                codec = codec,
                cacheCapacity = 16
            )
            sqlite.virtualFileSystems.register(vfs, makeDefault = false)

            try {
                // 4. Open outerFile through CompressedPageVfs as a read-only database
                sqlite.open(
                    fileName = outerFile.toString(),
                    flags = SqliteOpenFlag.READONLY,
                    vfs = vfsName
                ).use { innerDb ->
                    innerDb.prepare("SELECT COUNT(*) FROM items;").use { countStmt ->
                        val row = assertNotNull(countStmt.step())
                        assertEquals(500L, row.getLong(0))
                    }

                    innerDb.prepare("SELECT label FROM items WHERE id = ?;").use { selectStmt ->
                        selectStmt.parameters.bindLong(1, 321L)
                        val row = assertNotNull(selectStmt.step())
                        assertEquals("Packed item #321 with repetitive text for compression", row.getString(0))
                    }
                }
            } finally {
                sqlite.virtualFileSystems.unregister(vfs)
                vfs.close()
            }
        } finally {
            sqlite.close()
            Files.deleteIfExists(outerFile)
            Files.deleteIfExists(sourceFile)
            Files.deleteIfExists(tempDir)
        }
    }
}
