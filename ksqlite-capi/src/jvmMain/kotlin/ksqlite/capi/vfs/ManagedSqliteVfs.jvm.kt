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

import ksqlite.capi.memory.NullPtr
import ksqlite.capi.memory.StaticMemoryAllocator
import ksqlite.capi.memory.isNull
import ksqlite.capi.memory.readBytes
import ksqlite.capi.memory.setValue
import ksqlite.capi.memory.toKStringFromUtf8
import ksqlite.capi.memory.toKStringFromUtf8OrNull
import ksqlite.capi.vfs.callbacks.SqliteVfsCallbacks
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import ksqlite.foreign.sqlite3_file as s3_file
import ksqlite.foreign.sqlite3_io_methods as s3_io_methods
import ksqlite.foreign.sqlite3_vfs as s3_vfs

public actual class ManagedSqliteVfs actual constructor(
    name: String,
    maxPathname: Int,
    callbacks: SqliteVfsCallbacks
) : AutoCloseable {

    private val arena = Arena.ofShared()
    private val vfsSegment: MemorySegment = arena.allocate(s3_vfs.layout())
    private val ioMethodsSegment: MemorySegment = arena.allocate(s3_io_methods.layout())

    public actual val vfs: sqlite3_vfs

    init {
        val nameSegment = arena.allocateFrom(name, Charsets.UTF_8)

        s3_io_methods.iVersion(ioMethodsSegment, 1)
        s3_io_methods.xClose(ioMethodsSegment, IoCloseHandler)
        s3_io_methods.xRead(ioMethodsSegment, IoReadHandler)
        s3_io_methods.xWrite(ioMethodsSegment, IoWriteHandler)
        s3_io_methods.xTruncate(ioMethodsSegment, IoTruncateHandler)
        s3_io_methods.xSync(ioMethodsSegment, IoSyncHandler)
        s3_io_methods.xFileSize(ioMethodsSegment, IoFileSizeHandler)
        s3_io_methods.xLock(ioMethodsSegment, IoLockHandler)
        s3_io_methods.xUnlock(ioMethodsSegment, IoUnlockHandler)
        s3_io_methods.xCheckReservedLock(ioMethodsSegment, IoCheckReservedLockHandler)
        s3_io_methods.xFileControl(ioMethodsSegment, IoFileControlHandler)
        s3_io_methods.xSectorSize(ioMethodsSegment, IoSectorSizeHandler)
        s3_io_methods.xDeviceCharacteristics(ioMethodsSegment, IoDeviceCharacteristicsHandler)

        s3_vfs.iVersion(vfsSegment, 2)
        s3_vfs.szOsFile(vfsSegment, s3_file.layout().byteSize().toInt())
        s3_vfs.mxPathname(vfsSegment, maxPathname)
        s3_vfs.pNext(vfsSegment, NullPtr)
        s3_vfs.zName(vfsSegment, nameSegment)
        s3_vfs.pAppData(vfsSegment, NullPtr)
        s3_vfs.xOpen(vfsSegment, VfsOpenHandler)
        s3_vfs.xDelete(vfsSegment, VfsDeleteHandler)
        s3_vfs.xAccess(vfsSegment, VfsAccessHandler)
        s3_vfs.xFullPathname(vfsSegment, VfsFullPathnameHandler)
        s3_vfs.xDlOpen(vfsSegment, NullPtr)
        s3_vfs.xDlError(vfsSegment, NullPtr)
        s3_vfs.xDlSym(vfsSegment, NullPtr)
        s3_vfs.xDlClose(vfsSegment, NullPtr)
        s3_vfs.xRandomness(vfsSegment, VfsRandomnessHandler)
        s3_vfs.xSleep(vfsSegment, VfsSleepHandler)
        s3_vfs.xCurrentTime(vfsSegment, VfsCurrentTimeHandler)
        s3_vfs.xGetLastError(vfsSegment, VfsGetLastErrorHandler)
        s3_vfs.xCurrentTimeInt64(vfsSegment, VfsCurrentTimeInt64Handler)

        VfsStates[vfsSegment.address()] = VfsState(
            callbacks = callbacks,
            setIoMethodsOnFile = { fileAddress ->
                MemorySegment
                    .ofAddress(fileAddress)
                    .reinterpret(s3_file.layout().byteSize())
                    .let { fileSeg -> s3_file.pMethods(fileSeg, ioMethodsSegment) }
            }
        )

        vfs = sqlite3_vfs(vfsSegment)
    }

    actual override fun close() {
        VfsStates.remove(vfsSegment.address())
        if (arena.scope().isAlive) {
            arena.close()
        }
    }
}

