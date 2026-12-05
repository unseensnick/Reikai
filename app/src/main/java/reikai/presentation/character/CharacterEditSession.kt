package reikai.presentation.character

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import reikai.domain.character.CharacterRepository
import reikai.domain.character.CharacterText
import reikai.domain.character.SheetCharacter
import reikai.domain.character.characterNameKey
import reikai.domain.library.StoredType

/**
 * One opening of a character in the editor. Every write takes [lock] and writes the draft as it is then, so a
 * debounced save landing after [flush] writes the newest text rather than putting an older one back. The id an
 * insert returns stays with this opening, so the next character opened never takes it over.
 */
class CharacterEditSession(
    private val type: StoredType,
    private val entryId: Long,
    opened: SheetCharacter?,
    private val repository: CharacterRepository,
    private val appScope: CoroutineScope,
) {

    val text: StateFlow<CharacterText>
        field = MutableStateFlow(opened?.text ?: CharacterText("", "", ""))

    /** The character's row once it has one; a new character gets it at its first name. */
    val id: StateFlow<Long?>
        field = MutableStateFlow(opened?.id)

    private var savedName = opened?.name
    private val lock = Mutex()
    private var pending: Job? = null

    /** Set by a keystroke and cleared by the write that takes it, so leaving with nothing typed writes nothing. */
    @Volatile
    private var dirty = false

    /** Whether typing has yet to land, which a reopening of this character must not seed past. */
    val isWriting get() = dirty || lock.isLocked

    fun edit(new: CharacterText) {
        text.value = new
        dirty = true
        pending?.cancel()
        pending = appScope.launch {
            delay(SAVE_DELAY_MILLIS)
            write()
        }
    }

    /** Writes what is typed now, for an editor leaving the screen with no save step to wait for. */
    fun flush() {
        pending?.cancel()
        appScope.launch { write() }
    }

    private suspend fun write() = withContext(NonCancellable) {
        lock.withLock {
            if (!dirty) return@withLock
            // Cleared before the draft is read, so a keystroke between the two is written again rather than lost
            dirty = false
            val draft = text.value
            // A cleared name keeps the last one, and a character never gets a row without one
            val name = draft.name.takeUnless { characterNameKey(it).isEmpty() } ?: savedName ?: return@withLock
            val named = draft.copy(name = name)
            when (val existing = id.value) {
                null -> id.value = repository.insert(type, entryId, named)
                else -> repository.update(type, existing, named)
            }
            savedName = named.name
        }
    }

    companion object {
        const val SAVE_DELAY_MILLIS = 500L
    }
}
