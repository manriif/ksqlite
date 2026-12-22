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

import kotlinx.cinterop.Arena
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKStringFromUtf8
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import ksqlite.capi.memory.copyBytes
import ksqlite.capi.vfs.callbacks.SqliteVfsCallbacks
import ksqlite.foreign.sqlite3_int64Var
import platform.posix.memcpy
import platform.posix.memset
import ksqlite.foreign.sqlite3_file as s3_file
import ksqlite.foreign.sqlite3_io_methods as s3_io_methods
import ksqlite.foreign.sqlite3_vfs as s3_vfs

public actual class ManagedSqliteVfs actual constructor(
    name: String,
    maxPathname: Int,
    callbacks: SqliteVfsCallbacks
) : AutoCloseable {

    private val arena = Arena()
    private val vfsStruct: s3_vfs = arena.alloc()
    private val ioMethodsStruct: s3_io_methods = arena.alloc()

    public actual val vfs: sqlite3_vfs

    init {
        val namePtr = name.cstr.getPointer(arena)

        ioMethodsStruct.iVersion = 1
        ioMethodsStruct.xClose = IoCloseHandler
        ioMethodsStruct.xRead = IoReadHandler
        ioMethodsStruct.xWrite = IoWriteHandler
        ioMethodsStruct.xTruncate = IoTruncateHandler
        ioMethodsStruct.xSync = IoSyncHandler
        ioMethodsStruct.xFileSize = IoFileSizeHandler
        ioMethodsStruct.xLock = IoLockHandler
        ioMethodsStruct.xUnlock = IoUnlockHandler
        ioMethodsStruct.xCheckReservedLock = IoCheckReservedLockHandler
        ioMethodsStruct.xFileControl = IoFileControlHandler
        ioMethodsStruct.xSectorSize = IoSectorSizeHandler
        ioMethodsStruct.xDeviceCharacteristics = IoDeviceCharacteristicsHandler

        vfsStruct.iVersion = 2
        vfsStruct.szOsFile = sizeOf<s3_file>().toInt()
        vfsStruct.mxPathname = maxPathname
        vfsStruct.pNext = null
        vfsStruct.zName = namePtr
        vfsStruct.pAppData = null
        vfsStruct.xOpen = VfsOpenHandler
        vfsStruct.xDelete = VfsDeleteHandler
        vfsStruct.xAccess = VfsAccessHandler
        vfsStruct.xFullPathname = VfsFullPathnameHandler
        vfsStruct.xDlOpen = null
        vfsStruct.xDlError = null
        vfsStruct.xDlSym = null
        vfsStruct.xDlClose = null
        vfsStruct.xRandomness = VfsRandomnessHandler
        vfsStruct.xSleep = VfsSleepHandler
        vfsStruct.xCurrentTime = VfsCurrentTimeHandler
        vfsStruct.xGetLastError = VfsGetLastErrorHandler
        vfsStruct.xCurrentTimeInt64 = VfsCurrentTimeInt64Handler

        val ioMethodsPtr = ioMethodsStruct.ptr
        VfsStates[vfsStruct.ptr.toLong()] = VfsState(
            callbacks = callbacks,
            setIoMethodsOnFile = { fileAddress ->
                fileAddress.toCPointer<s3_file>()!!.pointed.pMethods = ioMethodsPtr
            }
        )

        vfs = sqlite3_vfs(vfsStruct.ptr)
    }

    actual override fun close() {
        VfsStates.remove(vfsStruct.ptr.toLong())
        arena.clear()
    }
}

///////////////////////////////////////////////////////////////////////////
// VFS Handlers
///////////////////////////////////////////////////////////////////////////

private val VfsOpenHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                               namePtr: CPointer<ByteVar>?,
                                               filePtr: CPointer<s3_file>?,
                                               flags: Int,
                                               outFlagsPtr: CPointer<IntVar>? ->
    vfsOpen(
        vfsAddress = vfsPtr!!.toLong(),
        fileAddress = filePtr!!.toLong(),
        name = namePtr?.toKStringFromUtf8(),
        flags = flags,
        setOutFlags = { out ->
            outFlagsPtr?.pointed?.value = out
        }
    )
}

private val VfsDeleteHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                 namePtr: CPointer<ByteVar>?,
                                                 syncDir: Int ->
    vfsDelete(
        vfsAddress = vfsPtr!!.toLong(),
        name = namePtr!!.toKStringFromUtf8(),
        syncDir = syncDir
    )
}

private val VfsAccessHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                 namePtr: CPointer<ByteVar>?,
                                                 flags: Int,
                                                 resOutPtr: CPointer<IntVar>? ->
    vfsAccess(
        vfsAddress = vfsPtr!!.toLong(),
        name = namePtr!!.toKStringFromUtf8(),
        flags = flags,
        setResOut = { res ->
            resOutPtr?.pointed?.value = res
        }
    )
}

@OptIn(UnsafeNumber::class)
private val VfsFullPathnameHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                       namePtr: CPointer<ByteVar>?,
                                                       nOut: Int,
                                                       zOutPtr: CPointer<ByteVar>? ->
    vfsFullPathname(
        vfsAddress = vfsPtr!!.toLong(),
        name = namePtr!!.toKStringFromUtf8(),
        nOut = nOut,
        writeOut = { bytes ->
            val out = zOutPtr!!
            if (bytes.isNotEmpty()) {
                val _ = bytes.usePinned { pinned ->
                    memcpy(out, pinned.addressOf(0), bytes.size.convert())
                }
            }
            out[bytes.size] = 0
        }
    )
}

