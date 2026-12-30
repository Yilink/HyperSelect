package io.github.yilink1.hyperselect

import org.json.JSONArray
import org.json.JSONObject

/**
 * 全局配置备份（规则 + 磁贴布局快照）的序列化与解析。
 * 直接复用 RuleConfig.toJson() / parseResponse()，后续新增规则字段自动兼容。
 */
data class ConfigBackupData(
    val config: RuleConfig,
    val tileBackups: List<TileBackupItem> = emptyList()
)

object ConfigBackup {
    const val BACKUP_TYPE_CONFIG = "hyperselect_config"
    const val CURRENT_VERSION = 1

    fun exportToJson(config: RuleConfig, tileBackups: List<TileBackupItem>): String {
        val root = JSONObject()
        root.put("type", BACKUP_TYPE_CONFIG)
        root.put("version", CURRENT_VERSION)
        root.put("timestamp", System.currentTimeMillis())

        val configObj = JSONObject(config.toJson()).apply {
            // 调试日志开关属于本机临时状态，不随配置导出
            remove("debugLogging")
        }
        root.put("config", configObj)

        val tileBackupsArr = JSONArray()
        tileBackups.forEach { tileBackupsArr.put(it.toJson()) }
        root.put("tileBackups", tileBackupsArr)

        return root.toString(2)
    }

    fun importFromJson(jsonStr: String, fallbackSnapshotName: String = ""): ConfigBackupData? {
        return runCatching {
            val trimmed = jsonStr.trim()
            if (!trimmed.startsWith("{")) return@runCatching null
            val root = JSONObject(trimmed)
            if (root.optString("type") != BACKUP_TYPE_CONFIG) return@runCatching null
            val configObj = root.optJSONObject("config") ?: return@runCatching null
            val config = RuleConfig.parseResponse(configObj.toString()) ?: return@runCatching null

            val tileBackups = ArrayList<TileBackupItem>()
            root.optJSONArray("tileBackups")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val item = TileBackupItem.fromJson(obj, fallbackSnapshotName)
                    if (TileSettings.hasTiles(item.tiles)) {
                        tileBackups.add(item)
                    }
                }
            }
            ConfigBackupData(config = config, tileBackups = tileBackups)
        }.getOrNull()
    }
}
