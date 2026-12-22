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
@file:Suppress("ClassName", "REDUNDANT_CALL_OF_CONVERSION_METHOD")

package ksqlite.capi.vfs

import ksqlite.capi.memory.NullPtr
import ksqlite.capi.memory.isNull
import ksqlite.capi.memory.readBytes
import ksqlite.capi.memory.setValue
import ksqlite.capi.memory.toKStringFromUtf8
import ksqlite.capi.memory.toKStringFromUtf8OrNull
import ksqlite.capi.vfs.callbacks.SqliteVfsCallbacks
import ksqlite.capi.wasm
import ksqlite.foreign.js.plus
import ksqlite.foreign.js.toInt8Array
import ksqlite.foreign.wasm.FunctionSignature
import ksqlite.foreign.wasm.JsFunction
import ksqlite.foreign.wasm.WasmPointer
import ksqlite.foreign.wasm.allocCString
import ksqlite.foreign.wasm.installFunction
import ksqlite.structs.StructType
import ksqlite.structs.offsetOf
import kotlin.js.toJsBigInt
import kotlin.js.toLong
import ksqlite.foreign.structs.sqlite3_io_methods as s3_io_methods
import ksqlite.foreign.structs.sqlite3_vfs as s3_vfs
import ksqlite.structs.sqlite3_file as struct_file
import ksqlite.structs.sqlite3_io_methods as struct_io_methods
import ksqlite.structs.sqlite3_vfs as struct_vfs
import ksqlite.foreign.wasm.FunctionSignature.Int32 as I32
import ksqlite.foreign.wasm.FunctionSignature.Int64 as I64
import ksqlite.foreign.wasm.FunctionSignature.Pointer as Ptr

public actual class ManagedSqliteVfs actual constructor(
    name: String,
    maxPathname: Int,
    callbacks: SqliteVfsCallbacks
) : AutoCloseable {

    private val vfsStruct = s3_vfs(
        wasm.alloc(StructType.Sqlite3Vfs.offsetOf(struct_vfs.Member.XNEXTSYSTEMCALL) + Long.SIZE_BYTES)
    )
    private val ioMethodsStruct = s3_io_methods(
        wasm.alloc(StructType.Sqlite3IoMethods.offsetOf(struct_io_methods.Member.XUNFETCH) + Long.SIZE_BYTES)
    )
    private val namePtr = wasm.allocCString(name)

    public actual val vfs: sqlite3_vfs

    init {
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
        vfsStruct.szOsFile = StructType.Sqlite3File.offsetOf(struct_file.Member.PMETHODS) + Long.SIZE_BYTES
        vfsStruct.mxPathname = maxPathname
        vfsStruct.pNext = NullPtr
        vfsStruct.zName = namePtr
        vfsStruct.pAppData = NullPtr
        vfsStruct.xOpen = VfsOpenHandler
        vfsStruct.xDelete = VfsDeleteHandler
        vfsStruct.xAccess = VfsAccessHandler
        vfsStruct.xFullPathname = VfsFullPathnameHandler
        vfsStruct.xDlOpen = NullPtr
        vfsStruct.xDlError = NullPtr
        vfsStruct.xDlSym = NullPtr
        vfsStruct.xDlClose = NullPtr
        vfsStruct.xRandomness = VfsRandomnessHandler
        vfsStruct.xSleep = VfsSleepHandler
        vfsStruct.xCurrentTime = VfsCurrentTimeHandler
        vfsStruct.xGetLastError = VfsGetLastErrorHandler
        vfsStruct.xCurrentTimeInt64 = VfsCurrentTimeInt64Handler

        val ioMethodsPtr = ioMethodsStruct.pointer
        VfsStates[vfsStruct.pointer.toLong()] = VfsState(
            callbacks = callbacks,
            setIoMethodsOnFile = { fileAddress ->
                wasm.pokePtr(fileAddress.toJsBigInt(), ioMethodsPtr)
            }
        )

        vfs = sqlite3_vfs(vfsStruct.pointer)
    }

    actual override fun close() {
        VfsStates.remove(vfsStruct.pointer.toLong())
        wasm.dealloc(namePtr)
        wasm.dealloc(ioMethodsStruct.pointer)
        wasm.dealloc(vfsStruct.pointer)
    }
}

private fun WasmPointer.writeBytes(bytes: ByteArray, appendNull: Boolean = false) {
    if (bytes.isNotEmpty()) {
        val startLong = toLong()
        require(startLong in 0L..Int.MAX_VALUE.toLong()) {
            "Wasm memory offset out of signed 32-bit range: $startLong"
        }
        val heap = wasm.heap8()
        heap.set(toInt8Array(bytes, bytes.size), startLong.toInt())
    }
    if (appendNull) {
        wasm.poke8(this + bytes.size, 0)
    }
}

///////////////////////////////////////////////////////////////////////////
// VFS Handlers
///////////////////////////////////////////////////////////////////////////