@OptIn(UnsafeNumber::class)
private val VfsRandomnessHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                     nByte: Int,
                                                     zOutPtr: CPointer<ByteVar>? ->
    vfsRandomness(
        vfsAddress = vfsPtr!!.toLong(),
        nByte = nByte,
        writeOut = { bytes ->
            if (bytes.isNotEmpty()) {
                val _ = bytes.usePinned { pinned ->
                    memcpy(zOutPtr!!, pinned.addressOf(0), bytes.size.convert())
                }
            }
        }
    )
}

private val VfsSleepHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                microseconds: Int ->
    vfsSleep(
        vfsAddress = vfsPtr!!.toLong(),
        microseconds = microseconds
    )
}

private val VfsCurrentTimeHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                      timeOutPtr: CPointer<DoubleVar>? ->
    vfsCurrentTime(
        vfsAddress = vfsPtr!!.toLong(),
        setTimeOut = { time ->
            timeOutPtr?.pointed?.value = time
        }
    )
}

@OptIn(UnsafeNumber::class)
private val VfsGetLastErrorHandler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                        nByte: Int,
                                                        zBufPtr: CPointer<ByteVar>? ->
    vfsGetLastError(
        vfsAddress = vfsPtr!!.toLong(),
        nByte = nByte,
        writeOut = { bytes ->
            val out = zBufPtr ?: return@vfsGetLastError
            if (bytes.isNotEmpty()) {
                val _ = bytes.usePinned { pinned ->
                    memcpy(out, pinned.addressOf(0), bytes.size.convert())
                }
            }
            out[bytes.size] = 0
        }
    )
}

private val VfsCurrentTimeInt64Handler = staticCFunction { vfsPtr: CPointer<s3_vfs>?,
                                                           timeOutPtr: CPointer<sqlite3_int64Var>? ->
    vfsCurrentTimeInt64(
        vfsAddress = vfsPtr!!.toLong(),
        setTimeOut = { time ->
            timeOutPtr?.pointed?.value = time
        }
    )
}

///////////////////////////////////////////////////////////////////////////
// IO Methods Handlers
///////////////////////////////////////////////////////////////////////////

private val IoCloseHandler = staticCFunction { filePtr: CPointer<s3_file>? ->
    ioClose(filePtr!!.toLong())
}

@OptIn(UnsafeNumber::class)
private val IoReadHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                              bufPtr: COpaquePointer?,
                                              amount: Int,
                                              offset: Long ->
    ioRead(
        fileAddress = filePtr!!.toLong(),
        amount = amount,
        offset = offset,
        writeOut = { bytes ->
            if (amount > 0 && bufPtr != null) {
                val copyLen = minOf(amount, bytes.size)
                if (copyLen > 0) {
                    val _ = bytes.usePinned { pinned ->
                        memcpy(bufPtr, pinned.addressOf(0), copyLen.convert())
                    }
                }
                if (copyLen < amount) {
                    memset(bufPtr.reinterpret<ByteVar>() + copyLen, 0, (amount - copyLen).convert())
                }
            }
        }
    )
}

private val IoWriteHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                               bufPtr: COpaquePointer?,
                                               amount: Int,
                                               offset: Long ->
    val bytes = if (amount > 0) bufPtr!!.copyBytes(amount) else ByteArray(0)
    ioWrite(
        fileAddress = filePtr!!.toLong(),
        buffer = bytes,
        amount = amount,
        offset = offset
    )
}

private val IoTruncateHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                                  size: Long ->
    ioTruncate(filePtr!!.toLong(), size)
}

private val IoSyncHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                              flags: Int ->
    ioSync(filePtr!!.toLong(), flags)
}

private val IoFileSizeHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                                  sizeOutPtr: CPointer<sqlite3_int64Var>? ->
    ioFileSize(
        fileAddress = filePtr!!.toLong(),
        setSizeOut = { size ->
            sizeOutPtr?.pointed?.value = size
        }
    )
}

private val IoLockHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                              lockType: Int ->
    ioLock(filePtr!!.toLong(), lockType)
}

private val IoUnlockHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                                lockType: Int ->
    ioUnlock(filePtr!!.toLong(), lockType)
}

private val IoCheckReservedLockHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                                           resOutPtr: CPointer<IntVar>? ->
    ioCheckReservedLock(
        fileAddress = filePtr!!.toLong(),
        setResOut = { res ->
            resOutPtr?.pointed?.value = res
        }
    )
}

private val IoFileControlHandler = staticCFunction { filePtr: CPointer<s3_file>?,
                                                     op: Int,
                                                     _: COpaquePointer? ->
    ioFileControl(filePtr!!.toLong(), op)
}

private val IoSectorSizeHandler = staticCFunction { filePtr: CPointer<s3_file>? ->
    ioSectorSize(filePtr!!.toLong())
}

private val IoDeviceCharacteristicsHandler = staticCFunction { filePtr: CPointer<s3_file>? ->
    ioDeviceCharacteristics(filePtr!!.toLong())
}