///////////////////////////////////////////////////////////////////////////
// VFS Handlers
///////////////////////////////////////////////////////////////////////////

private val VfsOpenHandler = s3_vfs.xOpen.allocate({ vfsPtr, namePtr, filePtr, flags, outFlagsPtr ->
    vfsOpen(
        vfsAddress = vfsPtr.address(),
        fileAddress = filePtr.address(),
        name = namePtr.toKStringFromUtf8OrNull(),
        flags = flags,
        setOutFlags = { out ->
            if (!outFlagsPtr.isNull) {
                outFlagsPtr.reinterpret(ValueLayout.JAVA_INT.byteSize()).setValue(out)
            }
        }
    )
}, StaticMemoryAllocator)

private val VfsDeleteHandler = s3_vfs.xDelete.allocate({ vfsPtr, namePtr, syncDir ->
    vfsDelete(
        vfsAddress = vfsPtr.address(),
        name = namePtr.toKStringFromUtf8(),
        syncDir = syncDir
    )
}, StaticMemoryAllocator)

private val VfsAccessHandler = s3_vfs.xAccess.allocate({ vfsPtr, namePtr, flags, resOutPtr ->
    vfsAccess(
        vfsAddress = vfsPtr.address(),
        name = namePtr.toKStringFromUtf8(),
        flags = flags,
        setResOut = { res ->
            if (!resOutPtr.isNull) {
                resOutPtr.reinterpret(ValueLayout.JAVA_INT.byteSize()).setValue(res)
            }
        }
    )
}, StaticMemoryAllocator)

private val VfsFullPathnameHandler = s3_vfs.xFullPathname.allocate({ vfsPtr, namePtr, nOut, zOutPtr ->
    vfsFullPathname(
        vfsAddress = vfsPtr.address(),
        name = namePtr.toKStringFromUtf8(),
        nOut = nOut,
        writeOut = { bytes ->
            if (!zOutPtr.isNull && nOut > 0) {
                val outSeg = zOutPtr.reinterpret(nOut.toLong())
                if (bytes.isNotEmpty()) {
                    MemorySegment.copy(MemorySegment.ofArray(bytes), 0, outSeg, 0, bytes.size.toLong())
                }
                outSeg.set(ValueLayout.JAVA_BYTE, bytes.size.toLong(), 0)
            }
        }
    )
}, StaticMemoryAllocator)

private val VfsRandomnessHandler = s3_vfs.xRandomness.allocate({ vfsPtr, nByte, zOutPtr ->
    vfsRandomness(
        vfsAddress = vfsPtr.address(),
        nByte = nByte,
        writeOut = { bytes ->
            val outSeg = zOutPtr.reinterpret(nByte.toLong())
            MemorySegment.copy(MemorySegment.ofArray(bytes), 0, outSeg, 0, bytes.size.toLong())
        }
    )
}, StaticMemoryAllocator)

private val VfsSleepHandler = s3_vfs.xSleep.allocate({ vfsPtr, microseconds ->
    vfsSleep(
        vfsAddress = vfsPtr.address(),
        microseconds = microseconds
    )
}, StaticMemoryAllocator)

private val VfsCurrentTimeHandler = s3_vfs.xCurrentTime.allocate({ vfsPtr, timeOutPtr ->
    vfsCurrentTime(
        vfsAddress = vfsPtr.address(),
        setTimeOut = { time ->
            if (!timeOutPtr.isNull) {
                timeOutPtr.reinterpret(ValueLayout.JAVA_DOUBLE.byteSize()).set(ValueLayout.JAVA_DOUBLE, 0, time)
            }
        }
    )
}, StaticMemoryAllocator)

