part of 'main.dart';

// 只在本人管理账号时使用本机目录，不能把隐藏的模型送到助手的选模接口。
typedef _GrantTarget = ({
  String program,
  List<String> models,
  bool hidden,
  String previousId,
  String previousEditRevision,
  String selected,
});

List<_GrantTarget> _grantTargets(Wire data, Wire row) {
  bool nonEmpty(Object? value) => value is String && value.trim().isNotEmpty;
  final visible = row['visible'];
  final compatible = (data['compatible'] as Map?)?[row['provider']];
  final clients = data['accessClients'];
  if (row['shared'] != true ||
      row['enabled'] != true ||
      row['available'] != true ||
      !(_isDeepSeek(row) && row['signedIn'] == true ||
          row['account'] == false &&
              row['hasKey'] == true &&
              row['noAuth'] != true) ||
      !const [
        'id',
        'revision',
        'editRevision',
        'name',
      ].every((k) => nonEmpty(row[k])) ||
      row['models'] is! List ||
      visible is! List ||
      compatible is! List ||
      clients is! List)
    return const [];
  final all = records(data['profiles']);
  if (all.where((entry) => entry['id'] == row['id']).length != 1 ||
      all.any((entry) => entry['agents'] is! List))
    return const [];
  final catalog = _channelModels(row).where(nonEmpty).toList();
  if (catalog.isEmpty) return const [];
  final targets = <_GrantTarget>[];
  for (final program in const [
    'CODEX',
    'CLAUDE',
    'GEMINI',
    'OPENCODE',
    'QWEN',
    'GOOSE',
    'PI',
  ]) {
    if (!compatible.contains(program) || !clients.contains(program)) continue;
    final hidden = !visible.contains(program);
    final models = hidden
        ? catalog
        : _scopeModels(row, program).where(nonEmpty).toList();
    if (models.isEmpty) continue;
    // 旧默认即使已暂停或隐藏也必须随提交一起核对，不能以空绑定覆盖。
    final previous = all
        .where((entry) => (entry['agents'] as List).contains(program))
        .toList();
    if (previous.length > 1) continue;
    final old = previous.firstOrNull;
    if (old != null && (!nonEmpty(old['id']) || !nonEmpty(old['editRevision'])))
      continue;
    targets.add((
      program: program,
      models: models,
      hidden: hidden,
      previousId: old?['id'] as String? ?? '',
      previousEditRevision: old?['editRevision'] as String? ?? '',
      selected: !hidden && old?['id'] == row['id']
          ? _choiceFor(row, program)
          : '',
    ));
  }
  return targets;
}

typedef _GrantGuard = ({ChatModel chat, bool Function() current});

// 选助手和选模型的浮层均独立于账号页面。切换主机或会话时立刻收起原目录。
extension _GrantPanel on Widget {
  Widget _whileGrantCurrent(_GrantGuard? guard) {
    if (guard == null) return this;
    return ListenableBuilder(
      listenable: guard.chat,
      child: this,
      builder: (ctx, child) => guard.current()
          ? child!
          : SafeArea(
              top: false,
              child: ListTile(
                title: const Text('账号或会话已变化，请重新选择'),
                onTap: () => Navigator.pop(ctx),
              ),
            ),
    );
  }
}

Future<_GrantTarget?> _chooseGrantTarget(
  BuildContext context,
  Wire row,
  List<_GrantTarget> targets,
  _GrantGuard guard,
) => showModalBottomSheet<_GrantTarget>(
  context: context,
  useSafeArea: true,
  isScrollControlled: true,
  showDragHandle: true,
  sheetAnimationStyle: panelMotion(context),
  builder: (ctx) => SafeArea(
    top: false,
    child: ListView(
      shrinkWrap: true,
      padding: const EdgeInsets.fromLTRB(6, 0, 6, 12),
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
          child: Text(
            '${row['name']} · 选择助手',
            style: Theme.of(ctx).textTheme.titleLarge,
          ),
        ),
        for (final target in targets)
          ListTile(
            leading: _AgentMark(target.program),
            title: Text(_sourceName(target.program)),
            subtitle: Text(
              target.hidden
                  ? '尚未开放'
                  : target.selected.isNotEmpty
                  ? _channelLabel(row, target.selected)
                  : '${target.models.length} 个可选模型',
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
            trailing: const Icon(Icons.chevron_right_rounded),
            onTap: () => Navigator.pop(ctx, target),
          ),
      ],
    ),
  )._whileGrantCurrent(guard),
);

Future<bool?> _confirmGrant(
  BuildContext context,
  ChatModel chat,
  Wire row,
  _GrantTarget target,
  String model,
  bool Function() valid,
) {
  final name = _sourceName(target.program);
  final label = _channelLabel(row, model);
  final change = target.previousId.isEmpty
      ? ''
      : target.previousId != row['id']
      ? '将替换当前默认渠道。'
      : target.selected != model
      ? '将替换当前默认模型。'
      : '';
  return showDialog<bool>(
    context: context,
    animationStyle: panelMotion(context),
    builder: (ctx) => ListenableBuilder(
      listenable: chat,
      builder: (ctx, _) {
        final current = valid();
        final theme = Theme.of(ctx);
        return AlertDialog(
          scrollable: true,
          title: Text(current ? '分配给 $name？' : '账号或会话已变化'),
          content: current
              ? Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(label, style: theme.textTheme.titleMedium),
                    if (model != label)
                      Text(
                        model,
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: theme.colorScheme.onSurfaceVariant,
                        ),
                      ),
                    const SizedBox(height: 12),
                    Text('${change}新对话默认通过「${row['name']}」计费，调用时消耗额度。已有对话不变。'),
                    const SizedBox(height: 8),
                    Text(target.hidden ? '仅开放所选模型，其他助手的权限不变。' : '保留原有可见范围。'),
                  ],
                )
              : const Text('请返回账号页重新选择。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: Text(current ? '取消' : '返回'),
            ),
            if (current)
              FilledButton(
                onPressed: () {
                  if (ctx.mounted &&
                      ModalRoute.of(ctx)?.isCurrent == true &&
                      valid()) {
                    Navigator.pop(ctx, true);
                  }
                },
                child: const Text('确认分配'),
              ),
          ],
        );
      },
    ),
  );
}
