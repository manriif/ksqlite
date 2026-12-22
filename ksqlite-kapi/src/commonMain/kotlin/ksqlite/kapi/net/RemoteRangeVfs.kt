/*
 * Copyright (C) 2026 Maanrifa Bacar Ali
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ksqlite.kapi.net

import ksqlite.capi.vfs.callbacks.SqliteVfsAccessResult
import ksqlite.kapi.vfs.ManagedVirtualFileSystem
import ksqlite.kapi.vfs.VirtualFile
import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode

/**
 * Read-only [ManagedVirtualFileSystem] that serves SQLite I/O over Network byte-range requests,
 * coalescing small page reads into aligned [chunkSize] fetches cached in an LRU memory cache,
 * with optional single-round-trip open and adaptive sequential read-ahead.
 */
public class RemoteRangeVfs(
    name: String,
    private val client: RemoteRangeClient,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    private val cacheCapacity: Int = DEFAULT_CACHE_CAPACITY,
    private val prefetchFirstChunk: Boolean = true,
    private val maxReadAheadChunks: Int = DEFAULT_MAX_READ_AHEAD_CHUNKS
) : ManagedVirtualFileSystem(name = name) {

    init {
        require(chunkSize > 0) { "chunkSize must be positive, got $chunkSize" }
        require(cacheCapacity >= 0) { "cacheCapacity must be non-negative, got $cacheCapacity" }
        require(maxReadAheadChunks >= 1) { "maxReadAheadChunks must be >= 1, got $maxReadAheadChunks" }
    }

    override fun accessResult(name: String, flags: SqliteAccessFlag): SqliteVfsAccessResult {
        if (name.endsWith("-journal") || name.endsWith("-wal") || name.endsWith("-shm")) {
            return SqliteVfsAccessResult.Success(false)
        }
        if (flags == SqliteAccessFlag.READWRITE) {
            return SqliteVfsAccessResult.Success(false)
        }
        return try {
            SqliteVfsAccessResult.Success(client.contentLength(name) >= 0L)
        } catch (_: Throwable) {
            SqliteVfsAccessResult.Failure(SqliteResultCode.IOERR.ACCESS)
        }
    }

    override fun open(
        fileName: String?,
        flags: SqliteOpenFlag.Vfs
    ): VirtualFile {
        val url = requireNotNull(fileName) { "Remote URI (fileName) must not be null" }

        val firstOpen = if (prefetchFirstChunk && cacheCapacity > 0) {
            client.openWithFirstChunk(url, chunkSize)
        } else null

        val totalSize: Long
        val initialChunk: ByteArray?
        if (firstOpen != null) {
            totalSize = firstOpen.first
            initialChunk = firstOpen.second
        } else {
            totalSize = client.contentLength(url)
            initialChunk = null
        }
        require(totalSize >= 0L) { "Invalid remote content length for $url: $totalSize" }

        return RemoteRangeFile(
            url = url,
            totalSize = totalSize,
            client = client,
            chunkSize = chunkSize,
            cacheCapacity = cacheCapacity,
            prefetchFirstChunk = prefetchFirstChunk,
            maxReadAheadChunks = maxReadAheadChunks,
            initialChunk = initialChunk
        )
    }

    private class RemoteRangeFile(
        private val url: String,
        private val totalSize: Long,
        private val client: RemoteRangeClient,
        private val chunkSize: Int,
        private val cacheCapacity: Int,
        prefetchFirstChunk: Boolean,
        private val maxReadAheadChunks: Int,
        initialChunk: ByteArray?
    ) : VirtualFile {

        private val chunkCache = LinkedHashMap<Long, ByteArray>()
        private var lastChunkIndex: Long = -1L
        private var readAheadChunks: Int = 1

        init {
            if (initialChunk != null && initialChunk.isNotEmpty() && cacheCapacity > 0) {
                putInCache(0L, initialChunk)
                lastChunkIndex = 0L
            } else if (prefetchFirstChunk && totalSize > 0L && cacheCapacity > 0) {
                val _ = getOrFetchChunk(0L)
            }
        }

        override fun fileSize(): Long = totalSize

        override fun read(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode {
            if (amount <= 0) return SqliteResultCode.OK
            if (offset < 0L || offset >= totalSize) {
                buffer.fill(0, 0, minOf(amount, buffer.size))
                return SqliteResultCode.IOERR.SHORT_READ
            }

            val isShortRead = offset + amount > totalSize
            var bytesRemaining = minOf(amount.toLong(), totalSize - offset).toInt()
            var destOffset = 0
            var currentOffset = offset

            while (bytesRemaining > 0) {
                val chunkIndex = currentOffset / chunkSize
                val inChunkOffset = (currentOffset % chunkSize).toInt()

                val chunk = getOrFetchChunk(chunkIndex) ?: return SqliteResultCode.IOERR.READ
                val available = chunk.size - inChunkOffset
                if (available <= 0) {
                    buffer.fill(0, destOffset, minOf(amount, buffer.size))
                    return SqliteResultCode.IOERR.SHORT_READ
                }

                val toCopy = minOf(bytesRemaining, available)
                chunk.copyInto(
                    destination = buffer,
                    destinationOffset = destOffset,
                    startIndex = inChunkOffset,
                    endIndex = inChunkOffset + toCopy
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

        private fun getOrFetchChunk(chunkIndex: Long): ByteArray? {
            if (cacheCapacity > 0) {
                val cached = chunkCache.remove(chunkIndex)
                if (cached != null) {
                    chunkCache[chunkIndex] = cached
                    if (chunkIndex != lastChunkIndex && chunkIndex != lastChunkIndex + 1L) {
                        readAheadChunks = 1
                    }
                    lastChunkIndex = chunkIndex
                    return cached
                }
            }

            val fetchCount = if (chunkIndex == lastChunkIndex + 1L && cacheCapacity > 1) {
                readAheadChunks = (readAheadChunks * 2).coerceAtMost(maxReadAheadChunks)
                readAheadChunks.coerceAtMost(cacheCapacity)
            } else {
                readAheadChunks = 1
                1
            }

            val startInclusive = chunkIndex * chunkSize
            if (startInclusive >= totalSize) return null
            val endInclusive = minOf(startInclusive + fetchCount.toLong() * chunkSize - 1L, totalSize - 1L)

            val data = try {
                client.readRange(url, startInclusive, endInclusive)
            } catch (_: Throwable) {
                return null
            }

            val firstChunkEnd = minOf(chunkSize.toLong(), totalSize - startInclusive).toInt()
            if (data.size < firstChunkEnd) return null

            var firstChunk: ByteArray? = null
            var offsetInData = 0
            var idx = chunkIndex
            while (offsetInData < data.size) {
                val sliceLen = minOf(chunkSize, data.size - offsetInData)
                val slice = if (offsetInData == 0 && sliceLen == data.size) {
                    data
                } else {
                    data.copyOfRange(offsetInData, offsetInData + sliceLen)
                }
                if (idx == chunkIndex) {
                    firstChunk = slice
                }
                if (cacheCapacity > 0) {
                    putInCache(idx, slice)
                }
                offsetInData += sliceLen
                idx++
            }

            lastChunkIndex = chunkIndex
            return firstChunk
        }

        private fun putInCache(chunkIndex: Long, data: ByteArray) {
            chunkCache.remove(chunkIndex)
            if (chunkCache.size >= cacheCapacity) {
                val oldestKey = chunkCache.entries.first().key
                chunkCache.remove(oldestKey)
            }
            chunkCache[chunkIndex] = data
        }

        override fun close(): SqliteResultCode {
            chunkCache.clear()
            return SqliteResultCode.OK
        }
    }

    public companion object {
        public const val DEFAULT_CHUNK_SIZE: Int = 64 * 1024 // 64 KiB aligned reads
        public const val DEFAULT_CACHE_CAPACITY: Int = 32    // 2 MiB default RAM cache
        public const val DEFAULT_MAX_READ_AHEAD_CHUNKS: Int = 8
    }
}
