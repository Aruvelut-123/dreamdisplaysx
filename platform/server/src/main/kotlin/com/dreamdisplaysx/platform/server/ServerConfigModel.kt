package com.dreamdisplaysx.platform.server

import com.dreamdisplaysx.platform.server.storage.StorageBackend
import com.dreamdisplaysx.util.asJsonObjectOrNull
import com.dreamdisplaysx.util.json.DreamJson
import com.dreamdisplaysx.util.toPlainJsonValue
import org.slf4j.Logger
import org.tomlj.TomlTable
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * `config.toml` shape shared by every server platform (`Paper`, Fabric, NeoForge). [Config] and
 * [VanillaConfig] each own only the platform-specific I / O (resource lookup, data directory,
 * `Material` resolution) and delegate parsing/language-loading here so the two never drift.
 */

/** Language section of the config. */
data class LanguageSection(
    val default_language: String = "en",
)

/** Settings section of the config. */
data class SettingsSection(
    val reports: ReportsConfig = ReportsConfig(),
    val updates: UpdatesConfig = UpdatesConfig(),
    val display: DisplayConfig = DisplayConfig(),
    val fullscreen: FullscreenConfig = FullscreenConfig(),
    val customMedia: CustomMediaConfig = CustomMediaConfig(),
) {
    // Reports
    val webhookUrl get() = reports.webhook_url
    val reportCooldown get() = reports.cooldown * 1000L

    // Updates
    val repoName get() = updates.repo_name
    val repoOwner get() = updates.repo_owner
    val updatesEnabled get() = display.updates && updates.enabled

    // Particles
    val particlesEnabled get() = display.particles
    val particleRenderDelay = 2

    // Mod detection
    val modDetectionEnabled get() = display.mod_detection_enabled

    // Display
    val minWidth get() = display.min_width
    val minHeight get() = display.min_height
    val maxWidth get() = display.max_width
    val maxHeight get() = display.max_height

    /** Max displays one player may own at once; `0` or less means no limit. Bypassed by [PermissionsSection.createBypass]. */
    val maxDisplaysPerPlayer get() = display.max_displays_per_player

    /** Volume in [0, 1] ready for the wire. */
    val defaultVolume get() = (display.default_volume / 100f).coerceIn(0f, 1f)

    /** Default stretch mode for new displays. */
    val defaultStretchMode get() = display.default_stretch_mode

    // Custom media (player-pasted links)
    val customMediaPolicy: com.dreamdisplaysx.api.security.policy.CustomMediaPolicy.Settings
        get() = com.dreamdisplaysx.api.security.policy.CustomMediaPolicy.Settings(
            enabled = customMedia.enabled,
            allowedHosts = customMedia.allowed_hosts,
            blockedHosts = customMedia.blocked_hosts,
        )

    // Fullscreen broadcasts
    val fullscreenAllowForced get() = fullscreen.allow_forced
    val fullscreenQualityCap get() = fullscreen.quality_cap
    val fullscreenDefaultMode: com.dreamdisplaysx.api.playback.model.FullscreenMode
        get() = runCatching { com.dreamdisplaysx.api.playback.model.FullscreenMode.valueOf(fullscreen.default_mode.uppercase()) }
            .getOrDefault(com.dreamdisplaysx.api.playback.model.FullscreenMode.STANDARD)

    /** Reports section. */
    data class ReportsConfig(
        val webhook_url: String = "",
        val cooldown: Int = 15,
    )

    /** Updates section. */
    data class UpdatesConfig(
        val enabled: Boolean = true,
        val repo_name: String = "dreamdisplaysx",
        val repo_owner: String = "arnodoelinger",
    )

    /** Display section. Materials are registry ids (e.g. `minecraft:diamond_axe`); platform code
     *  resolves them to their own material type (see `selectionMaterial`/`baseMaterial` in [Config]/[VanillaConfig]). */
    data class DisplayConfig(
        val selection_material: String = "minecraft:diamond_axe",
        val base_material: String = "minecraft:black_concrete",
        val updates: Boolean = true,
        val particles: Boolean = true,
        val particles_color: String = "#00FFFF",
        val mod_detection_enabled: Boolean = true,
        val min_width: Int = 1,
        val min_height: Int = 1,
        val max_width: Int = 32,
        val max_height: Int = 24,
        val default_volume: Int = 50,
        val max_displays_per_player: Int = 100,
        val default_stretch_mode: String = "LETTERBOX",
    )

    /**
     * Custom-media section: the policy for links players paste themselves, as opposed to the
     * platform pages the mod resolves. Off-by-host rather than off-by-default, so the feature works
     * out of the box while still giving an operator a switch and an allow / block list.
     */
    data class CustomMediaConfig(
        val enabled: Boolean = true,
        val allowed_hosts: List<String> = emptyList(),
        val blocked_hosts: List<String> = emptyList(),
    )

    /** Fullscreen broadcast section. */
    data class FullscreenConfig(
        val default_mode: String = "STANDARD",
        val allow_forced: Boolean = true,
        val quality_cap: Int = 1080,
    )

    }

