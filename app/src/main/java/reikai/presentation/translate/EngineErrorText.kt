package reikai.presentation.translate

import androidx.compose.runtime.Composable
import dev.icerock.moko.resources.StringResource
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/** Why an engine failed, in words a reader can act on, for the reader's line and Test engine alike. */
@Composable
fun engineErrorText(code: ErrorCode): String = stringResource(engineErrorResource(code))

/** [engineErrorText] as a resource, for a notification. */
internal fun engineErrorResource(code: ErrorCode): StringResource =
    when (code) {
        ErrorCode.UNKNOWN -> MR.strings.translation_error_unknown
        ErrorCode.NETWORK_ERROR -> MR.strings.translation_error_network
        ErrorCode.API_KEY_INVALID -> MR.strings.translation_error_key_invalid
        ErrorCode.API_KEY_MISSING -> MR.strings.translation_error_key_missing
        ErrorCode.RATE_LIMITED -> MR.strings.translation_error_rate_limited
        ErrorCode.QUOTA_EXCEEDED -> MR.strings.translation_error_quota
        ErrorCode.LANGUAGE_NOT_SUPPORTED -> MR.strings.translation_error_language
        ErrorCode.TEXT_TOO_LONG -> MR.strings.translation_error_too_long
        ErrorCode.SERVICE_UNAVAILABLE -> MR.strings.translation_error_unavailable
        ErrorCode.BAD_ANSWER -> MR.strings.translation_error_bad_answer
        ErrorCode.CUT_OFF -> MR.strings.translation_error_cut_off
        ErrorCode.DECLINED -> MR.strings.translation_error_declined
        ErrorCode.MODEL_DOWNLOAD_FAILED -> MR.strings.translation_error_model
        ErrorCode.STORAGE_FAILED -> MR.strings.translation_error_storage
        ErrorCode.NO_PAGES -> MR.strings.page_list_empty_error
    }
