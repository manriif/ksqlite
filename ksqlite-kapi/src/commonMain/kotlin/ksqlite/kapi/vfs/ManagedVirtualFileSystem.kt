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

import ksqlite.capi.vfs.ManagedSqliteVfs
import ksqlite.capi.vfs.callbacks.SqliteVfsAccessResult
import ksqlite.capi.vfs.callbacks.SqliteVfsCallbacks
import ksqlite.capi.vfs.callbacks.SqliteVfsFile
import ksqlite.capi.vfs.callbacks.SqliteVfsOpenResult
import ksqlite.kapi.SQLiteException
import ksqlite.types.SqliteAccessFlag
import ksqlite.types.SqliteOpenFlag
import ksqlite.types.SqliteResultCode
import kotlin.random.Random

/**
 * Base class for user-implemented [VirtualFileSystem]s in Kotlin.
 *
 * Register instances through [VirtualFileSystemManager.register] and close them when they are
 * no longer needed.
 */
public abstract class ManagedVirtualFileSystem private constructor(
    private val state: State
) : VirtualFileSystem(state.sqliteVfs.vfs) {

    public constructor(
        name: String,
        maxPathname: Int = 512
    ) : this(State(name, maxPathname))

    init {
        state.owner = this
    }

    /**
     * Opens the file at [fileName] with [flags] and returns a [VirtualFile].
     */
    public abstract fun open(
        fileName: String?,
        flags: SqliteOpenFlag.Vfs
    ): VirtualFile

    /**
     * Deletes the file at [name].
     */
    public open fun delete(name: String, syncDir: Boolean): SqliteResultCode =
        SqliteResultCode.IOERR.DELETE

    /**
     * Checks whether [name] is accessible according to [flags].
     */
    public open fun access(name: String, flags: SqliteAccessFlag): Boolean = false

    /**
     * Checks whether [name] is accessible according to [flags], returning a
     * [SqliteVfsAccessResult] so implementations can report I/O errors.
     */
    public open fun accessResult(name: String, flags: SqliteAccessFlag): SqliteVfsAccessResult =
        SqliteVfsAccessResult.Success(access(name, flags))

    /**
     * Converts [name] into a canonical full pathname.
     */
    public open fun fullPathname(name: String): String = name

    /**
     * Generates [size] bytes of randomness.
     */
    public open fun randomness(size: Int): ByteArray = Random.nextBytes(size)

    /**
     * Sleeps for at least [microseconds] microseconds and returns the actual microseconds slept.
     */
    public open fun sleep(microseconds: Int): Int = 0

    /**
     * Returns the current time as a Julian day number.
     */
    public open fun currentTime(): Double = 0.0

    /**
     * Returns the current time in milliseconds since the Julian epoch (-4713-11-24 12:00:00 UTC).
     */
    public open fun currentTimeInt64(): Long = (currentTime() * 86_400_000.0).toLong()

    /**
     * Optionally returns the last error code and message (up to [maxBytes] UTF-8 bytes).
     */
    public open fun getLastError(maxBytes: Int): Pair<Int, String?>? = null

    override fun onClose() {
        state.sqliteVfs.close()
    }

    private class State(name: String, maxPathname: Int) : SqliteVfsCallbacks {

        lateinit var owner: ManagedVirtualFileSystem

        val sqliteVfs: ManagedSqliteVfs = ManagedSqliteVfs(
            name = name,
            maxPathname = maxPathname,
            callbacks = this
        )

        override fun xOpen(
            name: String?,
            flags: SqliteOpenFlag.Vfs,
            outFlags: (SqliteOpenFlag.Vfs) -> Unit
        ): SqliteVfsOpenResult {
            val file = try {
                owner.open(name, flags)
            } catch (e: SQLiteException) {
                return SqliteVfsOpenResult.Failure(e.result)
            } catch (_: Throwable) {
                return SqliteVfsOpenResult.Failure(SqliteResultCode.CANTOPEN)
            }
            outFlags(flags)
            return SqliteVfsOpenResult.Success(FileAdapter(file))
        }

        override fun xDelete(name: String, syncDir: Boolean): SqliteResultCode =
            owner.delete(name, syncDir)

        override fun xAccess(name: String, flags: SqliteAccessFlag): SqliteVfsAccessResult =
            owner.accessResult(name, flags)

        override fun xFullPathname(name: String): String =
            owner.fullPathname(name)

        override fun xRandomness(size: Int): ByteArray =
            owner.randomness(size)

        override fun xSleep(microseconds: Int): Int =
            owner.sleep(microseconds)

        override fun xCurrentTime(): Double =
            owner.currentTime()

        override fun xGetLastError(maxBytes: Int): Pair<Int, String?>? =
            owner.getLastError(maxBytes)

        override fun xCurrentTimeInt64(): Long =
            owner.currentTimeInt64()
    }

    private class FileAdapter(private val file: VirtualFile) : SqliteVfsFile {
        override fun xClose(): SqliteResultCode = file.close()
        override fun xRead(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode =
            file.read(buffer, amount, offset)
        override fun xWrite(buffer: ByteArray, amount: Int, offset: Long): SqliteResultCode =
            file.write(buffer, amount, offset)
        override fun xTruncate(size: Long): SqliteResultCode = file.truncate(size)
        override fun xSync(flags: Int): SqliteResultCode = file.sync(flags)
        override fun xFileSize(): Long = file.fileSize()
        override fun xLock(lockType: Int): SqliteResultCode = file.lock(lockType)
        override fun xUnlock(lockType: Int): SqliteResultCode = file.unlock(lockType)
        override fun xCheckReservedLock(): Boolean = file.checkReservedLock()
        override fun xFileControl(op: Int): SqliteResultCode = file.fileControl(op)
        override fun xSectorSize(): Int = file.sectorSize()
        override fun xDeviceCharacteristics(): Int = file.deviceCharacteristics()
    }
}
