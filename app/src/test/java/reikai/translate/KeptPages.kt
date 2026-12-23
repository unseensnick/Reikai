package reikai.translate

/** The bytes a kept page or record holds, null for none and for a folder that could not tell, for an assertion. */
fun KeptPage.keptBytes(): ByteArray? = fold({ it }, { null }, { null })
