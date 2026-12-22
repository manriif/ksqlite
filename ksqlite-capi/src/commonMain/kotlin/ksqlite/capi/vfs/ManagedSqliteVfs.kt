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
@file:Suppress("NOTHING_TO_INLINE")

package ksqlite.capi.vfs

import ksqlite.capi.vfs.callbacks.SqliteVfsAccessResult
import ksqlite.capi.vfs.callbacks.SqliteVfsCallbacks
import ksqlite.capi.vfs.callbacks.SqliteVfsFile
import ksqlite.capi.vfs.callbacks.SqliteVfsOpenResult
import ksqlite.internal.runtime.concurrency.ConcurrentMutableMap
import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode

/**
 * A user-implemented `sqlite3_vfs` with its accompanying `sqlite3_io_methods`.
 */
public expect class ManagedSqliteVfs(
    name: String,
    maxPathname: Int,
    callbacks: SqliteVfsCallbacks
) : AutoCloseable {

    public val vfs: sqlite3_vfs

    override fun close()
}

///////////////////////////////////////////////////////////////////////////
// Shared State & Dispatch
///////////////////////////////////////////////////////////////////////////

internal class VfsState(
    val callbacks: SqliteVfsCallbacks,
    val setIoMethodsOnFile: (Long) -> Unit
)

internal val VfsStates = ConcurrentMutableMap<Long, VfsState>()
internal val OpenFileStates = ConcurrentMutableMap<Long, SqliteVfsFile>()

internal inline fun vfsOpen(
    vfsAddress: Long,
    fileAddress: Long,
    name: String?,
    flags: Int,
    crossinline setOutFlags: (Int) -> Unit
): Int {
    val state = VfsStates[vfsAddress] ?: return SqliteResultCode.CANTOPEN.code
    val vfsFlags = SqliteOpenFlag.Vfs.from(flags)

    return when (val result = state.callbacks.xOpen(name, vfsFlags) { setOutFlags(it.value) }) {
        is SqliteVfsOpenResult.Success -> {
            OpenFileStates[fileAddress] = result.file
            state.setIoMethodsOnFile(fileAddress)
            SqliteResultCode.OK.code
        }

        is SqliteVfsOpenResult.Failure -> result.code.code
    }
}

internal inline fun vfsDelete(
    vfsAddress: Long,
    name: String,
    syncDir: Int
): Int {
    val state = VfsStates[vfsAddress] ?: return SqliteResultCode.IOERR.DELETE.code
    return state.callbacks.xDelete(name, syncDir != 0).code
}

internal inline fun vfsAccess(
    vfsAddress: Long,
    name: String,
    flags: Int,
    setResOut: (Int) -> Unit
): Int {
    val state = VfsStates[vfsAddress] ?: return SqliteResultCode.IOERR.ACCESS.code
    val accessFlag = when (flags) {
        SqliteAccessFlag.EXISTS.value -> SqliteAccessFlag.EXISTS
        SqliteAccessFlag.READWRITE.value -> SqliteAccessFlag.READWRITE
        SqliteAccessFlag.READ.value -> SqliteAccessFlag.READ
        else -> SqliteAccessFlag.EXISTS
    }
    return when (val result = state.callbacks.xAccess(name, accessFlag)) {
        is SqliteVfsAccessResult.Success -> {
            setResOut(if (result.accessible) 1 else 0)
            SqliteResultCode.OK.code
        }

        is SqliteVfsAccessResult.Failure -> {
            setResOut(0)
            result.code.code
        }
    }
}

internal inline fun vfsFullPathname(
    vfsAddress: Long,
    name: String,
    nOut: Int,
    writeOut: (ByteArray) -> Unit
): Int {
    val state = VfsStates[vfsAddress] ?: return SqliteResultCode.CANTOPEN.FULLPATH.code
    val fullPath = state.callbacks.xFullPathname(name)
    val bytes = fullPath.encodeToByteArray()
    if (bytes.size + 1 > nOut) {
        return SqliteResultCode.CANTOPEN.FULLPATH.code
    }
    writeOut(bytes)
    return SqliteResultCode.OK.code
}

internal inline fun vfsRandomness(
    vfsAddress: Long,
    nByte: Int,
    writeOut: (ByteArray) -> Unit
): Int {
    val state = VfsStates[vfsAddress] ?: return 0
    val bytes = state.callbacks.xRandomness(nByte)
    val count = minOf(nByte, bytes.size)
    writeOut(if (count == bytes.size) bytes else bytes.copyOf(count))
    return count
}