@JsFun("(handler) => (p0, p1, p2, p3, p4) => handler(p0, p1, p2, p3, p4)")
private external fun vfsOpenFn(
    handler: (WasmPointer, WasmPointer, WasmPointer, Int, WasmPointer) -> Int
): JsFunction

private val VfsOpenHandler = wasm.installFunction(
    I32(Ptr, Ptr, Ptr, I32, Ptr),
    vfsOpenFn { vfsPtr, namePtr, filePtr, flags, outFlagsPtr ->
        vfsOpen(
            vfsAddress = vfsPtr.toLong(),
            fileAddress = filePtr.toLong(),
            name = namePtr.toKStringFromUtf8OrNull(),
            flags = flags,
            setOutFlags = { out ->
                if (!outFlagsPtr.isNull) {
                    outFlagsPtr.setValue(out)
                }
            }
        )
    }
)

@JsFun("(handler) => (p0, p1, p2) => handler(p0, p1, p2)")
private external fun vfsDeleteFn(
    handler: (WasmPointer, WasmPointer, Int) -> Int
): JsFunction

private val VfsDeleteHandler = wasm.installFunction(
    I32(Ptr, Ptr, I32),
    vfsDeleteFn { vfsPtr, namePtr, syncDir ->
        vfsDelete(
            vfsAddress = vfsPtr.toLong(),
            name = namePtr.toKStringFromUtf8(),
            syncDir = syncDir
        )
    }
)

@JsFun("(handler) => (p0, p1, p2, p3) => handler(p0, p1, p2, p3)")
private external fun vfsAccessFn(
    handler: (WasmPointer, WasmPointer, Int, WasmPointer) -> Int
): JsFunction

private val VfsAccessHandler = wasm.installFunction(
    I32(Ptr, Ptr, I32, Ptr),
    vfsAccessFn { vfsPtr, namePtr, flags, resOutPtr ->
        vfsAccess(
            vfsAddress = vfsPtr.toLong(),
            name = namePtr.toKStringFromUtf8(),
            flags = flags,
            setResOut = { res ->
                if (!resOutPtr.isNull) {
                    resOutPtr.setValue(res)
                }
            }
        )
    }
)

@JsFun("(handler) => (p0, p1, p2, p3) => handler(p0, p1, p2, p3)")
private external fun vfsFullPathnameFn(
    handler: (WasmPointer, WasmPointer, Int, WasmPointer) -> Int
): JsFunction

private val VfsFullPathnameHandler = wasm.installFunction(
    I32(Ptr, Ptr, I32, Ptr),
    vfsFullPathnameFn { vfsPtr, namePtr, nOut, zOutPtr ->
        vfsFullPathname(
            vfsAddress = vfsPtr.toLong(),
            name = namePtr.toKStringFromUtf8(),
            nOut = nOut,
            writeOut = { bytes -> zOutPtr.writeBytes(bytes, appendNull = true) }
        )
    }
)

@JsFun("(handler) => (p0, p1, p2) => handler(p0, p1, p2)")
private external fun vfsRandomnessFn(
    handler: (WasmPointer, Int, WasmPointer) -> Int
): JsFunction

private val VfsRandomnessHandler = wasm.installFunction(
    I32(Ptr, I32, Ptr),
    vfsRandomnessFn { vfsPtr, nByte, zOutPtr ->
        vfsRandomness(
            vfsAddress = vfsPtr.toLong(),
            nByte = nByte,
            writeOut = { bytes -> zOutPtr.writeBytes(bytes) }
        )
    }
)

@JsFun("(handler) => (p0, p1) => handler(p0, p1)")
private external fun vfsSleepFn(
    handler: (WasmPointer, Int) -> Int
): JsFunction

private val VfsSleepHandler = wasm.installFunction(
    I32(Ptr, I32),
    vfsSleepFn { vfsPtr, microseconds ->
        vfsSleep(vfsPtr.toLong(), microseconds)
    }
)

@JsFun("(handler) => (p0, p1) => handler(p0, p1)")
private external fun vfsCurrentTimeFn(
    handler: (WasmPointer, WasmPointer) -> Int
): JsFunction

private val VfsCurrentTimeHandler = wasm.installFunction(
    I32(Ptr, Ptr),
    vfsCurrentTimeFn { vfsPtr, timeOutPtr ->
        vfsCurrentTime(
            vfsAddress = vfsPtr.toLong(),
            setTimeOut = { time ->
                if (!timeOutPtr.isNull) {
                    wasm.poke64f(timeOutPtr, time)
                }
            }
        )
    }
)

@JsFun("(handler) => (p0, p1, p2) => handler(p0, p1, p2)")
private external fun vfsGetLastErrorFn(
    handler: (WasmPointer, Int, WasmPointer) -> Int
): JsFunction

private val VfsGetLastErrorHandler = wasm.installFunction(
    I32(Ptr, I32, Ptr),
    vfsGetLastErrorFn { vfsPtr, nByte, zBufPtr ->
        vfsGetLastError(
            vfsAddress = vfsPtr.toLong(),
            nByte = nByte,
            writeOut = { bytes ->
                if (!zBufPtr.isNull && nByte > 0) {
                    zBufPtr.writeBytes(bytes, appendNull = true)
                }
            }
        )
    }
)

