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
@file:Suppress("ClassName")

package ksqlite.capi.vfs

import ksqlite.capi.vfs.callbacks.SqliteVfsCallbacks
import ksqlite.foreign.JniPointer
import ksqlite.foreign.OutputPointer
import ksqlite.foreign.callbacks.VfsCallbacks
import ksqlite.foreign.vfsCreate
import ksqlite.foreign.vfsFree

public actual class ManagedSqliteVfs actual constructor(
    name: String,
    maxPathname: Int,
    callbacks: SqliteVfsCallbacks
) : AutoCloseable {

    private val vfsPointer: JniPointer = vfsCreate(name, maxPathname, VfsHandler)

    public actual val vfs: sqlite3_vfs = sqlite3_vfs(vfsPointer)

    init {
        VfsStates[vfsPointer] = VfsState(
            callbacks = callbacks,
            setIoMethodsOnFile = {}
        )
    }

    actual override fun close() {
        VfsStates.remove(vfsPointer)
        vfsFree(vfsPointer)
    }
}

private object VfsHandler : VfsCallbacks {

    override fun xOpen(
        vfsAddress: JniPointer,
        name: String?,
        fileAddress: JniPointer,
        flags: Int,
        outFlags: OutputPointer.OfInt32
    ): Int = vfsOpen(
        vfsAddress = vfsAddress,
        fileAddress = fileAddress,
        name = name,
        flags = flags,
        setOutFlags = { outFlags.value = it }
    )

    override fun xDelete(
        vfsAddress: JniPointer,
        name: String,
        syncDir: Int
    ): Int = vfsDelete(
        vfsAddress = vfsAddress,
        name = name,
        syncDir = syncDir
    )

    override fun xAccess(
        vfsAddress: JniPointer,
        name: String,
        flags: Int,
        outRes: OutputPointer.OfInt32
    ): Int = vfsAccess(
        vfsAddress = vfsAddress,
        name = name,
        flags = flags,
        setResOut = { outRes.value = it }
    )

    override fun xFullPathname(
        vfsAddress: JniPointer,
        name: String,
        nOut: Int,
        outPathBytes: OutputPointer.OfObject<ByteArray>
    ): Int = vfsFullPathname(
        vfsAddress = vfsAddress,
        name = name,
        nOut = nOut,
        writeOut = { outPathBytes.value = it }
    )

    override fun xRandomness(
        vfsAddress: JniPointer,
        nByte: Int,
        outBytes: OutputPointer.OfObject<ByteArray>
    ): Int = vfsRandomness(
        vfsAddress = vfsAddress,
        nByte = nByte,
        writeOut = { outBytes.value = it }
    )

    override fun xSleep(
        vfsAddress: JniPointer,
        microseconds: Int
    ): Int = vfsSleep(
        vfsAddress = vfsAddress,
        microseconds = microseconds
    )

    override fun xCurrentTime(
        vfsAddress: JniPointer,
        outTimeBits: OutputPointer.OfInt64
    ): Int = vfsCurrentTime(
        vfsAddress = vfsAddress,
        setTimeOut = { outTimeBits.value = it.toRawBits() }
    )

    override fun xGetLastError(
        vfsAddress: JniPointer,
        nByte: Int,
        outErrorBytes: OutputPointer.OfObject<ByteArray>
    ): Int = vfsGetLastError(
        vfsAddress = vfsAddress,
        nByte = nByte,
        writeOut = { outErrorBytes.value = it }
    )

    override fun xCurrentTimeInt64(
        vfsAddress: JniPointer,
        outTime: OutputPointer.OfInt64
    ): Int = vfsCurrentTimeInt64(
        vfsAddress = vfsAddress,
        setTimeOut = { outTime.value = it }
    )

    override fun xClose(fileAddress: JniPointer): Int = ioClose(fileAddress)

    override fun xRead(
        fileAddress: JniPointer,
        amount: Int,
        offset: Long,
        outBytes: OutputPointer.OfObject<ByteArray>
    ): Int = ioRead(
        fileAddress = fileAddress,
        amount = amount,
        offset = offset,
        writeOut = { outBytes.value = it }
    )

    override fun xWrite(
        fileAddress: JniPointer,
        buffer: ByteArray,
        amount: Int,
        offset: Long
    ): Int = ioWrite(
        fileAddress = fileAddress,
        buffer = buffer,
        amount = amount,
        offset = offset
    )

    override fun xTruncate(
        fileAddress: JniPointer,
        size: Long
    ): Int = ioTruncate(
        fileAddress = fileAddress,
        size = size
    )

    override fun xSync(
        fileAddress: JniPointer,
        flags: Int
    ): Int = ioSync(
        fileAddress = fileAddress,
        flags = flags
    )

    override fun xFileSize(
        fileAddress: JniPointer,
        outSize: OutputPointer.OfInt64
    ): Int = ioFileSize(
        fileAddress = fileAddress,
        setSizeOut = { outSize.value = it }
    )

    override fun xLock(
        fileAddress: JniPointer,
        lockType: Int
    ): Int = ioLock(
        fileAddress = fileAddress,
        lockType = lockType
    )

    override fun xUnlock(
        fileAddress: JniPointer,
        lockType: Int
    ): Int = ioUnlock(
        fileAddress = fileAddress,
        lockType = lockType
    )

    override fun xCheckReservedLock(
        fileAddress: JniPointer,
        outRes: OutputPointer.OfInt32
    ): Int = ioCheckReservedLock(
        fileAddress = fileAddress,
        setResOut = { outRes.value = it }
    )

    override fun xFileControl(
        fileAddress: JniPointer,
        op: Int
    ): Int = ioFileControl(
        fileAddress = fileAddress,
        op = op
    )

    override fun xSectorSize(fileAddress: JniPointer): Int = ioSectorSize(fileAddress)

    override fun xDeviceCharacteristics(fileAddress: JniPointer): Int =
        ioDeviceCharacteristics(fileAddress)
}
