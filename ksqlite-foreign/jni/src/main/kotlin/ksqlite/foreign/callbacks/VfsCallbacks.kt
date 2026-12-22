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
package ksqlite.foreign.callbacks

import ksqlite.foreign.JniPointer
import ksqlite.foreign.OutputPointer

/**
 * Callbacks for a custom `sqlite3_vfs` and its `sqlite3_io_methods`.
 * All functions are invoked from JNI.
 */
public interface VfsCallbacks {

    public fun xOpen(
        vfsAddress: JniPointer,
        name: String?,
        fileAddress: JniPointer,
        flags: Int,
        outFlags: OutputPointer.OfInt32
    ): Int

    public fun xDelete(
        vfsAddress: JniPointer,
        name: String,
        syncDir: Int
    ): Int

    public fun xAccess(
        vfsAddress: JniPointer,
        name: String,
        flags: Int,
        outRes: OutputPointer.OfInt32
    ): Int

    public fun xFullPathname(
        vfsAddress: JniPointer,
        name: String,
        nOut: Int,
        outPathBytes: OutputPointer.OfObject<ByteArray>
    ): Int

    public fun xRandomness(
        vfsAddress: JniPointer,
        nByte: Int,
        outBytes: OutputPointer.OfObject<ByteArray>
    ): Int

    public fun xSleep(
        vfsAddress: JniPointer,
        microseconds: Int
    ): Int

    public fun xCurrentTime(
        vfsAddress: JniPointer,
        outTimeBits: OutputPointer.OfInt64
    ): Int

    public fun xGetLastError(
        vfsAddress: JniPointer,
        nByte: Int,
        outErrorBytes: OutputPointer.OfObject<ByteArray>
    ): Int

    public fun xCurrentTimeInt64(
        vfsAddress: JniPointer,
        outTime: OutputPointer.OfInt64
    ): Int

    public fun xClose(fileAddress: JniPointer): Int

    public fun xRead(
        fileAddress: JniPointer,
        amount: Int,
        offset: Long,
        outBytes: OutputPointer.OfObject<ByteArray>
    ): Int

    public fun xWrite(
        fileAddress: JniPointer,
        buffer: ByteArray,
        amount: Int,
        offset: Long
    ): Int

    public fun xTruncate(
        fileAddress: JniPointer,
        size: Long
    ): Int

    public fun xSync(
        fileAddress: JniPointer,
        flags: Int
    ): Int

    public fun xFileSize(
        fileAddress: JniPointer,
        outSize: OutputPointer.OfInt64
    ): Int

    public fun xLock(
        fileAddress: JniPointer,
        lockType: Int
    ): Int

    public fun xUnlock(
        fileAddress: JniPointer,
        lockType: Int
    ): Int

    public fun xCheckReservedLock(
        fileAddress: JniPointer,
        outRes: OutputPointer.OfInt32
    ): Int

    public fun xFileControl(
        fileAddress: JniPointer,
        op: Int
    ): Int

    public fun xSectorSize(fileAddress: JniPointer): Int

    public fun xDeviceCharacteristics(fileAddress: JniPointer): Int
}
