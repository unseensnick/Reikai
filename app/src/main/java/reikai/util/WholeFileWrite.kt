package reikai.util

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Replaces this file with [text] in one step: written beside it and forced to disk, then moved over it, so a kill, a
 * failure or a power cut mid-write keeps the last whole copy. Unforced, the move can reach the disk before the text
 * does, which leaves an empty file.
 */
fun File.writeTextWhole(text: String) {
    // Named apart per write, since two writes of one file can run at once
    val part = File.createTempFile(name, ".part", parentFile)
    try {
        FileOutputStream(part).use {
            it.write(text.toByteArray())
            it.channel.force(true)
        }
        Files.move(part.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        // Gone already once moved; a write that failed leaves no stray file behind
        part.delete()
    }
}
