package reikai.util

import logcat.LogPriority
import logcat.LogcatLogger

/** What [block] logs. The logging it turns on, off in a unit test otherwise, is gone again for the next test. */
fun messagesLogged(block: () -> Unit): List<String> {
    val logged = mutableListOf<String>()
    val logger = object : LogcatLogger {
        override fun log(priority: LogPriority, tag: String, message: String) {
            logged += message
        }
    }
    LogcatLogger.install()
    LogcatLogger.loggers += logger
    try {
        block()
    } finally {
        LogcatLogger.loggers -= logger
        LogcatLogger.uninstall()
    }
    return logged
}
