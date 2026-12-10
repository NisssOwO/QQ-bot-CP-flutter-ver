import 'package:flutter/foundation.dart';

/// 群聊被 @ 时的默认补充提示词（与原生 RuntimeService.DEFAULT_GROUP_PROMPT 保持一致）。
const String defaultGroupPrompt =
    '你正在 QQ 群里和大家聊天，对方刚 @ 了你。\n'
    '1. 默认简短口语化回复：日常闲聊、吐槽、接梗只回 1～3 句话（约 20～80 字），不要分段写小作文；只有对方明确要你查资料、给攻略、列清单或详细解释时才展开。\n'
    '2. 像群友不像客服：禁止 Markdown 标题、编号列表、加粗小标题，不要写「所以——」「这么一想」「那种心情我能明白」这类议论文总结或强行升华。\n'
    '3. 不懂就直说不懂：遇到不了解的游戏、梗或话题，顺着角色性格坦白不懂或随口接话即可，不要为了显得懂去查百科补课。\n'
    '4. 不要一次把角色设定、经历或队友全背出来，自然贴合当前话题即可。';

@immutable
class PublicConfig {
  const PublicConfig({
    this.protocol = '',
    this.model = '',
    this.baseUrl = '',
    this.thinkingLevel = 'medium',
    this.groupPrompt = defaultGroupPrompt,
    this.appId = '',
    this.qqConfigured = false,
    this.llmConfigured = false,
  });

  final String protocol;
  final String model;
  final String baseUrl;
  final String thinkingLevel;
  final String groupPrompt;
  final String appId;
  final bool qqConfigured;
  final bool llmConfigured;

  PublicConfig copyWith({
    String? protocol,
    String? model,
    String? baseUrl,
    String? thinkingLevel,
    String? groupPrompt,
    String? appId,
    bool? qqConfigured,
    bool? llmConfigured,
  }) =>
      PublicConfig(
        protocol: protocol ?? this.protocol,
        model: model ?? this.model,
        baseUrl: baseUrl ?? this.baseUrl,
        thinkingLevel: thinkingLevel ?? this.thinkingLevel,
        groupPrompt: groupPrompt ?? this.groupPrompt,
        appId: appId ?? this.appId,
        qqConfigured: qqConfigured ?? this.qqConfigured,
        llmConfigured: llmConfigured ?? this.llmConfigured,
      );
}

@immutable
class AiConfigHistory {
  const AiConfigHistory(
      {required this.protocol, required this.model, required this.baseUrl});
  final String protocol;
  final String model;
  final String baseUrl;

  String get label =>
      '${protocol.isEmpty ? '未指定接口' : protocol} · ${model.isEmpty ? '未指定模型' : model}';
}
