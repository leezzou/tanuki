// 移植自 Magpie 的分段选择、渠道列表和按 Agent 分配模型的交互。
// Copyright (c) 2026 yetone. MIT，许可全文见 APK 的 assets/licenses/Magpie-MIT.txt。
part of 'main.dart';

/// 渠道分配和会话详情共用分段切换，按实际选项数计算滑块宽度。
class _ViewSwitch extends StatelessWidget {
  const _ViewSwitch(this.labels, this.selected, this.onChange);
  final List<String> labels;
  final int selected;
  final ValueChanged<int> onChange;
  @override
  Widget build(BuildContext context) {
    final dark = Theme.of(context).brightness == Brightness.dark;
    final muted = Color(dark ? 0xffa1a1aa : 0xff63636b);
    final motion = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 220);
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: DecoratedBox(
        decoration: BoxDecoration(
          color: dark ? const Color(0x0fffffff) : const Color(0x1008352e),
          borderRadius: BorderRadius.circular(16),
        ),
        child: Padding(
          padding: const EdgeInsets.all(2),
          child: Stack(
            children: [
              if (selected >= 0)
                Positioned.fill(
                  child: AnimatedAlign(
                    duration: motion,
                    curve: const Cubic(.2, .8, .2, 1),
                    alignment: AlignmentDirectional(
                      selected * 2.0 / (labels.length - 1) - 1,
                      0,
                    ),
                    child: FractionallySizedBox(
                      widthFactor: 1 / labels.length,
                      heightFactor: 1,
                      child: DecoratedBox(
                        decoration: BoxDecoration(
                          color: dark ? const Color(0x26ffffff) : Colors.white,
                          borderRadius: BorderRadius.circular(14),
                          boxShadow: [
                            BoxShadow(
                              color: Color(dark ? 0x44000000 : 0x22000000),
                              offset: const Offset(0, 1),
                              blurRadius: 2,
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
              Row(
                children: [
                  for (final (index, label) in labels.indexed)
                    Expanded(
                      child: Semantics(
                        selected: index == selected,
                        child: TextButton(
                          onPressed: () => onChange(index),
                          style: TextButton.styleFrom(
                            minimumSize: const Size(0, 44),
                            padding: const EdgeInsets.symmetric(horizontal: 4),
                            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                            foregroundColor: index == selected
                                ? Theme.of(context).colorScheme.onSurface
                                : muted,
                          ),
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            child: Text(label),
                          ),
                        ),
                      ),
                    ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _AgentBindings extends StatelessWidget {
  const _AgentBindings(
    this.chat,
    this.data,
    this.reload,
    this.add,
    this.chooseDsh,
    this.openView,
  );
  final Future<void> Function() chooseDsh;
  final ValueChanged<_AccountView> openView;
  final ChatModel chat;
  final Wire data;
  final Future<void> Function() reload;
  final ValueChanged<String> add;

  List<Wire> _options(String program) => _agentOptions(data, program);

  // 暂停或撤销可见范围并没有解除绑定。仅显示不可用状态，不透露受限渠道的名称或模型。
  bool _assigned(String program) => records(
    data['profiles'],
  ).any((row) => (row['agents'] as List?)?.contains(program) == true);

  Future<void> _choose(
    BuildContext context,
    String id,
    String name,
    Wire? current, {
    bool clear = false,
  }) async {
    final options = _options(id).map((row) {
      return <String, dynamic>{...row, 'model': _choiceFor(row, id)};
    }).toList();
    // 先在用户自己的账号页处理可见范围与空目录。助手列表只提示入口，不能显示未授权渠道的内容。
    final compatible = data['compatible'] as Map?;
    final offered = options.map((row) => row['id']).toSet();
    final pending = records(data['profiles']).where((row) {
      final allowed = compatible?[row['provider']];
      return (allowed is! List || allowed.contains(id)) &&
          (id == 'CUSTOM' || row['localCustom'] != true) &&
          !offered.contains(row['id']);
    }).toList();
    bool needsAccount(Wire row) =>
        (_isDeepSeek(row) || _isPlan(row)) &&
        row['enabled'] != false &&
        (row['signedIn'] != true ||
            row['available'] == false ||
            _channelModels(row).isEmpty);
    final checkAccount = pending.any(needsAccount);
    final checkAccess = pending.any((row) => !needsAccount(row));
    final source = chat.id;
    final scope = chat.text('agentScope');
    bool currentHost() =>
        context.mounted &&
        chat.id == source &&
        !_computerSession(chat) &&
        scope == chat.text('agentScope');
    final pick = await showModalBottomSheet<(String, String?)>(
      context: context,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      isScrollControlled: true,
      builder: (ctx) => ConstrainedBox(
        constraints: BoxConstraints(
          maxHeight: MediaQuery.sizeOf(ctx).height * .75,
        ),
        child: ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 18),
          children: [
            Text(name, style: Theme.of(ctx).textTheme.titleLarge),
            const SizedBox(height: 6),
            Text(
              '下次新建对话时生效。当前对话继续使用原配置。',
              style: Theme.of(ctx).textTheme.bodySmall,
            ),
            const SizedBox(height: 12),
            if (!clear) ...[
              for (final row in options)
                ListTile(
                  leading: const Icon(Icons.dns_outlined),
                  title: Text(row['name'] as String),
                  subtitle: Text(
                    _needsChoice(row, id)
                        ? '原模型不可用'
                        : _channelLabel(row, row['model'] as String),
                  ),
                  trailing: TextButton(
                    onPressed: () =>
                        Navigator.pop(ctx, (row['id'] as String, 'more')),
                    child: const Text('选模型'),
                  ),
                  selected:
                      current?['id'] == row['id'] && !_needsChoice(row, id),
                  onTap: () => Navigator.pop(ctx, (
                    row['id'] as String,
                    _needsChoice(row, id) ? 'more' : null,
                  )),
                ),
              if ((current?['choices'] as Map?)?[id] is String &&
                  _scopeModels(current!, id).contains(current['model']))
                ListTile(
                  leading: const Icon(Icons.restore_rounded),
                  title: const Text('使用渠道默认模型'),
                  subtitle: Text(
                    _channelLabel(current, current['model'] as String),
                  ),
                  onTap: () =>
                      Navigator.pop(ctx, (current['id'] as String, 'default')),
                ),
              if (id != 'ANTIGRAVITY' && checkAccess)
                ListTile(
                  leading: const Icon(Icons.tune_rounded),
                  title: const Text('设置可用模型'),
                  subtitle: Text('点一个渠道，检查开关和 $name 的可见范围'),
                  onTap: () => Navigator.pop(ctx, ('access', null)),
                ),
              if (id != 'ANTIGRAVITY' && (checkAccount || options.isEmpty))
                ListTile(
                  leading: const Icon(Icons.account_circle_outlined),
                  title: Text(
                    checkAccount
                        ? '检查账号与模型'
                        : pending.isEmpty
                        ? '登录模型账号'
                        : '从账号分配',
                  ),
                  subtitle: Text(
                    checkAccount
                        ? '查看登录状态或刷新模型'
                        : pending.isEmpty
                        ? '使用 DeepSeek 或 ChatGPT 账号'
                        : '打开账号登录，为${name}选择模型',
                  ),
                  onTap: () => Navigator.pop(ctx, ('accounts', null)),
                ),
              if (id == 'ANTIGRAVITY') ...[
                ListTile(
                  leading: const Icon(Icons.visibility_outlined),
                  title: const Text('设置渠道可见范围'),
                  subtitle: const Text('打开一个渠道，单独授权 Antigravity'),
                  onTap: () => Navigator.pop(ctx, ('access', null)),
                ),
                if (data['managedAntigravity'] != true)
                  ListTile(
                    leading: const Icon(Icons.refresh_rounded),
                    title: const Text('检测安装版本'),
                    subtitle: const Text('模型渠道需要豆芽安装的 1.6.4 或更高版本'),
                    onTap: () => Navigator.pop(ctx, ('inspect', null)),
                  ),
              ],
              if (id != 'ANTIGRAVITY' || data['managedAntigravity'] == true)
                ListTile(
                  leading: const Icon(Icons.add_rounded),
                  title: const Text('添加渠道'),
                  onTap: () => Navigator.pop(ctx, ('add', null)),
                ),
            ],
            if (!clear &&
                (id == 'CODEX' || allowsLoginTerminal(id)) &&
                !chat.has('remote'))
              ListTile(
                leading: const Icon(Icons.login_rounded),
                title: Text('登录 $name'),
                subtitle: _assigned(id) ? const Text('登录不会更改已选渠道') : null,
                onTap: () => Navigator.pop(ctx, ('login', null)),
              ),
            if (_assigned(id))
              ListTile(
                leading: const Icon(Icons.link_off_rounded),
                title: Text(
                  requiresModelChannel(id) ? '取消默认渠道' : '恢复 CLI 自带设置',
                ),
                subtitle: requiresModelChannel(id)
                    ? const Text('下次新建对话时重新选择模型')
                    : null,
                onTap: () => Navigator.pop(ctx, ('', null)),
              ),
          ],
        ),
      ),
    );
    if (pick == null || !currentHost()) return;
    if (pick.$1 == 'access' || pick.$1 == 'accounts') {
      openView(
        pick.$1 == 'access' ? _AccountView.channels : _AccountView.signIn,
      );
      return;
    }
    if (pick.$1 == 'inspect') {
      if (!_agentReady(chat)) {
        await chooseAgent(context, chat);
      } else if (await chat.tryAction('agentInventory', const {}) &&
          currentHost()) {
        await reload();
        if (currentHost()) chat.message('检测完成，请重新选择 Antigravity');
      }
      return;
    }
    if (pick.$1 == 'login') {
      await _officialLogin(context, chat, id);
      return;
    }
    if (pick.$1 == 'add') {
      add(id);
      return;
    }
    if (pick.$1 == current?['id'] && pick.$2 == null) return;
    final channel = options.where((row) => row['id'] == pick.$1).firstOrNull;
    final restore = pick.$1.isEmpty;
    if (scope.isEmpty || (!restore && channel?['revision'] is! String)) {
      chat.message('渠道已变更，请刷新后重试');
      return;
    }
    String? model = channel?['model'] as String?;
    if (pick.$2 == 'default') {
      if (pick.$1 != current?['id']) return;
      model = current!['model'] as String;
    } else if (pick.$2 == 'more') {
      if (channel == null) return;
      try {
        chat.message('正在获取模型…');
        final result = await chat.query('hubSavedModels', {
          'profileId': pick.$1,
          'program': id,
          'scope': scope,
          'revision': channel['revision'],
        });
        if (!currentHost()) return;
        chat.message('');
        final catalog = _readCatalog(result);
        if (catalog.models.isEmpty) {
          chat.message(catalog.complete ? '此渠道没有返回模型' : '未获取完整列表，请到渠道中手动添加模型');
          return;
        }
        model = await _selectSavedModel(
          context,
          catalog.models,
          channel,
          name,
          complete: catalog.complete,
        );
        if (model == null || !currentHost()) return;
      } on PlatformException catch (e) {
        chat.message(e.message ?? '读取模型失败');
        return;
      }
    }
    final ok = await chat.tryAction('hubBindAgent', {
      'scope': scope,
      if (restore)
        'useDefault': true
      else ...{
        'revision': channel!['revision'],
        'model': model,
      },
      'program': id,
      'profileId': pick.$1,
    });
    if (ok && context.mounted) {
      await reload();
      if (context.mounted) chat.message('$name 已更新，新对话生效');
    }
  }

  Widget _row(BuildContext context, String id, String name) {
    final theme = Theme.of(context);
    final previous = _options(
      id,
    ).where((p) => (p['agents'] as List?)?.contains(id) ?? false).firstOrNull;
    // 保留旧分配的解除入口，但重选同一渠道也须把当前版本提交给宿主。
    final review = (previous?['reviewDsh'] as List?)?.contains(id) == true;
    final profile = review ? null : previous;
    final assigned = _assigned(id);
    final reselect = profile != null && _needsChoice(profile, id);
    final model = profile == null ? null : _choiceFor(profile, id);
    final isRemote = chat.has('remote');
    return Padding(
      padding: const EdgeInsets.fromLTRB(14, 7, 8, 7),
      child: Row(
        children: [
          if (MediaQuery.sizeOf(context).width >= 355) ...[
            _AgentMark(id),
            const SizedBox(width: 10),
          ],
          Expanded(
            child: InkWell(
              onTap: isRemote
                  ? null
                  : () => _choose(context, id, name, profile),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    name,
                    style: theme.textTheme.titleSmall?.copyWith(
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  const SizedBox(height: 3),
                  Row(
                    children: [
                      if (assigned) ...[
                        _StatusDot(profile != null && !reselect),
                        const SizedBox(width: 6),
                      ],
                      Flexible(
                        child: Text(
                          _shortChannel(
                            profile?['name'] as String? ??
                                (review
                                    ? '恢复后请重选'
                                    : assigned
                                    ? '渠道不可用'
                                    : requiresModelChannel(id)
                                    ? '请选择模型渠道'
                                    : '使用自带设置'),
                          ),
                          semanticsLabel: profile?['name'] as String?,
                          style: theme.textTheme.bodySmall,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(width: 6),
          Expanded(
            child: TextButton(
              style: TextButton.styleFrom(
                padding: const EdgeInsets.symmetric(horizontal: 8),
                foregroundColor: theme.colorScheme.onSurface,
                backgroundColor: theme.colorScheme.surfaceContainer,
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(7),
                ),
              ),
              onPressed: isRemote
                  ? null
                  : () => _choose(context, id, name, profile),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Flexible(
                    child: Text(
                      reselect
                          ? '重新选择模型'
                          : _channelLabel(profile, model ?? '选择渠道'),
                      maxLines: 2,
                      textAlign: TextAlign.center,
                      semanticsLabel: reselect ? '重新选择模型' : model,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  const Icon(Icons.expand_more_rounded, size: 16),
                ],
              ),
            ),
          ),
          const SizedBox(width: 6),
          Semantics(
            label: '$name 渠道',
            child: Switch.adaptive(
              value: assigned,
              onChanged: isRemote
                  ? null
                  : (enable) =>
                        _choose(context, id, name, profile, clear: !enable),
            ),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) => _HubGroup('', [
    if (!chat.has('remote') && _dshInstalled(chat))
      _HubRow(
        _agentGlyph('DSH'),
        'DSH',
        chat.has('cli')
            ? () => chat.action('agent', {'program': 'DSH'})
            : chooseDsh,
        detail: chat.has('cli')
            ? '切回 DSH 后选模'
            : chat.text('modelStatus').isNotEmpty
            ? chat.text('modelStatus')
            : chat.text('currentModel').isEmpty
            ? '选择模型'
            : _modelLabel(chat.text('currentModel')),
      ),
    for (final (id, name, _, _) in _agentPrograms)
      if (id != 'ANTIGRAVITY' || !chat.has('remote')) _row(context, id, name),
    _HubRow(
      Icons.manage_accounts_outlined,
      '安装与登录',
      () => chooseAgent(context, chat),
    ),
  ]);
}

class _StatusDot extends StatelessWidget {
  const _StatusDot(this.configured);
  final bool configured;
  @override
  Widget build(BuildContext context) {
    final dark = Theme.of(context).brightness == Brightness.dark;
    return DecoratedBox(
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        color: configured
            ? Color(dark ? 0xff6fd99b : 0xff189a58)
            : Theme.of(context).colorScheme.outline,
      ),
      child: const SizedBox.square(dimension: 7),
    );
  }
}
