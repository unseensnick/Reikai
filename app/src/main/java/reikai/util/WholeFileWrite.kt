package reikai.util

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Replaces this file with [text] in one step: written beside it first, then moved over it, as Mihon's AtomicFile
 * writes its index, so a kill or a failure mid-write keeps the last whole copy.
 */
fun File.writeTextWhole(text: String) {
    val part = File(path + ".part")
    part.writeText(text)
    Files.move(part.toPath(), toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}
