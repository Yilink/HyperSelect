package io.github.yilink1.hyperselect

import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Parcel
import java.util.Locale

internal class RemovedTargetsBuffer<T>(private val ttlMs: Long) {
    private val items = LinkedHashSet<T>()
    private var activeScope: String? = null
    private var touchedAtMs = Long.MIN_VALUE

    @Synchronized
    fun syncScope(scope: String?) {
        if (scope == null) return
        if (activeScope != scope) {
            items.clear()
            activeScope = scope
            touchedAtMs = Long.MIN_VALUE
        }
    }

    @Synchronized
    fun record(removed: Collection<T>, nowMs: Long, scope: String? = null) {
        if (scope != null && activeScope != scope) {
            items.clear()
            activeScope = scope
            touchedAtMs = Long.MIN_VALUE
        }
        if (removed.isEmpty()) return
        if (touchedAtMs != Long.MIN_VALUE && nowMs - touchedAtMs > ttlMs) {
            items.clear()
        }
        touchedAtMs = nowMs
        items.addAll(removed)
    }

    @Synchronized
    fun take(nowMs: Long): List<T> {
        val fresh = touchedAtMs != Long.MIN_VALUE && nowMs - touchedAtMs <= ttlMs
        val result = if (fresh) items.toList() else emptyList()
        items.clear()
        touchedAtMs = Long.MIN_VALUE
        return result
    }
}

internal object HookPolicy {
    fun isEditorSearch(intent: Intent?): Boolean = runCatching {
        val uri = intent?.data ?: return false
        uri.isHierarchical && uri.scheme.equals("qsb", ignoreCase = true) &&
            uri.host == "query" && uri.getQueryParameter("ref") == "miuiEditor"
    }.getOrDefault(false)

    fun buildIntentSignature(
        action: String?,
        mimeType: String?,
        scheme: String?,
        host: String?,
        lastPathSegment: String? = null
    ): String? {
        val normalizedAction = action?.takeIf { it.isNotBlank() } ?: return null
        val normalizedType = mimeType?.trim().orEmpty().lowercase(Locale.ROOT)
        val normalizedScheme = scheme?.trim().orEmpty().lowercase(Locale.ROOT)
        val normalizedHost = if (normalizedScheme == "http" || normalizedScheme == "https") {
            host?.trim().orEmpty().lowercase(Locale.ROOT)
        } else {
            ""
        }
        val fallbackExt = if (normalizedType.isEmpty() && (normalizedScheme == "content" || normalizedScheme == "file")) {
            val segment = lastPathSegment.orEmpty()
            val dot = segment.lastIndexOf('.')
            if (dot in 1 until segment.lastIndex) segment.substring(dot + 1).lowercase(Locale.ROOT) else ""
        } else {
            ""
        }
        return "$normalizedAction|$normalizedType|$normalizedScheme|$normalizedHost|$fallbackExt"
    }

    fun copyPackageInfo(original: PackageInfo): PackageInfo? {
        val parcel = Parcel.obtain()
        return try {
            original.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            PackageInfo.CREATOR.createFromParcel(parcel)
        } catch (_: Throwable) {
            // A ROM-specific parcel failure must not break the package query.
            null
        } finally {
            parcel.recycle()
        }
    }
}
