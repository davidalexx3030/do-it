package app.idive

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

/**
 * Runtime localization helper backed by Android's `values/strings.xml` (EN default)
 * plus `values-ar` (AR), `values-it` (IT), `values-de` (DE), `values-ru` (RU) and
 * `values-es` (ES). Works cleanly in Activity, AccessibilityService, ForegroundService,
 * TileService, and AppWidgetProvider with zero hardcoded UI strings.
 */
object Strings {
    const val LANG_EN = "en"
    const val LANG_AR = "ar"
    const val LANG_IT = "it"
    const val LANG_DE = "de"
    const val LANG_RU = "ru"
    const val LANG_ES = "es"

    /** All bundled UI languages, in picker order (Arabic follows English). */
    val supported = listOf(LANG_EN, LANG_AR, LANG_IT, LANG_DE, LANG_RU, LANG_ES)

    /** Exact match on a bundled code (BCP-47 prefix tolerated); anything else falls back to English. */
    fun normalize(code: String?): String {
        val base = code?.lowercase()?.substringBefore('-')?.trim()
        return if (base != null && base in supported) base else LANG_EN
    }

    /** The first choice for a new user: the phone language when bundled, else English. */
    fun deviceDefault(): String = normalize(Resources.getSystem().configuration.locales[0].language)

    /** Only Arabic mirrors RTL; every other UI language keeps the English LTR layout. */
    fun isRtl(lang: String): Boolean = normalize(lang) == LANG_AR

    fun localizedContext(base: Context, lang: String): Context {
        val code = normalize(lang)
        val locale = Locale.forLanguageTag(code)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        cfg.setLayoutDirection(locale)
        return base.createConfigurationContext(cfg)
    }

    fun of(base: Context, prefs: Prefs): Context = localizedContext(base, prefs.appLanguage)

    fun of(base: Context, arabic: Boolean): Context =
        localizedContext(base, if (arabic) LANG_AR else LANG_EN)
}
