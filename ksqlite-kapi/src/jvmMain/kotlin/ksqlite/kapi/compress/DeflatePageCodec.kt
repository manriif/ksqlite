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

import ksqlite.kapi.SQLite
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * JVM [PageCodec] backed by `java.util.zip` [Deflater] and [Inflater].
 */
public class DeflatePageCodec(
    private val level: Int = Deflater.DEFAULT_COMPRESSION,
    private val maxPoolSize: Int = 8
) : PageCodec, AutoCloseable {

    private class DeflaterSlot(level: Int) {
        val deflater = Deflater(level)
        val buffer = ByteArray(4096)
    }

    private class InflaterSlot {
        val inflater = Inflater()
        val buffer = ByteArray(4096)
    }

    private val deflaterPool = ArrayDeque<DeflaterSlot>(maxPoolSize)
    private val inflaterPool = ArrayDeque<InflaterSlot>(maxPoolSize)
    private val lock = Any()
    @Volatile private var closed = false

    private inline fun <T> withDeflater(block: (Deflater, ByteArray) -> T): T {
        val slot = synchronized(lock) { deflaterPool.removeLastOrNull() } ?: DeflaterSlot(level)
        try {
            slot.deflater.reset()
            return block(slot.deflater, slot.buffer)
        } finally {
            val returned = synchronized(lock) {
                if (!closed && deflaterPool.size < maxPoolSize) {
                    deflaterPool.addLast(slot)
                    true
                } else {
                    false
                }
            }
            if (!returned) slot.deflater.end()
        }
    }

    private inline fun <T> withInflater(block: (Inflater, ByteArray) -> T): T {
        val slot = synchronized(lock) { inflaterPool.removeLastOrNull() } ?: InflaterSlot()
        try {
            slot.inflater.reset()
            return block(slot.inflater, slot.buffer)
        } finally {
            val returned = synchronized(lock) {
                if (!closed && inflaterPool.size < maxPoolSize) {
                    inflaterPool.addLast(slot)
                    true
                } else {
                    false
                }
            }
            if (!returned) slot.inflater.end()
        }
    }

    override fun compress(input: ByteArray, dictionary: ByteArray?): ByteArray =
        withDeflater { deflater, buffer ->
            if (dictionary != null && dictionary.isNotEmpty()) {
                deflater.setDictionary(dictionary)
            }
            deflater.setInput(input)
            deflater.finish()

            val out = ByteArrayOutputStream(input.size.coerceAtLeast(32))
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }

    override fun decompress(input: ByteArray, dictionary: ByteArray?): ByteArray =
        withInflater { inflater, buffer ->
            if (input.isEmpty()) return@withInflater ByteArray(0)
            inflater.setInput(input)

            val out = ByteArrayOutputStream((input.size * 2).coerceAtLeast(32))
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0) {
                    if (inflater.needsDictionary()) {
                        require(dictionary != null && dictionary.isNotEmpty()) {
                            "Deflate stream requires a dictionary, but none was provided"
                        }
                        inflater.setDictionary(dictionary)
                        continue
                    }
                    if (inflater.needsInput()) break
                }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }

    override fun compress(input: ByteArray): ByteArray = compress(input, null)

    override fun decompress(input: ByteArray): ByteArray = decompress(input, null)

    override fun close() {
        val deflaters: List<DeflaterSlot>
        val inflaters: List<InflaterSlot>
        synchronized(lock) {
            closed = true
            deflaters = deflaterPool.toList()
            inflaters = inflaterPool.toList()
            deflaterPool.clear()
            inflaterPool.clear()
        }
        deflaters.forEach { it.deflater.end() }
        inflaters.forEach { it.inflater.end() }
    }
}

/**
 * Reads [sourceFile] from disk and packs it into [outerFile] as a compressed page-table
 * container database.
 */
public fun CompressedPagePacker.packFile(
    sqlite: SQLite,
    sourceFile: Path,
    outerFile: Path,
    pageSize: Int = CompressedPagePacker.DEFAULT_PAGE_SIZE,
    codec: PageCodec = DeflatePageCodec(),
    dictionary: ByteArray? = null,
    dictId: Long = 1L
) {
    val sourceBytes = Files.readAllBytes(sourceFile)
    Files.deleteIfExists(outerFile)

    sqlite.open(outerFile.toString()).use { outerDb ->
        pack(
            sourceBytes = sourceBytes,
            outerDb = outerDb,
            pageSize = pageSize,
            codec = codec,
            dictionary = dictionary,
            dictId = dictId
        )
    }
}