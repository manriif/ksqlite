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
package ksqlite.kapi.vfs

import ksqlite.types.SqliteResultCode

/**
 * An open file handle returned by [ManagedVirtualFileSystem.open].
 */
public interface VirtualFile {

    /**
     * Returns the current size of this file in bytes.
     */
    public fun fileSize(): Long

    /**
     * Reads [amount] bytes starting at [offset] into [buffer].
     */
    public fun read(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode

    /**
     * Writes [amount] bytes from [buffer] starting at [offset].
     */
    public fun write(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode =
        SqliteResultCode.READONLY

    /**
     * Truncates this file to [size] bytes.
     */
    public fun truncate(size: Long): SqliteResultCode = SqliteResultCode.READONLY

    /**
     * Flushes pending writes to persistent storage.
     */
    public fun sync(flags: Int): SqliteResultCode = SqliteResultCode.OK

    /**
     * Acquires a lock of [lockType] on this file.
     */
    public fun lock(lockType: Int): SqliteResultCode = SqliteResultCode.OK

    /**
     * Releases a lock down to [lockType] on this file.
     */
    public fun unlock(lockType: Int): SqliteResultCode = SqliteResultCode.OK

    /**
     * Returns whether another process holds a reserved lock on this file.
     */
    public fun checkReservedLock(): Boolean = false

    /**
     * Handles an `xFileControl` operation [op].
     */
    public fun fileControl(op: Int): SqliteResultCode = SqliteResultCode.NOTFOUND

    /**
     * Returns the sector size of the underlying storage in bytes.
     */
    public fun sectorSize(): Int = 4096

    /**
     * Returns the device characteristics bitmask for this file.
     */
    public fun deviceCharacteristics(): Int = 0

    /**
     * Closes this file and releases its resources.
     */
    public fun close(): SqliteResultCode = SqliteResultCode.OK
}
