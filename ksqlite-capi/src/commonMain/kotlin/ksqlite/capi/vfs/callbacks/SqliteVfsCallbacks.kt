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
package ksqlite.capi.vfs.callbacks

import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode

/**
 * Callbacks for an open file created by [SqliteVfsCallbacks.xOpen].
 */
public interface SqliteVfsFile {

    public fun xClose(): SqliteResultCode

    public fun xRead(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode

    public fun xWrite(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode

    public fun xTruncate(size: Long): SqliteResultCode

    public fun xSync(flags: Int): SqliteResultCode

    public fun xFileSize(): Long

    public fun xLock(lockType: Int): SqliteResultCode

    public fun xUnlock(lockType: Int): SqliteResultCode

    public fun xCheckReservedLock(): Boolean

    public fun xFileControl(op: Int): SqliteResultCode

    public fun xSectorSize(): Int

    public fun xDeviceCharacteristics(): Int
}

/**
 * Result of [SqliteVfsCallbacks.xOpen].
 */
public sealed interface SqliteVfsOpenResult {

    public class Success(public val file: SqliteVfsFile) : SqliteVfsOpenResult

    public class Failure(public val code: SqliteResultCode) : SqliteVfsOpenResult
}

/**
 * Result of [SqliteVfsCallbacks.xAccess].
 */
public sealed interface SqliteVfsAccessResult {

    public class Success(public val accessible: Boolean) : SqliteVfsAccessResult

    public class Failure(public val code: SqliteResultCode) : SqliteVfsAccessResult
}

/**
 * Callbacks for a custom [ksqlite.capi.vfs.ManagedSqliteVfs].
 */
public interface SqliteVfsCallbacks {

    public fun xOpen(
        name: String?,
        flags: SqliteOpenFlag.Vfs,
        outFlags: (SqliteOpenFlag.Vfs) -> Unit
    ): SqliteVfsOpenResult

    public fun xDelete(name: String, syncDir: Boolean): SqliteResultCode

    public fun xAccess(name: String, flags: SqliteAccessFlag): SqliteVfsAccessResult

    public fun xFullPathname(name: String): String

    public fun xRandomness(size: Int): ByteArray

    public fun xSleep(microseconds: Int): Int

    public fun xCurrentTime(): Double

    public fun xGetLastError(maxBytes: Int): Pair<Int, String?>? = null

    public fun xCurrentTimeInt64(): Long = (xCurrentTime() * 86_400_000.0).toLong()
}
