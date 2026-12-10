import 'dart:async';
import 'package:flutter/services.dart';
import '../models/endpoint_test_result.dart';
import '../models/gateway_event.dart';
import '../models/gateway_status.dart';
import '../models/public_config.dart';
import '../models/runtime_log.dart';
import '../models/runtime_state.dart';
import '../models/role_card.dart';
import '../models/proactive_reply.dart';
import '../models/quiet_hours.dart';

class RuntimeBridge {
  static const _methods = MethodChannel('qq_bot_cp/runtime');
  static const _events = EventChannel('qq_bot_cp/runtime_events');

  Future<T?> _call<T>(String method, [Object? arguments, Duration timeout = const Duration(seconds: 12), int retries = 0]) async {
    RuntimeBridgeException? lastError;
    for (var attempt = 0; attempt <= retries; attempt++) {
      try {
        return await _methods.invokeMethod<T>(method, arguments).timeout(timeout);
      } on TimeoutException {
        lastError = RuntimeBridgeException('bridge_timeout', '操作“$method”超时，请查看日志后重试');
      } on PlatformException catch (error) {
        lastError = RuntimeBridgeException(error.code, error.message ?? '操作“$method”失败');
      }
      if (attempt < retries) await Future<void>.delayed(Duration(milliseconds: 200 * (1 << attempt)));
    }
    throw lastError ?? RuntimeBridgeException('bridge_error', '操作“$method”失败');
  }

  Stream<RuntimeLogEntry> get logs => _events.receiveBroadcastStream().where((event) => event is Map).cast<Map>().map((raw) {
        return _parseLog(raw);
      });

  RuntimeLogEntry _parseLog(Map raw) {
    final level = LogLevel.values.firstWhere((value) => value.name == raw['level'], orElse: () => LogLevel.info);
    // 原生侧历史上把毫秒数当字符串写进 JSON（`"time": "1758..."`），
    // 只认 num 或 ISO 字符串的话会解析失败，然后回落成 DateTime.now()——
    // 于是每条旧日志都被显示成"刚刚发生"。两种形态都要接住。
    final rawTime = raw['time'];
    final millis = rawTime is num ? rawTime.toInt() : int.tryParse('${rawTime ?? ''}');
    final time = millis != null
        ? DateTime.fromMillisecondsSinceEpoch(millis)
        : DateTime.tryParse('$rawTime') ?? DateTime.now();
    return RuntimeLogEntry(time: time, level: level, module: '${raw['module'] ?? 'runtime'}', message: '${raw['message'] ?? ''}', elapsedMs: (raw['elapsedMs'] as num?)?.toInt(), runId: raw['runId'] as String?, errorCode: raw['errorCode'] as String?);
  }

  Future<List<RuntimeLogEntry>> recentLogs() async => (await _call<List<dynamic>>('getRecentLogs', null, const Duration(seconds: 12), 2) ?? const []).whereType<Map>().map(_parseLog).toList();

  /// Removes the persisted history so the log page starts from an empty list next start.
  Future<void> clearLogs() async { await _call<void>('clearRuntimeLogs'); }

  Future<void> start() async { await _call<void>('startRuntime'); }

  /// Asks for the notification permission Android 13+ needs before the ongoing
  /// service notification can be shown. Returns granted, denied, unavailable or superseded.
  Future<String> requestNotificationPermission() async => await _call<String>('requestNotificationPermission') ?? 'unavailable';
  Future<void> stop() async { await _call<void>('stopRuntime'); }
  /// Returns `{started, reason}`; `reason` is `preparing` while the first
  /// extraction is still unpacking and the native side refused to interrupt it.
  Future<Map<String, Object?>> restart() async {
    final raw = await _call<Map<dynamic, dynamic>>('restartRuntime', null, const Duration(seconds: 20));
    return raw?.map((key, value) => MapEntry('$key', value)) ?? <String, Object?>{};
  }

