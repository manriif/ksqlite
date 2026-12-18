/*
 * Copyright (C) 2026 Maanrifa Bacar Ali
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ksqlite.kapi.compress

import ksqlite.kapi.buffer.readBytes
import ksqlite.kapi.connection.DatabaseConnection
import ksqlite.kapi.connection.SerializeResult

/**
 * Packs a SQLite database into an outer page-table container database for use with
 * [CompressedPageVfs].
 */
public object CompressedPagePacker {

    public const val DEFAULT_PAGE_SIZE: Int = 8192

    /**
     * Packs [sourceBytes] into [outerDb] using [pageSize]-byte chunks compressed with [codec]
     * and optional [dictionary] (stored in `dicts` under [dictId]).
     */
    public fun pack(
        sourceBytes: ByteArray,
        outerDb: DatabaseConnection,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        codec: PageCodec,
        dictionary: ByteArray? = null,
        dictId: Long = 1L
    ) {
        require(pageSize > 0) { "pageSize must be positive, got $pageSize" }
        val activeDict = dictionary?.takeIf { it.isNotEmpty() }

        outerDb.execute("BEGIN IMMEDIATE;")
        try {
            outerDb.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value BLOB NOT NULL);")
            outerDb.execute("CREATE TABLE IF NOT EXISTS dicts (dict_id INTEGER PRIMARY KEY, data BLOB NOT NULL);")
            outerDb.execute("CREATE TABLE IF NOT EXISTS pages (page_no INTEGER PRIMARY KEY, dict_id INTEGER, data BLOB NOT NULL);")

            outerDb.prepare("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?);").use { metaStmt ->
                metaStmt.parameters.bindString(1, "file_size")
                metaStmt.parameters.bindLong(2, sourceBytes.size.toLong())
                metaStmt.step()
                metaStmt.reset()

                metaStmt.parameters.bindString(1, "page_size")
                metaStmt.parameters.bindLong(2, pageSize.toLong())
                metaStmt.step()
            }

            if (activeDict != null) {
                outerDb.prepare("INSERT OR REPLACE INTO dicts (dict_id, data) VALUES (?, ?);").use { dictStmt ->
                    dictStmt.parameters.bindLong(1, dictId)
                    dictStmt.parameters.bindByteArray(2, activeDict)
                    dictStmt.step()
                }
            }

            val totalPages = (sourceBytes.size + pageSize - 1) / pageSize
            outerDb.prepare("INSERT OR REPLACE INTO pages (page_no, dict_id, data) VALUES (?, ?, ?);").use { pageStmt ->
                for (pageIndex in 0 until totalPages) {
                    val start = pageIndex * pageSize
                    val end = minOf(start + pageSize, sourceBytes.size)
                    val plainPage = sourceBytes.copyOfRange(start, end)
                    val compressedPage = codec.compress(plainPage, activeDict)

                    pageStmt.parameters.bindLong(1, (pageIndex + 1).toLong())
                    if (activeDict != null) {
                        pageStmt.parameters.bindLong(2, dictId)
                    } else {
                        pageStmt.parameters.bindNull(2)
                    }
                    pageStmt.parameters.bindByteArray(3, compressedPage)
                    pageStmt.step()
                    pageStmt.reset()
                }
            }

            outerDb.execute("COMMIT;")
        } catch (t: Throwable) {
            try {
                outerDb.execute("ROLLBACK;")
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    /**
     * Serializes [sourceDb] and packs its raw bytes into [outerDb].
     */
    public fun pack(
        sourceDb: DatabaseConnection,
        outerDb: DatabaseConnection,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        codec: PageCodec,
        dictionary: ByteArray? = null,
        dictId: Long = 1L
    ) {
        val result = sourceDb.serialize()
        val rawBytes = when (result) {
            is SerializeResult.Mutable -> result.buffer.use { it.readBytes() }
            is SerializeResult.Immutable -> result.buffer.readBytes()
            is SerializeResult.Failure -> error("Failed to serialize source database (size=${result.databaseSize})")
        }

        pack(
            sourceBytes = rawBytes,
            outerDb = outerDb,
            pageSize = pageSize,
            codec = codec,
            dictionary = dictionary,
            dictId = dictId
        )
    }
}
