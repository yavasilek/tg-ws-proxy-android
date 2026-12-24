package com.amurcanov.tgwsproxy

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.security.SecureRandom
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val engineKey = stringPreferencesKey("engine_options_v1")
private val autoStartOnBootKey = booleanPreferencesKey("auto_start_on_boot")

// Keep the legacy file private even before the first launch after an upgrade.
// The secret never moves. Only non-secret preferences enter the backed-up file.
private val secretKeyPreference = stringPreferencesKey("secret_key")
private val lastBootKey = intPreferencesKey("last_handled_boot")

internal fun shouldHandleBoot(previous: Int?, current: Int, installedBeforeBoot: Boolean): Boolean =
    if (previous == null || current < 0) installedBeforeBoot else current != previous
private val Context.privateStore: DataStore<Preferences> by preferencesDataStore(name = "proxy_settings")

internal fun backupPreferences(source: Preferences): Preferences =
    source.toMutablePreferences().apply {
        remove(secretKeyPreference)
        remove(lastBootKey)
    }.toPreferences()

private class SplitSettings(private val context: Context) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData.asMap().isEmpty() && context.privateStore.data.first().asMap().isNotEmpty()

    override suspend fun migrate(currentData: Preferences): Preferences =
        backupPreferences(context.privateStore.data.first())

    // DataStore calls this after the new file is committed. Preserve concurrent key changes.
    override suspend fun cleanUp() {
        context.privateStore.edit {
            val secret = it[secretKeyPreference]
            val boot = it[lastBootKey]
            it.clear()
            if (boot != null) it[lastBootKey] = boot
            if (secret != null) it[secretKeyPreference] = secret
        }
    }
}

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "proxy_preferences",
    produceMigrations = { context -> listOf(SplitSettings(context), FreshInstallDefaults(context)) }
)

internal class FreshInstallDefaults(private val context: Context) : DataMigration<Preferences> {
    @Suppress("DEPRECATION")
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        if (autoStartOnBootKey in currentData && engineKey in currentData) return false
        if (currentData.asMap().isEmpty()) return true
        val app = context.packageManager.getPackageInfo(context.packageName, 0)
        return app.firstInstallTime == app.lastUpdateTime
    }

    override suspend fun migrate(currentData: Preferences): Preferences =
        currentData.toMutablePreferences().apply {
            if (autoStartOnBootKey !in this) this[autoStartOnBootKey] = true
            if (engineKey !in this) this[engineKey] = EngineOptions().toJson()
        }.toPreferences()

    override suspend fun cleanUp() = Unit
}

class SettingsStore(context: Context) {
    private val context = context.applicationContext

