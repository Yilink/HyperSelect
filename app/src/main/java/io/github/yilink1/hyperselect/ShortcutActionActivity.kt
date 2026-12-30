package io.github.yilink1.hyperselect

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 快捷方式：长按应用图标时弹出的快捷方式列表。
 *
 * 与其它页面不同，条目不是 ResolveInfo 而是 ShortcutInfo，所以覆写 [loadItems] 直接构造列表项。
 * 枚举与跨包固定到桌面所需的权限均由 system_server 侧的钩子代查（详见 MainHook.hookLauncherShortcuts）。
 */
class ShortcutActionActivity : ManageListActivity() {

    override val screenTitle: String by lazy { getString(R.string.title_shortcut) }
    override val emptyText: String by lazy { getString(R.string.empty_no_shortcuts) }

    override fun queryTargets(pm: PackageManager): List<ResolveInfo> = emptyList()

    // 顺序由 ShortcutService 决定（同一应用的条目本来就相邻，桌面也按这个顺序渲染）。
    // 这里再按名称排序只会让同应用的条目散开、且与桌面不一致。
    override val sortByLabelWhenNoOrder: Boolean = false

    // 拖动无法影响桌面菜单的排序，保存了也不生效，直接关闭。
    override val supportsDragOrder: Boolean = false

    // 副标题优先显示应用名，比包名直观。
    override val preferAppName: Boolean = true

    // 右侧直接提供「创建」按钮，把快捷入口固定为桌面快捷方式。
    override val rowActionLabelRes: Int = R.string.action_create_shortcut

    private val shortcutInfoMap = ConcurrentHashMap<String, ShortcutInfo>()