/** Storage section of the config. */
data class StorageSection(
    val storage: StorageConfig = StorageConfig(),
) {
    val type get() = storage.type
    val host get() = storage.host
    val port get() = storage.port
    val database get() = storage.database
    val password get() = storage.password
    val username get() = storage.username
    val tablePrefix get() = storage.table_prefix
    val useSSL get() = storage.use_ssl
    val jdbcUrl get() = storage.jdbc_url

    data class StorageConfig(
        val type: String = StorageBackend.SQLITE.configToken,
        val host: String = "localhost",
        val port: String = "3306",
        val database: String = "my_database",
        val password: String = "veryStrongPassword",
        val username: String = "username",
        val table_prefix: String = "",
        val use_ssl: Boolean = false,
        val jdbc_url: String = "",
    )
}

/** Permissions section of the config. */
data class PermissionsSection(
    val permissions: PermissionsConfig = PermissionsConfig(),
) {
    val create get() = permissions.create
    val video get() = permissions.video
    val info get() = permissions.info
    val premium get() = permissions.premium
    val delete get() = permissions.delete
    val list get() = permissions.list
    val reload get() = permissions.reload
    val updates get() = permissions.updates
    val help get() = permissions.help
    val stats get() = permissions.stats
    val toggleOthers get() = permissions.toggle_others
    val local get() = permissions.local
    val synced get() = permissions.synced
    val broadcast get() = permissions.broadcast
    val watchparty get() = permissions.watchparty
    val lock get() = permissions.lock
    val deleteOthers get() = permissions.delete_others
    val createBypass get() = permissions.create_bypass
    val fullscreenStart get() = permissions.fullscreen_start
    val fullscreenStop get() = permissions.fullscreen_stop
    val fullscreenList get() = permissions.fullscreen_list
    val fullscreenNetwork get() = permissions.fullscreen_network
    val remote get() = permissions.remote
    val custom get() = permissions.custom
    val name get() = permissions.name
    val nameOthers get() = permissions.name_others
    val schedule get() = permissions.schedule
    val scheduleOthers get() = permissions.schedule_others
    val login get() = permissions.login
    val logout get() = permissions.logout

    data class PermissionsConfig(
        val create: String = "dreamdisplaysx.create",
        val video: String = "dreamdisplaysx.video",
        val info: String = "dreamdisplaysx.info",
        val premium: String = "group.premium",
        val delete: String = "dreamdisplaysx.delete",
        val list: String = "dreamdisplaysx.list",
        val reload: String = "dreamdisplaysx.reload",
        val updates: String = "dreamdisplaysx.updates",
        val help: String = "dreamdisplaysx.help",
        val stats: String = "dreamdisplaysx.stats",
        val toggle_others: String = "dreamdisplaysx.toggle.others",
        val local: String = "dreamdisplaysx.local",
        val synced: String = "dreamdisplaysx.synced",
        val broadcast: String = "dreamdisplaysx.broadcast",
        val watchparty: String = "dreamdisplaysx.watchparty",
        val lock: String = "dreamdisplaysx.lock",
        val delete_others: String = "dreamdisplaysx.delete.others",
        val create_bypass: String = "dreamdisplaysx.create.bypass",
        val fullscreen_start: String = "dreamdisplaysx.fullscreen.start",
        val fullscreen_stop: String = "dreamdisplaysx.fullscreen.stop",
        val fullscreen_list: String = "dreamdisplaysx.fullscreen.list",
        val fullscreen_network: String = "dreamdisplaysx.fullscreen.network",
        val remote: String = "dreamdisplaysx.remote",
        val custom: String = "dreamdisplaysx.custom",
        val name: String = "dreamdisplaysx.name",
        val name_others: String = "dreamdisplaysx.name.others",
        val schedule: String = "dreamdisplaysx.schedule",
        val schedule_others: String = "dreamdisplaysx.schedule.others",
        val login: String = "dreamdisplaysx.login",
        val logout: String = "dreamdisplaysx.logout",
    )
}

