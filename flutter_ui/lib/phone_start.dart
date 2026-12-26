part of 'main.dart';

typedef _PhoneStartTarget = ({
  String scope,
  String host,
  String engine,
  String program,
  String? version,
  int revision,
});

// 空闲首页允许读取本机清单，启动和选模仍由用户确认。
bool _phoneStartIdle(ChatModel chat) {
  if (!_chooseAgentFirst(chat) ||
      !chat.has('localExtensions') ||
      !chat.has('baseReady') ||
      chat.text('agentScope').trim().isEmpty ||
      chat.id.isNotEmpty ||
      chat.input.text.isNotEmpty ||
      chat.history.isNotEmpty ||
      chat.preview != null ||
      chat.canRecover ||
      chat.preparingDraft ||
      chat.text('error').isNotEmpty ||
      chat.text('modelIssue').isNotEmpty ||
      chat.text('agentRuntimeIssue').isNotEmpty ||
      chat.text('stream').isNotEmpty ||
      chat.text('agentMaintenanceBlocked').isNotEmpty ||
      chat.text('codexLogin') == 'pending' ||
      _agentRuntimeIssue(chat) != null ||
      const {
        'busy',
        'creating',
        'live',
        'loading',
        'running',
        'sending',
        'agentBusy',
        'checkingAgents',
        'checkingUpdates',
        'serviceStarting',
        'serviceStopping',
        'serviceFailed',
        'needsGuide',
        'codexInUse',
      }.any(chat.has) ||
      chat.sessions.any(
        (s) =>
            s['live'] == true ||
            s['running'] == true ||
            s['pending'] == true ||
            s['loading'] == true,
      ))
    return false;
  return true;
}

final _inventoryVisits = Expando<(String, String)>();

void _inspectPhoneAfterFrame(BuildContext context, ChatModel chat) {
  final scope = chat.text('agentScope');
  final engine = chat.text('engine');
  final visit = (scope, engine);
  bool available() =>
      _inventoryVisits[chat] != visit &&
      engine.isNotEmpty &&
      chat.text('agentScope') == scope &&
      chat.text('engine') == engine &&
      chat.has('phoneInventory') &&
      chat.rows('agentSetup').isEmpty &&
      _phoneStartIdle(chat);
  if (!available()) return;
  WidgetsBinding.instance.addPostFrameCallback((_) async {
    if (!context.mounted ||
        ModalRoute.of(context)?.isCurrent != true ||
        !available()) {
      return;
    }
    _inventoryVisits[chat] = visit;
    try {
      await chat.query('agentInventory', {'scope': scope, 'engine': engine});
    } catch (_) {
      // 无结果时保留「选择 Agent」。不能因探测失败切换运行方式或反复重试。
    }
  });
}

// 只有宿主已返回完整清单且恰好有一个受管助手时才考虑快捷入口。
_PhoneStartTarget? _phoneStartTarget(ChatModel chat) {
  if (!_phoneStartIdle(chat)) return null;
  final inventory = chat.rows('agentSetup');
  if (inventory.length != _agentPrograms.length ||
      !_agentPrograms.every(
        (p) => inventory.any((row) => row['program'] == p.$1),
      ) ||
      inventory.any(
        (row) =>
            row['invalidInventory'] == true ||
            !const {
              'INSTALLED',
              'MISSING',
              'UNSUPPORTED',
            }.contains(row['state']),
      ))
    return null;
  final row = inventory.where((r) => r['state'] == 'INSTALLED').singleOrNull;
  if (row == null ||
      row['program'] == 'CUSTOM' ||
      row['version'] != null && row['version'] is! String)
    return null;
  return (
    scope: chat.text('agentScope'),
    host: chat.text('host'),
    engine: chat.text('engine'),
    program: row['program'] as String,
    version: row['version'] as String?,
    revision: chat.number('channelRevision'),
  );
}

typedef _PhoneChoice = ({
  String id,
  String revision,
  String editRevision,
  String provider,
  String name,
  String model,
  String label,
});

