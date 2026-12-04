package exh.md.utils

@Suppress("unused")
enum class MdLang(val lang: String, val extLang: String = lang) {
    ENGLISH("en"),
    JAPANESE("ja"),
    POLISH("pl"),
    SERBIAN("sr"),
    DUTCH("nl"),
    ITALIAN("it"),
    RUSSIAN("ru"),
    GERMAN("de"),
    HUNGARIAN("hu"),
    FRENCH("fr"),
    FINNISH("fi"),
    VIETNAMESE("vi"),
    GREEK("el"),
    BULGARIAN("bg"),
    SPANISH_ES("es"),
    PORTUGUESE_BR("pt-br", "pt-BR"),
    PORTUGUESE("pt"),
    SWEDISH("sv"),
    ARABIC("ar"),
    DANISH("da"),
    CHINESE_SIMPLIFIED("zh", "zh-Hans"),
    BENGALI("bn"),
    ROMANIAN("ro"),
    CZECH("cs"),
    MONGOLIAN("mn"),
    TURKISH("tr"),
    INDONESIAN("id"),
    KOREAN("ko"),
    SPANISH_LATAM("es-la", "es-419"),
    PERSIAN("fa"),
    MALAY("ms"),
    THAI("th"),
    CATALAN("ca"),
    FILIPINO("tl", "fil"),
    CHINESE_TRAD("zh-hk", "zh-Hant"),
    UKRAINIAN("uk"),
    BURMESE("my"),
    LINTHUANIAN("lt"),
    HEBREW("he"),
    HINDI("hi"),
    NORWEGIAN("no"),
    NEPALI("ne"),
    LATIN("la"),
    TAMIL("ta"),
    KAZAKH("kk"),
    AFRIKAANS("af"),
    AZERBAIJANI("az"),
    BELARUSIAN("be"),
    CHUVASH("cv"),
    ESPERANTO("eo"),
    ESTONIAN("et"),
    BASQUE("eu"),
    IRISH("ga"),
    CROATIAN("hr"),
    JAVANESE("jv"),
    GEORGIAN("ka"),
    SLOVAK("sk"),
    ALBANIAN("sq"),
    TELUGU("te"),
    URDU("ur"),
    UZBEK("uz"),

    // The extension's all-languages source: MangaDex has no such code, so requests drop the language
    // filter and descriptions label each alternative title with its language.
    ALL("all"),
    ;

    companion object {
        fun fromIsoCode(isoCode: String): MdLang? =
            entries.firstOrNull {
                it.lang == isoCode
            }

        fun fromExt(extLang: String): MdLang? =
            entries.firstOrNull {
                it.extLang == extLang
            }
    }
}
