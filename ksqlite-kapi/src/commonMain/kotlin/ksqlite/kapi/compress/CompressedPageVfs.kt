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

import ksqlite.capi.vfs.callbacks.SqliteVfsAccessResult
import ksqlite.kapi.SQLite
import ksqlite.kapi.connection.DatabaseConnection
import ksqlite.kapi.statement.PreparedStatement
import ksqlite.kapi.vfs.ManagedVirtualFileSystem
import ksqlite.kapi.vfs.VirtualFile
import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteDataType
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode

/**
 * Read-only [ManagedVirtualFileSystem] that serves SQLite pages from an outer SQLite database
 * containing `meta` (`file_size`, `page_size`) and `pages` (`page_no`, `data`), decompressing each
 * page on demand with [codec] and caching recently accessed pages in an in-memory LRU cache.
 */
public class CompressedPageVfs(
    name: String,
    private val codec: PageCodec,
    private val cacheCapacity: Int = DEFAULT_CACHE_CAPACITY,
    private val ownsOuterConnection: Boolean = true,
    private val outerOpener: (fileName: String?) -> DatabaseConnection
) : ManagedVirtualFileSystem(name = name) {

    /**
     * Convenience constructor that opens the outer database file via [sqlite] using [outerVfs]
     * (or the default OS VFS when `null`).
     */
    public constructor(
        name: String,
        sqlite: SQLite,
        codec: PageCodec,
        cacheCapacity: Int = DEFAULT_CACHE_CAPACITY,
        outerVfs: String? = null
    ) : this(
        name = name,
        codec = codec,
        cacheCapacity = cacheCapacity,
        ownsOuterConnection = true,
        outerOpener = { fileName ->
            val path = requireNotNull(fileName) { "Outer database fileName must not be null" }
            sqlite.open(
                fileName = path,
                flags = SqliteOpenFlag.READONLY,
                vfs = outerVfs
            )
        }
    )

    init {
        require(cacheCapacity >= 0) { "cacheCapacity must be non-negative, got $cacheCapacity" }
    }

    override fun accessResult(name: String, flags: SqliteAccessFlag): SqliteVfsAccessResult {
        if (name.endsWith("-journal") || name.endsWith("-wal") || name.endsWith("-shm")) {
            return SqliteVfsAccessResult.Success(false)
        }
        return SqliteVfsAccessResult.Success(flags != SqliteAccessFlag.READWRITE)
    }

    override fun open(
        fileName: String?,
        flags: SqliteOpenFlag.Vfs
    ): VirtualFile {
        val outerDb = outerOpener(fileName)
        var pageQuery: PreparedStatement? = null
        try {
            val fileSize = outerDb.prepare("SELECT value FROM meta WHERE key = 'file_size';").use {
                checkNotNull(it.step()) { "Missing 'file_size' entry in meta table" }.getLong(0)
            }
            val pageSize = outerDb.prepare("SELECT value FROM meta WHERE key = 'page_size';").use {
                checkNotNull(it.step()) { "Missing 'page_size' entry in meta table" }.getLong(0).toInt()
            }
            require(pageSize > 0) { "Invalid page_size in meta table: $pageSize" }

            val dicts = loadDictionaries(outerDb)
            val fallbackDict = loadMetaDictionary(outerDb)
            val hasDictIdColumn = pagesHasDictIdColumn(outerDb)

            pageQuery = if (hasDictIdColumn) {
                outerDb.prepare("SELECT dict_id, data FROM pages WHERE page_no = ?;")
            } else {
                outerDb.prepare("SELECT data FROM pages WHERE page_no = ?;")
            }

            return CompressedPageFile(
                outerDb = outerDb,
                ownsOuterConnection = ownsOuterConnection,
                fileSize = fileSize,
                pageSize = pageSize,
                pageQuery = pageQuery,
                hasDictIdColumn = hasDictIdColumn,
                dicts = dicts,
                fallbackDict = fallbackDict,
                codec = codec,
                cacheCapacity = cacheCapacity
            )
        } catch (t: Throwable) {
            try {
                pageQuery?.close()
            } catch (_: Throwable) {
            }
            if (ownsOuterConnection) {
                try {
                    outerDb.close()
                } catch (_: Throwable) {
                }
            }
            throw t
        }
    }

    private fun loadDictionaries(outerDb: DatabaseConnection): Map<Long, ByteArray> {
        val hasDictsTable = outerDb.prepare(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'dicts';"
        ).use { it.step() != null }
        if (!hasDictsTable) return emptyMap()

        return buildMap {
            outerDb.prepare("SELECT dict_id, data FROM dicts;").use { stmt ->
                while (true) {
                    val row = stmt.step() ?: break
                    val dictId = row.getLong(0)
                    val data = row.getByteArray(1)
                    if (data != null && data.isNotEmpty()) {
                        put(dictId, data)
                    }
                }
            }
        }
    }

    private fun loadMetaDictionary(outerDb: DatabaseConnection): ByteArray? =
        outerDb.prepare("SELECT value FROM meta WHERE key = 'dictionary';").use { stmt ->
            val row = stmt.step() ?: return null
            if (row.getType(0) == SqliteDataType.BLOB) {
                row.getByteArray(0)?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }

    private fun pagesHasDictIdColumn(outerDb: DatabaseConnection): Boolean =
        outerDb.prepare("PRAGMA table_info(pages);").use { stmt ->
            while (true) {
                val row = stmt.step() ?: return false
                if (row.getString(1) == "dict_id") return true
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

    private class CompressedPageFile(
        private val outerDb: DatabaseConnection,
        private val ownsOuterConnection: Boolean,
        private val fileSize: Long,
        private val pageSize: Int,
        private val pageQuery: ksqlite.kapi.statement.PreparedStatement,
        private val hasDictIdColumn: Boolean,
        private val dicts: Map<Long, ByteArray>,
        private val fallbackDict: ByteArray?,
        private val codec: PageCodec,
        private val cacheCapacity: Int
    ) : VirtualFile {

        private val cache = LinkedHashMap<Long, ByteArray>()

        override fun fileSize(): Long = fileSize

        override fun read(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode {
            if (amount <= 0) return SqliteResultCode.OK
            if (offset < 0L || offset >= fileSize) {
                buffer.fill(0, 0, minOf(amount, buffer.size))
                return SqliteResultCode.IOERR.SHORT_READ
            }

            val isShortRead = offset + amount > fileSize
            var bytesRemaining = minOf(amount.toLong(), fileSize - offset).toInt()
            var destOffset = 0
            var currentOffset = offset

            while (bytesRemaining > 0) {
                val pageNo = (currentOffset / pageSize) + 1
                val inPageOffset = (currentOffset % pageSize).toInt()

                val plainPage = getOrLoadPage(pageNo)
                if (plainPage == null) {
                    buffer.fill(0, destOffset, minOf(amount, buffer.size))
                    return SqliteResultCode.IOERR.READ
                }
                val available = plainPage.size - inPageOffset
                if (available <= 0) {
                    buffer.fill(0, destOffset, minOf(amount, buffer.size))
                    return SqliteResultCode.IOERR.READ
                }

                val toCopy = minOf(bytesRemaining, available)
                plainPage.copyInto(
                    destination = buffer,
                    destinationOffset = destOffset,
                    startIndex = inPageOffset,
                    endIndex = inPageOffset + toCopy
                )

                bytesRemaining -= toCopy
                destOffset += toCopy
                currentOffset += toCopy
            }

            if (isShortRead) {
                buffer.fill(0, destOffset, minOf(amount, buffer.size))
                return SqliteResultCode.IOERR.SHORT_READ
            }

            return SqliteResultCode.OK
        }

        private fun getOrLoadPage(pageNo: Long): ByteArray? {
            if (cacheCapacity > 0) {
                val cached = cache.remove(pageNo)
                if (cached != null) {
                    cache[pageNo] = cached
                    return cached
                }
            }

            val plain = try {
                pageQuery.reset()
                pageQuery.parameters.bindLong(1, pageNo)
                val row = pageQuery.step() ?: return null
                if (hasDictIdColumn) {
                    val dict = if (row.getType(0) == SqliteDataType.NULL) {
                        null
                    } else {
                        dicts[row.getLong(0)] ?: fallbackDict
                    }
                    val compressed = row.getByteArray(1) ?: return null
                    codec.decompress(compressed, dict)
                } else {
                    val compressed = row.getByteArray(0) ?: return null
                    codec.decompress(compressed, fallbackDict)
                }
            } catch (_: Throwable) {
                return null
            }

            if (cacheCapacity > 0) {
                if (cache.size >= cacheCapacity) {
                    val oldestKey = cache.entries.first().key
                    cache.remove(oldestKey)
                }
                cache[pageNo] = plain
            }

            return plain
        }

        override fun close(): SqliteResultCode {
            cache.clear()
            pageQuery.close()
            if (ownsOuterConnection) {
                outerDb.close()
            }
            return SqliteResultCode.OK
        }
    }

    public companion object {
        public const val DEFAULT_CACHE_CAPACITY: Int = 64
    }
}
