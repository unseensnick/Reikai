package reikai.translate

/**
 * Where an engine's models on the device stand, the page models' and a language model's alike: on the device, on
 * their way, never fetched or taken off, or a download failed.
 */
enum class ModelsState { READY, DOWNLOADING, MISSING, FAILED }
