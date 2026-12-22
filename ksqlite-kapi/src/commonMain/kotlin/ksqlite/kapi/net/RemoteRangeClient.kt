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

/**
 * Pluggable synchronous Network byte-range client for [RemoteRangeVfs].
 *
 * Implementations can wrap Ktor, OkHttp, `HttpURLConnection`, `NSURLSession`, or an
 * in-memory mock in tests without coupling `ksqlite-kapi` to any networking library.
 */
public interface RemoteRangeClient {
    /**
     * Returns the total byte length of the remote resource identified by [uri].
     */
    public fun contentLength(uri: String): Long

    /**
     * Fetches bytes from [startInclusive] through [endInclusive] (0-based, inclusive)
     * for the remote resource identified by [uri].
     */
    public fun readRange(uri: String, startInclusive: Long, endInclusive: Long): ByteArray

    /**
     * Optional single-round-trip open: fetches the first chunk `[0, firstChunkSize - 1]` and
     * returns `(totalContentLength, firstChunkBytes)` (e.g. parsed from HTTP `Content-Range`),
     * or `null` to fall back to [contentLength] + [readRange].
     */
    public fun openWithFirstChunk(uri: String, firstChunkSize: Int): Pair<Long, ByteArray>? = null
}

/**
 * Convenience factory for creating an [RemoteRangeClient] from lambdas.
 */
public inline fun RemoteRangeClient(
    crossinline contentLength: (uri: String) -> Long,
    crossinline readRange: (uri: String, startInclusive: Long, endInclusive: Long) -> ByteArray
): RemoteRangeClient = object : RemoteRangeClient {
    override fun contentLength(uri: String): Long = contentLength(uri)
    override fun readRange(uri: String, startInclusive: Long, endInclusive: Long): ByteArray =
        readRange(uri, startInclusive, endInclusive)
}