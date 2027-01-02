package dev.armyja.cindylite

import android.app.Activity
import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.core.content.edit
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

internal class Catalogue(
    val tag: String,
    val text: (Int, Array<out Any?>) -> String,
    val quantity: (Int, Int, Array<out Any?>) -> String
)

// Background operations such as link and sign-in failures have no Compose scope.
// Publish the language and the resolver together, without retaining an Activity.
@Volatile internal lateinit var catalogue: Catalogue

internal fun tr(@StringRes id: Int, vararg args: Any?): String = catalogue.text(id, args)
// The quantity selects the plural and is always the first formatting argument.
internal fun trCount(@PluralsRes id: Int, count: Int, vararg args: Any?): String =
    catalogue.quantity(id, count, args)
internal fun uiLanguageTag() = catalogue.tag

internal fun Context.appLanguage(): String = if (Build.VERSION.SDK_INT >= 33) {
    val locales = getSystemService(LocaleManager::class.java).applicationLocales
    if (locales.isEmpty) "" else locales[0].toLanguageTag()
} else getSharedPreferences("settings", Context.MODE_PRIVATE).getString("language", "").orEmpty()

internal fun Context.supportedLanguages(): List<String> = buildList {
    resources.getXml(R.xml.locales_config).use { parser ->
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") {
                add(parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name"))
            }
        }
    }
}

internal fun Activity.selectLanguage(tag: String) {
    if (appLanguage() == tag) return
    if (Build.VERSION.SDK_INT >= 33) {
        getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
    } else {
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit { putString("language", tag) }
        (application as LiteApplication).reload()
        recreate()
    }
}

private fun Context.forLanguage(tag: String): Context {
    val config = Configuration(resources.configuration)
    config.setLocale(Locale.forLanguageTag(tag))
    return createConfigurationContext(config)
}

internal fun Context.withLanguage(): Context {
    if (Build.VERSION.SDK_INT >= 33) return this
    return appLanguage().takeIf { it.isNotEmpty() }?.let { forLanguage(it) } ?: this
}

class LiteApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        reload()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        reload()
    }

    internal fun reload() {
        val supported = supportedLanguages()
        val selected = appLanguage()
        val preferences = if (selected.isEmpty()) resources.configuration.locales else LocaleList.forLanguageTags(selected)
        val tag = (0 until preferences.size()).firstNotNullOfOrNull { index ->
            val locale = preferences[index]
            supported.firstOrNull { it.equals(locale.toLanguageTag(), ignoreCase = true) }
                ?: supported.firstOrNull { Locale.forLanguageTag(it).language == locale.language }
        } ?: supported.first()
        val strings = forLanguage(tag).resources
        catalogue = Catalogue(tag, text = { id, args ->
            if (args.isEmpty()) strings.getString(id) else strings.getString(id, *args)
        }, quantity = { id, count, args -> strings.getQuantityString(id, count, count, *args) })
    }
}
