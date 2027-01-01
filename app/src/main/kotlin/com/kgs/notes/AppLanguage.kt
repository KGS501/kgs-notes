package com.kgs.notes

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import java.lang.ref.WeakReference

private class LocalizedResourcesCacheEntry(
    val baseResources: WeakReference<Resources>,
    val localeTags: String,
    val baseConfiguration: Configuration,
    val localizedResources: Resources,
)

@Volatile
private var cachedLocalizedResources: LocalizedResourcesCacheEntry? = null
private val localizedResourcesLock = Any()

/** Application-owned work also follows the selected app language on Android 12 and earlier. */
internal fun Context.localizedResources(): Resources {
    val locales = AppCompatDelegate.getApplicationLocales()
    val baseResources = resources
    if (locales.isEmpty) return baseResources
    val localeTags = locales.toLanguageTags()
    val currentConfig = baseResources.configuration
    cachedLocalizedResources?.let { cached ->
        if (cached.baseResources.get() === baseResources &&
            cached.localeTags == localeTags &&
            cached.baseConfiguration == currentConfig
        ) {
            return cached.localizedResources
        }
    }
    return synchronized(localizedResourcesLock) {
        cachedLocalizedResources?.let { cached ->
            if (cached.baseResources.get() === baseResources &&
                cached.localeTags == localeTags &&
                cached.baseConfiguration == currentConfig
            ) {
                return@synchronized cached.localizedResources
            }
        }
        val snapshot = Configuration(currentConfig)
        val configuration = Configuration(snapshot).apply {
            setLocales(LocaleList.forLanguageTags(localeTags))
        }
        val localized = createConfigurationContext(configuration).resources
        cachedLocalizedResources = LocalizedResourcesCacheEntry(
            baseResources = WeakReference(baseResources),
            localeTags = localeTags,
            baseConfiguration = snapshot,
            localizedResources = localized,
        )
        localized
    }
}
