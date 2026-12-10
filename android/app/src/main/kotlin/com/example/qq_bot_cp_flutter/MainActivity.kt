package com.shinycolors.officialbot

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import android.provider.Settings
import android.net.Uri
import androidx.core.content.FileProvider

class MainActivity : FlutterActivity() {
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val methodChannel = "qq_bot_cp/runtime"
    private val eventChannel = "qq_bot_cp/runtime_events"
    private val apkPickerRequest = 1901
    private val backupExportRequest = 2001
    private val backupImportRequest = 2002
    private val roleExportRequest = 2101
    private val roleImportRequest = 2102
    private var pendingStartResult: MethodChannel.Result? = null

    private val notificationPermission by lazy { NotificationPermissionBinding(this) }


    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, methodChannel).setMethodCallHandler { call, result ->
            when (call.method) {
                "startRuntime" -> { startRuntimeService(); result.success(null) }
                "requestNotificationPermission" -> requestNotificationPermission(result)
                "stopRuntime" -> { markRuntimeStopping("用户请求停止 Runtime"); getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE).edit().putBoolean("userStopped", true).apply(); stopService(Intent(this, RuntimeService::class.java)); result.success(null) }
                "restartRuntime" -> {
                    ensureRuntimePresets()
                    val prefs = getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE)
                    prefs.edit().putBoolean("userStopped", false).apply()
                    // A slow first extraction is still running: restarting now would throw
                    // away every unpacked file, so report it instead of silently doing nothing.
                    val preparing = RuntimeService.serviceAlive &&
                        prefs.getString("status", "stopped") == "starting" &&
                        System.currentTimeMillis() - prefs.getLong("stageAt", 0L) < 120_000
                    if (preparing) {
                        result.success(mapOf("started" to false, "alreadyRunning" to true, "reason" to "preparing"))
                    } else if (RuntimeService.serviceAlive) {
                        // Restart inside the live service: stop/start would hit the same
                        // instance and be dropped as a duplicate start.
                        val error = RuntimeLauncher.restart(this, "user")
                        result.success(mapOf("started" to (error == null), "alreadyRunning" to false, "reason" to error))
                    } else {
                        markRuntimeStopping("准备重启 Runtime")
                        stopService(Intent(this, RuntimeService::class.java))
                        launchRuntime("user")
                        result.success(mapOf("started" to true, "alreadyRunning" to false))
                    }
                }
                "getRuntimeState" -> result.success(runtimeState())
                "getGatewayStatus" -> result.success(readGatewayStatus())
                "getGatewayEvents" -> result.success(readGatewayEvents(((call.arguments as? Map<*, *>)?.get("limit") as? Number)?.toInt() ?: DEFAULT_GATEWAY_EVENT_LIMIT))
                "getSessionRoleStatus" -> result.success(sessionRoleStatus())
                "getRecentLogs" -> result.success(RuntimeEventBus.recentLogs())
                "clearRuntimeLogs" -> result.success(clearRuntimeLogs())
                "getPublicConfig" -> result.success(publicConfig())
                 "getProactiveReplyConfig" -> result.success(readProactiveReplyConfig())
                 "getProactiveReplyStatus" -> result.success(readProactiveReplyStatus())
                 "testProactiveReply" -> try { result.success(requestProactiveReplyTest("${(call.arguments as? Map<*, *>)?.get("group") ?: ""}".trim())) } catch (error: Exception) { result.error("PROACTIVE_TEST", error.message, null) }
                 "getSessionPresetOverrides" -> result.success(sessionPresetOverrides())
                 "clearSessionPresetOverrides" -> try { val error = clearSessionPresetOverrides(); if (error == null) result.success(null) else result.error("RESTART", error, null) } catch (error: Exception) { result.error("PRESET_CLEAR", error.message, null) }
                 "saveProactiveReplyConfig" -> try { saveProactiveReplyConfig(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) } catch (error: Exception) { result.error("PROACTIVE_CONFIG", error.message, null) }
                 "getQuietHoursConfig" -> result.success(readQuietHoursConfig())
                 "getQuietHoursStatus" -> result.success(readQuietHoursStatus())
                 "saveQuietHoursConfig" -> try { saveQuietHoursConfig(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) } catch (error: Exception) { result.error("QUIET_CONFIG", error.message, null) }
                 "setQuietHoursOverride" -> try { setQuietHoursOverride("${(call.arguments as? Map<*, *>)?.get("kind") ?: ""}".trim()); result.success(null) } catch (error: Exception) { result.error("QUIET_OVERRIDE", error.message, null) }
                 "clearQuietHoursOverride" -> { clearQuietHoursOverride(); result.success(null) }
                "saveConfig" -> { saveConfig(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) }
                "fetchModels" -> fetchModels(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                "testLlmConnection" -> testLlmConnection(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                "testLlmRequest" -> testLlmRequest(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                "getConfigHistory" -> result.success(configHistory())
                "deleteConfigHistory" -> { getSharedPreferences("public-config-history", MODE_PRIVATE).edit().remove("items").apply(); result.success(null) }
                "testQqConnection" -> testQqConnection(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                "getAppInfo" -> result.success(appInfo())
                "pickAndInstallApk" -> pickAndInstallApk(result)
                "getUpdateCachePath" -> result.success(File(cacheDir, "online-update.apk").absolutePath)
                "getUpdateEndpoint" -> result.success(getSharedPreferences("public-config", MODE_PRIVATE).getString("updateUrl", "").orEmpty())
                "saveUpdateEndpoint" -> { getSharedPreferences("public-config", MODE_PRIVATE).edit().putString("updateUrl", (call.arguments as? String ?: "").trim()).apply(); result.success(null) }
                "verifyAndInstallUpdate" -> verifyAndInstallUpdate(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                "getThemeSettings" -> result.success(themeSettings())
                "saveThemeSettings" -> { saveThemeSettings(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) }
                "exportBackup" -> exportBackup(result)
                "importBackup" -> importBackup(result)
                "getBackups" -> result.success(listBackups())
                "restoreBackupFile" -> restoreBackupFile(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                "getDefaultRole" -> result.success(defaultRole())
                "saveDefaultRole" -> { saveDefaultRole(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) }
                "getRoles" -> result.success(roleCards())
                "saveRoleCard" -> { saveRoleCard(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) }
                "deleteRoleCard" -> { deleteRoleCard(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) }
                "exportRoleCard" -> exportRoleCard(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>(), result)
                "importRoleCard" -> importRoleCard(result)
                "clearData" -> { clearData(call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()); result.success(null) }
                "openBatteryOptimizationSettings" -> { openBatteryOptimizationSettings(); result.success(null) }
                "openNotificationSettings" -> { openNotificationSettings(); result.success(null) }
                else -> result.notImplemented()
            }
        }
        EventChannel(flutterEngine.dartExecutor.binaryMessenger, eventChannel).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) { RuntimeEventBus.attach(this@MainActivity, events) }
            override fun onCancel(arguments: Any?) { RuntimeEventBus.attach(null) }
        })
    }

    private fun runtimeState(): Map<String, Any?> {
        val prefs = getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE)
        val processAlive = prefs.getBoolean("runtimeProcessAlive", false) && RuntimeService.serviceAlive
        val persistedStatus = prefs.getString("status", "stopped") ?: "stopped"
        val status = if (!processAlive && persistedStatus == "online") "stopped" else persistedStatus
        return mapOf(
            "status" to status,
            "phase" to prefs.getString("phase", "未启动"),
            "message" to if (!processAlive && persistedStatus == "online") "Runtime 进程未运行" else prefs.getString("message", ""),
            "elapsedMs" to prefs.getLong("elapsedMs", 0L),
            "exitCode" to null,
            "errorCode" to prefs.getString("errorCode", "").orEmpty().ifBlank { null },
            "qqStatus" to prefs.getString("qqStatus", "未知"),
            "aiStatus" to prefs.getString("aiStatus", "未知"),
            "networkStatus" to prefs.getString("networkStatus", "未知"),
            "reconnectAttempts" to prefs.getInt("reconnectAttempts", 0),
            "nextRetryMs" to prefs.getLong("nextRetryMs", 0L),
            "qqFailureCount" to prefs.getInt("qqFailureCount", 0),
            "aiFailureCount" to prefs.getInt("aiFailureCount", 0),
            "processAlive" to processAlive,
            "userStopped" to prefs.getBoolean("userStopped", false),
            "stageAt" to prefs.getLong("stageAt", 0L),
        )
    }

    /**
     * Forgets every stored log line. Crashing and restarting used to leave rows from the
     * previous run on the page, so clearing has to touch the persisted history rather than
     * only the list held by the Flutter side.
     */
    private fun clearRuntimeLogs(): Any? {
        getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE).edit().remove("logHistory").apply()
        return null
    }

    private fun startRuntimeService() {
        ensureRuntimePresets()
        getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE).edit().putBoolean("userStopped", false).apply()
        val restricted = RuntimeLauncher.backgroundRestricted(this)
        getSharedPreferences("runtime", MODE_PRIVATE).edit()
            .putBoolean("notificationPermissionGranted", hasNotificationPermission())
            .putBoolean("batteryOptimizationIgnored", batteryOptimizationIgnored())
            .putBoolean("backgroundRestricted", restricted)
            .apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && batteryOptimizationIgnored().not()) {
            RuntimeEventBus.emit("warn", "后台", "尚未关闭电池优化，HyperOS 可能在锁屏后结束 Runtime", errorCode = "battery_optimization_enabled")
        }
        launchRuntime("foreground")
    }

    /** Starting from the background is refused by Android 12+, so only the foreground path exists. */
    private fun runtimeForeground(): Boolean = true

    /**
     * Starts the runtime, asking for notification permission first so the ongoing
     * notification is visible from the first second.
     */
    private fun requestNotificationPermission(result: MethodChannel.Result) {
        pendingStartResult?.let { previous -> previous.success("superseded") }
        pendingStartResult = null
        result.success(notificationPermission.request())
    }

    private fun hasNotificationPermission(): Boolean = !NotificationPermission.needed(this)

    private fun batteryOptimizationIgnored(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val manager = getSystemService(PowerManager::class.java) ?: return false
        return manager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun launchRuntime(source: String) {
        val error = RuntimeLauncher.request(this, source) ?: return
        val message = when (error) {
            RuntimeLauncher.CODE_RESTRICTED -> "系统禁止后台启动前台服务，请在设置中允许本应用后台运行，再从应用内启动"
            else -> "无法启动 Runtime：$error"
        }
        RuntimeLogRecorder(this).record(RuntimeLogRecorder.Status.FAILED, "runtime.launch", message, 0, error)
    }

    private fun markRuntimeStopping(message: String) {
        RuntimeLogRecorder(this).record(RuntimeLogRecorder.Status.STOPPED, "process.stop", message, 0)
    }

    private fun openBatteryOptimizationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_SETTINGS)
        }
        startActivity(intent)
    }

    private fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        startActivity(intent)
    }

    private fun proactiveReplyFile(): File = File(filesDir, ".dsh-qqbot/proactive-reply.json")

    private fun defaultProactiveReply(): JSONObject = JSONObject().put("schemaVersion", 1).put("global", JSONObject().put("enabled", false).put("probability", 5).put("minMessages", 3).put("cooldownSeconds", 300).put("dailyLimitPerGroup", 20).put("historyMessages", 12).put("minTextLength", 2).put("maxTextLength", 500).put("requireRecentActivitySeconds", 900).put("quietHoursEnabled", true).put("quietStart", "23:00").put("quietEnd", "08:00")).put("groups", JSONObject())

    private fun proactiveReplyStatusFile(): File = File(filesDir, ".dsh-qqbot/proactive-reply-state.json")

    private fun readProactiveReplyStatus(): Map<String, Any?> {
        val file = proactiveReplyStatusFile()
        val json = try { if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else null } catch (_: Exception) { null }
        return if (json?.optJSONObject("groups") != null) jsonToMap(json) else mapOf("schemaVersion" to 1, "groups" to emptyMap<String, Any?>())
    }

    private fun gatewayStatusFile(): File = File(filesDir, ".dsh-qqbot/gateway-status.json")

    /**
     * 网关真实连接状态。由 Node 侧 SDK 事件（ready / disconnected / start 失败）写入，
     * 每 20 秒心跳一次；文件不存在说明 Runtime 还没跑到网关阶段，不能当成"在线"。
     */
    private fun readGatewayStatus(): Map<String, Any?> {
        val file = gatewayStatusFile()
        val json = try { if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else null } catch (_: Exception) { null }
        return if (json != null) jsonToMap(json) else mapOf("schemaVersion" to 1, "state" to "unknown", "updatedAt" to 0L)
    }

    /**
     * 网关事件流水的候选路径。
     *
     * 优先读 App 私有状态目录：runtime 目录在 assetVersion 变化时会被整个删掉重建，
     * 事件流水不能跟着一起丢。第二个位置是旧版本（0.2.7）写过的路径，保留兼容。
     */
    private fun gatewayEventFiles(): List<File> = listOf(
        File(filesDir, ".dsh-qqbot/gateway-events.jsonl"),
        File(filesDir, "runtime/logs/gateway-events.jsonl"),
    )

    /**
     * 读取网关事件流水（只追加，永不覆盖）。
     *
     * 返回 `{path, lines, events}`：`lines` 是文件总行数，便于判断是否发生过轮转；
     * `events` 只带最后 [limit] 条。解析失败的行用 `raw` 原样带出——排查时宁可看到
     * 半截文本，也不要因为一行坏掉就整页空白。
     */
    private fun readGatewayEvents(limit: Int): Map<String, Any?> {
        val file = gatewayEventFiles().firstOrNull { it.isFile }
            ?: return mapOf("path" to "", "lines" to 0, "events" to emptyList<Map<String, Any?>>())
        val lines = try {
            file.useLines { it.toList() }
        } catch (_: Exception) {
            emptyList()
        }
        val tail = lines.filter { it.isNotBlank() }.takeLast(limit.coerceIn(1, MAX_GATEWAY_EVENTS))
        val events = tail.mapNotNull { line ->
            try {
                jsonToMap(JSONObject(line))
            } catch (_: Exception) {
                mapOf("event" to "unparsed", "raw" to line)
            }
        }
        return mapOf("path" to file.absolutePath, "lines" to lines.size, "events" to events)
    }

    private fun readProactiveReplyConfig(): Map<String, Any?> {
        val file = proactiveReplyFile()
        val json = try { if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else defaultProactiveReply() } catch (_: Exception) { defaultProactiveReply() }
        if (json.optInt("schemaVersion", 1) != 1 || !json.has("global") || !json.has("groups")) return jsonToMap(defaultProactiveReply())
        return jsonToMap(json)
    }

    private fun saveProactiveReplyConfig(values: Map<*, *>) {
        val json = JSONObject(values)
        require(json.optInt("schemaVersion", 1) == 1) { "不支持的主动回复配置版本" }
        require(json.optJSONObject("global") != null && json.optJSONObject("groups") != null) { "主动回复配置结构无效" }
        val target = proactiveReplyFile(); target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(temp).use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
        if (!temp.renameTo(target)) { temp.delete(); throw IllegalStateException("无法写入主动回复配置") }
    }

    // ── 静默时间（免打扰）──────────────────────────────────────────────────────
    // 判定逻辑全在 Node 侧（runtime/.../middleware/quiet-hours.js），这里只负责
    // 配置文件读写与「临时覆盖」的落地。覆盖状态写独立文件，Node 每次判定时读它，
    // 因此界面上点完立刻生效，不需要重启 Runtime。
    private fun quietHoursFile(): File = File(filesDir, ".dsh-qqbot/quiet-hours.json")

    private fun quietHoursOverrideFile(): File = File(filesDir, ".dsh-qqbot/quiet-hours-override.json")

    private fun quietHoursStatusFile(): File = File(filesDir, ".dsh-qqbot/quiet-hours-state.json")

    private fun defaultQuietHours(): JSONObject = JSONObject()
        .put("schemaVersion", 1)
        .put("enabled", true)
        .put("holidays", "cn")
        .put("workday", JSONObject()
            .put("weekdays", JSONArray(listOf(1, 2, 3, 4, 5)))
            .put("windows", JSONArray().put(JSONArray().put("23:00").put("08:00"))))
        .put("offday", JSONObject()
            .put("windows", JSONArray().put(JSONArray().put("23:00").put("09:00"))))

    private fun readQuietHoursConfig(): Map<String, Any?> {
        val file = quietHoursFile()
        val json = try { if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else defaultQuietHours() } catch (_: Exception) { defaultQuietHours() }
        if (json.optInt("schemaVersion", 1) != 1) return jsonToMap(defaultQuietHours())
        return jsonToMap(json)
    }

    private fun saveQuietHoursConfig(values: Map<*, *>) {
        val json = JSONObject(values)
        require(json.optInt("schemaVersion", 1) == 1) { "不支持的静默时间配置版本" }
        val workday = json.optJSONObject("workday")
        val offday = json.optJSONObject("offday")
        require(workday != null && offday != null) { "静默时间配置结构无效" }
        require(workday.optJSONArray("windows") != null && offday.optJSONArray("windows") != null) { "静默时间配置缺少 windows" }
        val target = quietHoursFile(); target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(temp).use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
        if (!temp.renameTo(target)) { temp.delete(); throw IllegalStateException("无法写入静默时间配置") }
    }

    private fun readQuietHoursStatus(): Map<String, Any?> {
        val file = quietHoursStatusFile()
        return try { if (file.isFile) jsonToMap(JSONObject(file.readText(Charsets.UTF_8))) else emptyMap() } catch (_: Exception) { emptyMap() }
    }

    private fun setQuietHoursOverride(kind: String) {
        val now = System.currentTimeMillis()
        val until = when (kind) {
            // 15 分钟后恢复。
            "minutes" -> now + 15 * 60 * 1000L
            // 跳过当前窗口：状态文件里的 until 就是当前窗口结束时刻；拿不到就退化成 1 小时。
            "window" -> {
                val candidate = (readQuietHoursStatus()["until"] as? Number)?.toLong() ?: 0L
                if (candidate > now) candidate else now + 60 * 60 * 1000L
            }
            // 今天剩余时间都不静默。
            "day" -> {
                val calendar = java.util.Calendar.getInstance()
                calendar.set(java.util.Calendar.HOUR_OF_DAY, 23)
                calendar.set(java.util.Calendar.MINUTE, 59)
                calendar.set(java.util.Calendar.SECOND, 59)
                calendar.set(java.util.Calendar.MILLISECOND, 999)
                calendar.timeInMillis
            }
            else -> throw IllegalArgumentException("未知的覆盖类型：$kind")
        }
        val payload = JSONObject().put("kind", kind).put("until", until)
        val target = quietHoursOverrideFile(); target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(temp).use { it.write(payload.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
        if (!temp.renameTo(target)) { temp.delete(); throw IllegalStateException("无法写入静默覆盖状态") }
    }

    private fun clearQuietHoursOverride() {
        quietHoursOverrideFile().delete()
    }

    private fun jsonToMap(json: JSONObject): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>()
        val keys = json.keys()
        while (keys.hasNext()) { val key = keys.next(); map[key] = jsonValue(json.get(key)) }
        return map
    }

    /**
     * MethodChannel 只认 Kotlin/Java 基础类型与 List/Map。
     * 直接把 org.json.JSONArray 塞进去会抛 `Unsupported value ... of type 'class org.json.JSONArray'`,
     * 所以 JSONObject/JSONArray 都要递归转成 Map/List。
     */
    private fun jsonValue(value: Any?): Any? = when (value) {
        null, org.json.JSONObject.NULL -> null
        is JSONObject -> jsonToMap(value)
        is JSONArray -> (0 until value.length()).map { jsonValue(value.opt(it)) }
        else -> value
    }

    private fun publicConfig(): Map<String, Any?> {
        val config = getSharedPreferences("public-config", MODE_PRIVATE)
        val credentials = CredentialStore(this)
        return mapOf(
            "protocol" to config.getString("protocol", ""),
            "model" to config.getString("model", ""),
            "baseUrl" to config.getString("baseUrl", ""),
            "thinkingLevel" to config.getString("thinkingLevel", "medium"),
            "groupPrompt" to if (config.contains("groupPrompt")) config.getString("groupPrompt", "") else RuntimeService.DEFAULT_GROUP_PROMPT,
            "appId" to if (credentials.has("qqbotAppId")) credentials.read("qqbotAppId") else "",
            "qqConfigured" to (credentials.has("qqbotAppId") && credentials.has("qqbotSecret")),
            "llmConfigured" to credentials.has("llmApiKey"),
        )
    }

    private fun saveConfig(values: Map<*, *>) {
        val credentials = CredentialStore(this)
        val appId = values["appId"] as? String ?: ""
        val secret = values["secret"] as? String ?: ""
        val apiKey = values["apiKey"] as? String ?: ""
        if (appId.isNotBlank()) credentials.save("qqbotAppId", appId.trim())
        if (secret.isNotBlank()) credentials.save("qqbotSecret", secret)
        if (apiKey.isNotBlank()) credentials.save("llmApiKey", apiKey)
        val editor = getSharedPreferences("public-config", MODE_PRIVATE).edit()
            .putString("protocol", values["protocol"] as? String ?: "")
            .putString("model", values["model"] as? String ?: "")
            .putString("baseUrl", values["baseUrl"] as? String ?: "")
            .putString("thinkingLevel", values["thinkingLevel"] as? String ?: "medium")
        if (values.containsKey("groupPrompt")) {
            editor.putString("groupPrompt", values["groupPrompt"] as? String ?: "")
        }
        editor.apply()
        val configured = credentials.has("qqbotAppId") && credentials.has("qqbotSecret") && credentials.has("llmApiKey")
        getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE).edit().putBoolean("credentialsConfigured", configured).apply()
        saveConfigHistory(
            values["protocol"] as? String ?: "",
            values["model"] as? String ?: "",
            values["baseUrl"] as? String ?: "",
        )
    }

    private fun fetchModels(values: Map<*, *>, result: MethodChannel.Result) {
        val baseUrl = (values["baseUrl"] as? String ?: "").trim().trimEnd('/')
        if (baseUrl.isBlank()) { result.error("MODEL_LIST_CONFIG", "请先填写 Base URL", null); return }
        Thread {
            try {
                val endpoint = if (baseUrl.endsWith("/models")) baseUrl else "$baseUrl/models"
                val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 12000
                    setRequestProperty("Accept", "application/json")
                    val suppliedKey = (values["apiKey"] as? String ?: "").trim()
                    val key = suppliedKey.ifBlank { CredentialStore(this@MainActivity).read("llmApiKey") }
                    if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
                }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                connection.disconnect()
                if (status !in 200..299) throw IllegalStateException("模型接口返回 HTTP $status${modelErrorDetail(body)}")
                val models = parseModelIds(body)
                runOnUiThread { result.success(models) }
            } catch (error: Exception) {
                runOnUiThread { result.error("MODEL_LIST_ERROR", error.message ?: "无法获取模型列表", null) }
            }
        }.start()
    }

    /** Node 的 prefs-store 写在 HOME(=filesDir)/.dsh-qqbot/model-prefs.json，/preset 覆盖在 presets 字段，键为 qqbot:<appId>:<group|c2c>:<peer>。 */
    private fun modelPrefsFile(): File = File(filesDir, ".dsh-qqbot/model-prefs.json")

    private fun sessionPresetOverrides(): Map<String, String> {
        val presets = try { JSONObject(modelPrefsFile().readText(Charsets.UTF_8)).optJSONObject("presets") } catch (_: Exception) { null } ?: return emptyMap()
        return buildMap {
            for (key in presets.keys()) {
                val id = presets.optString(key).takeIf { it.isNotBlank() } ?: continue
                val parts = key.split(":")
                val kind = when (parts.getOrNull(2)) { "group" -> "群"; "c2c" -> "私聊"; else -> parts.getOrNull(2) ?: "会话" }
                val peer = parts.drop(3).joinToString(":").ifBlank { key }
                put("$kind $peer", id)
            }
        }
    }

    /** 清空所有 /preset 覆盖后重启 Runtime；Node 内存里缓存了 prefs，不重启不会生效。 */
    private fun clearSessionPresetOverrides(): String? {
        val file = modelPrefsFile()
        if (file.isFile) {
            val json = try { JSONObject(file.readText(Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
            json.put("presets", JSONObject())
            val temp = File(file.parentFile, ".${file.name}.tmp")
            FileOutputStream(temp).use { it.write(json.toString(2).toByteArray(Charsets.UTF_8)); it.fd.sync() }
            if (!temp.renameTo(file)) { temp.delete(); throw IllegalStateException("无法写入会话角色设置") }
        }
        File(filesDir, ".dsh-qqbot/session-role-status.json").delete()
        return if (RuntimeService.serviceAlive) RuntimeLauncher.restart(this, "user") else null
    }

    /** 写测试请求文件，Node 每 2 秒轮询一次；结果写回状态文件的 lastTestId/lastTestResult。 */
    private fun requestProactiveReplyTest(group: String): String {
        require(group.isNotBlank()) { "请先选择群" }
        val id = System.currentTimeMillis().toString()
        val target = File(filesDir, ".dsh-qqbot/proactive-reply-test.json"); target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(temp).use { it.write(JSONObject().put("id", id).put("group", group).toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
        if (!temp.renameTo(target)) { temp.delete(); throw IllegalStateException("无法写入测试请求") }
        return id
    }

    private fun sessionRoleStatus(): Map<String, String> {
        // prefs-store 把摘要写在 model-prefs.json 同目录（filesDir/.dsh-qqbot），不是 runtime 目录。
        val file = File(filesDir, ".dsh-qqbot/session-role-status.json")
        if (!file.isFile) return emptyMap()
        return try {
            val json = JSONObject(file.readText())
            buildMap {
                json.optString("private").takeIf { it.isNotBlank() }?.let { put("private", it) }
                json.optString("group").takeIf { it.isNotBlank() }?.let { put("group", it) }
            }
        } catch (_: Exception) { emptyMap() }
    }

    private fun parseModelIds(body: String): List<String> = ModelIdParser.parse(body)

    private fun modelErrorDetail(body: String): String {
        return try {
            val json = org.json.JSONObject(body)
            val error = json.optJSONObject("error")
            val message = error?.optString("message")?.takeIf { it.isNotBlank() }
                ?: json.optString("message").takeIf { it.isNotBlank() }
            if (message == null) "" else "：$message"
        } catch (_: Exception) {
            ""
        }
    }

    private fun testLlmConnection(values: Map<*, *>, result: MethodChannel.Result) {
        val baseUrl = (values["baseUrl"] as? String ?: "").trim().trimEnd('/')
        if (baseUrl.isBlank()) { result.error("LLM_TEST_CONFIG", "请先填写 Base URL", null); return }
        Thread {
            val started = System.currentTimeMillis()
            try {
                val endpoint = if (baseUrl.endsWith("/models")) baseUrl else "$baseUrl/models"
                val suppliedKey = (values["apiKey"] as? String ?: "").trim()
                val key = suppliedKey.ifBlank { CredentialStore(this@MainActivity).read("llmApiKey") }
                val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 12000
                    setRequestProperty("Accept", "application/json")
                    if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
                }
                val status = connection.responseCode
                connection.disconnect()
                val message = when {
                    status in 200..299 -> "模型接口可用，认证通过"
                    status == 401 -> "模型接口拒绝认证：API Key 无效、未保存或不适用于此接口"
                    status == 404 -> "接口不提供 /models，请检查 Base URL"
                    else -> "模型接口返回 HTTP $status"
                }
                runOnUiThread { result.success(mapOf("ok" to (status in 200..299), "stage" to "模型接口", "message" to message, "statusCode" to status, "elapsedMs" to (System.currentTimeMillis() - started))) }
            } catch (error: Exception) {
                runOnUiThread { result.success(mapOf("ok" to false, "stage" to "DNS/TLS/网络", "message" to (error.message ?: "无法连接模型接口"), "elapsedMs" to (System.currentTimeMillis() - started))) }
            }
        }.start()
    }

    private fun testLlmRequest(values: Map<*, *>, result: MethodChannel.Result) {
        val baseUrl = (values["baseUrl"] as? String ?: "").trim().trimEnd('/')
        val protocol = (values["protocol"] as? String ?: "").trim()
        val model = (values["model"] as? String ?: "").trim()
        if (baseUrl.isBlank() || model.isBlank()) { result.error("LLM_REQUEST_CONFIG", "请先填写 Base URL 和模型名称", null); return }
        Thread {
            val started = System.currentTimeMillis()
            try {
                val suffix = when (protocol) {
                    "anthropic-messages" -> "/messages"
                    "openai-responses" -> "/responses"
                    else -> "/chat/completions"
                }
                val endpoint = if (baseUrl.endsWith(suffix)) baseUrl else "$baseUrl$suffix"
                val suppliedKey = (values["apiKey"] as? String ?: "").trim()
                val key = suppliedKey.ifBlank { CredentialStore(this@MainActivity).read("llmApiKey") }
                val body = when (protocol) {
                    "anthropic-messages" -> org.json.JSONObject()
                        .put("model", model).put("max_tokens", 1)
                        .put("messages", org.json.JSONArray().put(org.json.JSONObject().put("role", "user").put("content", "ping")))
                    "openai-responses" -> org.json.JSONObject().put("model", model).put("input", "ping").put("max_output_tokens", 1)
                    else -> org.json.JSONObject().put("model", model).put("messages", org.json.JSONArray().put(org.json.JSONObject().put("role", "user").put("content", "ping"))).put("max_tokens", 1).put("stream", false)
                }
                val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 20000
                    doOutput = true
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Content-Type", "application/json")
                    if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
                }
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                connection.disconnect()
                val message = when {
                    status in 200..299 -> "测试请求成功，模型已返回响应"
                    status == 401 -> "测试请求拒绝认证：请检查 API Key"
                    status == 404 -> "测试请求地址不存在：请检查 Base URL 与接口类型"
                    status == 400 -> "测试请求参数被拒绝：请检查模型名称或接口协议"
                    else -> "测试请求返回 HTTP $status"
                }
                runOnUiThread { result.success(mapOf("ok" to (status in 200..299), "stage" to "模型请求", "message" to message, "statusCode" to status, "elapsedMs" to (System.currentTimeMillis() - started))) }
            } catch (error: Exception) {
                runOnUiThread { result.success(mapOf("ok" to false, "stage" to "DNS/TLS/网络", "message" to (error.message ?: "无法连接模型请求接口"), "elapsedMs" to (System.currentTimeMillis() - started))) }
            }
        }.start()
    }

    private fun saveConfigHistory(protocol: String, model: String, baseUrl: String) {
        if (protocol.isBlank() && model.isBlank() && baseUrl.isBlank()) return
        val prefs = getSharedPreferences("public-config-history", MODE_PRIVATE)
        val items = try { org.json.JSONArray(prefs.getString("items", "[]")) } catch (_: Exception) { org.json.JSONArray() }
        val next = org.json.JSONArray()
        next.put(org.json.JSONObject().put("protocol", protocol.trim()).put("model", model.trim()).put("baseUrl", baseUrl.trim()))
        for (index in 0 until minOf(items.length(), 9)) {
            val item = items.optJSONObject(index) ?: continue
            if (item.optString("protocol") == protocol.trim() && item.optString("model") == model.trim() && item.optString("baseUrl") == baseUrl.trim()) continue
            next.put(item)
        }
        prefs.edit().putString("items", next.toString()).apply()
    }

    private fun configHistory(): List<Map<String, String>> {
        val prefs = getSharedPreferences("public-config-history", MODE_PRIVATE)
        val items = try { org.json.JSONArray(prefs.getString("items", "[]")) } catch (_: Exception) { org.json.JSONArray() }
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            mapOf("protocol" to item.optString("protocol"), "model" to item.optString("model"), "baseUrl" to item.optString("baseUrl"))
        }
    }

    private fun testQqConnection(values: Map<*, *>, result: MethodChannel.Result) {
        Thread {
            val started = System.currentTimeMillis()
            fun elapsed() = System.currentTimeMillis() - started
            fun reply(body: Map<String, Any?>) = runOnUiThread { result.success(body) }
            val store = CredentialStore(this)
            val typedId = (values["appId"] as? String ?: "").trim()
            val typedSecret = (values["secret"] as? String ?: "").trim()
            val appId = typedId.ifBlank { store.read("qqbotAppId") }
            val secret = typedSecret.ifBlank { store.read("qqbotSecret") }
            if (appId.isBlank() || secret.isBlank()) {
                reply(mapOf("ok" to false, "stage" to "凭据", "message" to "请填写 AppID 和 AppSecret（输入框为空时会使用已保存的凭据）", "elapsedMs" to elapsed()))
                return@Thread
            }
            // QQ 开放平台只接受 JSON body（appId/clientSecret）。用表单编码时服务端读不到 appId，
            // 会谎称 "appid invalid"，所以这里必须发 JSON。
            try {
                val body = org.json.JSONObject().put("appId", appId).put("clientSecret", secret).toString()
                val connection = (URL("https://bots.qq.com/app/getAppAccessToken").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 12000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                }
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val text = (if (status in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                connection.disconnect()
                val json = try { org.json.JSONObject(text) } catch (_: Exception) { null }
                val token = json?.optString("access_token").orEmpty()
                if (status in 200..299 && token.isNotBlank()) {
                    val expires = json?.optString("expires_in").orEmpty()
                    reply(mapOf("ok" to true, "configured" to true, "stage" to "凭据", "message" to "AppID/AppSecret 验证通过，已获取 access_token（有效期 ${expires} 秒）", "statusCode" to status, "elapsedMs" to elapsed()))
                } else {
                    val reason = json?.optString("message").orEmpty().ifBlank { text.take(120).trim().ifBlank { "服务端未返回原因" } }
                    val code = json?.optInt("code", 0) ?: 0
                    val hint = when (code) {
                        100016 -> "；AppID 或 AppSecret 不正确"
                        100007 -> "；请求里没有可识别的 AppID"
                        else -> ""
                    }
                    reply(mapOf("ok" to false, "configured" to true, "stage" to "凭据", "message" to "换取 access_token 失败：$reason$hint", "statusCode" to status, "elapsedMs" to elapsed()))
                }
            } catch (error: Exception) {
                reply(mapOf("ok" to false, "configured" to true, "stage" to "网络", "message" to "无法连接 bots.qq.com：${error.message ?: error}", "elapsedMs" to elapsed()))
            }
        }.start()
    }

    private fun themeSettings(): Map<String, Any?> {
        val prefs = getSharedPreferences("theme", MODE_PRIVATE)
        return mapOf("mode" to prefs.getString("mode", "dark"), "seedColor" to prefs.getInt("seedColor", 0xff8290ff.toInt()), "cardRadius" to prefs.getFloat("cardRadius", 16f), "cardOpacity" to prefs.getFloat("cardOpacity", 1f), "tintedBackground" to prefs.getBoolean("tintedBackground", false))
    }

    private fun saveThemeSettings(values: Map<*, *>) {
        getSharedPreferences("theme", MODE_PRIVATE).edit()
            .putString("mode", values["mode"] as? String ?: "dark")
            .putInt("seedColor", (values["seedColor"] as? Number)?.toInt() ?: 0xff8290ff.toInt())
            .putFloat("cardRadius", (values["cardRadius"] as? Number)?.toFloat() ?: 16f)
            .putFloat("cardOpacity", (values["cardOpacity"] as? Number)?.toFloat() ?: 1f)
            .putBoolean("tintedBackground", values["tintedBackground"] == true)
            .apply()
    }

    private fun defaultRole(): Map<String, String> {
        val prefs = getSharedPreferences("default-role", MODE_PRIVATE)
        val id = prefs.getString("id", "").orEmpty()
        if (id.isNotBlank() && roleCards().none { it["id"] == id }) {
            prefs.edit().clear().apply()
            return mapOf("id" to "", "name" to "", "prompt" to "", "missing" to "true")
        }
        return mapOf("id" to id, "name" to prefs.getString("name", "").orEmpty(), "prompt" to prefs.getString("prompt", "").orEmpty())
    }

    private fun saveDefaultRole(values: Map<*, *>) {
        getSharedPreferences("default-role", MODE_PRIVATE).edit().putString("id", values["id"] as? String ?: "").putString("name", values["name"] as? String ?: "").putString("prompt", values["prompt"] as? String ?: "").apply()
    }

    private fun roleCards(): List<Map<String, Any>> {
        ensureRuntimePresets()
        val result = mutableListOf<Map<String, Any>>()
        val seenIds = mutableSetOf<String>()
        val presets = File(filesDir, "runtime/presets")
        presets.listFiles()?.filter { it.name.startsWith("preset.") && it.name.endsWith(".json") }?.forEach { file ->
            try {
                val metadata = org.json.JSONObject(file.readText())
                val id = metadata.optString("id", file.name.removePrefix("preset.").removeSuffix(".json"))
                val promptFile = File(presets, file.name.removeSuffix(".json") + ".md")
                val promptText = if (promptFile.isFile) promptFile.readText() else ""
                val body = if (promptText.startsWith("---")) promptText.substringAfter("---\n", "").substringAfter("---\n", "") else promptText
                result += mapOf("id" to id, "displayName" to metadata.optString("displayName", metadata.optString("name", id)), "prompt" to body.trim())
                seenIds += id
            } catch (_: Exception) { }
        }
        val array = try { org.json.JSONArray(getSharedPreferences("role-cards", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { org.json.JSONArray() }
        result += (0 until array.length()).mapNotNull { index -> val item = array.optJSONObject(index) ?: return@mapNotNull null; val id = item.optString("id"); if (id.isBlank() || seenIds.contains(id)) return@mapNotNull null; mapOf("id" to id, "displayName" to item.optString("displayName"), "prompt" to item.optString("prompt")) }
        return result
    }

    private fun saveRoleCard(values: Map<*, *>) {
        val id = (values["id"] as? String ?: "").trim()
        val name = (values["displayName"] as? String ?: "").trim()
        val prompt = values["prompt"] as? String ?: ""
        val existingPreset = findPresetFiles(id)
        require(Regex("custom\\.[a-z0-9][a-z0-9._-]{0,48}").matches(id) || existingPreset != null) { "角色 ID 必须是 custom.xxx 或已有内置角色 ID" }
        require(prompt.trim().isNotEmpty()) { "角色提示词不能为空" }
        val displayName = name.ifBlank { id }
        if (existingPreset != null) {
            existingPreset.first.writeText(prompt)
            val metadata = try { org.json.JSONObject(existingPreset.second.readText()) } catch (_: Exception) { org.json.JSONObject() }
            metadata.put("id", id).put("displayName", displayName)
            existingPreset.second.writeText(metadata.toString())
        } else {
            writeRuntimePreset(id, displayName, prompt)
        }
        val old = try { org.json.JSONArray(getSharedPreferences("role-cards", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { org.json.JSONArray() }
        val next = org.json.JSONArray(); var replaced = false
        for (index in 0 until old.length()) { val item = old.optJSONObject(index) ?: continue; if (item.optString("id") == id) { next.put(org.json.JSONObject().put("id", id).put("displayName", displayName).put("prompt", prompt)); replaced = true } else next.put(item) }
        if (!replaced) next.put(org.json.JSONObject().put("id", id).put("displayName", displayName).put("prompt", prompt))
        getSharedPreferences("role-cards", MODE_PRIVATE).edit().putString("items", next.toString()).apply()
    }

    private fun deleteRoleCard(values: Map<*, *>) {
        val id = values["id"] as? String ?: return
        val preset = findPresetFiles(id)
        if (preset != null) { preset.first.delete(); preset.second.delete() }
        val old = try { org.json.JSONArray(getSharedPreferences("role-cards", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { org.json.JSONArray() }
        val next = org.json.JSONArray()
        for (index in 0 until old.length()) { val item = old.optJSONObject(index) ?: continue; if (item.optString("id") != id) next.put(item) }
        getSharedPreferences("role-cards", MODE_PRIVATE).edit().putString("items", next.toString()).apply()
        if (getSharedPreferences("default-role", MODE_PRIVATE).getString("id", "") == id) getSharedPreferences("default-role", MODE_PRIVATE).edit().clear().apply()
    }

    private fun writeRuntimePreset(id: String, name: String, prompt: String) {
        val directory = File(filesDir, "runtime/presets").apply { mkdirs() }
        File(directory, "preset.$id.md").writeText(prompt)
        File(directory, "preset.$id.json").writeText(org.json.JSONObject().put("id", id).put("displayName", name).put("builtin", false).toString())
    }

    private fun findPresetFiles(id: String): Pair<File, File>? {
        val directory = File(filesDir, "runtime/presets")
        val metadataFiles = directory.listFiles()?.filter { it.name.startsWith("preset.") && it.name.endsWith(".json") } ?: return null
        metadataFiles.forEach { metadataFile -> try { if (org.json.JSONObject(metadataFile.readText()).optString("id") == id) return Pair(File(directory, metadataFile.name.removeSuffix(".json") + ".md"), metadataFile) } catch (_: Exception) { } }
        return null
    }

    private fun clearData(values: Map<*, *>) {
        when (values["kind"] as? String) {
            "logs" -> getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE).edit().remove("runtimeLastOutput").remove("runtimeLastError").apply()
            "sessions" -> File(filesDir, "runtime/dsh-home/sessions").deleteRecursively()
            "all" -> {
                CredentialStore(this).clear()
                getSharedPreferences("public-config", MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("theme", MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("default-role", MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("public-config-history", MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences(RuntimeService.PREFS, MODE_PRIVATE).edit().putBoolean("credentialsConfigured", false).remove("runtimeLastOutput").remove("runtimeLastError").apply()
                // role-cards 不清的话，下次打开角色页 ensureRuntimePresets 会把自定义卡写回来。
                getSharedPreferences("role-cards", MODE_PRIVATE).edit().clear().apply()
                removeCustomRuntimePresets()
                proactiveReplyFile().delete()
                proactiveReplyStatusFile().delete()
                quietHoursFile().delete()
                quietHoursOverrideFile().delete()
                quietHoursStatusFile().delete()
                File(filesDir, ".dsh-qqbot/holidays-cn.json").delete()
            }
        }
    }

    private fun appInfo(): Map<String, String> {
        val info = packageManager.getPackageInfo(packageName, 0)
        return mapOf("versionName" to (info.versionName ?: "未知"), "versionCode" to info.longVersionCode.toString(), "abi" to (Build.SUPPORTED_ABIS.firstOrNull() ?: "未知"))
    }

    private fun pickAndInstallApk(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            result.success(mapOf("status" to "permission_required"))
            return
        }
        pendingInstallResult = result
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/vnd.android.package-archive"
        }, apkPickerRequest)
    }

    private var pendingInstallResult: MethodChannel.Result? = null
    private var pendingBackupResult: MethodChannel.Result? = null
    private var pendingRoleResult: MethodChannel.Result? = null
    private var roleExportJson: String = ""

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == backupExportRequest) {
            val result = pendingBackupResult; pendingBackupResult = null
            if (resultCode != RESULT_OK || data?.data == null) { result?.success(mapOf("status" to "cancelled")); return }
            try { contentResolver.openOutputStream(data.data!!)?.use { it.write(backupJson().toString().toByteArray(Charsets.UTF_8)) }; result?.success(mapOf("status" to "exported")) } catch (error: Exception) { result?.error("BACKUP_EXPORT_ERROR", error.message, null) }
            return
        }
        if (requestCode == backupImportRequest) {
            val result = pendingBackupResult; pendingBackupResult = null
            if (resultCode != RESULT_OK || data?.data == null) { result?.success(mapOf("status" to "cancelled")); return }
            try { val json = contentResolver.openInputStream(data.data!!)?.bufferedReader()?.use { it.readText() } ?: throw IllegalArgumentException("无法读取备份"); restoreBackup(JSONObject(json)); result?.success(mapOf("status" to "imported")) } catch (error: Exception) { result?.success(mapOf("status" to "rejected", "reason" to (error.message ?: "备份格式错误"))) }
            return
        }
        if (requestCode == roleExportRequest) {
            val result = pendingRoleResult; pendingRoleResult = null
            if (resultCode != RESULT_OK || data?.data == null) { result?.success(mapOf("status" to "cancelled")); return }
            try { contentResolver.openOutputStream(data.data!!)?.use { it.write(roleExportJson.toByteArray(Charsets.UTF_8)) }; result?.success(mapOf("status" to "exported")) } catch (error: Exception) { result?.error("ROLE_EXPORT_ERROR", error.message, null) }
            return
        }
        if (requestCode == roleImportRequest) {
            val result = pendingRoleResult; pendingRoleResult = null
            if (resultCode != RESULT_OK || data?.data == null) { result?.success(null); return }
            try { val text = contentResolver.openInputStream(data.data!!)?.bufferedReader()?.use { it.readText() } ?: throw IllegalArgumentException("无法读取角色卡"); result?.success(text) } catch (error: Exception) { result?.error("ROLE_IMPORT_ERROR", error.message, null) }
            return
        }
        if (requestCode != apkPickerRequest) return
        val result = pendingInstallResult
        pendingInstallResult = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            result?.success(mapOf("status" to "cancelled"))
            return
        }
        ioExecutor.execute {
            try {
                val cached = File(cacheDir, "pending-update.apk")
                contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(cached).use { output -> input.copyTo(output) } } ?: throw IllegalArgumentException("无法读取 APK 文件")
                val validation = validateApk(cached)
                runOnUiThread {
                    if (validation["ok"] != "true") {
                        result?.success(mapOf("status" to "rejected", "reason" to (validation["reason"] ?: "APK 校验失败"), "sha256" to (validation["sha256"] ?: "")))
                        return@runOnUiThread
                    }
                    val cachedUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", cached)
                    startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(cachedUri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                    result?.success(mapOf("status" to "installer_opened"))
                }
            } catch (error: Exception) {
                runOnUiThread { result?.error("INSTALLER_ERROR", error.message, null) }
            }
        }
    }

    private fun exportBackup(result: MethodChannel.Result) {
        pendingBackupResult = result
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { type = "application/json"; putExtra(Intent.EXTRA_TITLE, "qq-bot-cp-backup.json") }, backupExportRequest)
    }

    private fun importBackup(result: MethodChannel.Result) {
        createAutoBackup()
        pendingBackupResult = result
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/json" }, backupImportRequest)
    }

    private fun listBackups(): List<Map<String, Any>> {
        val directory = File(filesDir, "backups")
        return directory.listFiles()?.filter { it.isFile && it.extension == "json" }?.sortedByDescending { it.lastModified() }?.map {
            mapOf("path" to it.absolutePath, "name" to it.name, "size" to it.length(), "modified" to it.lastModified())
        } ?: emptyList()
    }

    private fun restoreBackupFile(values: Map<*, *>, result: MethodChannel.Result) {
        try {
            val directory = File(filesDir, "backups").canonicalFile
            val file = File(values["path"] as? String ?: "").canonicalFile
            require(file.parentFile == directory && file.isFile) { "备份文件路径无效" }
            createAutoBackup()
            restoreBackup(JSONObject(file.readText(Charsets.UTF_8)))
            result.success(mapOf("status" to "restored"))
        } catch (error: Exception) {
            result.success(mapOf("status" to "rejected", "reason" to (error.message ?: "备份恢复失败")))
        }
    }

    private fun exportRoleCard(values: Map<*, *>, result: MethodChannel.Result) {
        roleExportJson = values["json"] as? String ?: ""
        pendingRoleResult = result
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { type = "application/json"; putExtra(Intent.EXTRA_TITLE, "role-card.json") }, roleExportRequest)
    }

    private fun importRoleCard(result: MethodChannel.Result) {
        pendingRoleResult = result
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/json" }, roleImportRequest)
    }

    private fun createAutoBackup() {
        val directory = File(filesDir, "backups")
        directory.mkdirs()
        val name = "auto-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json"
        File(directory, name).writeText(backupJson().toString(), Charsets.UTF_8)
        directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }
    }

    private fun backupJson(): JSONObject {
        val config = getSharedPreferences("public-config", MODE_PRIVATE)
        val theme = getSharedPreferences("theme", MODE_PRIVATE)
        val role = getSharedPreferences("default-role", MODE_PRIVATE)
        val cards = try { org.json.JSONArray(getSharedPreferences("role-cards", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { org.json.JSONArray() }
        val groupPromptBackup = if (config.contains("groupPrompt")) config.getString("groupPrompt", "") else RuntimeService.DEFAULT_GROUP_PROMPT
        return JSONObject().put("schemaVersion", 1).put("appVersion", appInfo()["versionName"]).put("publicConfig", JSONObject().put("protocol", config.getString("protocol", "")).put("model", config.getString("model", "")).put("baseUrl", config.getString("baseUrl", "")).put("thinkingLevel", config.getString("thinkingLevel", "medium")).put("groupPrompt", groupPromptBackup).put("updateUrl", config.getString("updateUrl", ""))).put("theme", JSONObject().put("mode", theme.getString("mode", "dark")).put("seedColor", theme.getInt("seedColor", 0xff8290ff.toInt())).put("cardRadius", theme.getFloat("cardRadius", 16f)).put("cardOpacity", theme.getFloat("cardOpacity", 1f)).put("tintedBackground", theme.getBoolean("tintedBackground", false))).put("defaultRole", JSONObject().put("id", role.getString("id", "")).put("name", role.getString("name", "")).put("prompt", role.getString("prompt", ""))).put("roleCards", cards)
    }

    private fun restoreBackup(json: JSONObject) {
        val schema = json.optInt("schemaVersion", 0)
        if (schema == 1) {
            val config = json.optJSONObject("publicConfig") ?: JSONObject()
            val editor = getSharedPreferences("public-config", MODE_PRIVATE).edit().putString("protocol", config.optString("protocol")).putString("model", config.optString("model")).putString("baseUrl", config.optString("baseUrl")).putString("thinkingLevel", config.optString("thinkingLevel", "medium")).putString("updateUrl", config.optString("updateUrl"))
            if (config.has("groupPrompt")) editor.putString("groupPrompt", config.optString("groupPrompt", ""))
            editor.apply()
        } else if (json.optInt("version", 0) == 1) {
            // Legacy WebView export: migrate public AI fields and role cards only.
            // AppID, AppSecret and API keys are intentionally ignored.
            val legacy = json.optJSONObject("config") ?: JSONObject()
            val provider = legacy.optString("provider", "")
            val protocol = when (provider) {
                "relay", "openai-compatible", "" -> "openai-compatible"
                else -> provider
            }
            getSharedPreferences("public-config", MODE_PRIVATE).edit()
                .putString("protocol", protocol)
                .putString("model", legacy.optString("model", ""))
                .putString("baseUrl", legacy.optString("baseUrl", "")).apply()
            val legacyRoles = json.optJSONArray("roles") ?: org.json.JSONArray()
            val migrated = org.json.JSONArray()
            for (index in 0 until legacyRoles.length()) {
                val role = legacyRoles.optJSONObject(index) ?: continue
                val id = role.optString("id", "")
                val prompt = role.optString("prompt", "")
                if (id.startsWith("custom.") && prompt.isNotBlank()) migrated.put(JSONObject().put("id", id).put("displayName", role.optString("displayName", id)).put("prompt", prompt))
            }
            getSharedPreferences("role-cards", MODE_PRIVATE).edit().putString("items", migrated.toString()).apply()
            syncCustomRuntimePresets(migrated)
            getSharedPreferences("default-role", MODE_PRIVATE).edit().clear().apply()
            return
        } else {
            throw IllegalArgumentException("不支持的备份版本")
        }
        val theme = json.optJSONObject("theme") ?: JSONObject()
        getSharedPreferences("theme", MODE_PRIVATE).edit().putString("mode", theme.optString("mode", "dark")).putInt("seedColor", theme.optInt("seedColor", 0xff8290ff.toInt())).putFloat("cardRadius", theme.optDouble("cardRadius", 16.0).toFloat()).putFloat("cardOpacity", theme.optDouble("cardOpacity", 1.0).toFloat()).putBoolean("tintedBackground", theme.optBoolean("tintedBackground", false)).apply()
        val role = json.optJSONObject("defaultRole") ?: JSONObject()
        getSharedPreferences("default-role", MODE_PRIVATE).edit().putString("id", role.optString("id", "")).putString("name", role.optString("name", "")).putString("prompt", role.optString("prompt", "")).apply()
        val cards = json.optJSONArray("roleCards") ?: org.json.JSONArray()
        getSharedPreferences("role-cards", MODE_PRIVATE).edit().putString("items", cards.toString()).apply()
        syncCustomRuntimePresets(cards)
    }

    private fun syncCustomRuntimePresets(cards: org.json.JSONArray) {
        val directory = File(filesDir, "runtime/presets").apply { mkdirs() }
        removeCustomRuntimePresets()
        for (index in 0 until cards.length()) {
            val card = cards.optJSONObject(index) ?: continue
            val id = card.optString("id", "")
            val prompt = card.optString("prompt", "")
            if (!Regex("custom\\.[a-z0-9][a-z0-9._-]{0,48}").matches(id) || prompt.isBlank()) continue
            File(directory, "preset.$id.md").writeText(prompt, Charsets.UTF_8)
            File(directory, "preset.$id.json").writeText(JSONObject().put("id", id).put("displayName", card.optString("displayName", id)).put("builtin", false).toString(), Charsets.UTF_8)
        }
    }

    /** 设置里的角色卡必须有一份对应的 presets 文件，否则 Runtime 拿到的是空人格。 */
    private fun ensureRuntimePresets(): List<String> {
        val cards = mutableListOf<RolePresetCard>()
        val stored = try { org.json.JSONArray(getSharedPreferences("role-cards", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { org.json.JSONArray() }
        for (index in 0 until stored.length()) {
            val item = stored.optJSONObject(index) ?: continue
            cards += RolePresetCard(item.optString("id", ""), item.optString("displayName", ""), item.optString("prompt", ""))
        }
        val role = getSharedPreferences("default-role", MODE_PRIVATE)
        val defaultId = role.getString("id", "").orEmpty()
        if (defaultId.isNotBlank() && cards.none { it.id == defaultId }) {
            cards += RolePresetCard(defaultId, role.getString("name", "").orEmpty(), role.getString("prompt", "").orEmpty())
        }
        val repaired = RolePresetSync.sync(File(filesDir, "runtime/presets"), cards)
        if (repaired.isNotEmpty()) RuntimeEventBus.emit("info", "角色", "已把缺失的角色卡写回运行目录：${repaired.joinToString("、")}")
        return repaired
    }

    private fun removeCustomRuntimePresets() {
        val directory = File(filesDir, "runtime/presets")
        directory.listFiles()?.forEach { file ->
            if (!file.name.startsWith("preset.") || !file.name.endsWith(".json")) return@forEach
            try {
                val id = JSONObject(file.readText()).optString("id", "")
                if (id.startsWith("custom.")) {
                    file.delete()
                    File(directory, file.name.removeSuffix(".json") + ".md").delete()
                }
            } catch (_: Exception) { }
        }
    }

    private fun validateApk(file: File): Map<String, String> {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val archive = packageManager.getPackageArchiveInfo(file.absolutePath, flags) ?: return mapOf("ok" to "false", "reason" to "无法解析 APK 元数据")
        if (archive.packageName != packageName) return mapOf("ok" to "false", "reason" to "包名不匹配：${archive.packageName}")
        val current = packageManager.getPackageInfo(packageName, flags)
        val currentVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) current.longVersionCode else @Suppress("DEPRECATION") current.versionCode.toLong()
        val archiveVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archive.longVersionCode else @Suppress("DEPRECATION") archive.versionCode.toLong()
        if (archiveVersion <= currentVersion) return mapOf("ok" to "false", "reason" to "版本号必须高于当前版本")
        val archiveSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archive.signingInfo?.apkContentsSigners else @Suppress("DEPRECATION") archive.signatures
        val currentSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) current.signingInfo?.apkContentsSigners else @Suppress("DEPRECATION") current.signatures
        if (archiveSignatures.isNullOrEmpty() || currentSignatures.isNullOrEmpty() || !archiveSignatures.first().toCharsString().equals(currentSignatures.first().toCharsString(), ignoreCase = false)) return mapOf("ok" to "false", "reason" to "签名不匹配")
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(8192); var count = input.read(buffer); while (count > 0) { digest.update(buffer, 0, count); count = input.read(buffer) } }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        return mapOf("ok" to "true", "sha256" to sha256, "versionCode" to archiveVersion.toString())
    }

    private fun verifyAndInstallUpdate(values: Map<*, *>, result: MethodChannel.Result) {
        val file = File(values["path"] as? String ?: "")
        val expected = (values["sha256"] as? String ?: "").trim().lowercase()
        ioExecutor.execute {
            try {
                if (!file.isFile) {
                    runOnUiThread { result.success(mapOf("status" to "rejected", "reason" to "下载文件不存在")) }
                    return@execute
                }
                val actual = sha256(file)
                if (expected.isNotEmpty() && actual != expected) {
                    runOnUiThread { result.success(mapOf("status" to "rejected", "reason" to "SHA-256 校验失败", "sha256" to actual)) }
                    return@execute
                }
                val validation = validateApk(file)
                if (validation["ok"] != "true") {
                    runOnUiThread { result.success(mapOf("status" to "rejected", "reason" to (validation["reason"] ?: "APK 校验失败"), "sha256" to actual)) }
                    return@execute
                }
                runOnUiThread {
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                    startActivity(Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, "application/vnd.android.package-archive"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) })
                    result.success(mapOf("status" to "installer_opened", "sha256" to actual))
                }
            } catch (error: Exception) {
                runOnUiThread { result.error("UPDATE_VERIFY_ERROR", error.message, null) }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var count = input.read(buffer)
            while (count > 0) { digest.update(buffer, 0, count); count = input.read(buffer) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        /** 网关事件页默认拉取的条数，够覆盖最近一次重连风暴。 */
        const val DEFAULT_GATEWAY_EVENT_LIMIT = 500

        /** 单次读取的硬上限，防止文件被外部写爆时把 Flutter 主线程拖死。 */
        const val MAX_GATEWAY_EVENTS = 2000
    }
}
