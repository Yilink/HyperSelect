package io.github.yilink1.hyperselect

import org.json.JSONArray
import org.json.JSONObject

data class RuleConfig(
    val blacklist: Set<String> = emptySet(),
    val customOrder: List<String> = emptyList(),
    val blockAiWriting: Boolean = true,
    val debugLogging: Boolean = false,
    val shareBlacklist: Set<String> = emptySet(),
    val shareCustomOrder: List<String> = emptyList(),
    val openWithBlacklist: Set<String> = emptySet(),
    val openWithCustomOrder: List<String> = emptyList(),
    val tileBlacklist: Set<String> = emptySet(),
    val hideMiShare: Boolean = false,
    val hideDirectShare: Boolean = false,
    val shortcutBlacklist: Set<String> = emptySet()
) {
    fun toJson(): String {
        val root = JSONObject()

        // 1. 文本选择
        val blacklistArray = JSONArray()
        blacklist.forEach { blacklistArray.put(it) }
        root.put("blacklist", blacklistArray)

        val orderArray = JSONArray()
        customOrder.forEach { orderArray.put(it) }
        root.put("order", orderArray)

        root.put("blockAiWriting", blockAiWriting)
        root.put("debugLogging", debugLogging)

        // 2. 系统分享
        val shareArray = JSONArray()
        shareBlacklist.forEach { shareArray.put(it) }
        root.put("shareBlacklist", shareArray)

        val shareOrderArray = JSONArray()
        shareCustomOrder.forEach { shareOrderArray.put(it) }
        root.put("shareOrder", shareOrderArray)
        root.put("hideMiShare", hideMiShare)
        root.put("hideDirectShare", hideDirectShare)

        // 3. 打开方式
        val openWithArray = JSONArray()
        openWithBlacklist.forEach { openWithArray.put(it) }
        root.put("openWithBlacklist", openWithArray)

        val openWithOrderArray = JSONArray()
        openWithCustomOrder.forEach { openWithOrderArray.put(it) }
        root.put("openWithOrder", openWithOrderArray)

        // 4. 磁贴管理
        val tileArray = JSONArray()
        tileBlacklist.forEach { tileArray.put(it) }
        root.put("tileBlacklist", tileArray)

        // 5. 快捷方式
        val shortcutArray = JSONArray()
        shortcutBlacklist.forEach { shortcutArray.put(it) }
        root.put("shortcutBlacklist", shortcutArray)

        return root.toString()
    }

    companion object {
        // Provider responses must distinguish an empty rule set from a failed read.
        fun parseResponse(json: String?): RuleConfig? = runCatching {
            require(!json.isNullOrBlank())
            val root = JSONObject(json)
            val blacklist = root.opt("blacklist") as? JSONArray ?: return null
            val order = root.opt("order") as? JSONArray ?: return null
            val blockAiWriting = root.optBoolean("blockAiWriting", true)
            val debugLogging = root.optBoolean("debugLogging", false)
            val shareBlacklist = root.optJSONArray("shareBlacklist") ?: JSONArray()
            val shareOrder = root.optJSONArray("shareOrder") ?: JSONArray()
            val openWithBlacklist = root.optJSONArray("openWithBlacklist") ?: JSONArray()
            val openWithOrder = root.optJSONArray("openWithOrder") ?: JSONArray()
            val tileBlacklist = root.optJSONArray("tileBlacklist") ?: JSONArray()
            val hideMiShare = root.optBoolean("hideMiShare", false)
            val hideDirectShare = root.optBoolean("hideDirectShare", false)
            val shortcutBlacklist = root.optJSONArray("shortcutBlacklist") ?: JSONArray()

            fun strictStrings(array: JSONArray): List<String> = (0 until array.length()).map {
                val value = array.opt(it)
                require(value is String) { "Expected string at index $it" }
                value
            }.filter { it.isNotBlank() }

            fun strings(array: JSONArray): List<String> = (0 until array.length()).mapNotNull {
                val value = array.opt(it)
                if (value is String && value.isNotBlank()) value else null
            }

            RuleConfig(
                blacklist = strictStrings(blacklist).toSet(),
                customOrder = strictStrings(order),
                blockAiWriting = blockAiWriting,
                debugLogging = debugLogging,
                shareBlacklist = strings(shareBlacklist).toSet(),
                shareCustomOrder = strings(shareOrder),
                openWithBlacklist = strings(openWithBlacklist).toSet(),
                openWithCustomOrder = strings(openWithOrder),
                tileBlacklist = strings(tileBlacklist).toSet(),
                hideMiShare = hideMiShare,
                hideDirectShare = hideDirectShare,
                shortcutBlacklist = strings(shortcutBlacklist).toSet()
            )
        }.getOrNull()

        fun fromJson(jsonStr: String?): RuleConfig {
            if (jsonStr.isNullOrBlank()) return RuleConfig()
            return runCatching {
                val root = JSONObject(jsonStr)

                fun lenientStrings(array: JSONArray?): List<String> {
                    if (array == null) return emptyList()
                    val result = ArrayList<String>(array.length())
                    for (i in 0 until array.length()) {
                        val value = array.opt(i)
                        if (value is String && value.isNotBlank()) {
                            result.add(value)
                        }
                    }
                    return result
                }

                RuleConfig(
                    blacklist = lenientStrings(root.optJSONArray("blacklist")).toSet(),
                    customOrder = lenientStrings(root.optJSONArray("order")),
                    blockAiWriting = root.optBoolean("blockAiWriting", true),
                    debugLogging = root.optBoolean("debugLogging", false),
                    shareBlacklist = lenientStrings(root.optJSONArray("shareBlacklist")).toSet(),
                    shareCustomOrder = lenientStrings(root.optJSONArray("shareOrder")),
                    openWithBlacklist = lenientStrings(root.optJSONArray("openWithBlacklist")).toSet(),
                    openWithCustomOrder = lenientStrings(root.optJSONArray("openWithOrder")),
                    tileBlacklist = lenientStrings(root.optJSONArray("tileBlacklist")).toSet(),
                    hideMiShare = root.optBoolean("hideMiShare", false),
                    hideDirectShare = root.optBoolean("hideDirectShare", false),
                    shortcutBlacklist = lenientStrings(root.optJSONArray("shortcutBlacklist")).toSet()
                )
            }.getOrDefault(RuleConfig())
        }
    }
}
