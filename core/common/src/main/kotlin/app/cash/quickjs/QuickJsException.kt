package app.cash.quickjs

/**
 * Exception type of the legacy Cash API, resolved by `compileOnly` extensions from the host at
 * runtime (e.g. Comix `ApicoreKey` and synchrony `Deobfuscator` catch it to survive throwing scripts).
 * Mirrors zhanghai's JNI `(message, stack)` shape; see `docs/dev/subsystems/ln-plugin-host.md`.
 */
class QuickJsException @JvmOverloads constructor(
    message: String?,
    val stack: String? = null,
) : RuntimeException(message)
