package io.github.yilink1.hyperselect

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.ContentProvider
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ShortcutInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

class MainHook : XposedModule() {

    companion object {
        private const val TAG = "HyperSelect"
        private const val MODULE_PACKAGE = "io.github.yilink1.hyperselect"
        private const val VOICE_ASSIST_PACKAGE = "com.miui.voiceassist"
        private const val AI_EDITOR_WAKE_UP = "xiaoai.supportAIEditorWakeUp"
        const val EXTRA_RAW_QUERY = "io.github.yilink1.hyperselect.EXTRA_RAW_QUERY"

        // 记录的最长有效期，读取时超过则视为过期并丢弃
        private const val REMOVED_TARGETS_TTL_MS = 10 * 60_000L

        // LauncherApps.ShortcutQuery 与 ShortcutManager.getShortcuts 的位掩码值不同，需分开判断，
        // 避免仅查询已固定（PINNED）快捷方式时被长按菜单黑名单误过滤。
        private const val LAUNCHER_SHORTCUT_MENU_MASK = (1 shl 0) or (1 shl 3) // DYNAMIC | MANIFEST
        private const val LAUNCHER_SHORTCUT_PINNED_MASK = (1 shl 1) or (1 shl 10) // PINNED | PINNED_BY_ANY_LAUNCHER
        private const val SM_SHORTCUT_MENU_MASK = (1 shl 0) or (1 shl 1) // MANIFEST | DYNAMIC
        private const val SM_SHORTCUT_PINNED_MASK = 1 shl 2 // PINNED

        // HyperOS 桌面创建快捷方式时会校验目标应用的 MIUIOP(10017 / OP_INSTALL_SHORTCUT)。
        // 仅在 HyperSelect 主动发起固定请求的极短窗口内对目标 (包名, userId) 临时放行，不修改系统永久权限。
        private const val MIUI_OP_INSTALL_SHORTCUT = 10017
        private const val PENDING_PIN_ALLOW_TTL_MS = 5_000L

        private data class PendingPinGrant(val pkg: String, val userId: Int, val expiresAt: Long)

        @Volatile
        private var pendingPinGrant: PendingPinGrant? = null

        @Volatile
        private var cachedRules: RuleConfig? = null

        @Volatile
        private var observerRegistered = false

        @Volatile
        private var qsObserverRegistered = false

        @Volatile
        private var moduleAppId = -1

        @Volatile
        private var resolverAppId = -1

        @Volatile
        private var notesAppId = -1

        @Volatile
        private var cachedSystemContext: Context? = null

        private val workerThread = HandlerThread("HyperSelect-Worker").apply {
            setUncaughtExceptionHandler { _, throwable ->
                Log.e(TAG, "Caught unhandled exception in HyperSelect-Worker:\n${Log.getStackTraceString(throwable)}")
            }
            start()
        }
        private val workerHandler = Handler(workerThread.looper)
    }

    @Volatile private var servicesReady = false
    @Volatile private var bootCompleted = false
    private val refreshLock = Any()
    private var refreshAt = Long.MAX_VALUE
    private var retryDelayMs = 1_000L
    @Volatile private var settingsProviderHooked = false
    private val tileSettingsLock = Any()
    private val settingsProviderHookTask = Runnable {
        runCatching { ensureSettingsProviderHooked() }
    }
    private val refreshTask = Runnable {
        runCatching {
            synchronized(refreshLock) { refreshAt = Long.MAX_VALUE }
            if (!servicesReady) {
                // Fallback for ROMs without the expected boot-phase method.
                if (isSysBootCompleted()) {
                    servicesReady = true
                    bootCompleted = true
                }
            }
            if (!servicesReady) {
                scheduleRefresh(1_000L)
            } else if (refreshRules()) {
                retryDelayMs = 1_000L
            } else {
                scheduleRefresh(retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun isSysBootCompleted(): Boolean = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, "sys.boot_completed") == "1"
    }.getOrDefault(false)

    private fun ensureSettingsProviderHooked(context: Context? = null) {
        if (settingsProviderHooked) return
        val ctx = context ?: getSystemContext() ?: return
        settingsProviderHooked = hookSettingsProvider(ctx)
    }

    private fun scheduleRefresh(delayMs: Long = 0L) {
        synchronized(refreshLock) {
            val at = SystemClock.uptimeMillis() + delayMs
            if (refreshAt <= at) return
            workerHandler.removeCallbacks(refreshTask)
            refreshAt = at
            workerHandler.postAtTime(refreshTask, at)
        }
    }

    private inline fun debugLog(message: () -> String) {
        if (cachedRules?.debugLogging == true) {
            log(Log.INFO, TAG, message())
        }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) = Unit

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName == "com.android.intentresolver") {
            hookIntentResolver(param.classLoader)
        }
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        val classLoader = param.classLoader
        val sdkInt = Build.VERSION.SDK_INT
        var resolveHooked = false
        var queryHooked = false
        var queryOptionsHooked = false
        var getPackageHooked = false
        var getApplicationHooked = false
        var queryServicesHooked = false
        var shortcutsHooked = false
        var pinShortcutHooked = false

        // PHASE_THIRD_PARTY_APPS_CAN_START: application providers may now be started.
        // PHASE_BOOT_COMPLETED (1000): defer dynamic SettingsProvider hooking until boot completes.
        runCatching {
            Class.forName("com.android.server.SystemServiceManager", false, classLoader)
                .declaredMethods.filter {
                    it.name == "startBootPhase" && it.parameterTypes.lastOrNull() == Int::class.javaPrimitiveType
                }.forEach { method ->
                    hook(method).intercept { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val phase = chain.args.lastOrNull() as? Int ?: return@runCatching
                            if (phase >= 600 && !servicesReady) {
                                servicesReady = true
                                scheduleRefresh()
                            }
                            if (phase >= 1000 && !bootCompleted) {
                                bootCompleted = true
                                workerHandler.post(settingsProviderHookTask)
                            }
                        }
                        result
                    }
                }
        }.onFailure { log(Log.WARN, TAG, "Boot-phase hook unavailable; using boot-completed fallback") }
        scheduleRefresh(1_000L)

        runCatching {
            val ipmBaseClass = Class.forName("com.android.server.pm.IPackageManagerBase", false, classLoader)

            // 1. Hook resolveIntent -> Block Query search fallback
            resolveHooked = hookResolveIntent(ipmBaseClass)

            // 2. Hook queryIntentActivities -> Block search fallback & manage PROCESS_TEXT items
            queryHooked = hookQueryIntentActivities(ipmBaseClass, classLoader)
            queryOptionsHooked = hookQueryIntentActivityOptions(ipmBaseClass, classLoader)

            // 3. Hook getPackageInfo -> Globally block AiRecognition across all apps
            getPackageHooked = hookGetPackageInfo(ipmBaseClass)

            getApplicationHooked = hookGetApplicationInfo(ipmBaseClass)

            // 4. Hook queryIntentServices -> Filter hidden QS Tiles for SystemUI
            queryServicesHooked = hookQueryIntentServices(ipmBaseClass, classLoader)

            // 5. Hook LauncherAppsService -> filter shortcut list & serve full dump to this module
            shortcutsHooked = hookLauncherShortcuts(classLoader)
            pinShortcutHooked = cachedPinShortcutHooked
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook system_server IPackageManagerBase on Android $sdkInt:\n${Log.getStackTraceString(it)}")
        }