private val VfsGetLastErrorHandler = s3_vfs.xGetLastError.allocate({ vfsPtr, nByte, zBufPtr ->
    vfsGetLastError(
        vfsAddress = vfsPtr.address(),
        nByte = nByte,
        writeOut = { bytes ->
            if (!zBufPtr.isNull && nByte > 0) {
                val outSeg = zBufPtr.reinterpret(nByte.toLong())
                if (bytes.isNotEmpty()) {
                    MemorySegment.copy(MemorySegment.ofArray(bytes), 0, outSeg, 0, bytes.size.toLong())
                }
                outSeg.set(ValueLayout.JAVA_BYTE, bytes.size.toLong(), 0)
            }
        }
    )
}, StaticMemoryAllocator)

private val VfsCurrentTimeInt64Handler = s3_vfs.xCurrentTimeInt64.allocate({ vfsPtr, timeOutPtr ->
    vfsCurrentTimeInt64(
        vfsAddress = vfsPtr.address(),
        setTimeOut = { time ->
            if (!timeOutPtr.isNull) {
                timeOutPtr.reinterpret(ValueLayout.JAVA_LONG.byteSize()).set(ValueLayout.JAVA_LONG, 0, time)
            }
        }
    )
}, StaticMemoryAllocator)

///////////////////////////////////////////////////////////////////////////
// IO Methods Handlers
///////////////////////////////////////////////////////////////////////////

private val IoCloseHandler = s3_io_methods.xClose.allocate({ filePtr ->
    ioClose(filePtr.address())
}, StaticMemoryAllocator)

private val IoReadHandler = s3_io_methods.xRead.allocate({ filePtr, bufPtr, amount, offset ->
    ioRead(
        fileAddress = filePtr.address(),
        amount = amount,
        offset = offset,
        writeOut = { bytes ->
            val dest = bufPtr.reinterpret(amount.toLong())
            MemorySegment.copy(MemorySegment.ofArray(bytes), 0, dest, 0, amount.toLong())
        }
    )
}, StaticMemoryAllocator)

private val IoWriteHandler = s3_io_methods.xWrite.allocate({ filePtr, bufPtr, amount, offset ->
    val bytes = bufPtr.reinterpret(amount.toLong()).readBytes(amount)
    ioWrite(
        fileAddress = filePtr.address(),
        buffer = bytes,
        amount = amount,
        offset = offset
    )
}, StaticMemoryAllocator)

private val IoTruncateHandler = s3_io_methods.xTruncate.allocate({ filePtr, size ->
    ioTruncate(filePtr.address(), size)
}, StaticMemoryAllocator)

private val IoSyncHandler = s3_io_methods.xSync.allocate({ filePtr, flags ->
    ioSync(filePtr.address(), flags)
}, StaticMemoryAllocator)

private val IoFileSizeHandler = s3_io_methods.xFileSize.allocate({ filePtr, sizeOutPtr ->
    ioFileSize(
        fileAddress = filePtr.address(),
        setSizeOut = { size ->
            if (!sizeOutPtr.isNull) {
                sizeOutPtr.reinterpret(ValueLayout.JAVA_LONG.byteSize()).setValue(size)
            }
        }
    )
}, StaticMemoryAllocator)

private val IoLockHandler = s3_io_methods.xLock.allocate({ filePtr, lockType ->
    ioLock(filePtr.address(), lockType)
}, StaticMemoryAllocator)

private val IoUnlockHandler = s3_io_methods.xUnlock.allocate({ filePtr, lockType ->
    ioUnlock(filePtr.address(), lockType)
}, StaticMemoryAllocator)

private val IoCheckReservedLockHandler = s3_io_methods.xCheckReservedLock.allocate({ filePtr, resOutPtr ->
    ioCheckReservedLock(
        fileAddress = filePtr.address(),
        setResOut = { res ->
            if (!resOutPtr.isNull) {
                resOutPtr.reinterpret(ValueLayout.JAVA_INT.byteSize()).setValue(res)
            }
        }
    )
}, StaticMemoryAllocator)

private val IoFileControlHandler = s3_io_methods.xFileControl.allocate({ filePtr, op, _ ->
    ioFileControl(filePtr.address(), op)
}, StaticMemoryAllocator)

private val IoSectorSizeHandler = s3_io_methods.xSectorSize.allocate({ filePtr ->
    ioSectorSize(filePtr.address())
}, StaticMemoryAllocator)

private val IoDeviceCharacteristicsHandler = s3_io_methods.xDeviceCharacteristics.allocate({ filePtr ->
    ioDeviceCharacteristics(filePtr.address())
}, StaticMemoryAllocator)
