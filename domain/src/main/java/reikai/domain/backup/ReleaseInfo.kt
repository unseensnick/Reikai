@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package reikai.domain.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

/** Portable chapter evidence. A missing numeric label differs from an explicitly empty one. */
@Serializable
data class ReleaseInfo(
    @ProtoNumber(1) val key: String = "",
    @ProtoNumber(2) val unavailableAt: Long? = null,
    @ProtoNumber(3) val volume: String? = null,
    @ProtoNumber(4) val number: String? = null,
    @ProtoNumber(5) val language: String? = null,
    @ProtoNumber(6) val aliases: List<String> = emptyList(),
    @ProtoNumber(7) val decisions: List<ReleaseDecision> = emptyList(),
    @ProtoNumber(8) val unsafe: Boolean = false,
    @ProtoNumber(9) val sourceNumber: Double? = null,
    @ProtoNumber(10) val copyMark: Long? = null,
    @ProtoNumber(11) val fileAddress: String? = null,
    /** The number the source itself gave, -1 for none. Null when unknown: the chapter's own may be a guess. */
    @ProtoNumber(12) val rawNumber: Double? = null,
)

@Serializable
data class ReleaseDecision(
    @ProtoNumber(1) val field: String,
    @ProtoNumber(2) val cleared: Boolean,
    @ProtoNumber(3) val value: String? = null,
    @ProtoNumber(4) val origin: String,
    @ProtoNumber(5) val revision: Long,
)

@Serializable
data class ReleaseActivity(
    @ProtoNumber(1) val key: String,
    @ProtoNumber(2) val url: String,
    @ProtoNumber(3) val readAt: Long? = null,
    @ProtoNumber(4) val duration: Long? = null,
    @ProtoNumber(5) val listened: Long = 0,
    @ProtoNumber(6) val sessions: List<ReleaseSession> = emptyList(),
    @ProtoNumber(7) val unsafe: Boolean = false,
    @ProtoNumber(8) val label: ReleaseLabel? = null,
)

/** History alone needs the same evidence as a chapter when devices minted separate keys. */
@Serializable
data class ReleaseLabel(
    @ProtoNumber(1) val name: String,
    @ProtoNumber(2) val sourceNumber: Double,
    @ProtoNumber(3) val volume: String? = null,
    @ProtoNumber(4) val number: String? = null,
    @ProtoNumber(5) val language: String? = null,
    @ProtoNumber(6) val groups: List<String> = emptyList(),
    @ProtoNumber(7) val corrected: Boolean = false,
)

@Serializable
data class ReleaseSession(
    @ProtoNumber(1) val endedAt: Long,
    @ProtoNumber(2) val duration: Long,
)

/** Kept parallel to the decoded chapters until ownership has been checked, before any URL folding. */
data class ReleaseInput(
    val url: String,
    val info: ReleaseInfo,
    val state: RestoredChapterState,
    val number: Double,
    val words: Long = 0,
    val name: String = "",
    val pageCount: Int = 0,
    val groups: List<String> = emptyList(),
    val noLocalFiles: Boolean = false,
)