    companion object {
        const val DEFAULT_DIRECT_DC2_IP = "149.154.167.220"
        const val DEFAULT_DIRECT_DC4_IP = "149.154.167.220"
        private const val LEGACY_DIRECT_DC_IP = "149.154.167.220"
        const val DEFAULT_LOG_SHOW_INFO = true
        const val DEFAULT_LOG_SHOW_ERROR = true
    }

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val IS_DYNAMIC_COLOR = booleanPreferencesKey("is_dynamic_color")
        val THEME_PALETTE = stringPreferencesKey("theme_palette")
        val IS_DC_AUTO = booleanPreferencesKey("is_dc_auto")
        val DC2 = stringPreferencesKey("dc2")
        val DC4 = stringPreferencesKey("dc4")
        val PORT = stringPreferencesKey("port")
        val BIND_IP = stringPreferencesKey("bind_ip")
        val POOL_SIZE = intPreferencesKey("pool_size")
        val CFPROXY_ENABLED = booleanPreferencesKey("cfproxy_enabled")
        val CUSTOM_CF_DOMAIN_ENABLED = booleanPreferencesKey("custom_cf_domain_enabled")
        val CUSTOM_CF_DOMAIN = stringPreferencesKey("custom_cf_domain")
        val LOG_SHOW_INFO = booleanPreferencesKey("log_show_info")
        val LOG_SHOW_ERROR = booleanPreferencesKey("log_show_error")
        val LOG_SHOW_NULL = booleanPreferencesKey("log_show_null")
        val IS_EXPERIMENTAL_MODE = booleanPreferencesKey("is_experimental_mode")
        val UPDATE_LAST_CHECK_AT = longPreferencesKey("update_last_check_at")
        val UPDATE_LATEST_VERSION = stringPreferencesKey("update_latest_version")
        val UPDATE_LAST_ERROR = stringPreferencesKey("update_last_error")
        val UPDATE_CHECK_INTERVAL_HOURS = intPreferencesKey("update_check_interval_hours")
        val UPDATE_POSTPONE_UNTIL = longPreferencesKey("update_postpone_until")
        val UPDATE_POSTPONE_VERSION = stringPreferencesKey("update_postpone_version")
        val UPDATE_DIALOG_LAST_SHOWN_VERSION = stringPreferencesKey("update_dialog_last_shown_version")
        val UPDATE_DIALOG_LAST_SHOWN_AT = longPreferencesKey("update_dialog_last_shown_at")
        val UPDATE_DIALOG_LAST_ACTION_VERSION = stringPreferencesKey("update_dialog_last_action_version")
        val UPDATE_DIALOG_LAST_ACTION = stringPreferencesKey("update_dialog_last_action")
        val UPDATE_DIALOG_LAST_ACTION_AT = longPreferencesKey("update_dialog_last_action_at")
        val DIRECT_DC_DEFAULTS_MIGRATED = booleanPreferencesKey("direct_dc_defaults_migrated")
        val DIRECT_DC_DEFAULTS_V2_MIGRATED = booleanPreferencesKey("direct_dc_defaults_v2_migrated")
    }

    val engineOptions = context.dataStore.data.map { it[engineKey] }.distinctUntilChanged()
        .map { EngineOptions.fromJson(it ?: "{}") }

    suspend fun saveEngineOptions(value: EngineOptions) {
        context.dataStore.edit { it[engineKey] = value.toJson() }
    }

    val themeMode: Flow<String> = context.dataStore.data.map { it[Keys.THEME_MODE] ?: "system" }
    val isDynamicColor: Flow<Boolean> = context.dataStore.data.map { it[Keys.IS_DYNAMIC_COLOR] ?: true }
    val themePalette: Flow<String> = context.dataStore.data.map { it[Keys.THEME_PALETTE] ?: "indigo" }
    internal val connection = context.dataStore.data.map { prefs ->
        ConnectionSettings(
            bindIp = prefs[Keys.BIND_IP] ?: "127.0.0.1",
            port = prefs[Keys.PORT] ?: "1443",
            poolSize = prefs[Keys.POOL_SIZE] ?: 4,
            cfEnabled = prefs[Keys.CFPROXY_ENABLED] ?: true,
            customDomain = if (prefs[Keys.CUSTOM_CF_DOMAIN_ENABLED] == true)
                prefs[Keys.CUSTOM_CF_DOMAIN].orEmpty().trim() else "",
            dcAuto = prefs[Keys.IS_DC_AUTO] ?: true,
            experimental = prefs[Keys.IS_EXPERIMENTAL_MODE] ?: false,
            addresses = dcKeys.mapValues { (id, key) ->
                prefs[key] ?: when (id) {
                    2 -> DEFAULT_DIRECT_DC2_IP
                    4 -> DEFAULT_DIRECT_DC4_IP
                    else -> ""
                }
            },
            engineJson = prefs[engineKey] ?: "{}"
        )
    }.distinctUntilChanged()
    val port = connection.map { it.port }
    val autoStartOnBoot: Flow<Boolean> = context.dataStore.data.map { it[autoStartOnBootKey] ?: false }
    // Called by the activity, tile and boot receiver. A single DataStore transaction
    // decides the key even when the first two clients arrive at the same time.
    internal val secretKey = context.privateStore.data.map { prefs ->
        validSecret(prefs[secretKeyPreference]) ?: writeSecret(rotate = false)
    }.distinctUntilChanged()

    private suspend fun writeSecret(rotate: Boolean): String {
        val saved = context.privateStore.edit { prefs ->
            val current = validSecret(prefs[secretKeyPreference])
            if (rotate || current == null) {
                val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                prefs[secretKeyPreference] = bytes.joinToString("") { "%02x".format(it) }
            }
        }
        return requireNotNull(saved[secretKeyPreference])
    }

    internal suspend fun claimBoot(count: Int, installedBeforeBoot: Boolean): Boolean {
        var accepted = false
        context.privateStore.edit { prefs ->
            accepted = shouldHandleBoot(prefs[lastBootKey], count, installedBeforeBoot)
            if (count >= 0) prefs[lastBootKey] = count
        }
        return accepted
    }

    internal suspend fun rotateSecret() { writeSecret(rotate = true) }

    val logShowInfo: Flow<Boolean> = context.dataStore.data.map { it[Keys.LOG_SHOW_INFO] ?: DEFAULT_LOG_SHOW_INFO }
    val logShowError: Flow<Boolean> = context.dataStore.data.map { it[Keys.LOG_SHOW_ERROR] ?: DEFAULT_LOG_SHOW_ERROR }
    val logShowNull: Flow<Boolean> = context.dataStore.data.map { it[Keys.LOG_SHOW_NULL] ?: false }
    val updateLastCheckAt: Flow<Long> = context.dataStore.data.map { it[Keys.UPDATE_LAST_CHECK_AT] ?: 0L }
    val updateLatestVersion: Flow<String> = context.dataStore.data.map { it[Keys.UPDATE_LATEST_VERSION] ?: "" }
    val updateLastError: Flow<String> = context.dataStore.data.map { it[Keys.UPDATE_LAST_ERROR] ?: "" }
    val updateCheckIntervalHours: Flow<Int> = context.dataStore.data.map {
        it[Keys.UPDATE_CHECK_INTERVAL_HOURS] ?: DEFAULT_UPDATE_CHECK_INTERVAL_HOURS
    }
    val updatePostponeUntil: Flow<Long> = context.dataStore.data.map { it[Keys.UPDATE_POSTPONE_UNTIL] ?: 0L }
    val updatePostponeVersion: Flow<String> = context.dataStore.data.map { it[Keys.UPDATE_POSTPONE_VERSION] ?: "" }
    val updateDialogLastShownVersion: Flow<String> = context.dataStore.data.map { it[Keys.UPDATE_DIALOG_LAST_SHOWN_VERSION] ?: "" }
    val updateDialogLastShownAt: Flow<Long> = context.dataStore.data.map { it[Keys.UPDATE_DIALOG_LAST_SHOWN_AT] ?: 0L }
    val updateDialogLastActionVersion: Flow<String> = context.dataStore.data.map { it[Keys.UPDATE_DIALOG_LAST_ACTION_VERSION] ?: "" }
    val updateDialogLastAction: Flow<String> = context.dataStore.data.map { it[Keys.UPDATE_DIALOG_LAST_ACTION] ?: "" }
    val updateDialogLastActionAt: Flow<Long> = context.dataStore.data.map { it[Keys.UPDATE_DIALOG_LAST_ACTION_AT] ?: 0L }

    suspend fun saveThemeMode(mode: String) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode }
    }

    suspend fun saveDynamicColor(enabled: Boolean) {
        context.dataStore.edit { it[Keys.IS_DYNAMIC_COLOR] = enabled }
    }

    suspend fun saveThemePalette(palette: String) {
        context.dataStore.edit { it[Keys.THEME_PALETTE] = palette }
    }

    suspend fun saveLogFilters(info: Boolean, error: Boolean, isNull: Boolean) {
        context.dataStore.edit {
            it[Keys.LOG_SHOW_INFO] = info
            it[Keys.LOG_SHOW_ERROR] = error
            it[Keys.LOG_SHOW_NULL] = isNull
        }
    }

    suspend fun saveUpdateState(lastCheckAt: Long, latestVersion: String, error: String) {
        context.dataStore.edit {
            it[Keys.UPDATE_LAST_CHECK_AT] = lastCheckAt
            it[Keys.UPDATE_LATEST_VERSION] = latestVersion
            it[Keys.UPDATE_LAST_ERROR] = error
        }
    }

    suspend fun saveUpdateCheckIntervalHours(hours: Int) {
        context.dataStore.edit { it[Keys.UPDATE_CHECK_INTERVAL_HOURS] = hours }
    }

    suspend fun saveAutoStartOnBoot(enabled: Boolean) {
        context.dataStore.edit { it[autoStartOnBootKey] = enabled }
    }

    suspend fun saveUpdatePostpone(version: String, until: Long) {
        context.dataStore.edit {
            it[Keys.UPDATE_POSTPONE_VERSION] = version
            it[Keys.UPDATE_POSTPONE_UNTIL] = until
        }
    }

    suspend fun saveUpdateDialogShown(version: String, shownAt: Long) {
        context.dataStore.edit {
            it[Keys.UPDATE_DIALOG_LAST_SHOWN_VERSION] = version
            it[Keys.UPDATE_DIALOG_LAST_SHOWN_AT] = shownAt
        }
    }

    suspend fun saveUpdateDialogAction(version: String, action: String, actedAt: Long) {
        context.dataStore.edit {
            it[Keys.UPDATE_DIALOG_LAST_ACTION_VERSION] = version
            it[Keys.UPDATE_DIALOG_LAST_ACTION] = action
            it[Keys.UPDATE_DIALOG_LAST_ACTION_AT] = actedAt
        }
    }

    suspend fun migrateLegacyDefaults() {
        context.dataStore.edit {
            if (it[Keys.DIRECT_DC_DEFAULTS_V2_MIGRATED] == true) return@edit

            val dc2 = it[Keys.DC2].orEmpty().trim()
            if (dc2.isBlank() || dc2 == LEGACY_DIRECT_DC_IP) {
                it[Keys.DC2] = DEFAULT_DIRECT_DC2_IP
            }

            val dc4 = it[Keys.DC4].orEmpty().trim()
            if (dc4.isBlank() || dc4 == LEGACY_DIRECT_DC_IP) {
                it[Keys.DC4] = DEFAULT_DIRECT_DC4_IP
            }

            it[Keys.DIRECT_DC_DEFAULTS_MIGRATED] = true
            it[Keys.DIRECT_DC_DEFAULTS_V2_MIGRATED] = true
        }
    }

    internal suspend fun saveConnection(value: ConnectionSettings) {
        context.dataStore.edit { prefs ->
            prefs[Keys.IS_DC_AUTO] = value.dcAuto
            prefs[Keys.IS_EXPERIMENTAL_MODE] = value.experimental
            prefs[Keys.BIND_IP] = value.bindIp
            prefs[Keys.PORT] = value.port
            prefs[Keys.POOL_SIZE] = value.poolSize
            prefs[Keys.CFPROXY_ENABLED] = value.cfEnabled
            for ((id, key) in dcKeys) prefs[key] = value.addresses[id].orEmpty()
            // Engine, legacy custom domain and the private secret have separate writers.
        }
    }
}