  Future<RuntimeState> state() async {
    final raw = (await _call<Map<dynamic, dynamic>>('getRuntimeState', null, const Duration(seconds: 12), 2))?.map((key, value) => MapEntry('$key', value)) ?? <String, dynamic>{};
    final status = RuntimeStatus.values.firstWhere(
      (value) => value.name == raw['status'],
      orElse: () => RuntimeStatus.stopped,
    );
    return RuntimeState(
      status: status,
      phase: '${raw['phase'] ?? '未知'}',
      message: '${raw['message'] ?? ''}',
      elapsedMs: (raw['elapsedMs'] as num?)?.toInt() ?? 0,
      exitCode: (raw['exitCode'] as num?)?.toInt(),
      errorCode: raw['errorCode'] as String?,
      qqStatus: '${raw['qqStatus'] ?? '未知'}',
      aiStatus: '${raw['aiStatus'] ?? '未知'}',
      networkStatus: '${raw['networkStatus'] ?? '未知'}',
      reconnectAttempts: (raw['reconnectAttempts'] as num?)?.toInt() ?? 0,
      nextRetryMs: (raw['nextRetryMs'] as num?)?.toInt() ?? 0,
      qqFailureCount: (raw['qqFailureCount'] as num?)?.toInt() ?? 0,
      aiFailureCount: (raw['aiFailureCount'] as num?)?.toInt() ?? 0,
      processAlive: raw['processAlive'] == true,
      userStopped: raw['userStopped'] == true,
      stageAt: (raw['stageAt'] as num?)?.toInt() ?? 0,
    );
  }

  /// QQ 网关真实连接状态：由 Node 侧 SDK 事件落盘，进程活着不代表在线。
  Future<GatewayStatus> gatewayStatus() async => GatewayStatus.fromMap(
        (await _call<Map<dynamic, dynamic>>('getGatewayStatus', null, const Duration(seconds: 8), 1)) ?? const <dynamic, dynamic>{},
      );

  /// 网关事件流水（只追加，不会因为下一次重连被覆盖）。
  Future<GatewayEventLog> gatewayEvents({int limit = 500}) async {
    final raw = await _call<Map<dynamic, dynamic>>('getGatewayEvents', {'limit': limit}, const Duration(seconds: 12), 1);
    return GatewayEventLog.fromMap(raw ?? const {});
  }

  Future<ProactiveReplyConfig> proactiveReplyConfig() async {
    final raw = await _call<Map<dynamic, dynamic>>('getProactiveReplyConfig', null, const Duration(seconds: 12), 1);
    return ProactiveReplyConfig.fromJson(raw ?? const {});
  }

  Future<void> saveProactiveReplyConfig(ProactiveReplyConfig config) async {
    await _call<void>('saveProactiveReplyConfig', config.toJson(), const Duration(seconds: 12), 1);
  }

  Future<ProactiveReplyRuntimeStatus> proactiveReplyStatus() async {
    final raw = await _call<Map<dynamic, dynamic>>('getProactiveReplyStatus', null, const Duration(seconds: 12), 1);
    return ProactiveReplyRuntimeStatus.fromJson(raw ?? const {});
  }

  /// 请 Node 立刻在该群试发一条（跳过概率/冷却/次数）。返回请求 id，结果写在状态文件 lastTestId/lastTestResult。
  Future<String> testProactiveReply(String groupId) async =>
      await _call<String>('testProactiveReply', {'group': groupId}, const Duration(seconds: 12), 1) ?? '';

  Future<QuietHoursConfig> quietHoursConfig() async {
    final raw = await _call<Map<dynamic, dynamic>>('getQuietHoursConfig', null, const Duration(seconds: 12), 1);
    return QuietHoursConfig.fromJson(raw ?? const {});
  }

  Future<void> saveQuietHoursConfig(QuietHoursConfig config) async {
    await _call<void>('saveQuietHoursConfig', config.toJson(), const Duration(seconds: 12), 1);
  }

  Future<QuietHoursStatus> quietHoursStatus() async {
    final raw = await _call<Map<dynamic, dynamic>>('getQuietHoursStatus', null, const Duration(seconds: 12), 1);
    return QuietHoursStatus.fromJson(raw ?? const {});
  }

  /// 临时覆盖静默：kind 为 'minutes'（15 分钟）/ 'window'（跳过一个窗口）/ 'day'（今天不再静默）。
  Future<void> setQuietHoursOverride(String kind) async {
    await _call<void>('setQuietHoursOverride', {'kind': kind}, const Duration(seconds: 12), 1);
  }

  Future<void> clearQuietHoursOverride() async {
    await _call<void>('clearQuietHoursOverride', null, const Duration(seconds: 12), 1);
  }