    private val pinSuccessReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val label = intent.getStringExtra(EXTRA_PINNED_LABEL).orEmpty()
            if (label.isNotBlank()) {
                Toast.makeText(
                    this@ShortcutActionActivity,
                    getString(R.string.shortcut_pin_success, label),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(
            this,
            pinSuccessReceiver,
            IntentFilter(ACTION_SHORTCUT_PINNED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(pinSuccessReceiver) }
        super.onDestroy()
    }

    override fun blacklistOf(config: RuleConfig): Set<String> = config.shortcutBlacklist
    override fun orderOf(config: RuleConfig): List<String> = emptyList()
    override fun withRules(config: RuleConfig, blacklist: Set<String>, order: List<String>): RuleConfig =
        config.copy(shortcutBlacklist = blacklist)

    override fun helpItems(): List<HelpFeatureItem> = listOf(
        HelpFeatureItem(
            R.drawable.ic_help_gesture,
            getString(R.string.help_swipe_hide_title),
            getString(R.string.help_shortcut_swipe_desc)
        ),
        HelpFeatureItem(
            R.drawable.ic_help_create_shortcut,
            getString(R.string.help_shortcut_pin_title),
            getString(R.string.help_shortcut_pin_desc)
        )
    )

    override fun helpFooterHint(): String = getString(R.string.help_shortcut_footer_hint)

    override fun extraMenuItems(): List<PopupMenuItem> = listOf(
        PopupMenuItem(
            label = getString(R.string.menu_shortcut_smart_clean),
            enabled = isListLoaded()
        ) {
            showSmartCleanSheet()
        }
    )

    private enum class JunkCategory(val labelRes: Int) {
        UNINSTALL(R.string.shortcut_junk_uninstall),
        CLEAN(R.string.shortcut_junk_clean),
        PROMO(R.string.shortcut_junk_promo)
    }

    private fun showSmartCleanSheet() {
        val candidates = currentVisibleItems()
            .mapNotNull { item ->
                val cat = matchJunkCategory(item) ?: return@mapNotNull null
                item to cat
            }
            .sortedBy { it.second.ordinal }

        if (candidates.isEmpty()) {
            Toast.makeText(this, R.string.toast_no_junk_shortcuts, Toast.LENGTH_SHORT).show()
            return
        }

        val sheetItems = candidates.map { (item, cat) ->
            HyperMultiSelectItem(
                icon = item.icon,
                title = item.label,
                subtitle = item.appName.ifBlank { item.packageName },
                tag = getString(cat.labelRes)
            )
        }

        showHyperMultiSelectSheet(
            title = getString(R.string.dialog_shortcut_junk_title, candidates.size),
            subtitle = getString(R.string.dialog_shortcut_junk_subtitle),
            items = sheetItems,
            initialChecked = true,
            confirmTextProvider = { count ->
                if (count > 0) getString(R.string.action_hide_selected_count, count)
                else getString(R.string.action_hide_selected)
            }
        ) { selectedIndices ->
            hideItems(selectedIndices.map { candidates[it].first })
        }
    }

    private fun matchJunkCategory(item: TextActionItem): JunkCategory? {
        val label = item.label.lowercase(Locale.ROOT)
        val shortcutId = item.componentName.substringAfter("/shortcut.", "").lowercase(Locale.ROOT)
        val isLegitCleaner = item.packageName in LEGIT_CLEANER_PACKAGES

        // 先按标题精准归类，避免像贴吧把全部入口 ID 都前缀成 uninstall_shortcut_* 导致误标成「卸载挽留」。
        if (UNINSTALL_LABEL_KEYS.any { label.contains(it) }) return JunkCategory.UNINSTALL
        if (!isLegitCleaner && CLEAN_LABEL_KEYS.any { label.contains(it) }) return JunkCategory.CLEAN
        if (PROMO_LABEL_KEYS.any { label.contains(it) }) return JunkCategory.PROMO

        // 标题未命中时再按 ID 兜底（如快手把卸载挽留伪装成「删除」，ID 为 kwai://retain）。
        if (UNINSTALL_ID_KEYS.any { shortcutId.contains(it) }) return JunkCategory.UNINSTALL
        if (!isLegitCleaner && CLEAN_ID_KEYS.any { shortcutId.contains(it) }) return JunkCategory.CLEAN
        if (PROMO_ID_KEYS.any { shortcutId.contains(it) }) return JunkCategory.PROMO
        return null
    }

    override fun onRowAction(item: TextActionItem) {
        val info = shortcutInfoMap[item.componentName] ?: return
        if (!info.isEnabled) {
            Toast.makeText(this, R.string.shortcut_pin_disabled, Toast.LENGTH_SHORT).show()
            return
        }
        val shortcutManager = getSystemService(ShortcutManager::class.java)
        if (shortcutManager == null || !shortcutManager.isRequestPinShortcutSupported) {
            Toast.makeText(this, R.string.shortcut_pin_unsupported, Toast.LENGTH_SHORT).show()
            return
        }

        val callbackIntent = Intent(ACTION_SHORTCUT_PINNED)
            .setPackage(packageName)
            .putExtra(EXTRA_PINNED_LABEL, item.label)
        val callbackSender = PendingIntent.getBroadcast(
            this,
            item.componentName.hashCode(),
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).intentSender

        runInBackground {
            val result = runCatching {
                shortcutManager.requestPinShortcut(info, callbackSender)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { accepted ->
                    if (!accepted) {
                        Toast.makeText(this, R.string.shortcut_pin_failed, Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { err ->
                    Log.w("HyperSelect", "requestPinShortcut failed for ${item.componentName}", err)
                    val msgRes = if (err is SecurityException) {
                        R.string.shortcut_pin_need_module
                    } else {
                        R.string.shortcut_pin_failed
                    }
                    Toast.makeText(this, msgRes, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    @SuppressLint("WrongConstant")
    override fun loadItems(pm: PackageManager, blacklist: Set<String>): List<TextActionItem> {
        shortcutInfoMap.clear()
        val launcherApps = getSystemService(LauncherApps::class.java) ?: return emptyList()
        val query = LauncherApps.ShortcutQuery().apply {
            setQueryFlags(
                // 未指定包名时必须带 FLAG_MATCH_ALL_PACKAGES（ShortcutQuery 里是 @hide 常量，
                // SDK 不暴露，取值 0x200），否则服务端只会返回默认桌面的那几条。
                // 不带 FLAG_MATCH_PINNED：固定在桌面的独立图标属于桌面自己的数据，
                // 收纳后也不会从长按菜单消失，列进来只会造成误会。
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    FLAG_MATCH_ALL_PACKAGES
            )
        }
        val shortcuts = runCatching {
            launcherApps.getShortcuts(query, Process.myUserHandle())
        }.onFailure {
            // 权限由 system_server 侧代查，失败时这里静默为空会很难排查。
            Log.w("HyperSelect", "getShortcuts failed: ${it.javaClass.simpleName} ${it.message}")
        }.getOrNull() ?: emptyList()
        if (shortcuts.isEmpty()) return emptyList()

        val fallbackIcon = ContextCompat.getDrawable(this, R.drawable.ic_shortcut)!!
        val appInfoCache = HashMap<String, ApplicationInfo?>()
        val appNameCache = HashMap<String, String>()
        val appIconCache = HashMap<String, Drawable>()

        return shortcuts.mapNotNull { info ->
            val pkg = info.`package` ?: return@mapNotNull null
            if (pkg == packageName) return@mapNotNull null

            val key = shortcutKey(pkg, info.id)
            val isBlacklisted = blacklist.contains(key) || blacklist.contains(pkg)
            // 已禁用或声明从桌面长按菜单排除的条目本身不会在桌面长按菜单出现，
            // 未被用户手动收纳时不展示在列表中（已收纳的保留以便随时恢复）。
            val excludedFromLauncher = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                info.isExcludedFromSurfaces(ShortcutInfo.SURFACE_LAUNCHER)
            if (!isBlacklisted && (!info.isEnabled || excludedFromLauncher)) {
                return@mapNotNull null
            }
            shortcutInfoMap[key] = info

            val appInfo = appInfoCache.getOrPut(pkg) {
                runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            }
            val appName = appNameCache.getOrPut(pkg) {
                runCatching { appInfo?.loadLabel(pm)?.toString() }.getOrNull().orEmpty()
            }
            val label = info.shortLabel?.toString()?.takeIf { it.isNotBlank() }
                ?: info.longLabel?.toString()?.takeIf { it.isNotBlank() }
                ?: info.id

            // 仅在快捷入口本身没有独立图标时才懒加载应用图标兜底，避免为所有应用多做一次图标解码。
            val icon = runCatching {
                launcherApps.getShortcutIconDrawable(info, resources.displayMetrics.densityDpi)
            }.getOrNull() ?: appIconCache.getOrPut(pkg) {
                runCatching { appInfo?.loadIcon(pm) }.getOrNull() ?: fallbackIcon
            }

            TextActionItem(
                label = label,
                packageName = pkg,
                componentName = key,
                icon = icon,
                isEnabled = !isBlacklisted,
                appName = appName
            )
        }
    }

    private fun shortcutKey(pkg: String, id: String): String = "$pkg/shortcut.$id"

    private companion object {
        /** LauncherApps.ShortcutQuery.FLAG_MATCH_ALL_PACKAGES，@hide，SDK 未暴露。 */
        const val FLAG_MATCH_ALL_PACKAGES = 0x00000200
        const val ACTION_SHORTCUT_PINNED = "io.github.yilink1.hyperselect.ACTION_SHORTCUT_PINNED"
        const val EXTRA_PINNED_LABEL = "extra_pinned_label"

        val LEGIT_CLEANER_PACKAGES = setOf(
            "com.miui.securitymanager",
            "com.miui.cleanmaster",
            "com.google.android.apps.nbu.files"
        )

        val UNINSTALL_LABEL_KEYS = listOf("卸载", "挽留", "uninstall", "retention")
        val UNINSTALL_ID_KEYS = listOf("uninstall", "retention", "longpress=unload", "kwai://retain")

        val CLEAN_LABEL_KEYS = listOf(
            "空间清理", "清理空间", "垃圾清理", "清理缓存", "清除缓存",
            "内存不足", "微信清理", "微信专清", "清理加速", "内存清理",
            "手机清理", "一键清理", "深度清理"
        )
        val CLEAN_ID_KEYS = listOf(
            "clean_cache", "clearcache", "shortcut_clean", "shortcut_ec_clean",
            "diskclean", "clean_phone", "secondcleanup", "shortcut_clear"
        )

        val PROMO_LABEL_KEYS = listOf(
            "领红包", "领现金", "领金币", "赚金币", "赚现金", "领米金",
            "领视频会员", "领音乐会员", "0元领", "天天签到", "一键签到",
            "签到领", "成长任务", "我的福利", "钱包余额", "抽奖", "提现", "赚钱"
        )
        val PROMO_ID_KEYS = listOf(
            "welfare", "redpacket", "hongbao", "get_rewards", "max_money",
            "earnpage", "encourage.", "migold", "legou_task_center", "task_center"
        )
    }
}
