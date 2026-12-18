/*
 * Copyright (C) 2026 Maanrifa Bacar Ali
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://apache.org
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ksqlite.kapi.net

import ksqlite.kapi.SQLite
import ksqlite.kapi.buffer.readBytes
import ksqlite.kapi.compress.CompressedPagePacker
import ksqlite.kapi.compress.CompressedPageVfs
import ksqlite.kapi.compress.PageCodec
import ksqlite.kapi.connection.DatabaseConnection
import ksqlite.kapi.connection.SerializeResult
import ksqlite.kapi.vfs.ManagedVirtualFileSystem
import ksqlite.kapi.vfs.VirtualFile
import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode
import ksqlite.types.cipher.SqliteMcCodecType
import ksqlite.types.cipher.SqliteMcConfigParamPrefix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HttpsEncryptedCompressedVfsTest {

    @Test
    fun readOnlyQueriesWorkOverHttpsWithEncryptionAndCompression() {
        val sqlite = SQLite.initialize()
        val codec = XorTestCodec(keyByte = 0x5A) // Pure commonTest PageCodec
        val encryptionKey = "test-secret-key".encodeToByteArray()

        val memVfsName = "test_in_memory_rw_vfs"
        val memVfs = InMemoryWritableVfs(memVfsName)
        sqlite.virtualFileSystems.register(memVfs, makeDefault = false)

        try {
            val registeredMemVfs = requireNotNull(sqlite.virtualFileSystems.find(memVfsName))
            val localCipherVfs = sqlite.ciphers.virtualFileSystems.create(
                registeredMemVfs,
                makeDefault = false
            )

            // 1. Build a simple source database and serialize its raw bytes
            val rawInnerBytes = sqlite.open(":memory:").use { sourceDb ->
                sourceDb.execute("CREATE TABLE notes (id INTEGER PRIMARY KEY, title TEXT NOT NULL);")
                sourceDb.prepare("INSERT INTO notes (id, title) VALUES (?, ?);").use { stmt ->
                    for (i in 1..50) {
                        stmt.parameters.bindLong(1, i.toLong())
                        stmt.parameters.bindString(2, "Note #$i")
                        stmt.step()
                        stmt.reset()
                    }
                }
                sourceDb.serialize().toByteArray()
            }

            // 2. Pack the inner DB into an encrypted outer SQLite container backed by InMemoryWritableVfs
            // (simulating the file hosted on an HTTPS server)
            try {
                sqlite.open(
                    fileName = "outer_encrypted.db",
                    flags = SqliteOpenFlag.READWRITE or SqliteOpenFlag.CREATE,
                    vfs = localCipherVfs.zName
                ).use { outerDb ->
                    configureChaCha20(outerDb, encryptionKey)
                    CompressedPagePacker.pack(
                        sourceBytes = rawInnerBytes,
                        outerDb = outerDb,
                        pageSize = 4096,
                        codec = codec
                    )
                }
            } finally {
                localCipherVfs.close()
            }
            val hostedOuterBytes = memVfs.bytes("outer_encrypted.db")

            // 3. Wire up RemoteRangeVfs backed by an in-memory HTTP Range mock
            val remoteUri = "https://example.com"
            val rangeRequests = mutableListOf<LongRange>()
            val mockHttpClient = RemoteRangeClient(
                contentLength = { uri ->
                    assertEquals(remoteUri, uri)
                    hostedOuterBytes.size.toLong()
                },
                readRange = { uri, startInclusive, endInclusive ->
                    assertEquals(remoteUri, uri)
                    rangeRequests.add(startInclusive..endInclusive)
                    hostedOuterBytes.copyOfRange(
                        fromIndex = startInclusive.toInt(),
                        toIndex = (endInclusive + 1L).toInt()
                    )
                }
            )

            val httpsVfsName = "test_https_vfs"
            val httpsVfs = RemoteRangeVfs(
                name = httpsVfsName,
                client = mockHttpClient,
                chunkSize = 4096,
                cacheCapacity = 16
            )
            sqlite.virtualFileSystems.register(httpsVfs, makeDefault = false)

            try {
                val registeredHttpsVfs = requireNotNull(sqlite.virtualFileSystems.find(httpsVfsName))
                val remoteCipherVfs = sqlite.ciphers.virtualFileSystems.create(
                    registeredHttpsVfs,
                    makeDefault = false
                )

                val compressedVfsName = "test_https_encrypted_compressed_vfs"
                val compressedVfs = CompressedPageVfs(
                    name = compressedVfsName,
                    codec = codec,
                    cacheCapacity = 16,
                    ownsOuterConnection = true,
                    outerOpener = { uri ->
                        val targetUri = requireNotNull(uri)
                        sqlite.open(
                            fileName = targetUri,
                            flags = SqliteOpenFlag.READONLY,
                            vfs = remoteCipherVfs.zName
                        ).also { outerDb ->
                            configureChaCha20(outerDb, encryptionKey)
                        }
                    }
                )
                sqlite.virtualFileSystems.register(compressedVfs, makeDefault = false)

                try {
                    // 4. Open the inner DB over the full stack (HTTPS -> ChaCha20 -> CompressedPageVfs)
                    sqlite.open(
                        fileName = remoteUri,
                        flags = SqliteOpenFlag.READONLY,
                        vfs = compressedVfsName
                    ).use { innerDb ->
                        innerDb.prepare("SELECT COUNT(*) FROM notes;").use { countStmt ->
                            val row = assertNotNull(countStmt.step())
                            assertEquals(50L, row.getLong(0))
                        }

                        innerDb.prepare("SELECT title FROM notes WHERE id = ?;").use { selectStmt ->
                            selectStmt.parameters.bindLong(1, 37L)
                            val row = assertNotNull(selectStmt.step())
                            assertEquals("Note #37", row.getString(0))
                        }
                    }

                    // Verify HTTP range requests were actually served via RemoteRangeVfs
                    assertTrue(rangeRequests.isNotEmpty(), "Expected HTTP Range requests to be issued")
                } finally {
                    sqlite.virtualFileSystems.unregister(compressedVfs)
                    compressedVfs.close()
                    remoteCipherVfs.close()
                }
            } finally {
                sqlite.virtualFileSystems.unregister(httpsVfs)
                httpsVfs.close()
            }
        } finally {
            sqlite.virtualFileSystems.unregister(memVfs)
            memVfs.close()
            sqlite.close()
        }
    }

    private fun configureChaCha20(db: DatabaseConnection, key: ByteArray) {
        db.cipherConfig.setCipher(
            SqliteMcCodecType.CHACHA20,
            SqliteMcConfigParamPrefix.None
        )
        db.setKey(key)
    }

    private fun SerializeResult.toByteArray(): ByteArray = when (this) {
        is SerializeResult.Mutable -> buffer.use { it.readBytes() }
        is SerializeResult.Immutable -> buffer.readBytes()
        is SerializeResult.Failure -> error("Failed to serialize database (size=$databaseSize)")
    }

    private class XorTestCodec(private val keyByte: Byte) : PageCodec {
        override fun compress(input: ByteArray, dictionary: ByteArray?): ByteArray =
            ByteArray(input.size) { i -> (input[i].toInt() xor keyByte.toInt()).toByte() }

        override fun decompress(input: ByteArray, dictionary: ByteArray?): ByteArray =
            compress(input, dictionary)
    }

    private class InMemoryWritableVfs(name: String) : ManagedVirtualFileSystem(name = name) {
        private val files = mutableMapOf<String, ByteArray>()

        fun bytes(name: String): ByteArray = files[name] ?: ByteArray(0)

        override fun access(name: String, flags: SqliteAccessFlag): Boolean = name in files

        override fun delete(name: String, syncDir: Boolean): SqliteResultCode =
            if (files.remove(name) != null) SqliteResultCode.OK else SqliteResultCode.IOERR.DELETE_NOENT

        override fun open(fileName: String?, flags: SqliteOpenFlag.Vfs): VirtualFile {
            val key = fileName ?: "__temp__"
            if (key !in files) files[key] = ByteArray(0)
            return object : VirtualFile {
                override fun fileSize(): Long = (files[key] ?: ByteArray(0)).size.toLong()

                override fun read(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode {
                    val data = files[key] ?: return SqliteResultCode.IOERR.READ
                    val off = offset.toInt()
                    if (off < 0 || off + amount > data.size) return SqliteResultCode.IOERR.SHORT_READ
                    data.copyInto(buffer, destinationOffset = 0, startIndex = off, endIndex = off + amount)
                    return SqliteResultCode.OK
                }

                override fun write(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode {
                    val off = offset.toInt()
                    val required = off + amount
                    var data = files[key] ?: ByteArray(0)
                    if (required > data.size) {
                        data = data.copyOf(required)
                    }
                    buffer.copyInto(data, destinationOffset = off, startIndex = 0, endIndex = amount)
                    files[key] = data
                    return SqliteResultCode.OK
                }

                override fun truncate(size: Long): SqliteResultCode {
                    val newSize = size.toInt()
                    val data = files[key] ?: ByteArray(0)
                    files[key] = if (newSize < data.size) data.copyOf(newSize) else data
                    return SqliteResultCode.OK
                }

                override fun sync(flags: Int): SqliteResultCode = SqliteResultCode.OK
                override fun close(): SqliteResultCode = SqliteResultCode.OK
            }
        }
    }
}
