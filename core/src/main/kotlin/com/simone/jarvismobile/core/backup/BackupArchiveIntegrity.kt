package com.simone.jarvismobile.core.backup

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Checks encrypted archive bytes against their manifest digest; does not attempt decryption. */
object BackupArchiveIntegrity {
    private const val HEX = "0123456789abcdef"
    private val digestShape = Regex("[a-fA-F0-9]{64}")

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        return buildString(64) {
            for (b in digest.digest()) {
                val value = b.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0xf])
            }
        }
    }

    fun matches(file: File, expectedSha256: String): Boolean =
        try {
            digestShape.matches(expectedSha256) && file.isFile && file.canRead() && file.length() > 0 &&
                sha256(file).equals(expectedSha256, ignoreCase = true)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
}
