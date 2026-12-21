package io.github.yilink1.hyperselect

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** 系统分享：应用调出分享面板时的候选应用列表。 */
class ShareActionActivity : ManageListActivity() {

    override val screenTitle: String by lazy { getString(R.string.title_system_share) }
    override val emptyText: String by lazy { getString(R.string.empty_no_apps_available_share) }
    override val enablePinnedSection = true

    @Suppress("DEPRECATION")
    override fun queryTargets(pm: PackageManager): List<ResolveInfo> {
        val sendIntent = Intent(Intent.ACTION_SEND).setType("*/*")
        val sendMultipleIntent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
        return pm.queryIntentActivities(sendIntent, PackageManager.MATCH_ALL) +
            pm.queryIntentActivities(sendMultipleIntent, PackageManager.MATCH_ALL)
    }

    override fun blacklistOf(config: RuleConfig): Set<String> = config.shareBlacklist
    override fun orderOf(config: RuleConfig): List<String> = config.shareCustomOrder
    override fun withRules(config: RuleConfig, blacklist: Set<String>, order: List<String>): RuleConfig =
        config.copy(shareBlacklist = blacklist, shareCustomOrder = order)

    override fun extraMenuItems(): List<PopupMenuItem> {
        val rules = RuleStore.load(this)
        val region = detectShareSheetRegion()
        val items = ArrayList<PopupMenuItem>(2)

        if (region.showMiShare || rules.hideMiShare) {
            items.add(
                PopupMenuItem(
                    label = getString(R.string.menu_hide_mishare),
                    checked = rules.hideMiShare
                ) {
                    val current = RuleStore.load(this)
                    RuleStore.save(this, current.copy(hideMiShare = !current.hideMiShare))
                    contentResolver.notifyChange(ConfigProvider.CONTENT_URI, null)
                }
            )
        }

        if (region.showDirectShare || rules.hideDirectShare) {
            items.add(
                PopupMenuItem(
                    label = getString(R.string.menu_hide_direct_share),
                    checked = rules.hideDirectShare
                ) {
                    val current = RuleStore.load(this)
                    RuleStore.save(this, current.copy(hideDirectShare = !current.hideDirectShare))
                    contentResolver.notifyChange(ConfigProvider.CONTENT_URI, null)
                }
            )
        }

        return items
    }

    private data class ShareSheetRegion(
        val showMiShare: Boolean,
        val showDirectShare: Boolean
    )

    /**
     * 与 HyperOS intentresolver 内部规则保持一致：
     * - 国行 ROM（IS_INTERNATIONAL_BUILD == false）：显示小米互传，不显示 Direct Share
     * - 国际 / 欧版 ROM（IS_INTERNATIONAL_BUILD == true）：显示 Direct Share，不显示小米互传
     * - 无法识别 ROM 时兜底两项都显示，避免误隐藏可用开关
     */
    private fun detectShareSheetRegion(): ShareSheetRegion {
        val forceAosp = getSystemProperty("persist.sys.sharesheet.aosp")
            .equals("true", ignoreCase = true)
        val debugRegion = getSystemProperty("persist.sys.sharesheet.region").toIntOrNull() ?: 0
        if (debugRegion == 3) {
            return ShareSheetRegion(showMiShare = true, showDirectShare = true)
        }
        val isInternational: Boolean? = when (debugRegion) {
            1 -> false
            2 -> true
            else -> runCatching {
                Class.forName("miui.os.Build")
                    .getField("IS_INTERNATIONAL_BUILD")
                    .getBoolean(null)
            }.getOrNull() ?: getSystemProperty("ro.product.mod_device")
                .takeIf { it.isNotEmpty() }
                ?.endsWith("_global")
        }
        return when (isInternational) {
            true -> ShareSheetRegion(showMiShare = false, showDirectShare = true)
            false -> ShareSheetRegion(showMiShare = true, showDirectShare = forceAosp)
            null -> ShareSheetRegion(showMiShare = true, showDirectShare = true)
        }
    }

    private fun getSystemProperty(key: String): String = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
            .invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")

    override fun testActions(): List<Pair<String, () -> Unit>> =
        listOf(Pair(getString(R.string.action_test_effect), { showTestDialog() }))

    private fun showTestDialog() {
        val options = listOf(
            getString(R.string.test_share_plain_text),
            getString(R.string.test_share_file)
        )
        showHyperOptionSheet(getString(R.string.test_share_dialog_title), options) { which ->
            runCatching {
                val sendIntent = if (which == 0) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, getString(R.string.test_share_text_content))
                    }
                } else {
                    val testFile = File(cacheDir, "hyper_share_test.txt").apply {
                        writeText(getString(R.string.test_share_file_content))
                    }
                    val fileUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", testFile)
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, fileUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                startActivity(Intent.createChooser(sendIntent, getString(R.string.test_share_title)))
            }.onFailure { e ->
                Toast.makeText(this, getString(R.string.test_share_failed, e.message ?: ""), Toast.LENGTH_SHORT).show()
            }
        }
    }
}
