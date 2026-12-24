package mihon.gradle.extensions

import org.gradle.api.tasks.testing.Test

/**
 * Runs one part of the tests, so CI can spread the suite over several machines. [shard] is `index/total`,
 * counted from 1. A class is placed by its name alone, so the parts never overlap and a new test always lands
 * in one; its nested classes stay with it.
 */
internal fun Test.runShard(shard: String) {
    val parts = shard.split("/").mapNotNull(String::toIntOrNull)
    require(parts.size == 2 && parts[0] in 1..parts[1]) { "testShard must be index/total, such as 1/3, not $shard" }
    val (index, total) = parts

    exclude { file ->
        val className = file.path.substringBefore('$').removeSuffix(".class")
        !file.isDirectory && Math.floorMod(className.hashCode(), total) != index - 1
    }
    // A small module may have no test class in this part.
    failOnNoDiscoveredTests.set(false)
}