        val pinAppOpStatus = if (pinShortcutHooked) "lazy" else "false"
        // Diagnostic log: printed once on system_server startup
        log(
            Log.INFO,
            TAG,
            "HyperSelect initialized on Android $sdkInt | Hooks: [resolveIntent=$resolveHooked, queryIntent=$queryHooked, queryOptions=$queryOptionsHooked, queryServices=$queryServicesHooked, getPackageInfo=$getPackageHooked, getApplicationInfo=$getApplicationHooked, shortcuts=$shortcutsHooked, pinShortcut=$pinShortcutHooked, pinAppOp=$pinAppOpStatus]"
        )
    }

    private fun getSystemContext(): Context? {
        cachedSystemContext?.let { return it }
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentActivityThreadMethod = activityThreadClass.getDeclaredMethod("currentActivityThread")
            val activityThread = currentActivityThreadMethod.invoke(null)
            val getSystemContextMethod = activityThreadClass.getDeclaredMethod("getSystemContext")
            (getSystemContextMethod.invoke(activityThread) as? Context)?.also {
                cachedSystemContext = it
            }
        }.getOrNull()
    }

    // Called only on the worker, after system services are ready.
    private fun refreshRules(): Boolean {
        val token = Binder.clearCallingIdentity()
        return try {
            val context = getSystemContext() ?: return false
            // 提前在无服务锁的后台线程缓存模块、intentresolver 与笔记的 appId，避免钩子热路径回调 PMS。
            try {
                val ai = context.packageManager.getApplicationInfo(MODULE_PACKAGE, 0)
                val resolvedAppId = ai.uid % 100_000
                moduleAppId = if (resolvedAppId >= Process.FIRST_APPLICATION_UID) resolvedAppId else -1
            } catch (_: PackageManager.NameNotFoundException) {
                moduleAppId = -1
            } catch (_: Throwable) {
            }
            try {
                val ai = context.packageManager.getApplicationInfo("com.android.intentresolver", 0)
                val resolvedAppId = ai.uid % 100_000
                resolverAppId = if (resolvedAppId > 0) resolvedAppId else -1
            } catch (_: PackageManager.NameNotFoundException) {
                resolverAppId = -1
            } catch (_: Throwable) {
            }
            try {
                val ai = context.packageManager.getApplicationInfo("com.miui.notes", 0)
                val resolvedAppId = ai.uid % 100_000
                notesAppId = if (resolvedAppId >= Process.FIRST_APPLICATION_UID) resolvedAppId else -1
            } catch (_: PackageManager.NameNotFoundException) {
                notesAppId = -1
            } catch (_: Throwable) {
            }
            if (!settingsProviderHooked && (bootCompleted || isSysBootCompleted())) {
                bootCompleted = true
                ensureSettingsProviderHooked(context)
            }
            if (!observerRegistered) {
                context.contentResolver.registerContentObserver(
                    ConfigProvider.CONTENT_URI, true,
                    object : ContentObserver(workerHandler) {
                        override fun onChange(selfChange: Boolean) { runCatching { scheduleRefresh() } }
                    }
                )
                observerRegistered = true
            }
            if (!qsObserverRegistered) {
                // 普通应用无法读取 sysui_qs_tiles，由 system_server 代读并随规则同步给模块。
                runCatching {
                    context.contentResolver.registerContentObserver(
                        Settings.Secure.getUriFor(ConfigProvider.SETTING_QS_TILES), false,
                        object : ContentObserver(workerHandler) {
                            override fun onChange(selfChange: Boolean) { runCatching { scheduleRefresh() } }
                        }
                    )
                    qsObserverRegistered = true
                }
            }
            val extras = Bundle().apply {
                readQsTiles(context).getOrNull()?.let {
                    putString(ConfigProvider.EXTRA_QS_TILES, it)
                }
            }
            val bundle = context.contentResolver.call(
                ConfigProvider.CONTENT_URI,
                ConfigProvider.METHOD_GET_RULES,
                null,
                extras
            )
            val json = bundle?.getString(ConfigProvider.EXTRA_RULES_JSON)
            val config = RuleConfig.parseResponse(json) ?: return false
            val previousBlockAiWriting = cachedRules?.blockAiWriting
            cachedRules = config
            if (previousBlockAiWriting != config.blockAiWriting) invalidatePackageInfoCache()
            debugLog {
                "Rules updated: blacklist=${config.blacklist.size}, order=${config.customOrder.size}, share=${config.shareBlacklist.size}, openWith=${config.openWithBlacklist.size}, shortcuts=${config.shortcutBlacklist.size}, tiles=${config.tileBlacklist.size}"
            }
            true
        } catch (t: Throwable) {
            if (cachedRules?.debugLogging == true) {
                log(Log.WARN, TAG, "Failed to refresh rules async: ${t.message}")
            }
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    // Runs in system_server. App processes cache ApplicationInfo, including its metadata.
    @SuppressLint("BlockedPrivateApi")
    private fun invalidatePackageInfoCache() {
        runCatching {
            PackageManager::class.java.getDeclaredMethod("invalidatePackageInfoCache").invoke(null)
        }.onFailure { log(Log.WARN, TAG, "Failed to invalidate package info cache", it) }
    }

    private fun isModuleCaller(callingUid: Int, context: Context? = null): Boolean {
        if (callingUid <= 0) return false
        val appId = callingUid % 100_000
        if (appId < Process.FIRST_APPLICATION_UID) return false
        val cachedAppId = moduleAppId
        if (cachedAppId > 0) return appId == cachedAppId
        if (!servicesReady) return false
        val ctx = context ?: getSystemContext() ?: return false
        val token = Binder.clearCallingIdentity()
        return try {
            val ai = ctx.packageManager.getApplicationInfo(MODULE_PACKAGE, 0)
            val resolvedAppId = ai.uid % 100_000
            if (resolvedAppId >= Process.FIRST_APPLICATION_UID) {
                moduleAppId = resolvedAppId
                appId == resolvedAppId
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun isNotesAppCaller(callingUid: Int, context: Context? = null): Boolean {
        if (callingUid <= 0) return false
        val appId = callingUid % 100_000
        if (appId < Process.FIRST_APPLICATION_UID) return false
        val cachedAppId = notesAppId
        if (cachedAppId > 0) return appId == cachedAppId
        if (!servicesReady) return false
        val ctx = context ?: getSystemContext() ?: return false
        val token = Binder.clearCallingIdentity()
        return try {
            val ai = ctx.packageManager.getApplicationInfo("com.miui.notes", 0)
            val resolvedAppId = ai.uid % 100_000
            if (resolvedAppId >= Process.FIRST_APPLICATION_UID) {
                notesAppId = resolvedAppId
                appId == resolvedAppId
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun isIntentResolverCaller(callingUid: Int, context: Context? = null): Boolean {
        if (callingUid <= 0) return false
        val appId = callingUid % 100_000
        val cachedAppId = resolverAppId
        if (cachedAppId > 0) {
            return appId == cachedAppId
        }
        if (!servicesReady) return false
        val ctx = context ?: getSystemContext() ?: return false
        val token = Binder.clearCallingIdentity()
        return try {
            val ai = ctx.packageManager.getApplicationInfo("com.android.intentresolver", 0)
            val resolvedAppId = ai.uid % 100_000
            resolverAppId = resolvedAppId
            appId == resolvedAppId
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun hookResolveIntent(ipmBaseClass: Class<*>): Boolean {
        return runCatching {
            val resolveIntentMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                m.name == "resolveIntent" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == Intent::class.java &&
                    m.parameterTypes[1] == String::class.java &&
                    (m.parameterTypes[2] == Long::class.javaPrimitiveType || m.parameterTypes[2] == Int::class.javaPrimitiveType) &&
                    m.parameterTypes[3] == Int::class.javaPrimitiveType
            }
            if (resolveIntentMethod != null) {
                hook(resolveIntentMethod).intercept { chain ->
                    val intent = chain.args[0] as? Intent
                    if (HookPolicy.isEditorSearch(intent)) {
                        debugLog { "Blocked editor search [resolveIntent]: ${intent?.dataString}" }
                        return@intercept null
                    }
                    chain.proceed()
                }
                true
            } else {
                log(Log.WARN, TAG, "resolveIntent(Intent, String, long/int, int) not found in IPackageManagerBase")
                false
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook resolveIntent:\n${Log.getStackTraceString(it)}")
        }.getOrDefault(false)
    }

    private fun hookQueryIntentActivities(ipmBaseClass: Class<*>, classLoader: ClassLoader): Boolean {
        return runCatching {
            val queryMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                m.name == "queryIntentActivities" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == Intent::class.java &&
                    m.parameterTypes[1] == String::class.java &&
                    (m.parameterTypes[2] == Long::class.javaPrimitiveType || m.parameterTypes[2] == Int::class.javaPrimitiveType) &&
                    m.parameterTypes[3] == Int::class.javaPrimitiveType
            }
            if (queryMethod != null) {
                val sliceClass = Class.forName("android.content.pm.ParceledListSlice", false, classLoader)
                val sliceConstructor = sliceClass.getConstructor(List::class.java)
                val getListMethod = sliceClass.getMethod("getList")

                hook(queryMethod).intercept { chain ->
                    val intent = chain.args[0] as? Intent

                    // 1. Block fallback search
                    val blockedSlice = runCatching {
                        if (HookPolicy.isEditorSearch(intent)) {
                            debugLog { "Blocked editor search [queryIntentActivities]: ${intent?.dataString}" }
                            sliceConstructor.newInstance(emptyList<Any>())
                        } else {
                            null
                        }
                    }.getOrNull()
                    if (blockedSlice != null) {
                        return@intercept blockedSlice
                    }

                    val callingUid = Binder.getCallingUid()

                    // 2. Filter & sort PROCESS_TEXT items
                    if (intent != null && Intent.ACTION_PROCESS_TEXT == intent.action) {
                        // 先判调用方再读 extra，避免在 system_server 对第三方 Intent 解包触发 BadParcelableException
                        val isBypass = runCatching {
                            isModuleCaller(callingUid) && intent.getBooleanExtra(EXTRA_RAW_QUERY, false)
                        }.getOrDefault(false)

                        if (isBypass) {
                            return@intercept chain.proceed()
                        }

                        val rawResult = chain.proceed()
                        if (rawResult != null) {
                            return@intercept processTextActivities(rawResult, getListMethod, sliceConstructor)
                        }
                        return@intercept rawResult
                    }

                    // 3. Filter Share Menu & Open With Menu for com.android.intentresolver
                    if (intent != null) {
                        val action = intent.action
                        val isResolverAction = action == Intent.ACTION_SEND ||
                            action == Intent.ACTION_SEND_MULTIPLE ||
                            action == Intent.ACTION_VIEW
                        val isResolver = isResolverAction && runCatching {
                            isIntentResolverCaller(callingUid)
                        }.getOrDefault(false)
                        if (isResolver) {
                            val rawResult = chain.proceed()
                            if (rawResult != null) {
                                return@intercept processResolverActivities(intent, rawResult, getListMethod, sliceConstructor)
                            }
                            return@intercept rawResult
                        }
                    }

                    chain.proceed()
                }
                true
            } else {
                log(Log.WARN, TAG, "queryIntentActivities(Intent, String, long/int, int) not found in IPackageManagerBase")
                false
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook queryIntentActivities:\n${Log.getStackTraceString(it)}")
        }.getOrDefault(false)
    }

    private fun hookQueryIntentActivityOptions(ipmBaseClass: Class<*>, classLoader: ClassLoader): Boolean {
        return runCatching {
            val queryOptionsMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                val params = m.parameterTypes
                m.name == "queryIntentActivityOptions" &&
                    params.size == 7 &&
                    params[3] == Intent::class.java &&
                    (params[5] == Long::class.javaPrimitiveType || params[5] == Int::class.javaPrimitiveType) &&
                    params[6] == Int::class.javaPrimitiveType
            }
            if (queryOptionsMethod != null) {
                val sliceClass = Class.forName("android.content.pm.ParceledListSlice", false, classLoader)
                val sliceConstructor = sliceClass.getConstructor(List::class.java)
                val getListMethod = sliceClass.getMethod("getList")

                hook(queryOptionsMethod).intercept { chain ->
                    val intent = chain.args[3] as? Intent

                    // 1. Block fallback search
                    val blockedSlice = runCatching {
                        if (HookPolicy.isEditorSearch(intent)) {
                            debugLog { "Blocked editor search [queryIntentActivityOptions]: ${intent?.dataString}" }
                            sliceConstructor.newInstance(emptyList<Any>())
                        } else {
                            null
                        }
                    }.getOrNull()
                    if (blockedSlice != null) {
                        return@intercept blockedSlice
                    }

                    // 2. Filter & sort PROCESS_TEXT items (e.g. Firefox Menu.addIntentOptions)
                    if (intent != null && Intent.ACTION_PROCESS_TEXT == intent.action) {
                        val callingUid = Binder.getCallingUid()
                        // 先判调用方再读 extra，避免在 system_server 对第三方 Intent 解包触发 BadParcelableException
                        val isBypass = runCatching {
                            isModuleCaller(callingUid) && intent.getBooleanExtra(EXTRA_RAW_QUERY, false)
                        }.getOrDefault(false)

                        if (isBypass) {
                            return@intercept chain.proceed()
                        }

                        val rawResult = chain.proceed()
                        if (rawResult != null) {
                            return@intercept processTextActivities(rawResult, getListMethod, sliceConstructor)
                        }
                        return@intercept rawResult
                    }

                    chain.proceed()
                }
                true
            } else {
                log(Log.WARN, TAG, "queryIntentActivityOptions not found in IPackageManagerBase")
                false
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook queryIntentActivityOptions:\n${Log.getStackTraceString(it)}")
        }.getOrDefault(false)
    }

    private fun processTextActivities(
        rawSlice: Any,
        getListMethod: Method,
        sliceConstructor: Constructor<*>
    ): Any {
        return runCatching {
            val rules = cachedRules ?: return rawSlice
            val blacklist = rules.blacklist
            val customOrder = rules.customOrder
            if (blacklist.isEmpty() && customOrder.isEmpty()) return rawSlice

            @Suppress("UNCHECKED_CAST")
            val originalList = getListMethod.invoke(rawSlice) as? List<ResolveInfo> ?: return rawSlice
            if (originalList.isEmpty()) return rawSlice

            // Filter out items in blacklist
            val filtered = if (blacklist.isNotEmpty()) {
                originalList.filterNot { resolveInfo ->
                    val activityInfo = resolveInfo.activityInfo ?: return@filterNot false
                    val pkg = activityInfo.packageName ?: return@filterNot false
                    val name = activityInfo.name ?: return@filterNot false
                    val component = ComponentName(pkg, name).flattenToShortString()
                    blacklist.contains(component) || blacklist.contains(pkg)
                }
            } else {
                originalList
            }

            // Reorder remaining items if custom order is defined
            val resultList = if (customOrder.isNotEmpty()) {
                val orderMap = HashMap<String, Int>(customOrder.size)
                for (i in customOrder.indices) {
                    orderMap.putIfAbsent(customOrder[i], i)
                }
                filtered.sortedWith(compareBy { resolveInfo ->
                    val activityInfo = resolveInfo.activityInfo
                    val pkg = activityInfo?.packageName
                    val name = activityInfo?.name
                    val component = if (pkg != null && name != null) ComponentName(pkg, name).flattenToShortString() else null
                    (component?.let { orderMap[it] } ?: pkg?.let { orderMap[it] } ?: Int.MAX_VALUE)
                })
            } else {
                filtered
            }

            if (filtered.size != originalList.size || customOrder.isNotEmpty()) {
                debugLog {
                    "ProcessText applied: before=${originalList.size}, after=${filtered.size}, order=${customOrder.size}"
                }
            }

            if (filtered.size == originalList.size && customOrder.isEmpty()) return rawSlice

            // Create fresh ParceledListSlice with filtered & sorted list
            sliceConstructor.newInstance(resultList)
        }.getOrDefault(rawSlice)
    }

    private fun processResolverActivities(
        intent: Intent,
        rawSlice: Any,
        getListMethod: Method,
        sliceConstructor: Constructor<*>
    ): Any {
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val originalList = getListMethod.invoke(rawSlice) as? List<ResolveInfo> ?: return rawSlice
            if (originalList.isEmpty()) return rawSlice

            val rules = cachedRules ?: RuleConfig()
            val action = intent.action

            // ACTION_VIEW 不能在这里剔除黑名单：点「总是」时 intentresolver 会把它拿到的候选列表
            // 作为 set 存进 PreferredActivity；之后系统用【未过滤】的候选做 sameSet 校验，
            // 发现多出了被隐藏的应用，就会丢弃该「总是」。VIEW 的隐藏交给 intentresolver 进程内
            // 的 sortTargetsList 在显示层完成。分享（SEND）没有「总是」，仍在此处过滤。
            val blacklist = when {
                action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE -> rules.shareBlacklist
                else -> emptySet()
            }

            val customOrder = when {
                action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE -> rules.shareCustomOrder
                action == Intent.ACTION_VIEW -> rules.openWithCustomOrder
                else -> emptyList()
            }

            debugLog {
                "Resolver query: action=$action, items=${originalList.size}, blacklist=${blacklist.size}, order=${customOrder.size}"
            }

            if (blacklist.isEmpty() && customOrder.isEmpty()) return rawSlice

            val filtered = if (blacklist.isNotEmpty()) {
                originalList.filterNot { resolveInfo ->
                    val activityInfo = resolveInfo.activityInfo ?: return@filterNot false
                    val pkg = activityInfo.packageName ?: return@filterNot false
                    val name = activityInfo.name ?: return@filterNot false
                    val component = ComponentName(pkg, name).flattenToShortString()
                    blacklist.contains(component) || blacklist.contains(pkg)
                }
            } else {
                originalList
            }

            if (blacklist.isNotEmpty()) {
                debugLog { "Resolver filtered: before=${originalList.size}, after=${filtered.size}" }
            }

            val resultList = if (customOrder.isNotEmpty()) {
                val orderMap = HashMap<String, Int>(customOrder.size)
                for (i in customOrder.indices) {
                    orderMap.putIfAbsent(customOrder[i], i)
                }
                filtered.sortedWith(compareBy { resolveInfo ->
                    val activityInfo = resolveInfo.activityInfo
                    val pkg = activityInfo?.packageName
                    val name = activityInfo?.name
                    val component = if (pkg != null && name != null) ComponentName(pkg, name).flattenToShortString() else null
                    (component?.let { orderMap[it] } ?: pkg?.let { orderMap[it] } ?: Int.MAX_VALUE)
                })
            } else {
                filtered
            }

            if (filtered.size == originalList.size && customOrder.isEmpty()) return rawSlice

            sliceConstructor.newInstance(resultList)
        }.getOrDefault(rawSlice)
    }

    private fun hookGetApplicationInfo(ipmBaseClass: Class<*>): Boolean {
        return runCatching {
            val getApplicationInfoMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                val params = m.parameterTypes
                m.name == "getApplicationInfo" && params.size == 3 &&
                    params[0] == String::class.java &&
                    (params[1] == Long::class.javaPrimitiveType || params[1] == Int::class.javaPrimitiveType) &&
                    params[2] == Int::class.javaPrimitiveType &&
                    m.returnType == ApplicationInfo::class.java
            }
            if (getApplicationInfoMethod == null) {
                log(Log.WARN, TAG, "getApplicationInfo(String, long/int, int) not found in IPackageManagerBase")
                return false
            }

            hook(getApplicationInfoMethod).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    if (chain.args[0] != VOICE_ASSIST_PACKAGE || cachedRules?.blockAiWriting != true ||
                        Binder.getCallingPid() == Process.myPid()
                    ) return@runCatching result

                    val original = result as? ApplicationInfo ?: return@runCatching result
                    val metadata = original.metaData
                    if (metadata == null || !metadata.getBoolean(AI_EDITOR_WAKE_UP)) {
                        debugLog {
                            "[getApplicationInfo] Observed $VOICE_ASSIST_PACKAGE query (hasMetaData=${metadata != null}, flags=${chain.args[1]}) for pid=${Binder.getCallingPid()}, uid=${Binder.getCallingUid()} (not suppressed)"
                        }
                        return@runCatching original
                    }

                    debugLog {
                        "[getApplicationInfo] Suppressed $AI_EDITOR_WAKE_UP for pid=${Binder.getCallingPid()}, uid=${Binder.getCallingUid()}, flags=${chain.args[1]}"
                    }
                    // MiuixEditor reads this flag before adding the item in the host app.
                    // Copy the result so the package manager's own metadata stays intact.
                    ApplicationInfo(original).apply {
                        metaData = Bundle(metadata).apply { putBoolean(AI_EDITOR_WAKE_UP, false) }
                    }
                }.getOrDefault(result)
            }
            true
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook getApplicationInfo:\n${Log.getStackTraceString(it)}")
        }.getOrDefault(false)
    }


    private fun hookQueryIntentServices(ipmBaseClass: Class<*>, classLoader: ClassLoader): Boolean {
        return runCatching {
            val queryServicesMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                val params = m.parameterTypes
                m.name == "queryIntentServices" &&
                    params.size == 4 &&
                    params[0] == Intent::class.java &&
                    params[1] == String::class.java &&
                    (params[2] == Long::class.javaPrimitiveType || params[2] == Int::class.javaPrimitiveType) &&
                    params[3] == Int::class.javaPrimitiveType
            }
            if (queryServicesMethod != null) {
                val sliceClass = Class.forName("android.content.pm.ParceledListSlice", false, classLoader)
                val sliceConstructor = sliceClass.getConstructor(List::class.java)
                val getListMethod = sliceClass.getMethod("getList")

                hook(queryServicesMethod).intercept { chain ->
                    val intent = chain.args[0] as? Intent
                    if (intent != null && intent.action == "android.service.quicksettings.action.QS_TILE") {
                        val config = cachedRules
                        if (config != null && config.tileBlacklist.isNotEmpty()) {
                            // HyperSelect app itself needs to see all tiles, so bypass filtering
                            val isModule = runCatching { isModuleCaller(Binder.getCallingUid()) }.getOrDefault(false)
                            if (isModule) {
                                return@intercept chain.proceed()
                            }
                            val rawResult = chain.proceed()
                            if (rawResult != null) {
                                return@intercept processTileServices(rawResult, config.tileBlacklist, getListMethod, sliceConstructor)
                            }
                            return@intercept rawResult
                        }
                    }
                    chain.proceed()
                }
                true
            } else {
                log(Log.WARN, TAG, "queryIntentServices(Intent, String, long/int, int) not found in IPackageManagerBase")
                false
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook queryIntentServices", it)
        }.getOrDefault(false)
    }

    private fun processTileServices(
        rawSlice: Any,
        blacklist: Set<String>,
        getListMethod: Method,
        sliceConstructor: Constructor<*>
    ): Any {
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val rawList = getListMethod.invoke(rawSlice) as? List<ResolveInfo> ?: return rawSlice
            if (rawList.isEmpty()) return rawSlice
            val filtered = rawList.filter { rInfo ->
                val sInfo = rInfo.serviceInfo ?: return@filter true
                val pkg = sInfo.packageName ?: return@filter true
                val name = sInfo.name ?: return@filter true
                val comp = ComponentName(pkg, name).flattenToShortString()
                !blacklist.contains(comp) && !blacklist.contains(pkg)
            }
            if (filtered.size == rawList.size) return rawSlice
            sliceConstructor.newInstance(filtered)
        }.getOrDefault(rawSlice)
    }


    private fun hookLauncherShortcuts(classLoader: ClassLoader): Boolean {
        return runCatching {
            val implClass = Class.forName("com.android.server.pm.LauncherAppsService\$LauncherAppsImpl", false, classLoader)
            val getShortcuts = implClass.declaredMethods.firstOrNull { m ->
                m.name == "getShortcuts" && m.parameterTypes.size == 3 &&
                    m.returnType.name == "android.content.pm.ParceledListSlice"
            }
            if (getShortcuts == null) {
                log(Log.WARN, TAG, "getShortcuts not found in LauncherAppsService")
                return false
            }
            val sliceClass = Class.forName("android.content.pm.ParceledListSlice", false, classLoader)
            val sliceConstructor = sliceClass.getConstructor(List::class.java)
            val getListMethod = sliceClass.getMethod("getList")

            // 普通应用没有桌面角色，ShortcutService 会拒绝它枚举其它应用的快捷方式。
            // LauncherAppsImpl.getShortcuts 的校验链是：
            //   ensureShortcutPermission(uid, pid, pkg)
            //     -> verifyCallingPackage(pkg, uid)                             // 包名与 uid 必须自洽
            //     -> ShortcutServiceInternal.hasShortcutHostPermission(u, pkg, uid, pid)
            // 前者决定了不能伪造调用者身份（改包名会立刻被戳穿），所以只在本模块的 uid 上放行，
            // 调用者仍是模块自己，包名与 uid 保持自洽。
            // 最靠前的一道：直接跳过模块自身的权限检查。
            // getShortcuts 一进来就调 ensureShortcutPermission(String)，它内部会做
            // verifyCallingPackage(pkg, uid) 与 hasShortcutHostPermission，
            // 这里对模块直接返回，后续取数路径不再做身份校验。
            val ensurePermission = implClass.declaredMethods.firstOrNull { m ->
                m.name == "ensureShortcutPermission" && m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == String::class.java
            }
            if (ensurePermission != null) {
                hook(ensurePermission).intercept { chain ->
                    if (runCatching { isModuleCaller(Binder.getCallingUid()) }.getOrDefault(false)) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            } else {
                log(Log.WARN, TAG, "ensureShortcutPermission(String) not found")
            }

            val localService = runCatching {
                Class.forName("com.android.server.pm.ShortcutService\$LocalService", false, classLoader)
            }.getOrNull()
            val hostPermission = localService?.declaredMethods?.firstOrNull { m ->
                // (userId, callingPackage, callingPid, callingUid)
                m.name == "hasShortcutHostPermission" && m.parameterTypes.size == 4
            }
            if (hostPermission == null) {
                log(Log.WARN, TAG, "hasShortcutHostPermission not found, Shortcuts page may stay empty")
            } else {
                hook(hostPermission).intercept { chain ->
                    // OS 2（Android 15）上 ensureShortcutPermission 被内联，实际会走到这里。
                    // callingUid 在两处签名里都是 args[3]，早先按 args[2]/args[1] 读会拿到 pid/userId，
                    // 导致模块 uid 判定失败、抛出 SecurityException、列表为空。
                    val allow = runCatching {
                        val callingUid = chain.args.getOrNull(3) as? Int
                        callingUid != null && isModuleCaller(callingUid)
                    }.getOrDefault(false)
                    if (allow) {
                        return@intercept true
                    }
                    chain.proceed()
                }
            }

            // 兜底：部分版本会把校验下沉到 ShortcutService 自己，(callingPackage, userId, callingPid, callingUid)
            val serviceClass = runCatching {
                Class.forName("com.android.server.pm.ShortcutService", false, classLoader)
            }.getOrNull()
            val servicePermission = serviceClass?.declaredMethods?.firstOrNull { m ->
                m.name == "hasShortcutHostPermission" && m.parameterTypes.size == 4 &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            if (servicePermission != null) {
                hook(servicePermission).intercept { chain ->
                    val allow = runCatching {
                        val callingUid = chain.args.getOrNull(3) as? Int
                        callingUid != null && isModuleCaller(callingUid)
                    }.getOrDefault(false)
                    if (allow) {
                        return@intercept true
                    }
                    chain.proceed()
                }
            }

            // 允许本模块在「快捷入口」页为其它应用的 ShortcutInfo 发起原生固定到桌面请求。
            // 1) verifyShortcutInfoPackage：放行本模块同用户跨包 ShortcutInfo；
            // 2) requestPinShortcut：防止 ART 内联 verifyShortcutInfoPackage，跨包请求直接代调
            //    ShortcutRequestPinProcessor.requestPinItemLocked，由系统桌面完成原生固定。
            val verifyShortcutPkg = serviceClass?.declaredMethods?.firstOrNull { m ->
                m.name == "verifyShortcutInfoPackage" && m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[1] == ShortcutInfo::class.java
            }
            if (verifyShortcutPkg != null) {
                hook(verifyShortcutPkg).intercept { chain ->
                    val allow = runCatching {
                        val callerUid = Binder.getCallingUid()
                        val si = chain.args[1] as? ShortcutInfo
                        si != null && isModuleCaller(callerUid) &&
                            UserHandle.getUserHandleForUid(callerUid) == si.userHandle
                    }.getOrDefault(false)
                    if (allow) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            }

            if (serviceClass != null) {
                cachedPinShortcutHooked = hookRequestPinShortcut(serviceClass, classLoader)
            }

            val queryWrapperClass = runCatching {
                Class.forName("android.content.pm.ShortcutQueryWrapper", false, classLoader)
            }.getOrNull()
            val getQueryFlagsMethod = queryWrapperClass?.let { cls ->
                cls.declaredMethods.firstOrNull { it.name == "getQueryFlags" && it.parameterTypes.isEmpty() }
                    ?: cls.methods.firstOrNull { it.name == "getQueryFlags" && it.parameterTypes.isEmpty() }
            }

            // HyperOS 桌面是 Flutter/Rust 实现，快捷方式经 JNI 直接调 ShortcutManager，
            // 链路是 IShortcutService -> ShortcutService.getShortcuts，不经过 LauncherAppsImpl。
            // 桌面长按菜单命中的是这里，所以必须在这里再挂一层同样的过滤。
            val serviceGetShortcuts = serviceClass?.declaredMethods?.firstOrNull { m ->
                m.name == "getShortcuts" && m.parameterTypes.size == 3 &&
                    m.returnType.name == "android.content.pm.ParceledListSlice"
            }
            if (serviceGetShortcuts != null) {
                hook(serviceGetShortcuts).intercept { chain ->
                    val raw = chain.proceed() ?: return@intercept null
                    runCatching {
                        val blacklist = cachedRules?.shortcutBlacklist ?: emptySet()
                        if (blacklist.isEmpty()) return@runCatching raw
                        // 仅查询已固定到桌面的快捷方式时放行，避免把用户已创建到桌面的入口一起过滤掉。
                        val matchFlags = chain.args.getOrNull(1) as? Int ?: 0
                        val isPinnedOnly = (matchFlags and SM_SHORTCUT_PINNED_MASK) != 0 &&
                            (matchFlags and SM_SHORTCUT_MENU_MASK) == 0
                        if (isPinnedOnly) return@runCatching raw
                        val callerUid = Binder.getCallingUid()
                        if (isModuleCaller(callerUid)) return@runCatching raw
                        filterShortcuts(raw, getListMethod, sliceConstructor, blacklist, "ShortcutService", callerUid)
                    }.getOrDefault(raw)
                }
            } else {
                log(Log.WARN, TAG, "ShortcutService.getShortcuts not found")
            }

            hook(getShortcuts).intercept { chain ->
                val raw = chain.proceed() ?: return@intercept null
                runCatching {
                    val blacklist = cachedRules?.shortcutBlacklist ?: emptySet()
                    if (blacklist.isEmpty()) return@runCatching raw
                    // 桌面重启或刷新已固定图标时仅带 FLAG_MATCH_PINNED，放行以免桌面快捷方式失效。
                    val queryFlags = chain.args.getOrNull(1)?.let { q ->
                        runCatching { getQueryFlagsMethod?.invoke(q) as? Int }.getOrNull()
                    } ?: 0
                    val isPinnedOnly = (queryFlags and LAUNCHER_SHORTCUT_PINNED_MASK) != 0 &&
                        (queryFlags and LAUNCHER_SHORTCUT_MENU_MASK) == 0
                    if (isPinnedOnly) return@runCatching raw
                    val callerUid = Binder.getCallingUid()
                    // 本模块自己的枚举必须拿全量，「已隐藏」栏才有条目可以恢复。
                    if (isModuleCaller(callerUid)) return@runCatching raw
                    filterShortcuts(raw, getListMethod, sliceConstructor, blacklist, "LauncherApps", callerUid)
                }.getOrDefault(raw)
            }
            true
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook LauncherApps shortcuts: ${Log.getStackTraceString(it)}")
        }.getOrDefault(false)
    }

    @Volatile
    private var cachedRequestPinItemMethod: Method? = null

    @Volatile
    private var cachedPinShortcutHooked = false

    private val pinAppOpHookLock = Any()

    @Volatile
    private var pinAppOpHookAttempted = false

    @Volatile
    private var cachedPinAppOpHooked = false

    private fun ensurePinAppOpHooked(classLoader: ClassLoader): Boolean {
        if (pinAppOpHookAttempted) return cachedPinAppOpHooked
        synchronized(pinAppOpHookLock) {
            if (pinAppOpHookAttempted) return cachedPinAppOpHooked
            val hooked = hookInstallShortcutAppOp(classLoader)
            cachedPinAppOpHooked = hooked
            pinAppOpHookAttempted = true
            log(Log.INFO, TAG, "Lazy AppOpsService pin hook initialized: hooked=$hooked")
            return hooked
        }
    }

    private fun hookRequestPinShortcut(serviceClass: Class<*>, classLoader: ClassLoader): Boolean {
        val methods = serviceClass.declaredMethods.filter { m ->
            m.name == "requestPinShortcut" &&
                m.parameterTypes.size in 4..5 &&
                m.parameterTypes[0] == String::class.java &&
                m.parameterTypes[1] == ShortcutInfo::class.java &&
                m.parameterTypes[2] == IntentSender::class.java &&
                m.parameterTypes[3] == Int::class.javaPrimitiveType
        }
        if (methods.isEmpty()) {
            log(Log.WARN, TAG, "ShortcutService.requestPinShortcut not found")
            return false
        }

        val lockField = findFieldInHierarchy(serviceClass, "mServiceLock")
            ?: findFieldInHierarchy(serviceClass, "mLock")
        val processorField = findFieldInHierarchy(serviceClass, "mShortcutRequestPinProcessor")
            ?: serviceClass.declaredFields.firstOrNull {
                it.type.name == "com.android.server.pm.ShortcutRequestPinProcessor"
            }?.apply { isAccessible = true }

        for (method in methods) {
            hook(method).intercept { chain ->
                val callerUid = Binder.getCallingUid()
                val callerPkg = chain.args[0] as? String
                val shortcut = chain.args[1] as? ShortcutInfo
                val resultIntent = chain.args[2] as? IntentSender
                val userId = chain.args[3] as? Int ?: return@intercept chain.proceed()
                val future = chain.args.getOrNull(4)

                if (shortcut == null ||
                    shortcut.`package` == callerPkg ||
                    !isModuleCaller(callerUid) ||
                    UserHandle.getUserHandleForUid(callerUid) != shortcut.userHandle
                ) {
                    return@intercept chain.proceed()
                }

                if (!shortcut.isEnabled) {
                    if (future != null) {
                        completeAndroidFuture(future, "false")
                        return@intercept null
                    }
                    return@intercept false
                }

                val service = chain.thisObject
                val lockObj = runCatching { lockField?.get(service) }.getOrNull()
                val processor = runCatching { processorField?.get(service) }.getOrNull()
                val pinMethod = cachedRequestPinItemMethod ?: processor?.javaClass?.declaredMethods?.firstOrNull { m ->
                    m.name == "requestPinItemLocked" &&
                        m.parameterTypes.size == 5 &&
                        m.parameterTypes[0] == ShortcutInfo::class.java &&
                        m.parameterTypes[3] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[4] == IntentSender::class.java
                }?.apply {
                    isAccessible = true
                    cachedRequestPinItemMethod = this
                }

                if (lockObj == null || processor == null || pinMethod == null) {
                    log(
                        Log.WARN,
                        TAG,
                        "Proxy requestPinShortcut reflection unavailable (lock=${lockObj != null}, processor=${processor != null}, method=${pinMethod != null}), falling back"
                    )
                    return@intercept chain.proceed()
                }

                val targetPkg = shortcut.`package`
                // 仅在真正发起跨包固定快捷方式时才按需挂钩 AppOpsService（且在持 mServiceLock 之前），
                // 避免开机阶段提前触碰高并发热路径 AppOpsService.checkOperationImpl/noteOperationImpl。
                if (!targetPkg.isNullOrBlank()) {
                    ensurePinAppOpHooked(classLoader)
                }
                val grant = if (!targetPkg.isNullOrBlank()) {
                    PendingPinGrant(
                        pkg = targetPkg,
                        userId = userId,
                        expiresAt = SystemClock.uptimeMillis() + PENDING_PIN_ALLOW_TTL_MS
                    ).also { pendingPinGrant = it }
                } else {
                    null
                }

                val pinResult = runCatching {
                    synchronized(lockObj) {
                        pinMethod.invoke(processor, shortcut, null, null, userId, resultIntent) as? Boolean ?: false
                    }
                }
                if (pinResult.isSuccess) {
                    val pinned = pinResult.getOrDefault(false)
                    if (!pinned && grant != null && pendingPinGrant === grant) {
                        pendingPinGrant = null
                    }
                    debugLog { "Proxy requestPinShortcut pkg=${shortcut.`package`} id=${shortcut.id} result=$pinned" }
                    if (future != null) {
                        completeAndroidFuture(future, pinned.toString())
                        return@intercept null
                    }
                    return@intercept pinned
                } else {
                    if (grant != null && pendingPinGrant === grant) {
                        pendingPinGrant = null
                    }
                    val err = pinResult.exceptionOrNull()!!
                    val cause = (err as? java.lang.reflect.InvocationTargetException)?.targetException ?: err
                    log(Log.WARN, TAG, "Proxy requestPinShortcut failed for ${shortcut.`package`}/${shortcut.id}", cause)
                    if (future != null) {
                        completeAndroidFutureExceptionally(future, cause)
                        return@intercept null
                    }
                    throw cause
                }
            }
        }
        return true
    }

    private fun findFieldInHierarchy(clazz: Class<*>, name: String): Field? {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            val field = runCatching { cur.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            if (field != null) return field
            cur = cur.superclass
        }
        return null
    }

    private fun completeAndroidFuture(future: Any, value: String) {
        runCatching {
            future.javaClass.getMethod("complete", Any::class.java).invoke(future, value)
        }.onFailure {
            log(Log.WARN, TAG, "Failed to complete AndroidFuture", it)
        }
    }

    private fun completeAndroidFutureExceptionally(future: Any, cause: Throwable) {
        runCatching {
            future.javaClass.getMethod("completeExceptionally", Throwable::class.java).invoke(future, cause)
        }.onFailure {
            completeAndroidFuture(future, "false")
        }
    }

    private fun isPendingPinAllowed(code: Int, uid: Int, pkg: String?): Boolean {
        if (code != MIUI_OP_INSTALL_SHORTCUT || pkg.isNullOrBlank()) return false
        val grant = pendingPinGrant ?: return false
        if (SystemClock.uptimeMillis() > grant.expiresAt) {
            if (pendingPinGrant === grant) pendingPinGrant = null
            return false
        }
        return pkg == grant.pkg && uid / 100_000 == grant.userId
    }

    private fun hookInstallShortcutAppOp(classLoader: ClassLoader): Boolean {
        return runCatching {
            val appOpsClass = Class.forName("com.android.server.appop.AppOpsService", false, classLoader)
            val syncNotedClass = runCatching {
                Class.forName("android.app.SyncNotedAppOp", false, classLoader)
            }.getOrNull()
            val syncCtor = syncNotedClass?.let { cls ->
                runCatching {
                    cls.getDeclaredConstructor(
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        String::class.java,
                        String::class.java
                    ).apply { isAccessible = true }
                }.onFailure {
                    log(Log.WARN, TAG, "SyncNotedAppOp(int, int, String, String) not found, noteOperation hook skipped", it)
                }.getOrNull()
            }

            // 优先只挂汇流点 checkOperationImpl / noteOperationImpl，避免热路径被多层重复拦截；
            // 若部分 ROM 改名导致找不到 *Impl，再退回到公开 Binder 入口。
            val allMethods = appOpsClass.declaredMethods.filter { m ->
                val params = m.parameterTypes
                params.size >= 3 &&
                    params[0] == Int::class.javaPrimitiveType &&
                    params[1] == Int::class.javaPrimitiveType &&
                    params[2] == String::class.java
            }

            val checkTargets = allMethods.filter {
                it.name == "checkOperationImpl" && it.returnType == Int::class.javaPrimitiveType
            }.ifEmpty {
                allMethods.filter {
                    it.name in setOf(
                        "checkOperation", "checkOperationForDevice",
                        "checkOperationRaw", "checkOperationRawForDevice"
                    ) && it.returnType == Int::class.javaPrimitiveType
                }
            }

            val noteTargets = if (syncNotedClass != null && syncCtor != null) {
                allMethods.filter {
                    it.name == "noteOperationImpl" && it.returnType == syncNotedClass &&
                        it.parameterTypes.size >= 4 && it.parameterTypes[3] == String::class.java
                }.ifEmpty {
                    allMethods.filter {
                        it.name in setOf("noteOperation", "noteOperationForDevice") &&
                            it.returnType == syncNotedClass &&
                            it.parameterTypes.size >= 4 && it.parameterTypes[3] == String::class.java
                    }
                }
            } else {
                emptyList()
            }

            for (m in checkTargets) {
                val methodName = m.name
                hook(m).intercept { chain ->
                    val allow = runCatching {
                        val code = chain.args.getOrNull(0) as? Int ?: return@runCatching false
                        if (code != MIUI_OP_INSTALL_SHORTCUT) return@runCatching false
                        val uid = chain.args.getOrNull(1) as? Int ?: return@runCatching false
                        val pkg = chain.args.getOrNull(2) as? String
                        if (isPendingPinAllowed(code, uid, pkg)) {
                            debugLog { "Allowed transient MIUIOP(10017) [$methodName] for $pkg" }
                            true
                        } else {
                            false
                        }
                    }.getOrDefault(false)
                    if (allow) return@intercept 0 // AppOpsManager.MODE_ALLOWED
                    chain.proceed()
                }
            }

            val ctor = syncCtor
            if (ctor != null) {
                for (m in noteTargets) {
                    val methodName = m.name
                    hook(m).intercept { chain ->
                        val allowed = runCatching {
                            val code = chain.args.getOrNull(0) as? Int ?: return@runCatching null
                            if (code != MIUI_OP_INSTALL_SHORTCUT) return@runCatching null
                            val uid = chain.args.getOrNull(1) as? Int ?: return@runCatching null
                            val pkg = chain.args.getOrNull(2) as? String
                            if (!isPendingPinAllowed(code, uid, pkg)) return@runCatching null
                            val attrTag = chain.args.getOrNull(3) as? String
                            runCatching {
                                ctor.newInstance(0, code, attrTag, pkg)
                            }.onFailure {
                                log(Log.WARN, TAG, "Failed to construct SyncNotedAppOp for $pkg", it)
                            }.getOrNull()?.also {
                                debugLog { "Allowed transient MIUIOP(10017) [$methodName] for $pkg" }
                            }
                        }.getOrNull()
                        if (allowed != null) return@intercept allowed
                        chain.proceed()
                    }
                }
            }
            checkTargets.isNotEmpty() || noteTargets.isNotEmpty()
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook AppOpsService for MIUIOP(10017)", it)
        }.getOrDefault(false)
    }


    private fun filterShortcuts(
        rawSlice: Any,
        getListMethod: Method,
        sliceConstructor: Constructor<*>,
        blacklist: Set<String>,
        sourceTag: String,
        callerUid: Int = -1
    ): Any {
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val original = getListMethod.invoke(rawSlice) as? List<ShortcutInfo> ?: return rawSlice
            if (original.isEmpty()) return rawSlice
            // 应用通过 ShortcutManager 查自己的快捷方式也走这里。若把这类自查结果也过滤掉，
            // 应用会误以为没注册成功而反复添加，所以调用方 UID 属于条目自身包时跳过过滤。
            val callerPackages = getSystemContext()?.let { ctx ->
                val token = Binder.clearCallingIdentity()
                try {
                    if (callerUid >= 0) ctx.packageManager.getPackagesForUid(callerUid)?.toSet() else null
                } finally {
                    Binder.restoreCallingIdentity(token)
                }
            } ?: emptySet<String>()
            val filtered = original.filterNot { info ->
                val pkg = info.`package` ?: return@filterNot false
                if (pkg in callerPackages) return@filterNot false
                val key = "$pkg/shortcut.${info.id}"
                blacklist.contains(key) || blacklist.contains(pkg)
            }
            // 快捷方式允许「全部隐藏」：应用只挂了一条快捷方式时，隐藏它就等于清空，
            // 但这正是用户的意图，不能像选择器那样回退（否则单条快捷方式永远藏不掉）。
            if (filtered.size == original.size) return rawSlice
            debugLog { "Shortcuts filtered [$sourceTag]: before=${original.size}, after=${filtered.size}" }
            sliceConstructor.newInstance(filtered)
        }.getOrDefault(rawSlice)
    }

    private fun hookSettingsProvider(context: Context): Boolean {
        return runCatching {
            // SettingsProvider runs in system_server, but its class comes from its own APK.
            val providerContext = context.createPackageContext(
                "com.android.providers.settings", Context.CONTEXT_INCLUDE_CODE
            )
            val providerClass = providerContext.classLoader.loadClass("com.android.providers.settings.SettingsProvider")
            val call = providerClass.getDeclaredMethod(
                "call", String::class.java, String::class.java, Bundle::class.java
            )
            hook(call).intercept { chain ->
                val method = chain.args.getOrNull(0) as? String
                if (method == TileSettings.READ || method == TileSettings.ADD ||
                    method == TileSettings.REMOVE || method == TileSettings.RESTORE
                ) {
                    return@intercept runCatching {
                        val uid = Binder.getCallingUid()
                        if (UserHandle.getUserHandleForUid(uid) != Process.myUserHandle() ||
                            !isModuleCaller(uid, context)
                        ) return@runCatching Bundle()

                        val provider = chain.thisObject as? ContentProvider ?: return@runCatching Bundle()
                        val identity = provider.clearCallingIdentity()
                        try {
                            handleTileRequest(context, method, chain.args.getOrNull(1) as? String)
                        } finally {
                            provider.restoreCallingIdentity(identity)
                        }
                    }.onFailure {
                        log(Log.WARN, TAG, "Quick settings $method handler failed", it)
                    }.getOrDefault(Bundle())
                }
                chain.proceed()
            }
            debugLog { "SettingsProvider hook installed for sysui_qs_tiles" }
            true
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook SettingsProvider", it)
        }.getOrDefault(false)
    }

    private fun readQsTiles(context: Context): Result<String?> = runCatching {
        Settings.Secure.getString(context.contentResolver, ConfigProvider.SETTING_QS_TILES)
    }.onFailure {
        log(Log.WARN, TAG, "Failed to read sysui_qs_tiles: ${it.javaClass.simpleName}")
    }

    private fun handleTileRequest(context: Context, method: String, value: String?): Bundle =
        synchronized(tileSettingsLock) {
            val current = readQsTiles(context).getOrElse { return@synchronized Bundle() }
            if (method == TileSettings.READ) {
                if (current == null || !TileSettings.hasTiles(current)) {
                    logMissingTileLayout(method, current)
                    return@synchronized Bundle().apply { putBoolean(TileSettings.MISSING_LAYOUT, true) }
                }
                return@synchronized Bundle().apply { putString(TileSettings.TILES, current) }
            }
            val updated = when (method) {
                TileSettings.RESTORE -> value?.takeIf(TileSettings::hasTiles)
                else -> {
                    if (current == null || !TileSettings.hasTiles(current)) {
                        logMissingTileLayout(method, current)
                        return@synchronized Bundle().apply { putBoolean(TileSettings.MISSING_LAYOUT, true) }
                    }
                    value?.let { updateTileList(current, it, method == TileSettings.ADD) }
                }
            }
            if (updated == null) {
                log(Log.WARN, TAG, "Quick settings $method rejected: invalid request or empty result")
            }
            val written = when (updated) {
                null -> false
                current -> true
                else -> writeQsTiles(context, method, current, updated)
            }
            Bundle().apply { putBoolean(TileSettings.WRITTEN, written) }
        }

    private fun logMissingTileLayout(method: String, current: String?) {
        val state = when {
            current == null -> "unset"
            current.isBlank() -> "empty"
            else -> "no-usable-tiles"
        }
        log(Log.WARN, TAG, "Quick settings $method blocked: layout=$state")
    }

    private fun writeQsTiles(context: Context, method: String, current: String?, updated: String): Boolean {
        val latest = readQsTiles(context)
        if (latest.isFailure || latest.getOrNull() != current) {
            log(Log.WARN, TAG, "Quick settings changed before $method")
            return false
        }
        val written = runCatching {
            Settings.Secure.putString(context.contentResolver, ConfigProvider.SETTING_QS_TILES, updated)
        }.onFailure {
            log(Log.WARN, TAG, "Failed to write sysui_qs_tiles: ${it.javaClass.simpleName}")
        }.getOrDefault(false)
        val verified = written && readQsTiles(context).getOrNull() == updated
        if (!verified) {
            log(
                Log.WARN, TAG,
                "Quick settings $method verified=false " +
                    "before=${current?.split(',')?.count { it.isNotBlank() } ?: "unset"} " +
                    "requested=${updated.split(',').count { it.isNotBlank() }}"
            )
        } else {
            debugLog {
                "Quick settings $method verified=true " +
                    "before=${current?.split(',')?.count { it.isNotBlank() } ?: "unset"} " +
                    "requested=${updated.split(',').count { it.isNotBlank() }}"
            }
        }
        return verified
    }

    private fun updateTileList(current: String, component: String, add: Boolean): String? {
        val target = ComponentName.unflattenFromString(component) ?: return null
        val tiles = current.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val matches: (String) -> Boolean = { spec ->
            spec.startsWith("custom(") && spec.endsWith(")") &&
                ComponentName.unflattenFromString(spec.substring(7, spec.lastIndex)) == target
        }
        if (add) {
            if (tiles.any(matches)) return current
            val index = if (tiles.lastOrNull() == "edit") tiles.lastIndex else tiles.size
            tiles.add(index, "custom(${target.flattenToShortString()})")
        } else {
            if (!tiles.removeAll(matches)) return current
        }
        return tiles.joinToString(",").takeIf(TileSettings::hasTiles)
    }


    private fun hookGetPackageInfo(ipmBaseClass: Class<*>): Boolean {
        return runCatching {
            var hookedAny = false

            fun handlePackageInfo(
                methodName: String,
                pkgName: String?,
                flags: Long,
                proceed: () -> Any?
            ): Any? {
                val shouldSpoof = runCatching {
                    val rules = cachedRules ?: RuleConfig()
                    if (!rules.blockAiWriting || pkgName != "com.miui.notes") return@runCatching false
                    val callingPid = Binder.getCallingPid()
                    if (callingPid == Process.myPid()) return@runCatching false
                    val callingUid = Binder.getCallingUid()
                    if (flags == 0L) {
                        !isNotesAppCaller(callingUid)
                    } else {
                        if (rules.debugLogging && !isNotesAppCaller(callingUid)) {
                            debugLog {
                                "[$methodName] Observed notes query with flags=$flags for pid=$callingPid, uid=$callingUid (not spoofed)"
                            }
                        }
                        false
                    }
                }.getOrDefault(false)

                val original = proceed()
                if (!shouldSpoof) return original
                return runCatching {
                    val pkgInfo = original as? PackageInfo ?: return@runCatching original
                    val result = HookPolicy.copyPackageInfo(pkgInfo) ?: return@runCatching pkgInfo
                    debugLog {
                        "[$methodName] Spoofing notes versionCode to 1L for pid=${Binder.getCallingPid()}, uid=${Binder.getCallingUid()}, flags=$flags"
                    }
                    result.longVersionCode = 1L
                    result
                }.getOrDefault(original)
            }

            // 1. Hook standard getPackageInfo(String, long/int, int)
            val getPackageInfoMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                m.name == "getPackageInfo" &&
                    m.parameterTypes.size == 3 &&
                    m.parameterTypes[0] == String::class.java &&
                    (m.parameterTypes[1] == Long::class.javaPrimitiveType || m.parameterTypes[1] == Int::class.javaPrimitiveType) &&
                    m.parameterTypes[2] == Int::class.javaPrimitiveType
            }
            if (getPackageInfoMethod != null) {
                hook(getPackageInfoMethod).intercept { chain ->
                    val pkgName = chain.args[0] as? String
                    val flags = (chain.args[1] as? Number)?.toLong() ?: 0L
                    handlePackageInfo("getPackageInfo", pkgName, flags) { chain.proceed() }
                }
                hookedAny = true
            } else {
                log(Log.WARN, TAG, "getPackageInfo(String, long/int, int) not found in IPackageManagerBase")
            }

            // 2. Hook getPackageInfoVersioned(VersionedPackage, long/int, int) for Android 14/15/16
            // Verified signature in OS 3 services.jar: (Landroid/content/pm/VersionedPackage;JI)Landroid/content/pm/PackageInfo;
            val getPackageInfoVersionedMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                m.name == "getPackageInfoVersioned" &&
                    m.parameterTypes.size == 3 &&
                    (m.parameterTypes[1] == Long::class.javaPrimitiveType || m.parameterTypes[1] == Int::class.javaPrimitiveType) &&
                    m.parameterTypes[2] == Int::class.javaPrimitiveType
            }
            if (getPackageInfoVersionedMethod != null) {
                hook(getPackageInfoVersionedMethod).intercept { chain ->
                    val versionedPkg = chain.args[0]
                    val pkgName = versionedPkg?.let { vp ->
                        runCatching {
                            vp.javaClass.getMethod("getPackageName").invoke(vp) as? String
                        }.getOrNull()
                    }
                    val flags = (chain.args[1] as? Number)?.toLong() ?: 0L
                    handlePackageInfo("getPackageInfoVersioned", pkgName, flags) { chain.proceed() }
                }
                hookedAny = true
            }

            hookedAny
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook getPackageInfo:\n${Log.getStackTraceString(it)}")
        }.getOrDefault(false)
    }

    @Volatile
    private var latestIntentResolverAction: String? = null

    @Volatile
    private var resolverDebugLogging: Boolean = false

    @Volatile
    private var resolverHooksSummary: String? = null

    @Volatile
    private var resolverHooksSummaryLogged: Boolean = false

    // 点「总是」时，intentresolver 会把弹窗的候选存成 PreferredActivity 的 set，之后系统拿【未过滤】
    // 的候选做 sameSet 校验。sortTargetsList 把隐藏的应用从列表里删了，存下去的 set 就缺了它们，
    // 「总是」会被系统丢弃。这里按弹窗目标签名隔离记录 VIEW 弹窗里被删掉的组件，保存「总是」时补回 set。
    private val removedViewTargets = RemovedTargetsBuffer<ComponentName>(REMOVED_TARGETS_TTL_MS)

    // 最近一次在 intentresolver 进程内成功解析的规则，用于跨进程 IPC 偶发失败时保底不退回空规则。
    @Volatile
    private var cachedResolverRules: RuleConfig? = null

    // 每个 MiuiChooserGridAdapter 实例在构造阶段读取并冻结一次是否隐藏小米互传，
    // 保证 <init> / getItemCount / getItemViewType / onBindViewHolder 始终一致且滚动零 IPC。
    private val miShareHiddenByAdapter = java.util.WeakHashMap<Any, Boolean>()
    private val miShareLock = Any()

    // Direct Share 行数在 HyperOS 3 上是静态方法 MiuiChooserGridAdapter.getDirectShareRowCount()，
    // 在每次打开分享面板（createShortcutLoader / ChooserGridAdapterStubImpl.init）时刷新并冻结，
    // 确保 <init> / getItemCount / getItemViewType / onBindViewHolder 始终一致且滚动零 IPC。
    @Volatile
    private var cachedHideDirectShare: Boolean? = null

    private fun hookIntentResolver(classLoader: ClassLoader) {
        var processSortedListHooked = false
        var miuiGridHooked = false
        var chooser2Hooked = false
        var controllerSortHooked = false
        var preferredHookedCount = 0
        var miShareRowHooked = false
        var miShareAvailHooked = false
        var shortcutLoaderCount = 0
        var gridStubInitHooked = false
        var directShareRowHooked = false
        var serviceTargetRowHooked = false

        // 1. Hook ResolverListAdapter.processSortedList
        runCatching {
            val adapterClass = Class.forName("com.android.intentresolver.ResolverListAdapter", false, classLoader)
            // HyperOS 4 上该方法是 processSortedList(List) 单参，AOSP 旧版是 processSortedList(List, boolean)。
            // 两种签名都挂，否则显示层拿不到本次弹窗的 action，排序/收纳规则会被整段跳过。
            val pslMethod = adapterClass.declaredMethods.firstOrNull {
                it.name == "processSortedList" && it.parameterTypes.size in 1..2 &&
                    List::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (pslMethod != null) {
                var mContextField: Field? = null
                var mTargetIntentField: Field? = null
                var curr: Class<*>? = adapterClass
                while (curr != null && curr != Any::class.java) {
                    if (mContextField == null) {
                        runCatching { mContextField = curr.getDeclaredField("mContext").apply { isAccessible = true } }
                    }
                    if (mTargetIntentField == null) {
                        runCatching { mTargetIntentField = curr.getDeclaredField("mTargetIntent").apply { isAccessible = true } }
                    }
                    curr = curr.superclass
                }

                hook(pslMethod).intercept { chain ->
                    runCatching {
                        @Suppress("UNCHECKED_CAST")
                        val list = chain.args[0] as? MutableList<Any> ?: return@runCatching
                        val adapter = chain.thisObject
                        val context = mContextField?.get(adapter) as? Context
                        val targetIntent = mTargetIntentField?.get(adapter) as? Intent
                        val unwrappedIntent = unwrapTargetIntent(targetIntent)
                        val action = unwrappedIntent?.action?.takeIf { it.isNotBlank() }
                        val intentScope = buildTargetIntentSignature(unwrappedIntent)
                        removedViewTargets.syncScope(intentScope)
                        if (!action.isNullOrBlank()) {
                            latestIntentResolverAction = action
                        }
                        sortTargetsList(context, action, latestIntentResolverAction, intentScope, list, "processSortedList")
                    }.onFailure {
                        log(Log.ERROR, TAG, "Failed in processSortedList sort hook: ${it.message}", it)
                    }
                    chain.proceed()
                }
                processSortedListHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook processSortedList:\n${Log.getStackTraceString(it)}")
        }

        // 2. Hook MiuiChooserGridAdapter$UpdateListTask.onPostExecute(Object)
        runCatching {
            val taskClass = Class.forName("com.android.intentresolver.adapter.MiuiChooserGridAdapter\$UpdateListTask", false, classLoader)
            val postMethod = taskClass.declaredMethods.firstOrNull {
                it.name == "onPostExecute" && it.parameterTypes.size == 1
            }
            if (postMethod != null) {
                hook(postMethod).intercept { chain ->
                    runCatching {
                        @Suppress("UNCHECKED_CAST")
                        val list = chain.args[0] as? MutableList<Any> ?: return@runCatching
                        val fallbackAction = latestIntentResolverAction ?: Intent.ACTION_SEND
                        sortTargetsList(null, null, fallbackAction, null, list, "MiuiChooserGrid")
                    }.onFailure {
                        log(Log.ERROR, TAG, "Failed in MiuiChooserGrid onPostExecute hook: ${it.message}", it)
                    }
                    chain.proceed()
                }
                miuiGridHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook MiuiChooserGridAdapter:\n${Log.getStackTraceString(it)}")
        }

        // 3. Hook ChooserListAdapter$2.onPostExecute(Object)
        // HyperOS 4 已把 ChooserListAdapter 的异步更新改成 executor + lambda，不再有匿名内部类 $2，
        // 该钩点只存在于旧版 / AOSP 分支；类缺失属预期，不打警告。
        runCatching {
            val taskClass = Class.forName("com.android.intentresolver.ChooserListAdapter\$2", false, classLoader)
            val postMethod = taskClass.declaredMethods.firstOrNull {
                it.name == "onPostExecute" && it.parameterTypes.size == 1
            }
            if (postMethod != null) {
                hook(postMethod).intercept { chain ->
                    runCatching {
                        @Suppress("UNCHECKED_CAST")
                        val list = chain.args[0] as? MutableList<Any> ?: return@runCatching
                        val fallbackAction = latestIntentResolverAction ?: Intent.ACTION_SEND
                        sortTargetsList(null, null, fallbackAction, null, list, "ChooserListAdapter2")
                    }.onFailure {
                        log(Log.ERROR, TAG, "Failed in ChooserListAdapter\$2 onPostExecute hook: ${it.message}", it)
                    }
                    chain.proceed()
                }
                chooser2Hooked = true
            }
        }.onFailure {
            if (it !is ClassNotFoundException) {
                log(Log.WARN, TAG, "Failed to hook ChooserListAdapter\$2:\n${Log.getStackTraceString(it)}")
            }
        }

        // 4. Hook ResolverListController.sort(List) fallback
        runCatching {
            val controllerClass = Class.forName("com.android.intentresolver.ResolverListController", false, classLoader)
            val sortMethod = controllerClass.declaredMethods.firstOrNull {
                it.name == "sort" && it.parameterTypes.size == 1 && List::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (sortMethod != null) {
                var mContextField: Field? = null
                var mTargetIntentField: Field? = null
                var curr: Class<*>? = controllerClass
                while (curr != null && curr != Any::class.java) {
                    if (mContextField == null) {
                        runCatching { mContextField = curr.getDeclaredField("mContext").apply { isAccessible = true } }
                    }
                    if (mTargetIntentField == null) {
                        runCatching { mTargetIntentField = curr.getDeclaredField("mTargetIntent").apply { isAccessible = true } }
                    }
                    curr = curr.superclass
                }

                hook(sortMethod).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        @Suppress("UNCHECKED_CAST")
                        val targets = chain.args[0] as? MutableList<Any> ?: return@runCatching
                        val controller = chain.thisObject
                        val context = mContextField?.get(controller) as? Context
                        val targetIntent = mTargetIntentField?.get(controller) as? Intent
                        val unwrappedIntent = unwrapTargetIntent(targetIntent)
                        val action = unwrappedIntent?.action?.takeIf { it.isNotBlank() }
                        val intentScope = buildTargetIntentSignature(unwrappedIntent)
                        removedViewTargets.syncScope(intentScope)
                        if (!action.isNullOrBlank()) {
                            latestIntentResolverAction = action
                        }
                        sortTargetsList(context, action, latestIntentResolverAction, intentScope, targets, "ResolverListController.sort")
                    }.onFailure {
                        log(Log.ERROR, TAG, "Failed in ResolverListController.sort hook: ${it.message}", it)
                    }
                    result
                }
                controllerSortHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook ResolverListController:\n${Log.getStackTraceString(it)}")
        }

        // 5. ApplicationPackageManager / PackageManager.addPreferredActivity：保存「总是」时，把被我们隐藏的候选补回 set
        runCatching {
            val apmClass = Class.forName("android.app.ApplicationPackageManager")
            // 查找所有名为 addPreferredActivity 且包含 ComponentName[] 参数的方法
            val addMethods = apmClass.declaredMethods.filter { m ->
                m.name.contains("PreferredActivity") &&
                    m.parameterTypes.any { it.isArray && it.componentType == ComponentName::class.java }
            }

            var hookedCount = 0
            for (addMethod in addMethods) {
                val setParamIndex = addMethod.parameterTypes.indexOfFirst { it.isArray && it.componentType == ComponentName::class.java }
                if (setParamIndex >= 0) {
                    runCatching {
                        hook(addMethod).intercept { chain ->
                            val merged = runCatching {
                                @Suppress("UNCHECKED_CAST")
                                val set = chain.args[setParamIndex] as? Array<ComponentName> ?: return@runCatching null
                                val extra = removedViewTargets.take(SystemClock.uptimeMillis()).filter { it !in set }
                                if (resolverDebugLogging) {
                                    log(Log.INFO, TAG, "${addMethod.name}: set=${set.size}, restoring=${extra.map { it.flattenToShortString() }}")
                                }
                                if (extra.isEmpty()) null else arrayOf(*set, *extra.toTypedArray())
                            }.getOrNull()

                            if (merged != null) {
                                val newArgs = chain.args.toMutableList()
                                newArgs[setParamIndex] = merged
                                chain.proceed(newArgs.toTypedArray())
                            } else {
                                chain.proceed()
                            }
                        }
                        hookedCount++
                    }.onFailure {
                        log(Log.WARN, TAG, "Failed to hook ${addMethod.name}: ${it.message}")
                    }
                }
            }

            preferredHookedCount = hookedCount
            if (hookedCount == 0) {
                log(Log.WARN, TAG, "ApplicationPackageManager preferredActivity methods with ComponentName[] not found")
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook addPreferredActivity:\n${Log.getStackTraceString(it)}")
        }

        // 6. Hook MiuiChooserGridAdapter.getMiShareRowCount() -> HyperOS 2 隐藏分享面板中的小米互传行
        runCatching {
            val adapterClass = Class.forName("com.android.intentresolver.adapter.MiuiChooserGridAdapter", false, classLoader)
            val miShareMethod = adapterClass.declaredMethods.firstOrNull {
                it.name == "getMiShareRowCount" && it.parameterTypes.isEmpty()
            }
            if (miShareMethod != null) {
                val chooserActivityField = runCatching {
                    adapterClass.getDeclaredField("mChooserActivity").apply { isAccessible = true }
                }.getOrNull()

                hook(miShareMethod).intercept { chain ->
                    val hide = runCatching {
                        val adapter = chain.thisObject ?: return@runCatching false
                        shouldHideMiShare(adapter) {
                            runCatching { chooserActivityField?.get(adapter) as? Context }.getOrNull()
                        }
                    }.getOrDefault(false)
                    if (hide) 0 else chain.proceed()
                }
                miShareRowHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook MiuiChooserGridAdapter.getMiShareRowCount:\n${Log.getStackTraceString(it)}")
        }

        // 7. Hook MiShareConnectivity.isAvailable(Context) -> HyperOS 3/4 分享面板小米互传移至 ChooserActivityStubImpl，
        //    isAvailable() 返回 false 时系统原生跳过文件扫描并将 MiShareTransmissionView 设为 View.GONE（零占位、零闪烁）
        runCatching {
            val connectivityClass = Class.forName("com.miui.mishare.app.connect.MiShareConnectivity", false, classLoader)
            val isAvailableMethod = connectivityClass.declaredMethods.firstOrNull {
                it.name == "isAvailable" &&
                    it.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (isAvailableMethod != null) {
                hook(isAvailableMethod).intercept { chain ->
                    val hide = runCatching {
                        val ctx = chain.args.firstOrNull() as? Context
                        val cacheKey = unwrapActivity(ctx)
                        shouldHideMiShare(cacheKey) { ctx }
                    }.getOrDefault(false)
                    if (hide) false else chain.proceed()
                }
                miShareAvailHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook MiShareConnectivity.isAvailable:\n${Log.getStackTraceString(it)}")
        }

        // 8. 隐藏分享面板推荐联系人（Direct Share / Sharing Shortcuts）：
        //    8a. ChooserActivity.createShortcutLoader(...) 返回 null（走系统低内存原生空分支），直接跳过后台快捷分享查询
        runCatching {
            val chooserClass = Class.forName("com.android.intentresolver.ChooserActivity", false, classLoader)
            val createLoaderMethods = chooserClass.declaredMethods.filter { it.name == "createShortcutLoader" }
            for (method in createLoaderMethods) {
                hook(method).intercept { chain ->
                    val hide = runCatching {
                        val ctx = (chain.args.firstOrNull() as? Context) ?: (chain.thisObject as? Context)
                        refreshHideDirectShare(ctx)
                    }.getOrDefault(false)
                    if (hide) null else chain.proceed()
                }
            }
            shortcutLoaderCount = createLoaderMethods.size
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook ChooserActivity.createShortcutLoader:\n${Log.getStackTraceString(it)}")
        }

        //    8b. ChooserGridAdapterStubImpl.init(ChooserGridAdapter) -> 构造 MiuiChooserGridAdapter 前刷新冻结配置
        runCatching {
            val stubClass = Class.forName("com.android.intentresolver.ChooserGridAdapterStubImpl", false, classLoader)
            val initMethod = stubClass.declaredMethods.firstOrNull {
                it.name == "init" && it.parameterTypes.size == 1
            }
            if (initMethod != null) {
                hook(initMethod).intercept { chain ->
                    runCatching {
                        val gridAdapter = chain.args.firstOrNull()
                        val ctx = runCatching {
                            val listAdapter = gridAdapter?.javaClass?.getDeclaredField("mChooserListAdapter")
                                ?.apply { isAccessible = true }?.get(gridAdapter)
                            var curr: Class<*>? = listAdapter?.javaClass
                            var found: Context? = null
                            while (curr != null && curr != Any::class.java && found == null) {
                                runCatching {
                                    found = curr.getDeclaredField("mContext")
                                        .apply { isAccessible = true }.get(listAdapter) as? Context
                                }
                                curr = curr.superclass
                            }
                            found
                        }.getOrNull()
                        refreshHideDirectShare(ctx)
                    }
                    chain.proceed()
                }
                gridStubInitHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook ChooserGridAdapterStubImpl.init:\n${Log.getStackTraceString(it)}")
        }

        //    8c. MiuiChooserGridAdapter.getDirectShareRowCount() -> 返回 0 走国行原生分支，不建 DirectShareRowAdapter，零占位零闪烁
        runCatching {
            val adapterClass = Class.forName("com.android.intentresolver.adapter.MiuiChooserGridAdapter", false, classLoader)
            val directShareMethod = adapterClass.declaredMethods.firstOrNull {
                it.name == "getDirectShareRowCount" && it.parameterTypes.isEmpty()
            }
            if (directShareMethod != null) {
                val chooserActivityField = runCatching {
                    adapterClass.getDeclaredField("mChooserActivity").apply { isAccessible = true }
                }.getOrNull()

                hook(directShareMethod).intercept { chain ->
                    val hide = runCatching {
                        val adapter = chain.thisObject
                        shouldHideDirectShare {
                            if (adapter != null) {
                                runCatching { chooserActivityField?.get(adapter) as? Context }.getOrNull()
                            } else {
                                null
                            }
                        }
                    }.getOrDefault(false)
                    if (hide) 0 else chain.proceed()
                }
                directShareRowHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook MiuiChooserGridAdapter.getDirectShareRowCount:\n${Log.getStackTraceString(it)}")
        }

        //    8d. ChooserGridAdapter.getServiceTargetRowCount() -> 兜底 AOSP 样式分支（useAospVersion() == true）
        runCatching {
            val gridAdapterClass = Class.forName("com.android.intentresolver.grid.ChooserGridAdapter", false, classLoader)
            val serviceRowMethod = gridAdapterClass.declaredMethods.firstOrNull {
                it.name == "getServiceTargetRowCount" && it.parameterTypes.isEmpty()
            }
            if (serviceRowMethod != null) {
                hook(serviceRowMethod).intercept { chain ->
                    val hide = runCatching { shouldHideDirectShare { null } }.getOrDefault(false)
                    if (hide) 0 else chain.proceed()
                }
                serviceTargetRowHooked = true
            }
        }.onFailure {
            log(Log.WARN, TAG, "Failed to hook ChooserGridAdapter.getServiceTargetRowCount:\n${Log.getStackTraceString(it)}")
        }

        resolverHooksSummary = "IntentResolver hooks: [processSortedList=$processSortedListHooked, miuiGrid=$miuiGridHooked, chooser2=$chooser2Hooked, sort=$controllerSortHooked, preferred=$preferredHookedCount, miShareRow=$miShareRowHooked, miShareAvail=$miShareAvailHooked, shortcutLoader=$shortcutLoaderCount, gridStubInit=$gridStubInitHooked, directShareRow=$directShareRowHooked, serviceTargetRow=$serviceTargetRowHooked]"
        resolverHooksSummaryLogged = false
    }

    private fun unwrapActivity(context: Context?): android.app.Activity? {
        var current = context
        var depth = 0
        while (current is android.content.ContextWrapper && depth < 10) {
            if (current is android.app.Activity) return current
            current = current.baseContext
            depth++
        }
        return current as? android.app.Activity
    }

    private fun refreshHideDirectShare(context: Context?): Boolean {
        val config = readResolverRules(context)
        if (config != null) {
            cachedHideDirectShare = config.hideDirectShare
            return config.hideDirectShare
        }
        return cachedHideDirectShare ?: false
    }

    private fun shouldHideDirectShare(contextProvider: () -> Context?): Boolean {
        cachedHideDirectShare?.let { return it }
        return refreshHideDirectShare(contextProvider())
    }

    private fun shouldHideMiShare(cacheKey: Any?, contextProvider: () -> Context?): Boolean {
        if (cacheKey != null) {
            synchronized(miShareLock) {
                miShareHiddenByAdapter[cacheKey]?.let { return it }
            }
        }
        val value = readResolverRules(contextProvider())?.hideMiShare ?: false
        if (cacheKey != null) {
            synchronized(miShareLock) {
                miShareHiddenByAdapter[cacheKey] = value
            }
        }
        return value
    }

    private fun readResolverRules(context: Context?): RuleConfig? {
        val ctx = context ?: runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        }.getOrNull() ?: return cachedResolverRules

        val bundle = runCatching {
            ctx.contentResolver.call(
                Uri.parse("content://io.github.yilink1.hyperselect.provider/rules"),
                ConfigProvider.METHOD_GET_RULES,
                null,
                null
            )
        }.getOrNull()

        val json = bundle?.getString(ConfigProvider.EXTRA_RULES_JSON)
        val parsed = RuleConfig.parseResponse(json) ?: return cachedResolverRules
        cachedResolverRules = parsed
        cachedHideDirectShare = parsed.hideDirectShare
        resolverDebugLogging = parsed.debugLogging
        if (parsed.debugLogging && !resolverHooksSummaryLogged) {
            resolverHooksSummary?.let { summary ->
                resolverHooksSummaryLogged = true
                log(Log.INFO, TAG, summary)
            }
        }
        return parsed
    }

    private fun unwrapTargetIntent(intent: Intent?): Intent? {
        if (intent == null) return null
        if (intent.action == Intent.ACTION_CHOOSER) {
            @Suppress("DEPRECATION")
            return runCatching { intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) }.getOrNull() ?: intent
        }
        return intent
    }

    private fun unwrapIntentAction(intent: Intent?): String? =
        unwrapTargetIntent(intent)?.action?.takeIf { it.isNotBlank() }

    private fun buildTargetIntentSignature(intent: Intent?): String? {
        val target = unwrapTargetIntent(intent) ?: return null
        val uri = runCatching { target.data }.getOrNull()
        return HookPolicy.buildIntentSignature(
            action = target.action,
            mimeType = target.type,
            scheme = uri?.scheme,
            host = uri?.host,
            lastPathSegment = uri?.lastPathSegment
        )
    }

    private fun resolveEffectiveAction(
        authoritativeAction: String?,
        fallbackAction: String?,
        targets: List<Any>
    ): String? {
        if (!authoritativeAction.isNullOrBlank()) return authoritativeAction
        // MIUI 网格的 onPostExecute 钩子拿不到 mTargetIntent，直接统计条目自身 TargetIntent 的主 action，
        // 避免跨弹窗缓存残留（VIEW/SEND 串用）或单个 EXTRA_INITIAL_INTENTS 附加条目覆盖真实 action。
        val counts = LinkedHashMap<String, Int>()
        for (item in targets) {
            val intent = runCatching {
                item.javaClass.getMethod("getTargetIntent").invoke(item) as? Intent
            }.getOrNull() ?: continue
            val act = unwrapIntentAction(intent) ?: continue
            counts[act] = (counts[act] ?: 0) + 1
        }
        if (counts.isEmpty()) return fallbackAction
        val maxCount = counts.values.max()
        val topActions = counts.filterValues { it == maxCount }.keys
        return if (fallbackAction != null && fallbackAction in topActions) fallbackAction else topActions.first()
    }

    private fun sortTargetsList(
        context: Context?,
        authoritativeAction: String?,
        fallbackAction: String?,
        authoritativeScope: String?,
        targets: MutableList<Any>,
        sourceTag: String
    ) {
        if (targets.isEmpty()) return
        val config = readResolverRules(context) ?: return

        val effectiveAction = resolveEffectiveAction(authoritativeAction, fallbackAction, targets)
        if (authoritativeScope == null && effectiveAction != null && effectiveAction != Intent.ACTION_VIEW) {
            removedViewTargets.syncScope(effectiveAction)
        }

        val blacklist = when (effectiveAction) {
            Intent.ACTION_VIEW -> config.openWithBlacklist
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> config.shareBlacklist
            else -> emptySet()
        }

        val removedComponents = ArrayList<ComponentName>()
        if (blacklist.isNotEmpty()) {
            val beforeCount = targets.size
            targets.removeAll { item ->
                val pair = extractTargetInfo(item)
                val comp = pair?.first ?: ""
                val pkg = pair?.second ?: ""
                val hit = blacklist.contains(comp) || blacklist.contains(pkg)
                if (hit) {
                    val cn = ComponentName.unflattenFromString(comp)
                    if (cn != null) removedComponents.add(cn)
                }
                hit
            }
            if (targets.size != beforeCount && config.debugLogging) {
                log(Log.INFO, TAG, "IntentResolver blacklist filtered [$sourceTag]: before=$beforeCount, after=${targets.size}")
            }
        }
        // 记录打开方式（VIEW）弹窗中被隐藏的组件，用于在点「总是」时补回 set（按弹窗签名隔离，用后即清）
        if (effectiveAction == Intent.ACTION_VIEW) {
            removedViewTargets.record(removedComponents, SystemClock.uptimeMillis(), authoritativeScope)
        }

        val customOrder = when (effectiveAction) {
            Intent.ACTION_VIEW -> config.openWithCustomOrder
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> config.shareCustomOrder
            else -> emptyList()
        }

        if (customOrder.isNotEmpty()) {
            val orderMap = HashMap<String, Int>(customOrder.size)
            for (i in customOrder.indices) {
                orderMap[customOrder[i]] = i
            }

            val rankMap = java.util.IdentityHashMap<Any, Int>(targets.size)
            for (item in targets) {
                val pair = extractTargetInfo(item)
                val comp = pair?.first ?: ""
                val pkg = pair?.second ?: ""
                val rank = orderMap[comp] ?: orderMap[pkg] ?: Int.MAX_VALUE
                rankMap[item] = rank
            }

            targets.sortWith(compareBy { rankMap[it] ?: Int.MAX_VALUE })
            if (config.debugLogging) {
                val top3 = targets.take(3).mapNotNull { extractTargetInfo(it)?.first }
                log(Log.INFO, TAG, "IntentResolver sort applied [$sourceTag]: action=$effectiveAction, customOrderSize=${customOrder.size}, targetsCount=${targets.size}, top3=$top3")
            }
        }
    }

    @Volatile
    private var cachedComponentNameField: Field? = null

    private fun extractTargetInfo(item: Any): Pair<String, String>? {
        if (item is ResolveInfo) {
            val ai = item.activityInfo ?: return null
            return Pair(ComponentName(ai.packageName, ai.name).flattenToShortString(), ai.packageName)
        }
        runCatching {
            val comp = item.javaClass.getMethod("getResolvedComponentName").invoke(item) as? ComponentName
            if (comp != null) return Pair(comp.flattenToShortString(), comp.packageName)
        }
        cachedComponentNameField?.let { field ->
            runCatching {
                val comp = field.get(item) as? ComponentName
                if (comp != null) return Pair(comp.flattenToShortString(), comp.packageName)
            }
        }
        runCatching {
            val comp = item.javaClass.getMethod("getComponentName").invoke(item) as? ComponentName
            if (comp != null) return Pair(comp.flattenToShortString(), comp.packageName)
        }
        runCatching {
            val ri = item.javaClass.getMethod("getResolveInfo").invoke(item) as? ResolveInfo
            val ai = ri?.activityInfo
            if (ai != null) return Pair(ComponentName(ai.packageName, ai.name).flattenToShortString(), ai.packageName)
        }
        runCatching {
            var clazz: Class<*>? = item.javaClass
            while (clazz != null && clazz != Any::class.java) {
                for (f in clazz.declaredFields) {
                    if (f.name == "name" && ComponentName::class.java.isAssignableFrom(f.type)) {
                        f.isAccessible = true
                        cachedComponentNameField = f
                        val comp = f.get(item) as? ComponentName
                        if (comp != null) return Pair(comp.flattenToShortString(), comp.packageName)
                    }
                }
                clazz = clazz.superclass
            }
        }
        return null
    }

}
