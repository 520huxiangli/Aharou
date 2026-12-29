package com.aharou.feature.agent.domain.suggestion

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.R
import com.aharou.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.MonthDay
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.careData by preferencesDataStore(name = "chat_care", corruptionHandler = preferencesCorruptionHandler)

enum class CareOption(val field: String, val label: Int) {
    ENABLED("enabled", R.string.care_title), WEATHER("weather", R.string.care_weather),
    PROJECTS("projects", R.string.care_projects), WORK("work", R.string.care_work),
    AGENDA("agenda", R.string.care_agenda), NEWS("news", R.string.care_news),
    INTERESTS("interests", R.string.care_interests),
    BREAKS("breaks", R.string.care_breaks), NOTIFY("notify", R.string.care_notify),
}

@Serializable
data class CarePreferences(
    val disabled: Set<String> = emptySet(),
    val city: String = "",
    val quietStart: Int = 23,
    val quietEnd: Int = 8,
    val birthday: String = "",
    val muted: Set<String> = emptySet(),
) {
    fun allows(option: CareOption) = option.field !in disabled
    fun toggle(option: CareOption, on: Boolean) = copy(disabled = if (on) disabled - option.field else disabled + option.field)
    fun quiet(hour: Int) = when {
        quietStart == quietEnd -> false
        quietStart < quietEnd -> hour in quietStart until quietEnd
        else -> hour >= quietStart || hour < quietEnd
    }
    fun valid() = quietStart in 0..23 && quietEnd in 0..23 && city.length <= 80 &&
        city.none { it.isISOControl() } && (birthday.isBlank() || runCatching { MonthDay.parse("--$birthday") }.isSuccess)
}

@Singleton
class CareSettings @Inject constructor(@ApplicationContext private val context: Context) {
    private val key = stringPreferencesKey("preferences")
    private val json = Json { ignoreUnknownKeys = true }
    private fun decode(raw: String?) = raw?.let { json.decodeFromString<CarePreferences>(it) } ?: CarePreferences()
    val flow = context.careData.data.map { decode(it[key]) }.distinctUntilChanged()
    suspend fun update(change: (CarePreferences) -> CarePreferences) {
        context.careData.edit { prefs ->
            val next = change(decode(prefs[key]))
            require(next.valid())
            prefs[key] = json.encodeToString(next)
        }
        CareWorker.checkSoon(context)
    }
}
