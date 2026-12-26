package dev.eno2.openrgbremote.feature.profiles

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Imports larger than this are certainly not profile files. */
internal const val MAX_IMPORT_BYTES = 1_000_000

/** What reading a user-picked import file resulted in. */
sealed interface ImportFile {
    data class Content(val json: String) : ImportFile
    data object TooLarge : ImportFile
    data object Unreadable : ImportFile
}

/** Reads and closes [input], giving up once it exceeds [MAX_IMPORT_BYTES]. Blocks, so call off the main thread. */
internal fun readImportFile(input: InputStream?): ImportFile {
    if (input == null) return ImportFile.Unreadable
    return runCatching {
        input.use {
            // Manual loop: InputStream.readNBytes needs API 33.
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() <= MAX_IMPORT_BYTES) {
                val read = it.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            if (out.size() > MAX_IMPORT_BYTES) ImportFile.TooLarge else ImportFile.Content(out.toString(Charsets.UTF_8.name()))
        }
    }.getOrDefault(ImportFile.Unreadable)
}