private val VfsCurrentTimeInt64Handler = wasm.installFunction(
    I32(Ptr, Ptr),
    vfsCurrentTimeFn { vfsPtr, timeOutPtr ->
        vfsCurrentTimeInt64(
            vfsAddress = vfsPtr.toLong(),
            setTimeOut = { time ->
                if (!timeOutPtr.isNull) {
                    timeOutPtr.setValue(time)
                }
            }
        )
    }
)

///////////////////////////////////////////////////////////////////////////
// IO Methods Handlers
///////////////////////////////////////////////////////////////////////////

@JsFun("(handler) => (p0) => handler(p0)")
private external fun ioPtr1Fn(handler: (WasmPointer) -> Int): JsFunction

@JsFun("(handler) => (p0, p1) => handler(p0, p1)")
private external fun ioPtrIntFn(handler: (WasmPointer, Int) -> Int): JsFunction

@JsFun("(handler) => (p0, p1) => handler(p0, p1)")
private external fun ioPtrPtrFn(handler: (WasmPointer, WasmPointer) -> Int): JsFunction

@JsFun("(handler) => (p0, p1) => handler(p0, p1)")
private external fun ioPtrI64Fn(handler: (WasmPointer, Long) -> Int): JsFunction

@JsFun("(handler) => (p0, p1, p2, p3) => handler(p0, p1, p2, p3)")
private external fun ioReadWriteFn(handler: (WasmPointer, WasmPointer, Int, Long) -> Int): JsFunction

@JsFun("(handler) => (p0, p1, p2) => handler(p0, p1, p2)")
private external fun ioFileControlFn(handler: (WasmPointer, Int, WasmPointer) -> Int): JsFunction

private val IoCloseHandler = wasm.installFunction(
    I32(Ptr),
    ioPtr1Fn { filePtr -> ioClose(filePtr.toLong()) }
)

private val IoReadHandler = wasm.installFunction(
    I32(Ptr, Ptr, I32, I64),
    ioReadWriteFn { filePtr, bufPtr, amount, offset ->
        ioRead(
            fileAddress = filePtr.toLong(),
            amount = amount,
            offset = offset,
            writeOut = { bytes -> bufPtr.writeBytes(bytes) }
        )
    }
)

private val IoWriteHandler = wasm.installFunction(
    I32(Ptr, Ptr, I32, I64),
    ioReadWriteFn { filePtr, bufPtr, amount, offset ->
        val bytes = if (amount > 0) bufPtr.readBytes(amount) else ByteArray(0)
        ioWrite(
            fileAddress = filePtr.toLong(),
            buffer = bytes,
            amount = amount,
            offset = offset
        )
    }
)

private val IoTruncateHandler = wasm.installFunction(
    I32(Ptr, I64),
    ioPtrI64Fn { filePtr, size -> ioTruncate(filePtr.toLong(), size) }
)

private val IoSyncHandler = wasm.installFunction(
    I32(Ptr, I32),
    ioPtrIntFn { filePtr, flags -> ioSync(filePtr.toLong(), flags) }
)

private val IoFileSizeHandler = wasm.installFunction(
    I32(Ptr, Ptr),
    ioPtrPtrFn { filePtr, sizeOutPtr ->
        ioFileSize(
            fileAddress = filePtr.toLong(),
            setSizeOut = { size ->
                if (!sizeOutPtr.isNull) {
                    sizeOutPtr.setValue(size)
                }
            }
        )
    }
)

private val IoLockHandler = wasm.installFunction(
    I32(Ptr, I32),
    ioPtrIntFn { filePtr, lockType -> ioLock(filePtr.toLong(), lockType) }
)

private val IoUnlockHandler = wasm.installFunction(
    I32(Ptr, I32),
    ioPtrIntFn { filePtr, lockType -> ioUnlock(filePtr.toLong(), lockType) }
)

private val IoCheckReservedLockHandler = wasm.installFunction(
    I32(Ptr, Ptr),
    ioPtrPtrFn { filePtr, resOutPtr ->
        ioCheckReservedLock(
            fileAddress = filePtr.toLong(),
            setResOut = { res ->
                if (!resOutPtr.isNull) {
                    resOutPtr.setValue(res)
                }
            }
        )
    }
)

private val IoFileControlHandler = wasm.installFunction(
    I32(Ptr, I32, Ptr),
    ioFileControlFn { filePtr, op, _ -> ioFileControl(filePtr.toLong(), op) }
)

private val IoSectorSizeHandler = wasm.installFunction(
    I32(Ptr),
    ioPtr1Fn { filePtr -> ioSectorSize(filePtr.toLong()) }
)

private val IoDeviceCharacteristicsHandler = wasm.installFunction(
    I32(Ptr),
    ioPtr1Fn { filePtr -> ioDeviceCharacteristics(filePtr.toLong()) }
)
