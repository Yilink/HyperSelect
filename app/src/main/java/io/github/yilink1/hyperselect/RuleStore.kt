package io.github.yilink1.hyperselect

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import kotlin.math.abs

object RuleStore {
    private const val PREF_NAME = "hyper_select_rules"
    private const val KEY_CONFIG = "rule_config_json"
    internal const val KEY_CONFIG_CORRUPT_BACKUP = "rule_config_json_corrupt_backup"
    private const val KEY_LAST_SYSTEM_READ_BOOT = "last_system_read_boot"
    private const val KEY_LAST_SYSTEM_READ_BOOT_COUNT = "last_system_read_boot_count"
    private const val KEY_QS_TILES = "qs_tiles"

    // 开机时间估算的容忍误差（仅在无法读取 Settings.Global.BOOT_COUNT 时兜底使用）
    internal const val BOOT_TIME_TOLERANCE_MS = 10_000L

    fun getPrefs(context: Context): SharedPreferences {
        // Use device protected storage if available to ensure availability across boot
        val deContext = runCatching {
            context.createDeviceProtectedStorageContext()
        }.getOrDefault(context)
        return deContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    internal fun shouldBackupCorruptConfig(rawJson: String?): Boolean =
        !rawJson.isNullOrBlank() && RuleConfig.parseResponse(rawJson) == null

    internal fun isBootSessionActive(
        currentBootCount: Int,
        storedBootCount: Int,
        currentBootTimeMs: Long,
        storedBootTimeMs: Long
    ): Boolean {
        if (currentBootCount >= 0 && storedBootCount >= 0) {
            return storedBootCount == currentBootCount
        }
        if (storedBootTimeMs < 0L) return false
        return abs(currentBootTimeMs - storedBootTimeMs) <= BOOT_TIME_TOLERANCE_MS
    }

    fun load(context: Context): RuleConfig {
        val json = getPrefs(context).getString(KEY_CONFIG, null)
        return RuleConfig.fromJson(json)
    }

    /**
     * 供 ConfigProvider 跨进程返回使用：
     * - 首次安装尚未保存过配置时返回默认空规则；
     * - 若已有非空 JSON 但当前版本无法严格解析（损坏/降级），返回 null，
     *   避免 system_server / intentresolver 用空规则覆写内存中的有效缓存。
     */
    internal fun loadForProvider(context: Context): RuleConfig? {
        val json = getPrefs(context).getString(KEY_CONFIG, null)
        if (json.isNullOrBlank()) return RuleConfig()
        return RuleConfig.parseResponse(json)
    }

    fun save(context: Context, config: RuleConfig) {
        val prefs = getPrefs(context)
        val editor = prefs.edit()
        val existing = prefs.getString(KEY_CONFIG, null)
        if (shouldBackupCorruptConfig(existing)) {
            editor.putString(KEY_CONFIG_CORRUPT_BACKUP, existing)
        }
        editor.putString(KEY_CONFIG, config.toJson())
            .apply()
    }

    /** 由 ConfigProvider 在被 system_server 读取规则时调用，记录生效凭证。 */
    fun saveSystemReadReceipt(context: Context) {
        val bootTime = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val bootCount = currentBootCount(context)
        getPrefs(context).edit()
            .putLong(KEY_LAST_SYSTEM_READ_BOOT, bootTime)
            .putInt(KEY_LAST_SYSTEM_READ_BOOT_COUNT, bootCount)
            .apply()
    }

    /** 最近一次成功读取的布局，仅用于预览。 */
    fun saveQsTiles(context: Context, tiles: String) {
        getPrefs(context).edit().putString(KEY_QS_TILES, tiles).apply()
    }

    fun loadQsTiles(context: Context): String? = getPrefs(context).getString(KEY_QS_TILES, null)

    private fun currentBootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    private fun currentBootTime(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    /**
     * 模块自检：system_server 是否在【本次开机】后来读取过规则。
     * 是 ⟺ Hook 已加载并正在工作；否则说明模块未激活或激活后未重启。
     * 优先使用单调递增的 Settings.Global.BOOT_COUNT（完整重启与软重启均递增，不受改时间/NTP 影响）。
     */
    fun isModuleActiveSinceBoot(context: Context): Boolean {
        val prefs = getPrefs(context)
        return isBootSessionActive(
            currentBootCount = currentBootCount(context),
            storedBootCount = prefs.getInt(KEY_LAST_SYSTEM_READ_BOOT_COUNT, -1),
            currentBootTimeMs = currentBootTime(),
            storedBootTimeMs = prefs.getLong(KEY_LAST_SYSTEM_READ_BOOT, -1L)
        )
    }
}
