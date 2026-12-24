package io.github.yilink1.hyperselect

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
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
        val appCache = HashMap<String, Pair<String, Drawable>>()

        return shortcuts.mapNotNull { info ->
            val pkg = info.`package` ?: return@mapNotNull null
            if (pkg == packageName) return@mapNotNull null

            val key = shortcutKey(pkg, info.id)
            shortcutInfoMap[key] = info

            val app = appCache.getOrPut(pkg) {
                runCatching {
                    val ai = pm.getApplicationInfo(pkg, 0)
                    Pair(ai.loadLabel(pm).toString(), ai.loadIcon(pm))
                }.getOrNull() ?: Pair("", fallbackIcon)
            }
            val label = info.shortLabel?.toString()?.takeIf { it.isNotBlank() }
                ?: info.longLabel?.toString()?.takeIf { it.isNotBlank() }
                ?: info.id

            TextActionItem(
                label = label,
                packageName = pkg,
                componentName = key,
                icon = runCatching {
                    launcherApps.getShortcutIconDrawable(info, resources.displayMetrics.densityDpi)
                }.getOrNull() ?: app.second,
                isEnabled = !blacklist.contains(key) && !blacklist.contains(pkg),
                appName = app.first
            )
        }
    }

    private fun shortcutKey(pkg: String, id: String): String = "$pkg/shortcut.$id"

    private companion object {
        /** LauncherApps.ShortcutQuery.FLAG_MATCH_ALL_PACKAGES，@hide，SDK 未暴露。 */
        const val FLAG_MATCH_ALL_PACKAGES = 0x00000200
        const val ACTION_SHORTCUT_PINNED = "io.github.yilink1.hyperselect.ACTION_SHORTCUT_PINNED"
        const val EXTRA_PINNED_LABEL = "extra_pinned_label"
    }
}