/**
 * `[proxy]` section: opt-in `BungeeCord` / `Velocity` network coordination. Deliberately has no
 * `server_name` key — the backend learns its own name from the proxy's `ProxyWelcome` instead of
 * being told it twice in two configs. See `ProxyBridge` / `ProxyClock`.
 */
data class ProxySection(
    val enabled: Boolean = false,
    val clock_sync_interval: Int = 5,
)

/** Parsed result of a `config.toml`. */
data class ParsedServerConfig(
    val language: LanguageSection,
    val settings: SettingsSection,
    val storage: StorageSection,
    val permissions: PermissionsSection,
    val proxy: ProxySection,
)

/** Parses [t] into a [ParsedServerConfig], falling back to defaults for missing or malformed sections. */
fun parseServerConfig(t: TomlTable?): ParsedServerConfig = ParsedServerConfig(
    language = LanguageSection(
        default_language = t?.getString("language.default_language") ?: "en"
    ),
    settings = SettingsSection(
        reports = SettingsSection.ReportsConfig(
            webhook_url = t?.getString("reports.webhook_url") ?: "",
            cooldown = t?.getLong("reports.cooldown")?.toInt() ?: 15
        ),
        updates = SettingsSection.UpdatesConfig(
            enabled = t?.getBoolean("updates.enabled") ?: true,
            repo_name = t?.getString("updates.repo_name") ?: "dreamdisplaysx",
            repo_owner = t?.getString("updates.repo_owner") ?: "arnodoelinger"
        ),
        display = SettingsSection.DisplayConfig(
            selection_material = t?.getString("display.selection_material") ?: "minecraft:diamond_axe",
            base_material = t?.getString("display.base_material") ?: "minecraft:black_concrete",
            updates = t?.getBoolean("display.updates") ?: true,
            particles = t?.getBoolean("display.particles") ?: true,
            particles_color = t?.getString("display.particles_color") ?: "#00FFFF",
            mod_detection_enabled = t?.getBoolean("display.mod_detection_enabled") ?: true,
            min_width = t?.getLong("display.min_width")?.toInt() ?: 1,
            min_height = t?.getLong("display.min_height")?.toInt() ?: 1,
            max_width = t?.getLong("display.max_width")?.toInt() ?: 32,
            max_height = t?.getLong("display.max_height")?.toInt() ?: 24,
            default_volume = t.intOr("display.default_volume", 50).coerceIn(0, 200),
            max_displays_per_player = t?.getLong("display.max_displays_per_player")?.toInt() ?: 100,
            default_stretch_mode = t?.getString("display.default_stretch_mode") ?: "LETTERBOX",
        ),
        customMedia = SettingsSection.CustomMediaConfig(
            enabled = t?.getBoolean("custom_media.enabled") ?: true,
            allowed_hosts = stringList(t, "custom_media.allowed_hosts"),
            blocked_hosts = stringList(t, "custom_media.blocked_hosts"),
        ),
        fullscreen = SettingsSection.FullscreenConfig(
            default_mode = t?.getString("fullscreen.default_mode") ?: "STANDARD",
            allow_forced = t?.getBoolean("fullscreen.allow_forced") ?: true,
            quality_cap = t?.getLong("fullscreen.quality_cap")?.toInt() ?: 1080,
        ),
        ),
    storage = StorageSection(
        storage = StorageSection.StorageConfig(
            type = t?.getString("storage.type") ?: StorageBackend.SQLITE.configToken,
            host = t?.getString("storage.host") ?: "localhost",
            port = t?.getString("storage.port") ?: "3306",
            database = t?.getString("storage.database") ?: "my_database",
            password = t?.getString("storage.password") ?: "veryStrongPassword",
            username = t?.getString("storage.username") ?: "username",
            table_prefix = t?.getString("storage.table_prefix") ?: "",
            use_ssl = t?.getBoolean("storage.use_ssl") ?: false,
            jdbc_url = t?.getString("storage.jdbc_url") ?: "",
        )
    ),
    permissions = PermissionsSection(
        permissions = PermissionsSection.PermissionsConfig(
            create = t?.getString("permissions.create") ?: "dreamdisplaysx.create",
            video = t?.getString("permissions.video") ?: "dreamdisplaysx.video",
            info = t?.getString("permissions.info") ?: "dreamdisplaysx.info",
            premium = t?.getString("permissions.premium") ?: "group.premium",
            delete = t?.getString("permissions.delete") ?: "dreamdisplaysx.delete",
            list = t?.getString("permissions.list") ?: "dreamdisplaysx.list",
            reload = t?.getString("permissions.reload") ?: "dreamdisplaysx.reload",
            updates = t?.getString("permissions.updates") ?: "dreamdisplaysx.updates",
            help = t?.getString("permissions.help") ?: "dreamdisplaysx.help",
            stats = t?.getString("permissions.stats") ?: "dreamdisplaysx.stats",
            toggle_others = t?.getString("permissions.toggle_others") ?: "dreamdisplaysx.toggle.others",
            local = t?.getString("permissions.local") ?: "dreamdisplaysx.local",
            synced = t?.getString("permissions.synced") ?: "dreamdisplaysx.synced",
            broadcast = t?.getString("permissions.broadcast") ?: "dreamdisplaysx.broadcast",
            watchparty = t?.getString("permissions.watchparty") ?: "dreamdisplaysx.watchparty",
            lock = t?.getString("permissions.lock") ?: "dreamdisplaysx.lock",
            delete_others = t?.getString("permissions.delete_others") ?: "dreamdisplaysx.delete.others",
            create_bypass = t?.getString("permissions.create_bypass") ?: "dreamdisplaysx.create.bypass",
            fullscreen_start = t?.getString("permissions.fullscreen_start") ?: "dreamdisplaysx.fullscreen.start",
            fullscreen_stop = t?.getString("permissions.fullscreen_stop") ?: "dreamdisplaysx.fullscreen.stop",
            fullscreen_list = t?.getString("permissions.fullscreen_list") ?: "dreamdisplaysx.fullscreen.list",
            fullscreen_network = t?.getString("permissions.fullscreen_network") ?: "dreamdisplaysx.fullscreen.network",
            remote = t?.getString("permissions.remote") ?: "dreamdisplaysx.remote",
            custom = t?.getString("permissions.custom") ?: "dreamdisplaysx.custom",
            name = t?.getString("permissions.name") ?: "dreamdisplaysx.name",
            name_others = t?.getString("permissions.name_others") ?: "dreamdisplaysx.name.others",
            schedule = t?.getString("permissions.schedule") ?: "dreamdisplaysx.schedule",
            schedule_others = t?.getString("permissions.schedule_others") ?: "dreamdisplaysx.schedule.others",
            login = t?.getString("permissions.login") ?: "dreamdisplaysx.login",
            logout = t?.getString("permissions.logout") ?: "dreamdisplaysx.logout",
        )
    ),
    proxy = ProxySection(
        enabled = t?.getBoolean("proxy.enabled") ?: false,
        clock_sync_interval = t?.getLong("proxy.clock_sync_interval")?.toInt() ?: 5,
    ),
)

