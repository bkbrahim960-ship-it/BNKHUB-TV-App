package com.nuvio.tv.core.plugin.cloudstream

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest

private val SHA256_HEX = Regex("[0-9a-f]{64}")

/** Reads at most [maxBytes]; null when the file is larger, however large the server said it was. */
internal fun readExtensionBytes(input: InputStream, maxBytes: Long): ByteArray? {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) return output.toByteArray()
        if (output.size() + read > maxBytes) return null
        output.write(buffer, 0, read)
    }
}

/** Compares a file with the repository's `sha256-<hex>` entry. Repositories that list no SHA-256 pass. */
internal fun extensionHashMatches(bytes: ByteArray, fileHash: String?): Boolean {
    val expected = fileHash?.trim()?.lowercase()?.removePrefix("sha256-")?.takeIf(SHA256_HEX::matches) ?: return true
    val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    return actual == expected
}