  /// 各会话用 /preset 切换过的角色卡（key 为会话，如 `group:xxx`；value 为角色卡 id）。
  Future<Map<String, String>> sessionPresetOverrides() async =>
      ((await _call<Map<dynamic, dynamic>>('getSessionPresetOverrides', null, const Duration(seconds: 12), 1)) ?? {})
          .map((key, value) => MapEntry('$key', '$value'));

  /// 清除所有会话的 /preset 覆盖，并重启 Runtime 让全部会话回到默认角色卡。
  Future<void> clearSessionPresetOverrides() =>
      _call<void>('clearSessionPresetOverrides', null, const Duration(seconds: 20), 1);
  Future<PublicConfig> config() async {
    final raw = (await _call<Map<dynamic, dynamic>>('getPublicConfig', null, const Duration(seconds: 12), 2))?.map((key, value) => MapEntry('$key', value)) ?? <String, dynamic>{};
    return PublicConfig(
      protocol: '${raw['protocol'] ?? ''}',
      model: '${raw['model'] ?? ''}',
      baseUrl: '${raw['baseUrl'] ?? ''}',
      thinkingLevel: '${raw['thinkingLevel'] ?? 'medium'}',
      groupPrompt: raw.containsKey('groupPrompt') ? '${raw['groupPrompt'] ?? ''}' : defaultGroupPrompt,
      appId: '${raw['appId'] ?? ''}',
      qqConfigured: raw['qqConfigured'] == true,
      llmConfigured: raw['llmConfigured'] == true,
    );
  }

  Future<void> saveConfig({required String protocol, required String model, required String baseUrl, required String thinkingLevel, String? groupPrompt, required String appId, required String secret, required String apiKey}) =>
      _call<void>('saveConfig', {
        'protocol': protocol, 'model': model, 'baseUrl': baseUrl,
        'thinkingLevel': thinkingLevel,
        if (groupPrompt != null) 'groupPrompt': groupPrompt,
        'appId': appId, 'secret': secret, 'apiKey': apiKey,
      });

  Future<List<String>> fetchModels(String baseUrl, {String apiKey = ''}) async => (await _call<List<dynamic>>('fetchModels', {'baseUrl': baseUrl, 'apiKey': apiKey}, const Duration(seconds: 20)))?.whereType<String>().toList() ?? const [];
  Future<EndpointTestResult> testLlmConnection(String baseUrl, {String apiKey = ''}) async {
    final raw = (await _call<Map<dynamic, dynamic>>('testLlmConnection', {'baseUrl': baseUrl, 'apiKey': apiKey}, const Duration(seconds: 20)))?.map((key, value) => MapEntry('$key', value)) ?? <String, dynamic>{};
    return EndpointTestResult(ok: raw['ok'] == true, stage: '${raw['stage'] ?? 'HTTP'}', message: '${raw['message'] ?? '接口测试失败'}', statusCode: (raw['statusCode'] as num?)?.toInt(), elapsedMs: (raw['elapsedMs'] as num?)?.toInt());
  }
  Future<Map<String, String>> sessionRoleStatus() async => ((await _call<Map<dynamic, dynamic>>('getSessionRoleStatus', null, const Duration(seconds: 12), 2)) ?? {}).map((key, value) => MapEntry('$key', '$value'));
  Future<EndpointTestResult> testLlmRequest({required String protocol, required String baseUrl, required String model, String apiKey = ''}) async {
    final raw = (await _call<Map<dynamic, dynamic>>('testLlmRequest', {'protocol': protocol, 'baseUrl': baseUrl, 'model': model, 'apiKey': apiKey}, const Duration(seconds: 30)))?.map((key, value) => MapEntry('$key', value)) ?? <String, dynamic>{};
    return EndpointTestResult(ok: raw['ok'] == true, stage: '${raw['stage'] ?? '模型请求'}', message: '${raw['message'] ?? '测试请求失败'}', statusCode: (raw['statusCode'] as num?)?.toInt(), elapsedMs: (raw['elapsedMs'] as num?)?.toInt());
  }

  Future<List<AiConfigHistory>> configHistory() async {
    final raw = await _call<List<dynamic>>('getConfigHistory', null, const Duration(seconds: 12), 2) ?? const [];
    return raw.whereType<Map>().map((item) => AiConfigHistory(
      protocol: '${item['protocol'] ?? ''}',
      model: '${item['model'] ?? ''}',
      baseUrl: '${item['baseUrl'] ?? ''}',
    )).toList();
  }