private fun TomlTable?.intOr(key: String, default: Int): Int {
    val table = this ?: return default
    table.getLong(key)?.toInt()?.let { return it }
    table.getDouble(key)?.toInt()?.let { return it }
    return default
}

/**
 * Reads [key] as a TOML array of strings, dropping blanks and non-string entries. Returns an empty
 * list when the key is absent or is not an array, so a malformed rule never turns into a
 * silently-empty allowlist that would block every custom link.
 */
private fun stringList(t: TomlTable?, key: String): List<String> =
    t?.getArrayOrEmpty(key)
        ?.toList()
        ?.filterIsInstance<String>()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

/** Language files bundled with every server platform's JAR. */
internal val LANGUAGE_FILES = listOf(
    "en.json", "es.json", "fr.json", "it.json", "pl.json",
    "ru.json", "uk.json", "de.json", "cs.json", "be.json", "he.json", "zh.json",
)

/** Maps a Minecraft locale string (e.g. `ru_ru`, `ru-ru`) to the plugin's short language code (e.g. `ru`). */
internal fun mapLocaleToLang(locale: String): String {
    return when (val normalized = locale.lowercase()) {
        "ru_ru", "ru-ru" -> "ru"
        "uk_ua", "uk-ua" -> "uk"
        "pl_pl", "pl-pl" -> "pl"
        "de_de", "de-de" -> "de"
        "cs_cz", "cs-cz" -> "cs"
        "be_by", "be-by" -> "be"
        "he_il", "he-il" -> "he"
        "zh_cn", "zh-cn", "zh_cn_tw", "zh_cn_hans", "zh_cn_hant", "zh_tw", "zh-tw" -> "zh"
        else -> normalized.substringBefore('_').substringBefore('-').ifEmpty { "en" }
    }
}