// 只接受显式分配且仍在授权范围内的默认模型。不从历史、列表首项或 CLI 登录推断。
Future<_PhoneChoice?> _phoneChoice(
  ChatModel chat,
  _PhoneStartTarget target,
) async {
  try {
    final raw = await chat
        .query('hubLaunchOptions', {'scope': target.scope})
        .timeout(const Duration(seconds: 5));
    final data = Wire.from(raw as Map);
    final custom = data['customCli'] as Map;
    if (custom['installed'] != false ||
        custom['error'] != null ||
        custom['enabled'] is! bool)
      return null;
    final program = target.program;
    final profiles = data['profiles'] as List;
    // 已暂停的绑定也算在内，不能误将另一行当作唯一默认。
    final assigned = [
      for (final row in profiles.cast<Map>())
        for (final client in row['agents'] as List)
          if (client == program) row['id'],
    ];
    if (assigned.length != 1 ||
        assigned.single is! String ||
        profiles.where((p) => p['id'] == assigned.single).length != 1)
      return null;
    final channel = _agentOptions(
      data,
      program,
    ).where((p) => p['id'] == assigned.single).singleOrNull;
    if (channel == null ||
        _needsChoice(channel, program) ||
        channel['shared'] != true ||
        channel['enabled'] != true ||
        channel['available'] != true ||
        channel['visible'] is! List ||
        !const [
          'id',
          'revision',
          'editRevision',
          'name',
          'provider',
        ].every((key) => (channel[key] as String).trim().isNotEmpty))
      return null;
    if (channel['account'] == true) {
      if (channel['signedIn'] != true || _usesDshLogin(channel)) return null;
    } else if (channel['account'] != false ||
        channel['hasKey'] != true && channel['noAuth'] != true) {
      return null;
    }
    final access = channel['modelAccess'] as Map;
    if (access.containsKey(program) && access[program] is! List) return null;
    final choices = channel['choices'] as Map;
    final model = choices.containsKey(program)
        ? choices[program]
        : channel['model'];
    if (model is! String ||
        model.trim().isEmpty ||
        channel['models'] is! List ||
        !_scopeModels(channel, program).contains(model))
      return null;
    return (
      id: channel['id'] as String,
      revision: channel['revision'] as String,
      editRevision: channel['editRevision'] as String,
      provider: channel['provider'] as String,
      name: channel['name'] as String,
      model: model,
      label: _channelLabel(channel, model),
    );
  } on PlatformException {
    return null;
  } on MissingPluginException {
    return null;
  } on TimeoutException {
    return null;
  } on TypeError {
    return null;
  }
}

class _PhoneStart extends StatefulWidget {
  const _PhoneStart({
    super.key,
    required this.chat,
    required this.open,
    required this.target,
    required this.fallback,
  });
  final ChatModel chat;
  final ValueChanged<String> open;
  final _PhoneStartTarget target;
  final Widget fallback;

  @override
  State<_PhoneStart> createState() => _PhoneStartState();
}

class _PhoneStartState extends State<_PhoneStart> {
  _PhoneChoice? choice;
  bool starting = false;
  bool changed = false;

  @override
  void initState() {
    super.initState();
    widget.chat.addListener(_observe);
    unawaited(_load());
  }

  void _observe() {
    if (_phoneStartTarget(widget.chat) != widget.target) changed = true;
  }

  @override
  void dispose() {
    widget.chat.removeListener(_observe);
    super.dispose();
  }

  bool get current =>
      mounted &&
      !changed &&
      ModalRoute.of(context)?.isCurrent == true &&
      _phoneStartTarget(widget.chat) == widget.target;

  Future<void> _load() async {
    final result = await _phoneChoice(widget.chat, widget.target);
    if (current && result != null) setState(() => choice = result);
  }

  Future<void> _start(_PhoneChoice shown) async {
    if (starting || !current) return;
    setState(() => starting = true);
    // 即使版本号尚未随下一帧到达，点按后也须复核当前分配和可见范围。
    final fresh = await _phoneChoice(widget.chat, widget.target);
    if (!current) return;
    if (fresh != shown ||
        Scaffold.maybeOf(context)?.isDrawerOpen == true ||
        !await widget.chat.tryAction('agent', {
          'program': widget.target.program,
          'scope': widget.target.scope,
          'profileId': shown.id,
          'revision': shown.revision,
          'model': shown.model,
        })) {
      if (mounted) setState(() => choice = null);
    }
  }

  @override
  Widget build(BuildContext context) {
    final selected = choice;
    if (selected == null || changed) return widget.fallback;
    final program = widget.target.program;
    final theme = Theme.of(context);
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(16),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 380),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              _AgentMark(program),
              const SizedBox(height: 12),
              Text(_sourceName(program), style: theme.textTheme.titleLarge),
              const SizedBox(height: 4),
              Text(
                '${selected.name} · ${selected.label}',
                textAlign: TextAlign.center,
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 20),
              FilledButton.icon(
                onPressed: starting ? null : () => _start(selected),
                icon: const Icon(Icons.add_rounded),
                label: const Text('开始对话'),
              ),
              const SizedBox(height: 8),
              Wrap(
                alignment: WrapAlignment.center,
                children: [
                  TextButton.icon(
                    onPressed: starting ? null : () => widget.open('agents'),
                    icon: const Icon(Icons.swap_horiz_rounded),
                    label: const Text('选择 Agent'),
                  ),
                  TextButton.icon(
                    onPressed: starting ? null : () => widget.open('hosts'),
                    icon: const Icon(Icons.dns_outlined),
                    label: const Text('连接电脑'),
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
