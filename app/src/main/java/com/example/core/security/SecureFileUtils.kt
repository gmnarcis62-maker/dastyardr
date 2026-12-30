package com.example.core.security

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Security utilities for handling sensitive local files (keys, migration journals, audio).
 * Never stores files outside the app-private sandbox and never logs file contents or paths.
 */
object SecureFileUtils {

    private const val ZERO_BUFFER_SIZE = 16 * 1024

    /**
     * Best-effort overwrite with zeros followed by fsync and delete.
     * Note: On modern flash/F2FS/ext4 SSDs with wear-leveling, physical block erasure
     * cannot be mathematically guaranteed, which is why sensitive persisted files must be encrypted.
     */
    fun secureDelete(file: File?): Boolean {
        if (file == null || !file.exists()) return true
        return runCatching {
            if (file.isFile) {
                val len = file.length()
                if (len > 0L) {
                    RandomAccessFile(file, "rw").use { raf ->
                        val zeros = ByteArray(ZERO_BUFFER_SIZE)
                        var remaining = len
                        raf.seek(0L)
                        while (remaining > 0L) {
                            val toWrite = minOf(remaining, zeros.size.toLong()).toInt()
                            raf.write(zeros, 0, toWrite)
                            remaining -= toWrite
                        }
                        runCatching { raf.fd.sync() }
                    }
                }
            }
            file.delete()
        }.getOrDefault(false)
    }

    /**
     * Writes bytes atomically via a sibling `.tmp` file + fsync + rename so crashes
     * never leave a half-written key blob or state file.
     */
    fun writeAtomicWithSync(target: File, data: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: target.absoluteFile.parentFile, "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(data)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (target.exists() && !target.delete()) {
                // On POSIX/Linux renameTo atomically replaces target even if it exists;
                // fallback check below verifies the rename succeeded.
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                secureDelete(tmp)
            }
        } catch (t: Throwable) {
            secureDelete(tmp)
            throw t
        }
    }

    fun wipeDirectoryContents(dir: File?) {
        if (dir == null || !dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                wipeDirectoryContents(child)
                runCatching { child.delete() }
            } else {
                secureDelete(child)
            }
        }
    }

    fun wipeBytes(bytes: ByteArray?) {
        bytes?.fill(0)
    }
}