  Future<void> deleteConfigHistory() async { await _call<void>('deleteConfigHistory'); }

  Future<Map<String, Object?>> testQqConnection({String appId = '', String secret = ''}) async => ((await _call<Map<dynamic, dynamic>>('testQqConnection', {'appId': appId, 'secret': secret}, const Duration(seconds: 20), 1)) ?? {}).map((key, value) => MapEntry('$key', value));
  Future<Map<String, String>> appInfo() async => ((await _call<Map<dynamic, dynamic>>('getAppInfo', null, const Duration(seconds: 12), 2)) ?? {}).map((key, value) => MapEntry('$key', '$value'));
  Future<Map<String, Object?>> pickAndInstallApk() async => ((await _call<Map<dynamic, dynamic>>('pickAndInstallApk')) ?? {}).map((key, value) => MapEntry('$key', value));
  Future<String> updateCachePath() async => await _call<String>('getUpdateCachePath') ?? '';
  Future<String> updateEndpoint() async => await _call<String>('getUpdateEndpoint', null, const Duration(seconds: 12), 2) ?? '';
  Future<void> saveUpdateEndpoint(String value) async { await _call<void>('saveUpdateEndpoint', value.trim()); }
  Future<Map<String, Object?>> verifyAndInstallUpdate({required String path, required String sha256}) async => ((await _call<Map<dynamic, dynamic>>('verifyAndInstallUpdate', {'path': path, 'sha256': sha256}, const Duration(minutes: 2))) ?? {}).map((key, value) => MapEntry('$key', value));
  Future<Map<String, Object?>> exportBackup() async => ((await _call<Map<dynamic, dynamic>>('exportBackup')) ?? {}).map((key, value) => MapEntry('$key', value));
  Future<Map<String, Object?>> importBackup() async => ((await _call<Map<dynamic, dynamic>>('importBackup', null, const Duration(seconds: 30))) ?? {}).map((key, value) => MapEntry('$key', value));
  Future<List<Map<String, Object?>>> backups() async => (await _call<List<dynamic>>('getBackups', null, const Duration(seconds: 12), 2) ?? const []).whereType<Map>().map((item) => item.map((key, value) => MapEntry('$key', value))).toList();
  Future<Map<String, Object?>> restoreBackupFile(String path) async => ((await _call<Map<dynamic, dynamic>>('restoreBackupFile', {'path': path}, const Duration(seconds: 30))) ?? {}).map((key, value) => MapEntry('$key', value));
  Future<Map<String, String>> defaultRole() async => ((await _call<Map<dynamic, dynamic>>('getDefaultRole')) ?? {}).map((key, value) => MapEntry('$key', '$value'));
  Future<void> saveDefaultRole({String id = '', required String name, required String prompt}) async { await _call<void>('saveDefaultRole', {'id': id, 'name': name, 'prompt': prompt}); }
  Future<List<RoleCard>> roles() async => (await _call<List<dynamic>>('getRoles', null, const Duration(seconds: 12), 2) ?? const []).whereType<Map>().map(RoleCard.fromMap).toList();
  Future<void> saveRoleCard(RoleCard role) async { await _call<void>('saveRoleCard', role.toMap()); }
  Future<void> deleteRoleCard(String id) async { await _call<void>('deleteRoleCard', {'id': id}); }
  Future<Map<String, Object?>> exportRoleCard(String json) async => ((await _call<Map<dynamic, dynamic>>('exportRoleCard', {'json': json})) ?? {}).map((key, value) => MapEntry('$key', value));
  Future<String?> importRoleCard() async => await _call<String>('importRoleCard', null, const Duration(seconds: 30));
  Future<void> clearData(String kind) async { await _call<void>('clearData', {'kind': kind}); }
  Future<void> openBatteryOptimizationSettings() async { await _call<void>('openBatteryOptimizationSettings'); }
  Future<void> openNotificationSettings() async { await _call<void>('openNotificationSettings'); }
}

class RuntimeBridgeException implements Exception {
  const RuntimeBridgeException(this.code, this.message);
  final String code;
  final String message;
  @override
  String toString() => '$code: $message';
}