private fun loadLanguageMessages(file: File): Map<String, Any> {
    val root = DreamJson.compact.parseToJsonElement(file.readText()).asJsonObjectOrNull()
        ?: error("Language file root must be a JSON object.")
    return root.mapNotNull { (key, value) ->
        value.toPlainJsonValue()?.let { key to it }
    }.toMap()
}

/** Extracts bundled per-language JSONs into [dataDir] / lang and loads them as message lookups. */
internal class LanguageStore(
    private val dataDir: File,
    private val resourceLookup: (String) -> InputStream?,
    private val warn: (String) -> Unit,
) {
    val messages = mutableMapOf<String, Any>()
    val languages = mutableMapOf<String, Map<String, Any>>()

    fun extractLangFiles() {
        val langFolder = File(dataDir, "lang")
        if (!langFolder.exists() && !langFolder.mkdirs()) {
            warn("Could not create lang folder")
            return
        }

        LANGUAGE_FILES.forEach { fileName ->
            runCatching {
                val target = File(langFolder, fileName)
                if (target.exists() && isValidLangFile(target)) return@forEach

                val resource = resourceLookup("assets/dreamdisplaysx/lang/server/$fileName")
                    ?: resourceLookup("assets/dreamdisplaysx/lang/$fileName")
                resource?.use { input ->
                    if (target.exists()) {
                        warn("Language file $fileName is corrupt; restoring the bundled default.")
                    }
                    Files.copy(input, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }.onFailure {
                warn("Could not extract $fileName: ${it.message}")
            }
        }
    }

    private fun isValidLangFile(file: File): Boolean =
        runCatching { loadLanguageMessages(file) }.isSuccess

    /** Parses every language JSON in [dataDir]/lang into [languages] and reseeds the English fallback map. */
    fun loadMessages(logger: Logger) {
        languages.clear()
        LANGUAGE_FILES.forEach { fileName ->
            val langCode = fileName.removeSuffix(".json")
            val langFile = File(dataDir, "lang/$fileName")
            if (langFile.exists()) {
                runCatching {
                    languages[langCode] = loadLanguageMessages(langFile)
                }.onFailure {
                    logger.error("Error loading language file: $fileName.", it)
                }
            }
        }
        messages.clear()
        messages.putAll(languages["en"] ?: emptyMap())
    }

    /** Resolves [key] in [locale], then in [defaultLocale], then in the English fallback. */
    fun getMessage(locale: String, defaultLocale: String, key: String): Any? {
        val langCode = mapLocaleToLang(locale)
        val defaultLangCode = mapLocaleToLang(defaultLocale)
        return languages[langCode]?.get(key)
            ?: languages[defaultLangCode]?.get(key)
            ?: messages[key]
    }
}
