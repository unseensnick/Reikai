package reikai.translate

import reikai.translate.engine.GoogleCloudEngine

/**
 * The engines named in [engines] (joined by [TranslationPlanning.BILLED_TOGETHER]), each as its answers are credited
 * wherever they show: the reader's line and an export's metadata. Only the credit changes, never the engine's name,
 * which consent and billing key by.
 */
fun creditedEngines(engines: String): List<String> = engines.split(TranslationPlanning.BILLED_TOGETHER)
    .filter(String::isNotEmpty)
    .map { if (it == GoogleCloudEngine.NAME) GoogleCloudEngine.CREDIT else it }
    .distinct()

/** [creditedEngines] as one name, as a line shows them. */
fun creditedAs(engines: String): String = creditedEngines(engines).joinToString(TranslationPlanning.BILLED_TOGETHER)
