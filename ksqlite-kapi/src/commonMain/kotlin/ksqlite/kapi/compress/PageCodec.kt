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

/**
 * Codec used by [CompressedPagePacker] and [CompressedPageVfs] to compress and decompress
 * individual database pages.
 */
public interface PageCodec {

    public fun compress(input: ByteArray, dictionary: ByteArray?): ByteArray
    public fun decompress(input: ByteArray, dictionary: ByteArray?): ByteArray

    /**
     * Compresses a raw database page [input] and returns the compressed bytes.
     */
    public fun compress(input: ByteArray): ByteArray = compress(input, dictionary = null)

    /**
     * Decompresses a compressed page [input] and returns the original raw page bytes.
     */
    public fun decompress(input: ByteArray): ByteArray = decompress(input, dictionary = null)
}