internal inline fun vfsSleep(
    vfsAddress: Long,
    microseconds: Int
): Int {
    val state = VfsStates[vfsAddress] ?: return 0
    return state.callbacks.xSleep(microseconds)
}

internal inline fun vfsCurrentTime(
    vfsAddress: Long,
    setTimeOut: (Double) -> Unit
): Int {
    val state = VfsStates[vfsAddress] ?: return SqliteResultCode.ERROR.code
    setTimeOut(state.callbacks.xCurrentTime())
    return SqliteResultCode.OK.code
}

internal inline fun vfsGetLastError(
    vfsAddress: Long,
    nByte: Int,
    writeOut: (ByteArray) -> Unit
): Int {
    val state = VfsStates[vfsAddress] ?: return 0
    val (code, message) = state.callbacks.xGetLastError(nByte) ?: return 0
    if (message != null && nByte > 0) {
        val bytes = message.encodeToByteArray()
        val count = minOf(bytes.size, nByte - 1)
        writeOut(if (count == bytes.size) bytes else bytes.copyOf(count))
    }
    return code
}

internal inline fun vfsCurrentTimeInt64(
    vfsAddress: Long,
    setTimeOut: (Long) -> Unit
): Int {
    val state = VfsStates[vfsAddress] ?: return SqliteResultCode.ERROR.code
    setTimeOut(state.callbacks.xCurrentTimeInt64())
    return SqliteResultCode.OK.code
}

internal inline fun ioClose(fileAddress: Long): Int {
    val file = OpenFileStates.remove(fileAddress) ?: return SqliteResultCode.OK.code
    return file.xClose().code
}

internal inline fun ioRead(
    fileAddress: Long,
    amount: Int,
    offset: Long,
    writeOut: (ByteArray) -> Unit
): Int {
    if (amount <= 0) return SqliteResultCode.OK.code
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.READ.code
    val buffer = ByteArray(amount)
    val result = file.xRead(buffer, amount, offset)
    if (result == SqliteResultCode.OK || result == SqliteResultCode.IOERR.SHORT_READ) {
        writeOut(buffer)
    } else {
        writeOut(ByteArray(amount))
    }
    return result.code
}

internal inline fun ioWrite(
    fileAddress: Long,
    buffer: ByteArray,
    amount: Int,
    offset: Long
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.WRITE.code
    return file.xWrite(buffer, amount, offset).code
}

internal inline fun ioTruncate(
    fileAddress: Long,
    size: Long
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.TRUNCATE.code
    return file.xTruncate(size).code
}

internal inline fun ioSync(
    fileAddress: Long,
    flags: Int
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.FSYNC.code
    return file.xSync(flags).code
}

internal inline fun ioFileSize(
    fileAddress: Long,
    setSizeOut: (Long) -> Unit
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.FSTAT.code
    val size = file.xFileSize()
    if (size < 0) return SqliteResultCode.IOERR.FSTAT.code
    setSizeOut(size)
    return SqliteResultCode.OK.code
}

internal inline fun ioLock(
    fileAddress: Long,
    lockType: Int
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.LOCK.code
    return file.xLock(lockType).code
}

internal inline fun ioUnlock(
    fileAddress: Long,
    lockType: Int
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.UNLOCK.code
    return file.xUnlock(lockType).code
}

internal inline fun ioCheckReservedLock(
    fileAddress: Long,
    setResOut: (Int) -> Unit
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.IOERR.CHECKRESERVEDLOCK.code
    setResOut(if (file.xCheckReservedLock()) 1 else 0)
    return SqliteResultCode.OK.code
}

internal inline fun ioFileControl(
    fileAddress: Long,
    op: Int
): Int {
    val file = OpenFileStates[fileAddress] ?: return SqliteResultCode.NOTFOUND.code
    return file.xFileControl(op).code
}

internal inline fun ioSectorSize(fileAddress: Long): Int {
    val file = OpenFileStates[fileAddress] ?: return 4096
    return file.xSectorSize()
}

internal inline fun ioDeviceCharacteristics(fileAddress: Long): Int {
    val file = OpenFileStates[fileAddress] ?: return 0
    return file.xDeviceCharacteristics()
}
