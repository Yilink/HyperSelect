package io.github.yilink1.hyperselect

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

class ConfigProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "io.github.yilink1.hyperselect.provider"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY/rules")

        const val METHOD_GET_RULES = "getRules"
        const val METHOD_NOTIFY_CHANGED = "notifyChanged"
        const val EXTRA_RULES_JSON = "rules_json"
        const val EXTRA_QS_TILES = "qs_tiles"
        const val SETTING_QS_TILES = "sysui_qs_tiles"
    }

    override fun onCreate(): Boolean = true

    private fun isSystemUid(uid: Int): Boolean =
        uid >= 0 && (uid % 100_000) == Process.SYSTEM_UID

    private fun isTrustedRulesReader(ctx: android.content.Context, uid: Int): Boolean {
        if (uid == Process.myUid() || isSystemUid(uid)) return true
        if (callingPackage == "com.android.intentresolver") return true
        return runCatching {
            ctx.packageManager.getPackagesForUid(uid)?.contains("com.android.intentresolver") == true
        }.getOrDefault(false)
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val callingUid = Binder.getCallingUid()
        return when (method) {
            METHOD_GET_RULES -> {
                if (!isTrustedRulesReader(ctx, callingUid)) return null
                // 仅记录来自 system_server 的读取，作为“模块本次开机已生效”的签收凭证
                if (isSystemUid(callingUid)) {
                    RuleStore.saveSystemReadReceipt(ctx)
                    extras?.getString(EXTRA_QS_TILES)?.let { RuleStore.saveQsTiles(ctx, it) }
                }
                val config = RuleStore.loadForProvider(ctx) ?: return null
                Bundle().apply {
                    putString(EXTRA_RULES_JSON, config.toJson())
                }
            }
            METHOD_NOTIFY_CHANGED -> {
                if (callingUid != Process.myUid() && !isSystemUid(callingUid)) return null
                ctx.contentResolver.notifyChange(CONTENT_URI, null)
                Bundle().apply { putBoolean("result", true) }
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
