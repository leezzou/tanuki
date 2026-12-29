part of 'main.dart';

Future<void> showAccounts(BuildContext context, ChatModel chat) =>
    _pushHub(context, _accountPage(chat));

Widget _accountPage(ChatModel chat, {_AccountView? initial}) {
  final computer = _accountHost(chat);
  return computer == null
      ? _Accounts(chat, initial: initial)
      : _ComputerAccounts(chat, computer);
}

// 空会话和同名电脑可能共用展示名称。只认进入时的主机与本次连接代次。
Record? _accountHost(ChatModel chat) => _computerSession(chat)
    ? (
        chat.text('agentScope'),
        chat.text('host'),
        chat.has('remote'),
        chat.has('sshOnly'),
        chat.has('relayOnly'),
      )
    : null;

Widget _accountDisconnected() => Scaffold(
  appBar: AppBar(),
  body: const Center(child: Text('连接已更改，请重新打开')),
);

class _ComputerAccounts extends StatelessWidget {
  const _ComputerAccounts(this.chat, this.origin);
  final ChatModel chat;
  final Record origin;

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      bool current() =>
          context.mounted &&
          origin == _accountHost(chat) &&
          ModalRoute.of(context)?.isCurrent == true;
      final ssh = chat.has('sshOnly');
      final relay = chat.has('relayOnly');
      final cli = chat.has('cli');
      final canSwitch = !ssh && !cli && chat.has('online');
      final terminal = _hasSshTerminal(chat) || _hasComputerDshTerminal(chat);
      final target = _pickerOrigin(chat);
      final canChoose =
          !relay &&
          chat.text('agentScope').isNotEmpty &&
          (ssh || chat.has('agentReady') || cli || canSwitch);
      final detected = chat
          .rows('agentSetup')
          .where(
            (row) => row['state'] == 'AVAILABLE' || row['state'] == 'INSTALLED',
          )
          .map((row) => row['program'])
          .toSet();
      final names = [
        for (final (id, name, _, _) in _agentPrograms)
          if (detected.contains(id)) name,
      ];
      final active = cli
          ? chat.text('agent').trim()
          : canSwitch
          ? 'DSH'
          : '';
      final host = chat.text('host').trim();
      return StudioBackdrop(
        child: Scaffold(
          backgroundColor: Colors.transparent,
          appBar: AppBar(
            title: const Text('账号与模型'),
            backgroundColor: Colors.transparent,
            centerTitle: true,
          ),
          body: origin != _accountHost(chat)
              ? const Center(child: Text('连接已更改，请重新打开'))
              : ListView(
                  padding: const EdgeInsets.fromLTRB(16, 6, 16, 20),
                  children: [
                    _HubGroup('当前电脑', [
                      _HubRow(
                        Icons.computer_rounded,
                        host.isEmpty ? '远程主机' : host,
                        null,
                        detail: [
                          if (active.isNotEmpty) active,
                          '使用电脑上的账号和额度',
                        ].join(' · '),
                      ),
                      if (canSwitch)
                        _HubRow(Icons.tune_rounded, '切换模型', () {
                          if (current() &&
                              !chat.has('cli') &&
                              chat.has('online')) {
                            showModelPicker(context, chat);
                          }
                        }, detail: chat.text('currentModel')),
                      if (canChoose)
                        _HubRow(
                          Icons.smart_toy_outlined,
                          '选择电脑助手',
                          () {
                            if (current()) chooseAgent(context, chat);
                          },
                          detail: names.isEmpty
                              ? null
                              : '已检测到 ${names.join('、')}',
                        ),
                      if (terminal)
                        _HubRow(
                          Icons.terminal_rounded,
                          ssh ? '打开电脑终端' : '电脑 DSH 终端',
                          () {
                            if (current() && target == _pickerOrigin(chat))
                              _openComputerTerminal(context, chat);
                          },
                          detail: !ssh && cli
                              ? '切换到 DSH 后登录或配置电脑助手'
                              : '登录或配置电脑上的模型',
                        ),
                      _HubRow(
                        Icons.dns_outlined,
                        relay ? '返回我的电脑' : '管理连接',
                        () {
                          if (current()) chat.action('hosts');
                        },
                      ),
                    ]),
                    if (!relay)
                      _HubGroup('这台手机', [
                        _HubRow(Icons.phone_android_rounded, '手机账号与模型', () {
                          if (current())
                            _pushHub(
                              context,
                              _Accounts(chat, computer: origin),
                            );
                        }, detail: '仅供手机上的助手使用'),
                      ]),
                  ],
                ),
        ),
      );
    },
  );
}

// 空的本机会话也带有 DSH 占位名称。安装或缓存的版本号不能代替用户选择。
bool _idleModelSelection(ChatModel chat) =>
    chat.id.isEmpty &&
    !chat.has('cli') &&
    !chat.has('remote') &&
    !chat.has('relayOnly') &&
    !chat.has('sshOnly') &&
    !chat.has('online');

// 编辑渠道、按 Agent 分配和当前会话选模共用相同的自定义端点限制。
bool _supportsEndpoint(String program, Object? provider, String base) =>
    base.isEmpty ||
    program != 'GOOSE' ||
    const {'openai', 'anthropic', 'magpie'}.contains(provider);

const _channelNames = <String, String>{
  'openai': 'OpenAI 兼容',
  'magpie': 'Magpie 多协议网关',
  'anthropic': 'Anthropic',
  'google': 'Google Gemini',
  'deepseek': 'DeepSeek',
  'openrouter': 'OpenRouter',
  'groq': 'Groq',
  'mistral': 'Mistral',
};

// 普通 SSH 只提供电脑端 CLI。连接手机引擎或电脑 DSH 后才有可切换的主机模型。
bool _computerSession(ChatModel chat) =>
    chat.has('remote') || chat.has('sshOnly') || chat.has('relayOnly');

bool _chooseComputerAgent(ChatModel chat) =>
    chat.has('sshOnly') && !chat.has('cli') && !chat.has('relayOnly');

bool _waitingComputerDsh(ChatModel chat) =>
    _computerSession(chat) &&
    !chat.has('sshOnly') &&
    !chat.has('cli') &&
    !chat.has('online');

enum _ComputerModelAction { terminal, agent, hosts }

enum _AccountView {
  signIn('账号登录'),
  channels('按渠道'),
  agents('按 Agent');

  const _AccountView(this.label);
  final String label;
}

List<String> _accessTargets(Wire row, Iterable<String> ids) => ids
    .where((id) => id != 'ANTIGRAVITY' || row['canGrantAntigravity'] == true)
    .toList();

Future<Wire?> _editVisibility(
  BuildContext context,
  Wire row,
  Iterable<String> ids, {
  _SpecCatalog? specs,
}) => Navigator.of(context).push<Wire>(
  MaterialPageRoute(
    builder: (_) => _ChannelScope(row, _accessTargets(row, ids), specs: specs),
  ),
);

Future<bool> _saveVisibility(
  ChatModel chat,
  String scope,
  Wire row,
  Wire values,
) => chat.tryAction('hubAccess', {
  'profileId': row['id'],
  'access': values,
  'scope': scope,
  'revision': row['editRevision'] ?? row['revision'],
});

class _Accounts extends StatefulWidget {
  const _Accounts(this.chat, {this.initial, this.computer});
  final Record? computer;
  final _AccountView? initial;
  final ChatModel chat;
  @override
  State<_Accounts> createState() => _AccountsState();
}

class _AccountsState extends State<_Accounts> {
  ChatModel get chat => widget.chat;
  bool get _changed => widget.computer != _accountHost(chat);
  _AccountView? _view;
  Wire? data;
  Wire _planState = const {};
  Wire _deepSeekState = const {};
  int _request = 0;
  String? error;
  bool working = false;
  late int _channelRevision;
  final _usageOwner = ValueNotifier<_UsageOwner?>(null);
  // 目录刷新时替换缓存。聊天流式更新不应反复遍历所有助手和完整模型目录。
  final _toolsCache =
      <
        (String, Object?, Object?),
        ({List<_GrantTarget> targets, bool probe, _SpecCatalog? specs})
      >{};

  @override
  void initState() {
    super.initState();
    _view = widget.initial;
    _channelRevision = chat.number('channelRevision');
    chat.addListener(_onChannelApplied);
    _load(checkLinkedAccount: true);
  }

  // 连接恢复早于设置落盘。收到新回执才更新已打开的列表，不轮询或重置用户所在的页签。
  void _onChannelApplied() {
    final owner = _usageOwner.value;
    if (owner != null && owner != _localUsageOwner(chat, owner.request)) {
      _usageOwner.value = null;
    }
    final revision = chat.number('channelRevision');
    if (revision == _channelRevision) return;
    _channelRevision = revision;
    if (!working && !_changed && !_computerSession(chat)) _load();
  }

  @override
  void dispose() {
    chat.removeListener(_onChannelApplied);
    _usageOwner.dispose();
    super.dispose();
  }

  Future<void> _load({bool checkLinkedAccount = false}) async {
    if (_changed) return;
    final request = ++_request;
    _usageOwner.value = null;
    final owner = _localUsageOwner(chat, request);
    try {
      final result = Wire.from(await chat.query('hubProfiles') as Map);
      if (mounted && !_changed && request == _request)
        setState(() {
          _toolsCache.clear();
          data = result;
          if (owner == _localUsageOwner(chat, request))
            _usageOwner.value = owner;
          // 首个账号授权成功后仍留在登录页，直接展示选择助手的入口。
          if (_view == null &&
              !chat.has('remote') &&
              records(data?['profiles']).isEmpty) {
            _view = _AccountView.signIn;
          }
          final plan = result['planState'];
          _planState = plan is Map ? Wire.from(plan) : const {};
          final deepSeek = result['deepSeekState'];
          _deepSeekState = deepSeek is Map ? Wire.from(deepSeek) : const {};
          if (_planState['welcome'] == true ||
              _pendingPlan(_planState) ||
              _pendingPlan(_deepSeekState)) {
            _view = _AccountView.signIn;
          }
          error = null;
        });
      // 手机渠道先可用。只在进入本页且已连接本机 DSH 时补入它的账号目录。
      if (checkLinkedAccount &&
          !_changed &&
          !_computerSession(chat) &&
          mounted &&
          request == _request &&
          result['refreshDshAccount'] == true) {
        try {
          final linked = await chat.query('hubAccountState');
          if (mounted &&
              request == _request &&
              !working &&
              !chat.has('remote') &&
              linked is Map &&
              const {
                'ready',
                'pending',
                'signedIn',
              }.contains(linked['status'])) {
            await _load();
          }
        } on PlatformException {
          // 连接或会话变化只影响这次补充查询，保留本机可用渠道。
        }
      }
    } on PlatformException {
      if (mounted && request == _request)
        setState(() => error = '读取失败，请解锁设备后重试');
    }
  }

  Future<void> _edit([Wire? profile, String? target]) async {
    if (_changed || data == null || working) return;
    final saved = await Navigator.of(context).push<bool>(
      MaterialPageRoute(
        builder: (_) => _ProfileEditor(
          chat,
          data!,
          profile,
          target: target,
          computer: widget.computer,
        ),
      ),
    );
    if (mounted && saved == true) {
      if (_view != _AccountView.agents || target == 'ANTIGRAVITY')
        _view = _AccountView.channels;
      await _load();
    }
  }

  Future<void> _chooseModel({bool forDsh = false}) async {
    await showModelPicker(
      context,
      chat,
      forDsh: forDsh,
      onAccounts: (view) {
        if (mounted) setState(() => _view = view);
      },
    );
    if (mounted) await _load();
  }

  List<String> get clients =>
      (data?['accessClients'] as List?)?.cast<String>() ?? const [];

  PopupMenuItem<String>? _usageItem(Wire row) =>
      _changed || working || error != null
      ? null
      : _usageEntry(context, chat, _usageOwner, row);

  _SpecCatalog? _specs(Wire row) => _changed || working || error != null
      ? null
      : _savedSpecs(context, chat, _usageOwner, row);

  PopupMenuItem<String>? _specItem(Wire row) => _specs(row)?.menu(context);

  bool _busySource(Wire row) =>
      working ||
      (_isDeepSeek(row) && _pendingPlan(_deepSeekState)) ||
      (_isPlan(row) && _pendingPlan(_planState));

  Widget? _channelToggle(Wire row, bool disabled) {
    final owner = _usageOwner.value;
    if (clients.isEmpty ||
        _changed ||
        owner == null ||
        owner != _localUsageOwner(chat, _request) ||
        row['id'] is! String)
      return null;
    final directory = data;
    return Semantics(
      label: '启用${row['name']}',
      child: Switch.adaptive(
        value: row['enabled'] != false,
        onChanged: disabled || _busySource(row) || error != null
            ? null
            : (enabled) {
                if (!mounted ||
                    !identical(data, directory) ||
                    owner != _usageOwner.value ||
                    owner != _localUsageOwner(chat, _request) ||
                    ModalRoute.of(context)?.isCurrent != true)
                  return;
                _access(row, enabled);
              },
      ),
    );
  }

  // 用户添加的无密钥网关只开放可见范围编辑，不走账号和密钥的快捷授权。
  bool _manualAudience(Wire row) =>
      row['noAuth'] == true &&
      row['hasKey'] == false &&
      row['account'] == false &&
      row['shared'] == true &&
      row['enabled'] == true &&
      row['available'] == true &&
      row['visible'] is List &&
      clients.isNotEmpty &&
      !_computerSession(chat) &&
      chat.desktop.isEmpty;

  Widget? _channelTools(Wire row, bool disabled) {
    final directory = data;
    final owner = _usageOwner.value;
    if (directory == null ||
        owner == null ||
        error != null ||
        _changed ||
        owner != _localUsageOwner(chat, _request) ||
        row['id'] is! String)
      return null;
    final key = (row['id'] as String, row['revision'], row['editRevision']);
    // 模型详情还绑定当前会话。会话有变化时重新取这条渠道的目录。
    if (_toolsCache[key]?.specs?.current() == false) _toolsCache.remove(key);
    final (:targets, :probe, :specs) = _toolsCache.putIfAbsent(
      key,
      () => (
        targets: _grantTargets(directory, row),
        probe: _probeTargets(row).isNotEmpty,
        specs: _savedSpecs(context, chat, _usageOwner, row),
      ),
    );
    final locked = disabled || _busySource(row);
    final usage = _usageAction(context, chat, _usageOwner, row);
    final assigned = (row['agents'] as List? ?? const [])
        .whereType<String>()
        .where(clients.contains)
        .toSet();
    final manual = _manualAudience(row);
    if (targets.isEmpty &&
        !manual &&
        assigned.isEmpty &&
        !probe &&
        specs == null &&
        usage == null)
      return null;
    bool current() =>
        mounted &&
        !_busySource(row) &&
        !_changed &&
        identical(data, directory) &&
        owner == _usageOwner.value &&
        owner == _localUsageOwner(chat, _request) &&
        ModalRoute.of(context)?.isCurrent == true;
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final actions = <Widget>[
      if (specs != null)
        TextButton(
          onPressed: locked ? null : () => specs.open(context),
          child: const Text('模型'),
        ),
      if (usage != null)
        TextButton(onPressed: locked ? null : usage, child: const Text('用量')),
      if (probe)
        TextButton(
          onPressed: locked
              ? null
              : () {
                  if (current()) _change('test', row);
                },
          child: const Text('测试'),
        ),
      if (targets.isNotEmpty || manual)
        FilledButton.tonal(
          style: FilledButton.styleFrom(
            padding: const EdgeInsets.symmetric(horizontal: 12),
          ),
          onPressed: locked
              ? null
              : () {
                  if (!current()) return;
                  if (manual) {
                    _access(row);
                  } else {
                    _grant(directory, row, targets);
                  }
                },
          child: Text(manual ? '选择助手' : '分配给助手'),
        ),
    ];
    // 只为原本就可用、已经分配的助手提供直接换模。隐藏的分配不泄露原模型。
    Widget assignment(String id) {
      final target = targets.where((item) => item.program == id).singleOrNull;
      final canUse =
          _canChoose(row, id) &&
          (row['account'] != true || row['signedIn'] == true) &&
          (row['reviewDsh'] as List?)?.contains(id) != true;
      final model = canUse ? _choiceFor(row, id) : '';
      final change =
          canUse &&
          target != null &&
          !target.hidden &&
          target.previousId == row['id'];
      final label = !canUse
          ? '暂不可用'
          : model.isEmpty
          ? '待选模型'
          : _usageName(_channelLabel(row, model), _usageName(model, '已选模型'));
      final text = '${_sourceName(id)} · $label';
      return InkWell(
        borderRadius: BorderRadius.circular(12),
        onTap: locked || !change
            ? null
            : () {
                if (current())
                  _grant(directory, row, targets, selected: target);
              },
        child: ConstrainedBox(
          constraints: BoxConstraints(minHeight: change ? 48 : 32),
          child: Row(
            children: [
              Text('默认', style: theme.textTheme.bodySmall),
              const SizedBox(width: 12),
              Expanded(
                child: Text(
                  text,
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: theme.textTheme.labelLarge?.copyWith(
                    color: !locked && change
                        ? colors.primary
                        : colors.onSurfaceVariant,
                  ),
                ),
              ),
              if (change)
                Icon(
                  Icons.swap_horiz_rounded,
                  size: 19,
                  color: colors.onSurfaceVariant,
                ),
            ],
          ),
        ),
      );
    }

    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 0, 12, 6),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          for (final id in assigned) assignment(id),
          if (actions.isNotEmpty)
            TextButtonTheme(
              data: TextButtonThemeData(
                style: TextButton.styleFrom(
                  minimumSize: const Size(48, 48),
                  padding: const EdgeInsets.symmetric(horizontal: 6),
                ),
              ),
              child: Wrap(
                alignment: WrapAlignment.end,
                crossAxisAlignment: WrapCrossAlignment.center,
                spacing: 4,
                children: actions,
              ),
            ),
        ],
      ),
    );
  }

  Widget _addSource({
    required bool remote,
    required bool login,
    required bool enabled,
  }) {
    final scale = MediaQuery.textScalerOf(context).scale(14);
    final stacked = MediaQuery.sizeOf(context).width < 240 + scale * 5;
    final style = FilledButton.styleFrom(
      padding: const EdgeInsets.symmetric(horizontal: 6),
      minimumSize: const Size.fromHeight(48),
    );
    final key = (login && !remote ? FilledButton.tonalIcon : FilledButton.icon)(
      onPressed: enabled ? () => _edit() : null,
      icon: const Icon(Icons.key_rounded, size: 19),
      label: const Text('填写 API Key'),
      style: style,
    );
    if (remote) return key;
    final signIn = Semantics(
      selected: login,
      child: (login ? FilledButton.icon : FilledButton.tonalIcon)(
        onPressed: working
            ? null
            : () => setState(() => _view = _AccountView.signIn),
        icon: const Icon(Icons.person_add_alt_rounded, size: 19),
        label: const Text('账号登录'),
        style: style,
      ),
    );
    if (stacked)
      return Column(children: [signIn, const SizedBox(height: 8), key]);
    return Row(
      children: [
        Expanded(child: signIn),
        const SizedBox(width: 10),
        Expanded(child: key),
      ],
    );
  }

  Future<void> _grant(
    Wire directory,
    Wire row,
    List<_GrantTarget> targets, {
    _GrantTarget? selected,
  }) async {
    final route = ModalRoute.of(context);
    final owner = _usageOwner.value;
    final scope = chat.text('agentScope');
    final source = chat.id;
    bool current() =>
        mounted &&
        !_busySource(row) &&
        !_changed &&
        identical(data, directory) &&
        owner != null &&
        owner == _usageOwner.value &&
        owner == _localUsageOwner(chat, _request) &&
        chat.id == source;
    bool foreground() => current() && route?.isCurrent == true;
    if (!foreground()) return;
    final guard = (chat: chat, current: current);
    if (selected != null &&
        (!targets.contains(selected) ||
            selected.hidden ||
            selected.previousId != row['id']))
      return;
    final target =
        selected ?? await _chooseGrantTarget(context, row, targets, guard);
    if (!mounted || target == null || !foreground()) return;
    final name = _sourceName(target.program);
    final model = await _selectSavedModel(
      context,
      target.models,
      row,
      name,
      selectedModel: target.selected,
      grant: guard,
    );
    if (!mounted || model == null || !foreground()) return;
    final yes = await _confirmGrant(context, chat, row, target, model, current);
    if (yes != true || !foreground()) return;

    // 授权和默认选择必须由同一条宿主请求提交，失败后不能留下半次授权。
    setState(() => working = true);
    try {
      final ok = await chat.tryAction('hubGrantModel', {
        'scope': scope,
        'profileId': row['id'],
        'revision': row['revision'],
        'editRevision': row['editRevision'],
        'program': target.program,
        'model': model,
        'previousId': target.previousId,
        'previousEditRevision': target.previousEditRevision,
        'confirmed': true,
      });
      if (!mounted || _changed || chat.text('agentScope') != scope) return;
      if (ok && chat.desktop.isEmpty && chat.id == source)
        chat.confirmed(
          '$name 新对话将使用 ${row['name']} · ${_channelLabel(row, model)}',
        );
      await _load();
    } finally {
      if (mounted) setState(() => working = false);
    }
  }

  Future<void> _access(Wire row, [bool? enabled]) async {
    if (working ||
        _changed ||
        _computerSession(chat) ||
        chat.desktop.isNotEmpty)
      return;
    final scope = chat.text('agentScope');
    final owner = _usageOwner.value;
    final directory = data;
    bool current() =>
        owner != null &&
        owner == _usageOwner.value &&
        owner == _localUsageOwner(chat, _request) &&
        identical(directory, data) &&
        !working &&
        error == null;
    if (!current()) return;
    final values = enabled == null
        ? await _editVisibility(context, row, clients, specs: _specs(row))
        : <String, dynamic>{'enabled': enabled};
    if (!mounted ||
        values == null ||
        _changed ||
        _computerSession(chat) ||
        chat.desktop.isNotEmpty ||
        scope != chat.text('agentScope'))
      return;
    // 保存前再次确认打开编辑器时的目录仍有效。切回同一主机也不能复活旧授权。
    if (!current()) {
      chat.message('渠道已变更，请重新选择助手和模型');
      if (_usageOwner.value == null && !working) await _load();
      return;
    }
    setState(() => working = true);
    try {
      final saved = await _saveVisibility(chat, scope, row, values);
      if (!mounted) return;
      if (saved)
        chat.confirmed(
          enabled == null
              ? '已更新可见范围'
              : enabled
              ? '渠道已启用'
              : '渠道已暂停',
        );
      await _load();
    } finally {
      if (mounted) setState(() => working = false);
    }
  }

  Future<void> _openChannel(Wire row) async {
    if (working || _changed || _computerSession(chat)) return;
    final deepSeek = _isDeepSeek(row);
    if (deepSeek || _isPlan(row)) {
      if (row['signedIn'] != true) return _change('plan', row);
      if (row['enabled'] != false && row['available'] == false) {
        // 渠道行上的刷新只查询点选的账号，不触发新授权，也不替用户改变可见范围。
        if (_pendingPlan(deepSeek ? _deepSeekState : _planState)) return;
        setState(() => working = true);
        try {
          final result = await chat.query(
            deepSeek ? 'hubDeepSeekRefresh' : 'hubPlanRefresh',
            {'profileId': row['id']},
          );
          if (!mounted || _changed) return;
          if (result is! Map) throw PlatformException(code: 'account_refresh');
          await _load();
        } on PlatformException {
          if (mounted && !_changed) {
            chat.message('暂时无法获取模型，点击该账号重试');
            await _load();
          }
        } finally {
          if (mounted) setState(() => working = false);
        }
        return;
      }
      if (clients.isEmpty) return _change('plan', row);
    }
    return clients.isEmpty ? _edit(row) : _access(row);
  }

  Future<void> _change(String method, Wire row) async {
    if (method == 'plan') {
      setState(() => _view = _AccountView.signIn);
      await _load();
      return;
    }
    if (method == 'scope') return _access(row);
    if (method == 'edit') return _edit(row);
    if (method == 'test') {
      if (working || _changed || _computerSession(chat)) return;
      final targets = _probeTargets(row);
      if (targets.isEmpty || chat.text('agentScope').isEmpty) return;
      await showDialog<void>(
        context: context,
        barrierDismissible: false,
        builder: (_) => _TestModelDialog(chat, row, targets),
      );
      return;
    }

    if (working) return;
    final remove = method == 'hubDelete';
    final sync = method == 'hubApplyDsh';
    final source = chat.id;
    final origin = _pickerOrigin(chat);
    final scope = chat.text('agentScope');
    final pin = sync
        ? _dshSelection(row, scope, _choiceFor(row, 'DSH'))
        : _channelEdit(row, scope);
    if (pin == null) {
      chat.message('渠道已变更，请重新选择模型');
      return;
    }
    final approved = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        scrollable: true,
        title: Text(
          remove
              ? '删除渠道？'
              : sync
              ? '应用到本机 DSH？'
              : '从本机 DSH 移除？',
        ),
        content: Text(
          remove
              ? '删除后使用此渠道的对话需要重新选择模型。'
              : sync
              ? '将「${row['name']}」的地址、模型 ${pin['model']}${row['noAuth'] == true ? '' : ' 和凭据'}写入本机 DSH，并在${source.isEmpty ? '新对话' : '当前对话'}中使用。'
              : '移除这条渠道${row['noAuth'] == true ? '' : '及关联凭据'}。可在豆芽中继续使用。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: Text(
              remove
                  ? '删除'
                  : sync
                  ? '应用'
                  : '移除',
            ),
          ),
        ],
      ),
    );
    if (!mounted || approved != true) return;
    setState(() => working = true);
    try {
      if (sync) {
        if (_pickerOrigin(chat) != origin ||
            !chat.has('online') ||
            chat.has('remote') ||
            chat.has('cli'))
          return;
        if (!await _openFirstSession(chat) ||
            !mounted ||
            scope != chat.text('agentScope'))
          return;
      }
      if (!sync &&
          (_pickerOrigin(chat) != origin ||
              chat.has('remote') ||
              chat.has('sshOnly') ||
              chat.has('relayOnly'))) {
        chat.message('主机或会话已变化，请重新核对渠道');
        return;
      }
      final ok = await chat.tryAction(method, pin);
      if (!mounted) return;
      await _load();
      if (ok && mounted)
        chat.confirmed(
          remove
              ? '已删除'
              : sync
              ? '已同步到本机 DSH'
              : '已从 DSH 移除',
        );
    } finally {
      if (mounted) setState(() => working = false);
    }
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      if (_changed) return _accountDisconnected();
      final rows = records(data?['profiles']);
      final remote = _computerSession(chat);
      final online = chat.has('online') && !remote;
      const views = [_AccountView.channels, _AccountView.agents];
      final fallback = remote || rows.isNotEmpty
          ? _AccountView.channels
          : _AccountView.signIn;
      final view = _view ?? fallback;
      final enabled = data != null && !working;
      final theme = Theme.of(context);
      final idle = _idleModelSelection(chat);
      final current = idle ? '' : chat.text('currentModel');
      final target = idle
          ? '按 Agent 分配'
          : chat.text('agent').isEmpty
          ? 'DSH'
          : chat.text('agent');
      return StudioBackdrop(
        child: Scaffold(
          backgroundColor: Colors.transparent,
          appBar: AppBar(
            title: Text(remote ? '手机账号与模型' : '账号与模型'),
            backgroundColor: Colors.transparent,
            centerTitle: true,
            actions: [
              if (!remote && rows.isNotEmpty)
                IconButton(
                  tooltip: '渠道关联图',
                  icon: const Icon(Icons.hub_outlined),
                  onPressed: () async {
                    final edit = await showModalBottomSheet<Wire>(
                      context: context,
                      showDragHandle: true,
                      isScrollControlled: true,
                      sheetAnimationStyle: panelMotion(context),
                      builder: (sheet) => ConstrainedBox(
                        constraints: BoxConstraints(
                          maxHeight: MediaQuery.sizeOf(context).height * .78,
                        ),
                        child: SingleChildScrollView(
                          padding: const EdgeInsets.symmetric(horizontal: 16),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Text('渠道关联图', style: theme.textTheme.titleMedium),
                              const SizedBox(height: 16),
                              AgentRoutes(
                                profiles: rows,
                                onEdit: (row) => Navigator.pop(sheet, row),
                                onAgents: () {
                                  Navigator.pop(sheet);
                                  setState(() => _view = _AccountView.agents);
                                },
                              ),
                            ],
                          ),
                        ),
                      ),
                    );
                    if (edit != null && mounted) {
                      if (edit['account'] == true) {
                        await _access(edit);
                      } else {
                        await _edit(edit);
                      }
                    }
                  },
                ),
            ],
          ),
          body: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 620),
              child: ListView(
                padding: const EdgeInsets.fromLTRB(16, 6, 16, 24),
                children: [
                  if (working) const LinearProgressIndicator(),
                  if (!remote)
                    _HubGroup('', [
                      _HubRow(
                        Icons.tune_rounded,
                        '切换模型',
                        _chooseModel,
                        detail: [
                          target,
                          _hostLabel(chat),
                          if (!idle && chat.text('modelStatus').isNotEmpty)
                            chat.text('modelStatus')
                          else if (current.isNotEmpty)
                            _modelLabel(current),
                        ].join(' · '),
                      ),
                    ]),
                  _addSource(
                    remote: remote,
                    login: view == _AccountView.signIn,
                    enabled: enabled,
                  ),
                  const SizedBox(height: 16),
                  if (remote)
                    const Padding(
                      padding: EdgeInsets.only(bottom: 16),
                      child: Text('仅供手机上的助手使用。'),
                    ),
                  if (error != null)
                    _HubRow(Icons.refresh_rounded, error!, _load)
                  else if (data == null)
                    const Center(child: CircularProgressIndicator())
                  else if (remote) ...[
                    if (rows.isNotEmpty)
                      _HubGroup('手机渠道', [
                        for (final row in rows)
                          _HubRow(
                            row['account'] == true
                                ? Icons.account_circle_outlined
                                : Icons.key_outlined,
                            row['name'] as String,
                            working ||
                                    row['account'] == true ||
                                    row['linked'] == true
                                ? null
                                : () => _edit(row),
                            detail:
                                row['account'] == true || row['linked'] == true
                                ? '切回手机后管理'
                                : '编辑手机渠道',
                          ),
                      ]),
                  ] else ...[
                    _ViewSwitch(
                      views.map((v) => v.label).toList(),
                      views.indexOf(view),
                      (v) => setState(() => _view = views[v]),
                    ),
                    if (view == _AccountView.agents)
                      _AgentBindings(
                        chat,
                        data!,
                        _load,
                        (agent) => _edit(null, agent),
                        () => _chooseModel(forDsh: true),
                        (target) => setState(() => _view = target),
                      )
                    else if (view == _AccountView.channels && rows.isEmpty)
                      _HubGroup('', [
                        _HubRow(
                          Icons.add_rounded,
                          '添加模型渠道',
                          enabled ? () => _edit() : null,
                          detail: 'OpenAI、DeepSeek、Magpie 等',
                        ),
                      ])
                    else if (view == _AccountView.channels)
                      _HubGroup('', [
                        for (final row in rows)
                          _HubRow(
                            row['account'] == true
                                ? Icons.account_circle_outlined
                                : Icons.key_outlined,
                            row['name'] as String,
                            working ? null : () => _openChannel(row),
                            actions: _channelTools(row, false),
                            detail: [
                              if (row['awaitingDsh'] == true) '待同步 DSH',
                              if (row['enabled'] == false)
                                '已暂停'
                              else if (row['available'] == false)
                                row['issue'] as String? ?? '暂不可用'
                              else if (clients.isNotEmpty) ...[
                                '${_channelModels(row).length} 个模型',
                                if (!remote &&
                                    !_isDeepSeek(row) &&
                                    row['hasKey'] != true &&
                                    (_needsAudience(row) ||
                                        (row['account'] != true &&
                                            row['visible'] is List &&
                                            (row['visible'] as List).isEmpty)))
                                  _manualAudience(row) ? '未选助手' : '点此选择助手'
                                else if ((row['agents'] as List?)?.isEmpty ==
                                        true &&
                                    row['shared'] == true)
                                  '未设默认'
                                else
                                  '${clients.where((id) => _canChoose(row, id)).length} 个助手可见',
                              ] else ...[
                                _modelLabel(row['model'] as String),
                                if (row['linked'] == true) 'DSH',
                                for (final (id, name, _, _) in _agentPrograms)
                                  if ((row['agents'] as List?)?.contains(id) ==
                                      true)
                                    name,
                              ],
                            ].join(' · '),
                            end: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                if (_channelToggle(row, false)
                                    case final toggle?)
                                  toggle
                                else
                                  _StatusDot(
                                    row['hasKey'] == true ||
                                        row['noAuth'] == true,
                                  ),
                                PopupMenuButton<String>(
                                  enabled: !working,
                                  tooltip: '渠道操作',
                                  onSelected: (v) => _change(v, row),
                                  itemBuilder: (_) => [
                                    if (!remote &&
                                        chat.text('agentScope').isNotEmpty &&
                                        _probeTargets(row).isNotEmpty)
                                      const PopupMenuItem(
                                        value: 'test',
                                        child: Text('测试模型'),
                                      ),
                                    if (_specItem(row) case final item?) item,
                                    if (_usageItem(row) case final item?) item,
                                    if (clients.isNotEmpty && !remote)
                                      const PopupMenuItem(
                                        value: 'scope',
                                        child: Text('可见范围'),
                                      ),
                                    if ((_isPlan(row) || _isDeepSeek(row)) &&
                                        !remote)
                                      PopupMenuItem(
                                        value: 'plan',
                                        child: Text(
                                          _isDeepSeek(row)
                                              ? '管理 DeepSeek 账号'
                                              : '管理 ChatGPT 账号',
                                        ),
                                      ),
                                    if (row['account'] != true) ...[
                                      const PopupMenuItem(
                                        value: 'edit',
                                        child: Text('编辑渠道'),
                                      ),
                                      PopupMenuItem(
                                        value: 'hubApplyDsh',
                                        enabled:
                                            online &&
                                            !chat.has('cli') &&
                                            _canChoose(row, 'DSH') &&
                                            (row['hasKey'] == true ||
                                                row['noAuth'] == true),
                                        child: const Text('应用到本机 DSH'),
                                      ),
                                      if (row['linked'] == true)
                                        PopupMenuItem(
                                          value: 'hubRemoveDsh',
                                          enabled: online,
                                          child: const Text('从本机 DSH 移除'),
                                        ),
                                      PopupMenuItem(
                                        value: 'hubDelete',
                                        enabled: row['linked'] != true,
                                        child: Text(
                                          row['linked'] == true
                                              ? '请先从 DSH 移除'
                                              : '删除渠道',
                                        ),
                                      ),
                                    ],
                                  ],
                                ),
                              ],
                            ),
                          ),
                      ]),
                  ],
                  if (!remote &&
                      ((data != null && view == _AccountView.signIn) ||
                          error != null))
                    _HubGroup('', [
                      for (final row in rows.where(
                        (r) =>
                            r['provider'] == 'deepseek-account' &&
                            r['signedIn'] == true,
                      ))
                        _HubRow(
                          Icons.account_circle_outlined,
                          '已登录 DeepSeek',
                          () async {
                            final target = chat.has('cli')
                                ? chat.text('program')
                                : 'DSH';
                            if (!_canChoose(row, target)) return _access(row);
                            await showModelPicker(
                              context,
                              chat,
                              profileId: row['id'] as String,
                              forDsh: !chat.has('cli'),
                            );
                            if (mounted) await _load();
                          },
                          detail:
                              '来自本机 DSH · ${_channelModels(row).length} 个模型',
                        ),
                      _AccountControls(
                        chat,
                        rows.where(_isDeepSeek).toList(),
                        _deepSeekState,
                        _load,
                        (row) => _access(row),
                        deepSeek: true,
                        tools: _channelTools,
                        toggle: _channelToggle,
                        specItem: _specItem,
                        usageItem: _usageItem,
                      ),
                      if (data != null)
                        _AccountControls(
                          chat,
                          rows.where(_isPlan).toList(),
                          _planState,
                          _load,
                          (row) => _access(row),
                          tools: _channelTools,
                          toggle: _channelToggle,
                          specItem: _specItem,
                          usageItem: _usageItem,
                        ),
                    ]),
                  if (!remote && data != null && view == _AccountView.signIn)
                    _HubGroup('', [
                      ExpansionTile(
                        shape: const Border(),
                        collapsedShape: const Border(),
                        leading: const Icon(Icons.terminal_rounded),
                        title: const Text('CLI 专用登录'),
                        children: [
                          _HubRow(
                            Icons.account_circle_outlined,
                            '仅登录 Codex',
                            () => showCodexLogin(context, chat),
                            detail: switch (chat.text('codexLogin')) {
                              'pending' => '正在等待授权',
                              'success' => '已登录 ChatGPT',
                              _ => '使用官方 CLI 设备码',
                            },
                          ),
                          if (!_agentReady(chat))
                            _HubRow(
                              Icons.login_rounded,
                              '其他 CLI 登录',
                              () => _pushHub(context, _RuntimePage(chat)),
                              detail: '先准备本机环境',
                            )
                          else
                            for (final (id, label, _, _) in _agentPrograms)
                              if (allowsLoginTerminal(id))
                                _HubRow(
                                  _agentGlyph(id),
                                  '登录 $label',
                                  () => _officialLogin(context, chat, id),
                                ),
                        ],
                      ),
                    ]),
                ],
              ),
            ),
          ),
        ),
      );
    },
  );
}

class _ProfileEditor extends StatefulWidget {
  const _ProfileEditor(
    this.chat,
    this.data,
    this.profile, {
    this.target,
    this.computer,
  });
  final Record? computer;
  final String? target;
  final ChatModel chat;
  final Wire data;
  final Wire? profile;
  @override
  State<_ProfileEditor> createState() => _ProfileEditorState();
}

class _ProfileEditorState extends State<_ProfileEditor>
    with WidgetsBindingObserver {
  late final name = TextEditingController(
    text: widget.profile?['name'] as String?,
  );
  late String _listedDefault = widget.profile?['model'] as String? ?? '';
  late final model = TextEditingController(text: _listedDefault);
  late final extras = <String>{
    if (widget.profile != null) ..._channelModels(widget.profile!),
  }..remove(_listedDefault);
  Set<String> get selectedModels {
    final id = model.text.trim();
    // 输入已有 ID 只切换默认模型。输入新 ID 则替换原默认，不记录输入过程中的片段。
    return {
      if (id.isNotEmpty) id,
      if (extras.contains(id) && _listedDefault.isNotEmpty) _listedDefault,
      ...extras,
    };
  }

  void _clearList() {
    // 更换服务时旧模型限制失效。要求重新选择助手，不能把限量授权扩大为全部模型。
    if (_creating && _limits.isNotEmpty) assigned.removeAll(_limits.keys);
    _limits.clear();
    extras.clear();
    _listedDefault = '';
    model.clear();
  }

  void _useList(List<String> ids) {
    if (ids.isEmpty) return;
    setState(() {
      _listedDefault = ids.first;
      model.text = _listedDefault;
      extras
        ..clear()
        ..addAll(ids.skip(1));
    });
  }

  late final base = TextEditingController(
    text: widget.profile?['baseUrl'] as String?,
  );
  final secret = TextEditingController();
  // 从具体 Agent 进入时仅列出它能使用的协议，避免保存后才发现所选 Agent 不可用。
  late final providers = _channelNames.entries.where((item) {
    final target = widget.target;
    return target == null ||
        ((widget.data['compatible'] as Map?)?[item.key] as List?)?.contains(
              target,
            ) ==
            true;
  }).toList();
  late String provider =
      widget.profile?['provider'] as String? ?? _defaultProvider();
  String _defaultProvider() {
    final preferred = switch (widget.target) {
      'CLAUDE' => 'anthropic',
      'GEMINI' => 'google',
      _ => 'openai',
    };
    return providers.any((item) => item.key == preferred)
        ? preferred
        : providers.firstOrNull?.key ?? 'openai';
  }

  late bool noAuth = widget.profile?['noAuth'] == true;
  bool clear = false, working = false;
  late bool useDsh =
      widget.target == null &&
      _dshInstalled(widget.chat) &&
      !widget.chat.has('cli') &&
      !_computerSession(widget.chat) &&
      widget.profile?['linked'] == true;
  bool get canDsh =>
      (_dshInstalled(widget.chat) || widget.profile?['linked'] == true) &&
      !_computerSession(widget.chat) &&
      !widget.chat.has('cli') &&
      (widget.profile == null || _canChoose(widget.profile!, 'DSH'));
  bool get _creating => widget.profile == null;
  late bool _useForNewChats =
      widget.target != null && widget.target != 'ANTIGRAVITY';
  final _limits = <String, List<String>>{};
  List<String> get _granted => assigned.where(allowed.contains).toList();
  Map<String, List<String>> get _activeLimits {
    final models = selectedModels.toSet();
    return {
      for (final id in _granted)
        if (_limits[id] case final ids?)
          id: ids.where(models.contains).toList(),
    };
  }

  Future<void> _restrict() async {
    final grants = _granted;
    if (grants.isEmpty || selectedModels.isEmpty) return;
    FocusManager.instance.primaryFocus?.unfocus();
    if (reveal) setState(() => reveal = false);
    final row = <String, dynamic>{
      'name': name.text.trim().isEmpty
          ? _channelNames[provider]!
          : name.text.trim(),
      'models': selectedModels.toList(),
      'modelAccess': _activeLimits,
      'visible': grants,
    };
    final result = await Navigator.of(
      context,
    ).push<Wire>(MaterialPageRoute(builder: (_) => _ChannelScope(row, grants)));
    if (!mounted || result == null) return;
    final active = (result['visible'] as List).cast<String>().toSet();
    final limits = result['modelAccess'] as Map;
    setState(() {
      for (final id in grants) {
        if (!active.contains(id)) assigned.remove(id);
        if (limits[id] case final List models when active.contains(id)) {
          _limits[id] = models.cast<String>();
        } else {
          _limits.remove(id);
        }
      }
    });
  }

  late final assigned = <String>{
    if (widget.target case final String target when target != 'ANTIGRAVITY')
      target,
    ...?(widget.profile?['agents'] as List?)?.cast<String>(),
  };
  List<String> get allowed =>
      ((widget.data['compatible'] as Map)[provider] as List)
          .cast<String>()
          .where(
            (agent) =>
                agent != 'ANTIGRAVITY' &&
                (widget.data['accessClients'] != null ||
                    _supportsEndpoint(agent, provider, base.text.trim())) &&
                (widget.profile == null || _canChoose(widget.profile!, agent)),
          )
          .toList();
  @override
  void dispose() {
    widget.chat.removeListener(_checkHost);
    WidgetsBinding.instance.removeObserver(this);
    _cancelLookup();
    modelFocus.dispose();
    secretFocus.dispose();
    for (final c in [name, model, base, secret]) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> _submit({bool discover = false}) async {
    if (working) return;
    if (reveal) setState(() => reveal = false);
    final chat = widget.chat;
    if (_changed) return;
    if (widget.target != null &&
        assigned.contains(widget.target) &&
        !allowed.contains(widget.target)) {
      chat.message('${_sourceName(widget.target!)} 不支持此地址，请改用兼容的协议');
      return;
    }
    if (provider == 'magpie' && base.text.trim().isEmpty) {
      chat.message('请填写手机可访问的 Magpie 地址');
      return;
    }
    if (!discover &&
        widget.profile?['linked'] == true &&
        (widget.profile?['provider'] != provider ||
            widget.profile?['baseUrl'] != base.text.trim())) {
      chat.message('更换地址或协议前请先从 DSH 移除该渠道，或新增独立渠道');
      return;
    }
    if (!discover &&
        widget.profile?['linked'] == true &&
        (!canDsh || !useDsh) &&
        (clear ||
            noAuth != widget.profile?['noAuth'] ||
            secret.text.trim().isNotEmpty ||
            widget.profile?['provider'] != provider ||
            widget.profile?['baseUrl'] != base.text.trim())) {
      chat.message('此渠道已同步。请同时更新本机 DSH，或先从渠道菜单移除 DSH 配置');
      return;
    }
    // 官方公开目录允许先查模型。保存受管渠道时必须有密钥，或明确选择无鉴权网关。
    if (!noAuth && secret.text.trim().isEmpty) {
      final retained = !clear && widget.profile?['hasKey'] == true;
      final changed =
          retained &&
          (widget.profile?['provider'] != provider ||
              widget.profile?['baseUrl'] != base.text.trim());
      if (changed || !retained && (!discover || base.text.trim().isNotEmpty)) {
        setState(() {
          _keyIssue = changed
              ? '更改供应商或地址后，请重新填写 API Key'
              : base.text.trim().isEmpty
              ? '请填写 API Key'
              : '请填写 API Key 或选择无鉴权网关';
        });
        secretFocus.requestFocus();
        return;
      }
    }
    if (!discover && model.text.trim().isEmpty) {
      modelFocus.requestFocus();
      chat.message('请填写模型 ID');
      return;
    }
    final limits = _activeLimits;
    if (!discover &&
        _creating &&
        limits.values.any((values) => values.isEmpty)) {
      chat.message('可用模型已变化，请重新选择每个助手可用的模型');
      return;
    }
    final lookup = discover ? (++_nextLookup).toString() : null;
    final data = {
      if (discover) 'lookup': lookup,
      if (!discover && _catalogLookup != null) 'catalogLookup': _catalogLookup,
      if (!discover) 'useDsh': canDsh && useDsh,
      'profile': {
        if (widget.profile != null) ...{
          'id': widget.profile!['id'],
          'revision':
              widget.profile!['editRevision'] ?? widget.profile!['revision'],
        },
        if (!discover && _creating) ...{
          'visible': [..._granted, if (canDsh && useDsh) 'DSH'],
          'modelAccess': limits,
        },
        'name': name.text.trim().isEmpty
            ? _channelNames[provider]
            : name.text.trim(),
        'provider': provider,
        'model': model.text.trim(),
        'models': selectedModels.toList(),
        'baseUrl': base.text.trim(),
        'apiKey': secret.text.trim(),
        'noAuth': noAuth,
        'clearKey': clear,
        'agents': [
          if ((widget.profile?['agents'] as List?)?.contains('ANTIGRAVITY') ==
              true)
            'ANTIGRAVITY',
          for (final id in assigned)
            if ((!_creating || _useForNewChats) &&
                id != 'ANTIGRAVITY' &&
                ((widget.data['compatible'] as Map)[provider] as List).contains(
                  id,
                ) &&
                (allowed.contains(id) || widget.data['accessClients'] != null))
              id,
        ],
      },
    };
    // 清除当前输入框的焦点记录，避免选模弹层收起后又恢复密钥键盘。
    FocusManager.instance.primaryFocus?.unfocus();
    setState(() {
      reveal = false;
      working = true;
      fetching = discover;
      _activeLookup = lookup;
      fetchError = null;
    });
    try {
      if (discover) {
        final response = await chat.query('hubModels', data);
        if (!mounted || _changed || lookup != _activeLookup) return;
        if (response is Map && response['cancelled'] == true) return;
        final catalog = _readCatalog(response);
        if (catalog.models.isEmpty) {
          setState(
            () => fetchError = catalog.complete
                ? '渠道没有返回可用模型，可手动填写。'
                : '未获取完整列表，可重试或手动填写模型 ID。',
          );
          return;
        }
        setState(() {
          working = false;
          fetching = false;
          _activeLookup = null;
        });
        final result = await _pickModels(
          context,
          title: _channelNames[provider]!,
          catalog: catalog.models,
          complete: catalog.complete,
          initial: selectedModels,
          chooseDefault: true,
        );
        if (mounted && !_changed && result != null) {
          _catalogLookup = lookup;
          _useList(result);
        }
      } else {
        if (canDsh && useDsh && chat.has('online') && chat.id.isEmpty) {
          if (!await _openFirstSession(chat) || !mounted) return;
        }
        if (_changed) return;
        final status = await chat.query('hubSave', data);
        if (!mounted || _changed) return;
        if (status == 'savedSpecsUnavailable') {
          chat.message('渠道已保存，本机模型设置无法更新');
        } else if (status == 'saved') {
          chat.message('已保存，模型同步失败。请点切换模型重试');
        } else {
          chat.confirmed(
            !canDsh || !useDsh
                ? (_computerSession(chat) ? '渠道已保存到手机' : '渠道已保存')
                : chat.has('online') && chat.id.isNotEmpty
                ? '已应用到本机 DSH'
                : '已保存，首次连接本机 DSH 时自动应用',
          );
        }
        if (mounted) Navigator.pop(context, true);
      }
    } on PlatformException catch (e) {
      if (!mounted || _changed || lookup != _activeLookup) return;
      if (discover) {
        final message = e.code == 'chat' ? e.message : null;
        setState(() => fetchError = message ?? '获取失败，请检查地址和密钥，或手动填写模型 ID。');
      } else {
        chat.message(e.message ?? '请检查模型配置');
      }
    } finally {
      if (mounted && working && lookup == _activeLookup) {
        setState(() {
          _activeLookup = null;
          working = false;
          fetching = false;
        });
      }
    }
  }

  bool reveal = false, fetching = false;
  static int _nextLookup = 0;
  String? _catalogLookup;
  String? _activeLookup;

  // 先使迟到的结果失效，再通知宿主断开请求。请求编号在页面之间也不会复用。
  void _cancelLookup() {
    final lookup = _activeLookup;
    if (lookup == null) return;
    _activeLookup = null;
    Future<void> cancel() async {
      try {
        await widget.chat.query('hubCancelModels', {'lookup': lookup});
      } on PlatformException {
        // 切换会话后宿主也可能已经释放旧请求。
      } on MissingPluginException {
        // 宿主随页面一同销毁。
      }
    }

    unawaited(cancel());
  }

  void _stopFetching() {
    _cancelLookup();
    setState(() {
      working = false;
      fetching = false;
    });
  }

  String? fetchError;
  String? _keyIssue;
  final modelFocus = FocusNode();
  final secretFocus = FocusNode();

  // 断开 SSH 后会话编号可能仍为空。立即收起旧表单，不让编辑中的渠道改用新主机的规则。
  bool _stale = false;
  bool get _changed => _stale || widget.computer != _accountHost(widget.chat);
  void _checkHost() {
    if (!_stale && _changed) {
      if (fetching) _stopFetching();
      setState(() {
        reveal = false;
        _stale = true;
      });
    }
  }

  @override
  void initState() {
    super.initState();
    widget.chat.addListener(_checkHost);
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed && reveal && mounted) {
      setState(() => reveal = false);
    }
  }

  // 仅在点按时读取，若在等待剪贴板期间切换地址或用户继续输入则作废。
  Future<void> _paste() async {
    final source = (provider, base.text, secret.text);
    try {
      final copied = await Clipboard.getData(Clipboard.kTextPlain);
      if (!mounted ||
          _changed ||
          working ||
          noAuth ||
          source != (provider, base.text, secret.text))
        return;
      final value = copied?.text?.trim() ?? '';
      if (value.isEmpty ||
          value.length > 4096 ||
          value.contains(RegExp(r'[^!-~]'))) {
        widget.chat.message('请复制完整的单行 API Key');
        return;
      }
      setState(() {
        reveal = clear = false;
        secret.text = value;
        _keyIssue = null;
        fetchError = null;
      });
    } on PlatformException {
      if (mounted) widget.chat.message('无法访问剪贴板，请手动输入');
    }
  }

  void _changeProvider(String? next) {
    if (next == null || next == provider) return;
    setState(() {
      if (provider == 'magpie' && base.text == 'http://127.0.0.1:3425/v1') {
        base.clear();
      }
      provider = next;
      _clearList();
      if (provider == 'magpie' && base.text.trim().isEmpty) {
        base.text = 'http://127.0.0.1:3425/v1';
      }
      noAuth = reveal = false;
      _keyIssue = null;
      fetchError = null;
      assigned.removeWhere(
        (id) => !allowed.contains(id) && id != widget.target,
      );
      secret.clear();
    });
  }

  Widget _group(String title, List<Widget> children) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 18),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(6, 0, 6, 8),
            child: Text(
              title,
              style: theme.textTheme.labelLarge?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
          Material(
            borderRadius: BorderRadius.circular(20),
            color: theme.colorScheme.surface.withValues(alpha: .82),
            child: Padding(
              padding: const EdgeInsets.fromLTRB(14, 18, 14, 14),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: children,
              ),
            ),
          ),
        ],
      ),
    );
  }

  InputDecoration _field(
    String label, {
    String? hint,
    String? help,
    Widget? action,
  }) {
    final colors = Theme.of(context).colorScheme;
    return InputDecoration(
      labelText: label,
      floatingLabelBehavior: FloatingLabelBehavior.always,
      floatingLabelStyle: TextStyle(
        fontWeight: FontWeight.w600,
        color: colors.onSurface,
      ),
      border: OutlineInputBorder(borderRadius: BorderRadius.circular(14)),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: colors.outline.withValues(alpha: .52)),
      ),
      filled: true,
      fillColor: colors.surface.withValues(alpha: .78),
      hintText: hint,
      hintMaxLines: 1,
      helperText: help,
      helperMaxLines: 4,
      suffixIcon: action,
      contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 14),
    );
  }

  Widget _channel() {
    return _group('模型渠道', [
      DropdownButtonFormField<String>(
        initialValue: provider,
        isExpanded: true,
        decoration: _field('供应商 / 协议'),
        borderRadius: BorderRadius.circular(18),
        items: [
          for (final e in providers)
            DropdownMenuItem(
              value: e.key,
              child: Text(e.value, overflow: TextOverflow.ellipsis),
            ),
        ],
        onChanged: _changeProvider,
      ),
      const SizedBox(height: 18),
      TextField(
        controller: name,
        autocorrect: false,
        textInputAction: TextInputAction.next,
        decoration: _field('渠道名称', hint: _channelNames[provider]),
      ),
    ]);
  }

  Widget _connection(Duration duration) {
    final hasKey = widget.profile?['hasKey'] == true;
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return _group('连接', [
      TextField(
        controller: base,
        keyboardType: TextInputType.url,
        autocorrect: false,
        enableSuggestions: false,
        textInputAction: TextInputAction.next,
        onChanged: (v) => setState(() {
          // 已输入的密钥不能跟随地址变动，避免误发给其他服务。
          secret.clear();
          _clearList();
          _keyIssue = null;
          reveal = false;
          fetchError = null;
          if (v.trim().isEmpty) noAuth = false;
          assigned.removeWhere(
            (id) => !allowed.contains(id) && id != widget.target,
          );
        }),
        decoration: _field(
          '自定义 API 地址',
          hint: (widget.data['defaults'] as Map)[provider] as String?,
          help: provider == 'magpie'
              ? '127.0.0.1 指这台手机。连接电脑请用 HTTPS 网关或端口转发。'
              : '留空使用官方地址，支持 HTTPS 和本机回环地址。',
        ),
      ),
      if (base.text.trim().isNotEmpty)
        SwitchListTile.adaptive(
          contentPadding: EdgeInsets.zero,
          title: const Text('无鉴权网关'),
          value: noAuth,
          onChanged: (v) => setState(() {
            noAuth = v;
            _keyIssue = null;
            reveal = false;
            fetchError = null;
            if (v) secret.clear();
          }),
        ),
      AnimatedSize(
        duration: duration,
        alignment: Alignment.topCenter,
        curve: Curves.easeOutCubic,
        child: noAuth
            ? const SizedBox.shrink()
            : Column(
                children: [
                  Row(
                    children: [
                      Icon(
                        Icons.lock_outline_rounded,
                        size: 15,
                        color: colors.onSurfaceVariant,
                      ),
                      const SizedBox(width: 5),
                      Expanded(
                        child: Text('本机加密保存', style: theme.textTheme.bodySmall),
                      ),
                      TextButton(onPressed: _paste, child: const Text('粘贴')),
                    ],
                  ),
                  TextField(
                    controller: secret,
                    focusNode: secretFocus,
                    obscureText: !reveal,
                    enableSuggestions: false,
                    autocorrect: false,
                    keyboardType: TextInputType.visiblePassword,
                    enableIMEPersonalizedLearning: false,
                    textInputAction: TextInputAction.next,
                    onChanged: (v) {
                      if (clear || fetchError != null || _keyIssue != null)
                        setState(() {
                          clear = false;
                          fetchError = null;
                          _keyIssue = null;
                        });
                    },
                    decoration: _field(
                      'API Key',
                      hint: hasKey && !clear ? '已保存，留空保持不变' : '输入密钥',
                      action: IconButton(
                        tooltip: reveal ? '隐藏密钥' : '显示密钥',
                        onPressed: () => setState(() => reveal = !reveal),
                        icon: Icon(
                          reveal
                              ? Icons.visibility_off_outlined
                              : Icons.visibility_outlined,
                          size: 21,
                        ),
                      ),
                    ).copyWith(errorText: _keyIssue, errorMaxLines: 2),
                  ),
                  if (hasKey)
                    CheckboxListTile(
                      contentPadding: EdgeInsets.zero,
                      title: const Text('清除原密钥'),
                      value: clear,
                      onChanged: (v) => setState(() {
                        clear = v == true;
                        _keyIssue = null;
                        if (clear) secret.clear();
                        reveal = false;
                      }),
                    ),
                ],
              ),
      ),
    ]);
  }

  Future<void> _addModel() async {
    final result = await showDialog<String>(
      context: context,
      builder: (context) {
        String value = '';
        return AlertDialog(
          title: const Text('添加模型'),
          scrollable: true,
          content: TextField(
            autofocus: true,
            autocorrect: false,
            enableSuggestions: false,
            decoration: const InputDecoration(labelText: '新模型 ID'),
            onChanged: (v) => value = v.trim(),
            onSubmitted: (v) => Navigator.pop(context, v.trim()),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, value),
              child: const Text('添加'),
            ),
          ],
        );
      },
    );
    if (mounted && result != null && result.isNotEmpty)
      _useList({...selectedModels, result}.toList());
  }

  Widget _model() {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return _group('模型', [
      TextField(
        controller: model,
        focusNode: modelFocus,
        autocorrect: false,
        enableSuggestions: false,
        onChanged: (_) {
          setState(() => fetchError = null);
        },
        decoration: _field(
          '模型 ID',
          hint: '手动输入或从列表选择',
          action: IconButton(
            tooltip: '添加其他模型',
            icon: const Icon(Icons.add_rounded),
            onPressed: _addModel,
          ),
        ),
      ),
      const SizedBox(height: 6),
      TextButton.icon(
        onPressed: working ? null : () => _submit(discover: true),
        icon: fetching
            ? const SizedBox.square(
                dimension: 16,
                child: CircularProgressIndicator(strokeWidth: 2),
              )
            : const Icon(Icons.cloud_download_outlined, size: 20),
        label: Text(fetching ? '正在获取模型' : '获取模型'),
        style: TextButton.styleFrom(
          backgroundColor: colors.primaryContainer.withValues(alpha: .58),
        ),
      ),
      if (extras.isNotEmpty) ...[
        const SizedBox(height: 10),
        Text(
          '共 ${selectedModels.length} 个模型 · 点按设为默认',
          style: theme.textTheme.bodySmall,
        ),
        const SizedBox(height: 6),
        Wrap(
          spacing: 6,
          runSpacing: 4,
          children: [
            for (final id in selectedModels.take(6))
              InputChip(
                label: Text(_modelLabel(id), overflow: TextOverflow.ellipsis),
                selected: model.text.trim() == id,
                onPressed: () => _useList({id, ...selectedModels}.toList()),
                onDeleted: () =>
                    _useList(selectedModels.where((m) => m != id).toList()),
              ),
            if (selectedModels.length > 6)
              ActionChip(
                label: const Text('管理全部'),
                onPressed: () async {
                  final result = await _pickModels(
                    context,
                    title: '点星标设为默认',
                    catalog: selectedModels.toList(),
                    initial: selectedModels,
                    chooseDefault: true,
                  );
                  if (mounted && result != null) _useList(result);
                },
              ),
          ],
        ),
      ],
      if (fetchError != null)
        Text(
          fetchError!,
          style: theme.textTheme.bodySmall?.copyWith(color: colors.error),
        ),
    ]);
  }

  String get _saveLabel {
    if (canDsh && useDsh) return '保存并使用';
    if (!_creating || !_useForNewChats) return '保存';
    final programs = _granted;
    return switch (programs.length) {
      0 => '保存',
      1 => '保存并分配给 ${_sourceName(programs.single)}',
      _ => '保存并分配给 ${programs.length} 个 Agent',
    };
  }

  Widget _sharing() {
    final linked = widget.profile?['linked'] == true;
    final theme = Theme.of(context);
    final title = _computerSession(widget.chat)
        ? (_creating ? '允许使用的手机助手' : '手机助手默认渠道')
        : (_creating ? '允许使用的助手' : '默认使用此渠道');
    return _group(title, [
      if (widget.target == 'ANTIGRAVITY')
        const Text('保存后，在渠道的可见范围中单独开放 Antigravity。'),
      if (canDsh) ...[
        SwitchListTile.adaptive(
          contentPadding: EdgeInsets.zero,
          title: const Text('用于本机 DSH'),
          subtitle: Text(
            linked
                ? '关闭仅跳过本次同步，撤销请从渠道菜单移除。'
                : noAuth
                ? '无需密钥，连接后切换模型。'
                : '同步凭据，连接后切换模型。',
          ),
          value: useDsh,
          onChanged: (value) => setState(() => useDsh = value),
        ),
        const Divider(),
        const SizedBox(height: 12),
      ],
      if (!_creating)
        Text('勾选后，将此渠道设为助手的新对话默认值。', style: theme.textTheme.bodySmall)
      else if (_granted.isEmpty && !(canDsh && useDsh))
        Text('未选择时仅保存渠道。', style: theme.textTheme.bodySmall),
      const SizedBox(height: 8),
      Wrap(
        spacing: 8,
        runSpacing: 4,
        children: [
          for (final (id, label, _, _) in _agentPrograms)
            if (allowed.contains(id))
              FilterChip(
                label: Text(label, overflow: TextOverflow.ellipsis),
                selected: assigned.contains(id),
                onSelected: (v) => setState(() {
                  if (v) {
                    assigned.add(id);
                  } else {
                    assigned.remove(id);
                    _limits.remove(id);
                  }
                }),
              ),
        ],
      ),
      if (_creating && _granted.isNotEmpty) ...[
        const SizedBox(height: 8),
        SwitchListTile.adaptive(
          contentPadding: EdgeInsets.zero,
          title: const Text('设为新对话默认渠道'),
          value: _useForNewChats,
          onChanged: (value) => setState(() => _useForNewChats = value),
        ),
        if (selectedModels.length > 1 || _activeLimits.isNotEmpty)
          ListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('按助手限制模型'),
            subtitle: Text(
              _activeLimits.isEmpty
                  ? '全部模型'
                  : _activeLimits.values.any((v) => v.isEmpty)
                  ? '模型已移除，请重新选择'
                  : _activeLimits.entries
                        .map(
                          (e) => '${_sourceName(e.key)} · ${e.value.length} 个',
                        )
                        .join('，'),
            ),
            onTap: selectedModels.isEmpty ? null : _restrict,
            trailing: const Icon(Icons.chevron_right_rounded),
          ),
      ],
    ]);
  }

  @override
  Widget build(BuildContext context) {
    if (_changed) return _accountDisconnected();
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final compact = MediaQuery.sizeOf(context).height < 280;
    final duration = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 170);
    final width = MediaQuery.sizeOf(context).width;
    final gutter = width < 300 ? 8.0 : 16.0;
    return StudioBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          backgroundColor: Colors.transparent,
          surfaceTintColor: Colors.transparent,
          scrolledUnderElevation: 0,
          toolbarHeight: compact ? 44 : 60,
          centerTitle: true,
          title: Text(
            widget.target != null
                ? '为 ${_sourceName(widget.target!)} 添加渠道'
                : widget.profile == null
                ? '填写 API Key'
                : '编辑渠道',
            style: theme.textTheme.titleMedium,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
          leading: Center(
            child: IconButton.filledTonal(
              onPressed: () => Navigator.maybePop(context),
              icon: const Icon(Icons.arrow_back_rounded, size: 21),
              tooltip: MaterialLocalizations.of(context).backButtonTooltip,
              style: IconButton.styleFrom(
                backgroundColor: colors.surface.withValues(alpha: .85),
                foregroundColor: colors.onSurface,
              ),
            ),
          ),
        ),
        body: Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 620),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Expanded(
                  child: AbsorbPointer(
                    absorbing: working,
                    child: SingleChildScrollView(
                      padding: EdgeInsets.fromLTRB(gutter, 8, gutter, 0),
                      keyboardDismissBehavior:
                          ScrollViewKeyboardDismissBehavior.onDrag,
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          _channel(),
                          _connection(duration),
                          _model(),
                          _sharing(),
                        ],
                      ),
                    ),
                  ),
                ),
                Padding(
                  padding: EdgeInsets.fromLTRB(
                    gutter,
                    compact ? 2 : 8,
                    gutter,
                    compact ? 2 : 12,
                  ),
                  child: FilledButton(
                    style: FilledButton.styleFrom(
                      minimumSize: Size(48, compact ? 42 : 50),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(15),
                      ),
                    ),
                    onPressed: fetching
                        ? _stopFetching
                        : working
                        ? null
                        : () => _submit(),
                    child: AnimatedSwitcher(
                      duration: duration,
                      child: working && !fetching
                          ? const Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                SizedBox.square(
                                  dimension: 16,
                                  child: CircularProgressIndicator(
                                    strokeWidth: 2,
                                  ),
                                ),
                                SizedBox(width: 8),
                                Text('正在保存'),
                              ],
                            )
                          : FittedBox(
                              key: ValueKey(fetching ? '取消获取' : _saveLabel),
                              fit: BoxFit.scaleDown,
                              child: Text(fetching ? '取消获取' : _saveLabel),
                            ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

// 删除和解除关联只能操作打开对话框时的记录。
Wire? _channelEdit(Wire row, String scope) {
  final id = row['id'];
  final version = row['editRevision'] ?? row['revision'];
  if (scope.isEmpty ||
      id is! String ||
      id.isEmpty ||
      version is! String ||
      version.isEmpty)
    return null;
  return {'profileId': id, 'scope': scope, 'revision': version};
}

// 始终传用户看到的模型和授权版本。editRevision 只用于修改表单，不可代替授权。
Wire? _dshSelection(Wire row, String scope, String model, {bool host = false}) {
  final id = row[host ? 'profileId' : 'id'];
  final version = row['revision'];
  if (scope.isEmpty ||
      id is! String ||
      id.isEmpty ||
      version is! String ||
      version.isEmpty ||
      model.isEmpty)
    return null;
  return {'scope': scope, 'profileId': id, 'revision': version, 'model': model};
}

// 在点击时固定使用对象，不能等到弹窗首帧再读。安装完成并不改变用户选择。
Record _pickerOrigin(ChatModel chat) => (
  session: chat.id,
  program: chat.text('program'),
  scope: chat.text('agentScope'),
  host: chat.text('host'),
  cli: chat.has('cli'),
  remote: chat.has('remote'),
  relay: chat.has('relayOnly'),
  ssh: chat.has('sshOnly'),
  online: !chat.has('cli') && chat.has('online'),
);

Future<void> showModelPicker(
  BuildContext context,
  ChatModel chat, {
  String? profileId,
  bool forDsh = false,
  ValueChanged<_AccountView>? onAccounts,
}) async {
  if (_chooseComputerAgent(chat)) {
    await chooseAgent(context, chat);
    return;
  }
  final origin = _pickerOrigin(chat);
  final destination = await showModalBottomSheet<Object>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    showDragHandle: false,
    clipBehavior: Clip.antiAlias,
    sheetAnimationStyle: panelMotion(context),
    builder: (ctx) => ConstrainedBox(
      constraints: BoxConstraints(maxHeight: _modelPanelHeight(ctx)),
      child: _ModelPicker(chat, profileId, forDsh, origin),
    ),
  );
  if (destination == null || !context.mounted || origin != _pickerOrigin(chat))
    return;
  // 先收起模型面板再跳转。旧连接的回调不能打开新主机的终端。
  if (_computerSession(chat)) {
    if (destination == _ComputerModelAction.terminal &&
        (_hasSshTerminal(chat) || _hasComputerDshTerminal(chat))) {
      _openComputerTerminal(context, chat);
    } else if (destination == _ComputerModelAction.agent &&
        !chat.has('relayOnly')) {
      await chooseAgent(context, chat);
    } else if (destination == _ComputerModelAction.hosts) {
      await chat.action('hosts');
    }
    return;
  }
  if (destination == _LocalModelAction.agent && chat.has('cli')) {
    await chooseAgent(context, chat);
    return;
  }
  if (destination is! _AccountView) return;
  if (onAccounts != null) {
    onAccounts(destination);
  } else {
    await _pushHub(context, _Accounts(chat, initial: destination));
  }
}

double _modelPanelHeight(BuildContext context) {
  final height = MediaQuery.sizeOf(context).height;
  return height < 420 ? height : height * .86;
}

bool _modelMatches(String id, String filter) =>
    filter.isEmpty ||
    id.toLowerCase().contains(filter) ||
    _modelLabel(id).toLowerCase().contains(filter);

enum _LocalModelAction { agent }

class _ModelPicker extends StatefulWidget {
  const _ModelPicker(this.chat, this.profileId, this.forDsh, this.origin);
  final Record origin;
  final bool forDsh;
  final String? profileId;
  final ChatModel chat;
  @override
  State<_ModelPicker> createState() => _ModelPickerState();
}

class _ModelPickerState extends State<_ModelPicker> {
  ChatModel get chat => widget.chat;
  Wire? data;
  List<Wire> catalog = [];
  List<Wire> failures = [];
  bool loading = true, working = false;
  String? problem;
  String query = '';
  int _request = 0;
  bool get cli => chat.has('cli');
  bool get remote => _computerSession(chat);
  bool get online => chat.has('online');
  late bool _forDsh = widget.forDsh;
  bool get independent => !_forDsh && _idleModelSelection(chat);

  bool get _changed => _pickerOrigin(chat) != widget.origin;

  void _leaveFor(_ComputerModelAction action) {
    if (!mounted || _changed || ModalRoute.of(context)?.isCurrent != true)
      return;
    Navigator.pop(context, action);
  }

  Future<void> _chooseDsh() async {
    if (loading || working || _changed || !independent || !_dshInstalled(chat))
      return;
    _forDsh = true;
    query = '';
    await _load();
  }

  List<String> _clients(Wire row) {
    final compatible = (data?['compatible'] as Map?)?[row['provider']];
    if (compatible is! List ||
        row['shared'] != true ||
        row['visible'] is! List ||
        row['account'] == true && row['signedIn'] != true ||
        row['provider'] == 'deepseek-account')
      return [];
    return compatible
        .whereType<String>()
        .where(
          (id) =>
              _agentPrograms.any((entry) => entry.$1 == id) &&
              (id != 'ANTIGRAVITY' || data?['managedAntigravity'] == true) &&
              _canChoose(row, id),
        )
        .toList();
  }

  List<String> _modelsFor(Wire row) => [
    ...{for (final name in _clients(row)) ..._scopeModels(row, name)},
  ];

  // 用户主动调整当前账号的授权范围。选择更多模型并不意味着切换本轮模型。
  Future<void> _editModels(Wire row) async {
    if (working || remote || loading || _changed) return;
    final scope = chat.text('agentScope');
    final request = _request;
    final ids =
        (data?['accessClients'] as List?)?.whereType<String>() ??
        const <String>[];
    if (scope.isEmpty || ids.isEmpty) return;
    setState(() => working = true);
    try {
      final values = await _editVisibility(context, row, ids);
      if (!mounted ||
          values == null ||
          remote ||
          _changed ||
          request != _request)
        return;
      final saved = await _saveVisibility(chat, scope, row, values);
      if (!mounted || remote || chat.text('agentScope') != scope) return;
      if (saved) chat.confirmed('已更新可见范围');
      await _load();
    } finally {
      if (mounted) setState(() => working = false);
    }
  }

  Future<void> _assign(Wire row) async {
    final scope = chat.text('agentScope');
    if (_changed ||
        !independent ||
        scope.isEmpty ||
        row['revision'] is! String ||
        (row['revision'] as String).isEmpty) {
      chat.message('渠道已变更，请刷新后重试');
      return;
    }
    final model = row['model'] as String;
    final clients = _clients(
      row,
    ).where((id) => _scopeModels(row, id).contains(model)).toSet();
    if (clients.isEmpty) return;
    final name = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      isScrollControlled: true,
      sheetAnimationStyle: panelMotion(context),
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .76,
      ),
      builder: (ctx) => ListView(
        shrinkWrap: true,
        children: [
          ListTile(
            title: Text(
              '用于哪个 Agent？',
              style: Theme.of(ctx).textTheme.titleLarge,
            ),
            subtitle: Text("${row['name']} · ${_channelLabel(row, model)}"),
          ),
          for (final (id, title, _, _) in _agentPrograms)
            if (clients.contains(id))
              ListTile(
                leading: _AgentMark(id),
                title: Text(title),
                subtitle: const Text('设为新对话默认模型'),
                trailing: const Icon(Icons.chevron_right_rounded),
                onTap: () => Navigator.pop(ctx, id),
              ),
        ],
      ),
    );
    if (!mounted ||
        name == null ||
        !independent ||
        _changed ||
        !clients.contains(name))
      return;
    setState(() => working = true);
    final ok = await chat.tryAction('hubBindAgent', {
      'program': name,
      'profileId': row['id'],
      'model': model,
      'scope': scope,
      'revision': row['revision'],
    });
    if (!mounted) return;
    setState(() => working = false);
    if (ok) {
      Navigator.pop(context);
      chat.confirmed(
        '${_sourceName(name)} 新对话将使用 ${_channelLabel(row, model)}',
      );
    }
  }

  @override
  void initState() {
    super.initState();
    _load();
  }

  // 首次登录时还未授予任何助手权限。仅在手机上由账号本人点选重试，不能并入批量刷新。
  bool _missingCatalog(Wire row, Wire? source) {
    if (!independent || !(_isDeepSeek(row) || _isPlan(row))) return false;
    final status = source?[_isDeepSeek(row) ? 'deepSeekState' : 'planState'];
    if (status is Map && _pendingPlan(Wire.from(status))) return false;
    return row['signedIn'] == true &&
        row['enabled'] == true &&
        row['available'] == false &&
        row['shared'] == true &&
        row['visible'] is List &&
        row['visible'].isEmpty &&
        row['agents'] is List &&
        row['agents'].isEmpty &&
        row['models'] is List &&
        row['models'].isEmpty &&
        const ['id', 'name', 'revision'].every(
          (key) => row[key] is String && (row[key] as String).trim().isNotEmpty,
        );
  }

  Future<void> _load({bool refreshAccounts = false, Wire? retry}) async {
    if (_changed || retry != null && (loading || working || !independent))
      return;
    final request = ++_request;
    final program = cli ? chat.text('program') : 'DSH';
    bool active() => mounted && request == _request && !_changed;
    setState(() {
      loading = true;
      catalog = [];
      failures = [];
      data = null;
    });
    try {
      if (refreshAccounts && !remote && program == 'ANTIGRAVITY') {
        await chat.action('agentInventory');
        if (!active()) return;
      }
      var channels = remote
          ? <String, dynamic>{}
          : Wire.from(await chat.query('hubProfiles') as Map);
      if (!active()) return;
      final selected = widget.profileId;
      String? accountIssue;
      // 打开列表只读缓存。用户点刷新时，空目录也应能重试，不能依赖 DSH 启动。
      if ((refreshAccounts || retry != null) && !remote) {
        var changed = false;
        final rows = records(channels['profiles']);
        for (final row in rows) {
          if (program == 'ANTIGRAVITY' &&
              (channels['managedAntigravity'] != true ||
                  row['antigravity'] != true))
            continue;
          // 已有会话会通过 hubPlanCatalog 获取方案模型。空会话没有目标助手，按账号独立刷新。
          final deepSeek = _isDeepSeek(row);
          if (!(deepSeek || (independent && _isPlan(row))) ||
              row['enabled'] == false ||
              row['signedIn'] != true ||
              selected != null && selected != row['id'])
            continue;
          final visible = row['visible'];
          if (retry != null) {
            // 账号、授权范围或当前页面发生变化时，只刷新本机目录。
            if (!mounted ||
                !_missingCatalog(row, channels) ||
                ModalRoute.of(context)?.isCurrent != true ||
                !const [
                  'id',
                  'provider',
                  'revision',
                  'editRevision',
                ].every((key) => retry[key] == row[key]) ||
                rows.where((p) => p['id'] == retry['id']).length != 1)
              continue;
          } else if (visible is! List ||
              (independent
                  ? !visible.any((id) => id != 'DSH')
                  : !visible.contains(program))) {
            continue;
          }
          try {
            final result = await chat.query(
              deepSeek ? 'hubDeepSeekRefresh' : 'hubPlanRefresh',
              {'profileId': row['id']},
            );
            if (result is Map &&
                result['issue'] is String &&
                result['issue'] != '') {
              accountIssue ??= result['issue'] as String;
            }
          } on PlatformException {
            accountIssue ??= deepSeek
                ? 'DeepSeek 模型获取失败，请稍后刷新'
                : 'ChatGPT 模型获取失败，请稍后刷新';
          }
          if (!active()) return;
          changed = true;
        }
        if (changed) {
          channels = Wire.from(await chat.query('hubProfiles') as Map);
          if (!active()) return;
        }
      }
      // 其他渠道可立即选择。账号模型以这次获取的列表为准，不显示宿主上次登记的目录。
      final saved = records(channels['profiles']);
      if (independent) {
        setState(() {
          data = {...channels, 'hasProfiles': saved.isNotEmpty};
          problem = accountIssue;
        });
        return;
      }
      final requested = saved
          .where((row) {
            if (program == 'ANTIGRAVITY' &&
                (channels['managedAntigravity'] != true ||
                    row['antigravity'] != true))
              return false;
            if (!_isPlan(row) ||
                row['enabled'] == false ||
                row['signedIn'] != true)
              return false;
            if (selected != null && selected != row['id']) return false;
            return row['visible'] is List &&
                (row['visible'] as List).contains(program);
          })
          .map((row) => row['id'])
          .toSet();
      List<Wire> plans = [];
      var other = saved.where((row) => !_isPlan(row)).toList();
      void publish() {
        data = {
          ...channels,
          'hasProfiles': other.isNotEmpty || saved.any(_isPlan),
          'profiles': [...other, ...plans],
        };
      }

      setState(() {
        publish();
        problem = accountIssue;
      });

      Future<void> refreshPlans() async {
        final response = await chat.query('hubPlanCatalog', {
          'program': program,
          if (selected != null) 'profileId': selected,
        });
        if (!active()) return;
        if (response is! Map) throw PlatformException(code: 'plan_catalog');
        plans = records(response['profiles'])
            .where((row) => _isPlan(row) && requested.contains(row['id']))
            .toList();
        setState(() {
          publish();
          if (plans.any((row) => row['available'] == false))
            problem = '部分 ChatGPT 账号未取得模型，请刷新或检查登录';
        });
      }

      Future<void> refreshHost() async {
        final response = await chat.query('hubCatalog');
        if (!active()) return;
        setState(() {
          catalog = records(response is Map ? response['models'] : response);
          failures = response is Map ? records(response['failures']) : [];
          if (response is Map && response['profiles'] is List) {
            other = records(
              response['profiles'],
            ).where((row) => !_isPlan(row)).toList();
            publish();
          }
        });
      }

      await Future.wait([
        if (requested.isNotEmpty && !remote) refreshPlans(),
        if (!cli && online && selected == null) refreshHost(),
      ]);
    } on PlatformException {
      if (active()) setState(() => problem = '无法读取模型，请检查主机与账号');
    } finally {
      if (mounted && request == _request) setState(() => loading = false);
    }
  }

  Future<void> _add() async {
    if (data == null) return;
    final program = cli ? chat.text('program') : '';
    final compatible = data!['compatible'] as Map?;
    final target =
        program.isNotEmpty &&
            compatible != null &&
            compatible.values.any((v) => v is List && v.contains(program))
        ? program
        : null;
    final saved = await Navigator.of(context).push<bool>(
      MaterialPageRoute(
        builder: (_) => _ProfileEditor(chat, data!, null, target: target),
      ),
    );
    if (saved == true && mounted) await _load();
  }

  bool _compatible(Wire row) {
    final program = cli ? chat.text('program') : 'DSH';
    if (independent) return _clients(row).isNotEmpty;
    if (program == 'ANTIGRAVITY' && data?['managedAntigravity'] != true)
      return false;
    if (!_canChoose(row, program)) return false;
    if (!cli)
      return row['account'] == true ||
          row['hasKey'] == true ||
          row['noAuth'] == true;
    if (program != 'CUSTOM' &&
        row['account'] != true &&
        row['hasKey'] != true &&
        row['noAuth'] != true)
      return false;
    if (row['shared'] != true &&
        !_supportsEndpoint(
          program,
          row['provider'],
          row['baseUrl'] as String? ?? '',
        ))
      return false;
    return ((data?['compatible'] as Map?)?[row['provider']] as List? ?? [])
        .contains(program);
  }

  // 主列表和全部模型都按当前会话的实际来源打勾，不能用渠道默认值或同名模型推断。
  bool _currentChannel(Wire row) {
    if (independent) return false;
    final source = chat.text(cli ? 'currentChannelId' : 'currentProvider');
    final channel = cli
        ? row['id']
        : row['id'] == null
        ? row['provider']
        : _channelRoute(row);
    return source.isNotEmpty && source == channel;
  }

  Future<void> _more(Wire row) async {
    if (working || _changed) return;
    final source = chat.id;
    final ticket = chat.modelTicket;
    final scope = chat.text('agentScope');
    bool current() =>
        mounted &&
        !_changed &&
        chat.id == source &&
        chat.modelTicket == ticket &&
        scope == chat.text('agentScope') &&
        !remote;
    if (independent) {
      final id = await _selectSavedModel(
        context,
        _modelsFor(row),
        row,
        '选择模型',
        selectedModel: '',
      );
      if (id != null && current() && independent) {
        await _assign({...row, 'model': id});
      }
      return;
    }
    setState(() => working = true);
    _ModelCatalog result;
    try {
      result = _readCatalog(
        await chat.query('hubSavedModels', {
          'profileId': row['id'],
          'program': cli ? chat.text('program') : 'DSH',
          'scope': scope,
          'revision': row['revision'],
        }),
      );
    } on PlatformException catch (error) {
      chat.message(error.message ?? '获取模型失败');
      return;
    } finally {
      if (mounted) setState(() => working = false);
    }
    if (!current()) return;
    if (result.models.isEmpty) {
      chat.message(result.complete ? '此渠道没有返回模型' : '未获取完整列表，请到渠道中手动添加模型');
      return;
    }
    final selected = await _selectSavedModel(
      context,
      result.models,
      row,
      cli ? chat.text('agent') : 'DSH',
      complete: result.complete,
      selectedModel: _currentChannel(row) ? chat.text('currentModel') : '',
    );
    if (selected == null || !current()) return;
    await _choose({...row, 'model': selected}, saved: true, model: selected);
  }

  // 仅说明为什么新建。能否带入历史始终由当前对话、渠道和授权版本共同决定。
  String _newChatNotice(Wire row, bool saved, String carry) {
    const kept = '原对话和草稿保留。';
    final current = chat.text('currentChannelId');
    if (current.isNotEmpty && (!saved || current != row['id'])) {
      return '更换渠道时不会带入原对话内容。$kept';
    }
    final issue = chat.text('carryIssue');
    if (saved && current.isNotEmpty && issue.isNotEmpty) {
      return '$issue$kept';
    }
    if (saved && carry.isNotEmpty && carry != row['revision']) {
      return '渠道授权已变化，无法带入原对话。$kept';
    }
    return '使用新配置打开空白对话，$kept';
  }

  Future<void> _choose(Wire row, {bool saved = false, String? model}) async {
    if (working || _changed) return;
    final source = chat.id;
    final wasCli = cli;
    if (cli && !saved && requiresModelChannel(chat.text('program'))) {
      chat.message('请选择已授权的模型渠道');
      return;
    }
    final ticket = chat.modelTicket;
    final queued = cli && chat.has('running');
    final carry = chat.text('carryRevision');
    final keep =
        cli &&
        saved &&
        carry.isNotEmpty &&
        carry == row['revision'] &&
        chat.text('currentChannelId') == row['id'] &&
        chat.text('currentModel') != (model ?? row['model']);
    final scope = chat.text('agentScope');
    if (independent) {
      if (saved) await _assign(row);
      return;
    }
    if (cli && !remote && saved && _usesDshLogin(row) && !online) {
      // 一次模型选择不授予启动服务的权限。保留现有对话，交由助手选择页单独确认。
      final installed = chat.has('installed');
      final action = await showDialog<Object>(
        context: context,
        animationStyle: panelMotion(context),
        builder: (ctx) => AlertDialog(
          title: Text(installed ? '本机 DSH 尚未运行' : '本机尚未安装 DSH'),
          scrollable: true,
          content: Text(
            installed
                ? '这个账号由本机 DSH 管理。可在选择助手时确认启动，也可独立登录 DeepSeek。当前对话和草稿保留。'
                : '这个账号由本机 DSH 管理。可直接在手机登录 DeepSeek，当前对话和草稿保留。',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            if (installed)
              TextButton(
                onPressed: () => Navigator.pop(ctx, _LocalModelAction.agent),
                child: const Text('选择 Agent'),
              ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, _AccountView.signIn),
              child: const Text('独立登录'),
            ),
          ],
        ),
      );
      if (mounted &&
          action != null &&
          !_changed &&
          cli &&
          source == chat.id &&
          scope == chat.text('agentScope') &&
          !remote) {
        Navigator.pop(context, action);
      }
      return;
    }
    final deferDsh = !cli && saved && !online;
    if (saved && remote) return;
    final managedDsh = !cli && !remote && (saved || row['profileId'] != null);
    final pin = managedDsh
        ? _dshSelection(
            row,
            scope,
            model ?? row['model'] as String? ?? '',
            host: !saved,
          )
        : null;
    if (managedDsh && pin == null) {
      chat.message('渠道已变更，请重新选择模型');
      return;
    }
    String? effort;
    final levels = records(row['efforts']);
    if (!cli && !saved && levels.isNotEmpty) {
      effort = await showModalBottomSheet<String>(
        context: context,
        showDragHandle: true,
        sheetAnimationStyle: panelMotion(context),
        builder: (ctx) => ListView(
          shrinkWrap: true,
          children: [
            ListTile(
              title: Text(row['name'] as String),
              subtitle: const Text('推理强度'),
            ),
            for (final level in levels)
              ListTile(
                title: Text(level['name'] as String),
                trailing: level['id'] == row['defaultEffort']
                    ? const Text('默认')
                    : null,
                onTap: () => Navigator.pop(ctx, level['id']),
              ),
          ],
        ),
      );
      if (effort == null || !mounted || chat.id != source) return;
    }
    if (cli || (saved && row['account'] != true && row['linked'] != true)) {
      final allowed = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(
            !cli
                ? '使用这个模型？'
                : keep
                ? (queued ? '下一轮切换模型？' : '在当前对话切换模型？')
                : queued
                ? '本轮结束后新建对话？'
                : '切换并新建对话？',
          ),
          scrollable: true,
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                saved ? row['name'] as String : '${chat.text('agent')} 自带设置',
                style: Theme.of(context).textTheme.titleMedium,
              ),
              if (row['model'] is String) Text(row['model'] as String),
              const SizedBox(height: 12),
              Text(
                cli
                    ? keep
                          ? '仅带入当前对话的可见文字，下一次发送时使用新模型。'
                          : _newChatNotice(row, saved, carry)
                    : '将地址、模型${row['noAuth'] == true ? '' : '和凭据'}同步到本机 DSH。${online ? '当前对话将切换模型。' : '就绪后自动切换。'}',
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('确认切换'),
            ),
          ],
        ),
      );
      if (allowed != true || !mounted || chat.id != source) return;
    }
    if (_changed ||
        wasCli != cli ||
        cli && (remote || scope.isEmpty || scope != chat.text('agentScope')))
      return;
    // 打开确认时的这条回复可能刚好生成完。仍交回最初的票据，由宿主核对会话和授权。
    final completedHere =
        cli &&
        queued &&
        keep &&
        !chat.has('running') &&
        ticket == chat.text('completedModelTicket');
    if (cli &&
        (ticket.isEmpty ||
            (!completedHere &&
                (ticket != chat.modelTicket ||
                    queued != chat.has('running'))) ||
            keep && carry != chat.text('carryRevision'))) {
      chat.message('会话状态已变化，请重新选择模型');
      return;
    }
    if (cli && saved && row['revision'] is! String) {
      chat.message('渠道已变更，请刷新后重试');
      return;
    }
    setState(() => working = true);
    if (!cli && online && chat.id.isEmpty) {
      if (!await _openFirstSession(chat) ||
          !mounted ||
          (pin != null && scope != chat.text('agentScope'))) {
        if (mounted) setState(() => working = false);
        return;
      }
    }
    final ok = await chat.tryAction(
      cli
          ? 'hubSelectCli'
          : saved
          ? 'hubApplyDsh'
          : 'hubSelectModel',
      cli
          ? {
              'profileId': row['id'],
              'scope': scope,
              'modelTicket': ticket,
              'keepConversation': keep,
              if (saved) ...{
                'model': model ?? row['model'],
                'revision': row['revision'],
              } else
                'useDefault': true,
            }
          : saved
          ? pin!
          : {
              'provider': row['provider'],
              'model': row['model'],
              ...?pin,
              if (effort != null) 'effort': effort,
            },
    );
    if (!mounted) return;
    setState(() => working = false);
    if (ok) {
      Navigator.of(context).pop();
      if (!queued)
        chat.confirmed(
          cli
              ? '正在核对模型'
              : deferDsh
              ? '已选择，连接本机 DSH 后自动应用'
              : '已切换模型',
        );
    }
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      if (_changed) {
        if (working) return const SafeArea(child: LinearProgressIndicator());
        return SafeArea(
          child: ListTile(
            leading: const BackButton(),
            title: const Text('会话已变化，请重新选择模型'),
            onTap: () => Navigator.pop(context),
          ),
        );
      }
      bool matches(Wire row) =>
          [
            'name',
            'model',
            'label',
          ].any((k) => _modelMatches(row[k]?.toString() ?? '', query)) ||
          _modelMatches(
            _channelLabel(row, row['model'] as String? ?? ''),
            query,
          );
      final program = cli ? chat.text('program') : 'DSH';
      final profiles = records(data?['profiles']).where(
        (row) => widget.profileId == null || widget.profileId == row['id'],
      );
      final channels = profiles.where(_compatible).toList();
      final canAssign =
          independent &&
          query.isEmpty &&
          chat.text('agentScope').isNotEmpty &&
          (data?['accessClients'] as List?)?.isNotEmpty == true;
      final unassigned = canAssign
          ? profiles
                .where(
                  (row) =>
                      row['shared'] == true &&
                      row['visible'] is List &&
                      row['provider'] != 'deepseek-account' &&
                      row['enabled'] != false &&
                      row['available'] != false &&
                      (row['account'] != true || row['signedIn'] == true) &&
                      _clients(row).isEmpty,
                )
                .toList()
          : const <Wire>[];
      final retryable = canAssign
          ? profiles.where((row) => _missingCatalog(row, data)).toList()
          : const <Wire>[];
      final offerDsh =
          independent &&
          _dshInstalled(chat) &&
          query.isEmpty &&
          (widget.profileId == null ||
              profiles.any((row) => _canChoose(row, 'DSH')));
      final localModels = <(Object?, Object?), Wire>{};
      final options = <Object?, List<Wire>>{};
      for (final row in channels) {
        final preferred = _choiceFor(row, program);
        final managed = row['shared'] == true;
        final list = <Wire>[];
        for (final model in {
          if (!independent) preferred,
          if (independent)
            ..._modelsFor(row)
          else if (managed)
            ..._scopeModels(row, program),
        }) {
          if (model.isEmpty) continue;
          final item = <String, dynamic>{
            ...row,
            'model': model,
            'override': managed || (row['choices'] as Map?)?[program] is String,
          };
          list.add(item);
          localModels[(_channelRoute(row), model)] = item;
        }
        options[row['id']] = list;
      }
      // 账号与本机目录常常包含同一个模型。按渠道和模型两项去重并保留各自的推理强度。
      final duplicate = <(Object?, Object?), Wire>{};
      final hostModels = <Wire>[];
      for (final model in catalog) {
        final local = localModels[(model['provider'], model['model'])];
        if (local == null) {
          // 登录、刷新与暂停时，本机引擎的旧目录可能晚一帧更新。不能借此展示未授权模型。
          if (!remote &&
              (model['provider'] as String? ?? '').startsWith('douya-plan-'))
            continue;
          hostModels.add(model);
        } else if (model['profileId'] == local['id'] &&
            model['revision'] == local['revision']) {
          // 主机与账号目录并行返回。旧会话推理强度不能借同名新渠道的凭据重新提交。
          duplicate[(local['id'], model['model'])] = model;
        }
      }
      for (final list in options.values) {
        list.removeWhere((row) {
          final host = duplicate[(row['id'], row['model'])];
          return !matches(row) && (host == null || !matches(host));
        });
      }
      final saved = channels
          .where((row) => options[row['id']]!.isNotEmpty)
          .toList();
      final current = independent ? '' : chat.text('currentModel');
      final scheduled = chat.modelSwitch;
      final switching = scheduled != null && (scheduled['issue'] ?? '') == '';
      final disabled =
          working ||
          chat.has('sending') ||
          switching ||
          (cli ? chat.has('loading') || remote : chat.has('running'));
      final visible = hostModels.where(matches);
      final provider = chat.text('currentProvider');
      bool selected(Wire row) =>
          current.isNotEmpty && current == row['model'] && _currentChannel(row);

      final actual = localModels.values.where(selected).firstOrNull;
      final host = hostModels.where(selected).firstOrNull;
      final resolvedLabel =
          (actual?['name'] as String? ?? host?['label'] as String? ?? '')
              .trim();
      final sourceLabel = resolvedLabel.isNotEmpty
          ? resolvedLabel
          : !cli && provider.isNotEmpty && !provider.startsWith('douya-')
          ? (remote ? _hostLabel(chat) : '本机 DSH')
          : '';
      final status = independent ? '' : chat.text('modelStatus');
      final emptyLocal =
          !remote &&
          !loading &&
          widget.profileId == null &&
          query.isEmpty &&
          saved.isEmpty &&
          unassigned.isEmpty &&
          visible.isEmpty;
      final manage =
          widget.profileId == null &&
          !remote &&
          data?['hasProfiles'] == true &&
          query.isEmpty;
      Widget? check(Wire row) => selected(row)
          ? Icon(
              Icons.check_circle_rounded,
              color: Theme.of(context).colorScheme.primary,
            )
          : null;
      final searchable =
          hostModels.length + localModels.length > 6 || query.isNotEmpty;
      return StudioBackdrop(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            SizedBox(
              height: math.min(56.0, MediaQuery.sizeOf(context).height * .46),
              child: AppBar(
                backgroundColor: Colors.transparent,
                primary: false,
                leading: const BackButton(),
                centerTitle: true,
                title: Text(
                  remote && cli
                      ? _hostLabel(chat)
                      : independent
                      ? '分配模型'
                      : _forDsh && !online
                      ? '为 DSH 选择模型'
                      : '切换模型',
                ),
                actions: [
                  if (!remote || (!cli && online))
                    IconButton(
                      tooltip: '刷新模型',
                      onPressed: loading || working
                          ? null
                          : () => _load(refreshAccounts: true),
                      icon: const Icon(Icons.refresh_rounded),
                    ),
                ],
              ),
            ),
            Flexible(
              child: ListView(
                shrinkWrap: !searchable,
                padding: const EdgeInsets.fromLTRB(16, 6, 16, 0),
                keyboardDismissBehavior:
                    ScrollViewKeyboardDismissBehavior.onDrag,
                children: [
                  if (loading || working) const LinearProgressIndicator(),
                  if (problem != null) Text(problem!),
                  for (final issue in failures)
                    _HubRow(
                      Icons.info_outline_rounded,
                      issue['label'] as String,
                      loading ? null : _load,
                      detail: issue['issue'] as String,
                      end: const Icon(Icons.refresh_rounded),
                    ),
                  if (status.isNotEmpty)
                    Padding(
                      padding: const EdgeInsets.only(bottom: 12),
                      child: Text(
                        status,
                        style: Theme.of(context).textTheme.titleMedium,
                      ),
                    )
                  else if (current.isNotEmpty)
                    Padding(
                      padding: const EdgeInsets.only(bottom: 16),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            '当前模型  ${_modelLabel(current)}',
                            style: Theme.of(context).textTheme.titleMedium,
                          ),
                          if (sourceLabel.isNotEmpty)
                            Text(
                              '当前渠道  $sourceLabel',
                              style: Theme.of(context).textTheme.bodySmall,
                            ),
                        ],
                      ),
                    ),
                  if (!working && switching)
                    const Text('请先取消已选的切换')
                  else if (!working && !cli && disabled)
                    const Text('本轮回复结束后可切换模型')
                  else if (!working && cli && !disabled && chat.has('running'))
                    const Text('本轮照常回复，结束后切换'),
                  if (searchable)
                    Padding(
                      padding: const EdgeInsets.only(bottom: 16),
                      child: TextField(
                        decoration: const InputDecoration(
                          hintText: '搜索供应商或模型',
                          prefixIcon: Icon(Icons.search_rounded),
                        ),
                        onChanged: (v) =>
                            setState(() => query = v.trim().toLowerCase()),
                      ),
                    ),
                  if (independent && saved.isNotEmpty)
                    const Padding(
                      padding: EdgeInsets.only(bottom: 12),
                      child: Text('选择模型后，再指定使用它的助手。'),
                    ),
                  if (!remote && saved.isNotEmpty)
                    for (final row in saved)
                      _HubGroup(row == saved.first ? '已保存的渠道' : '', [
                        Padding(
                          padding: const EdgeInsetsDirectional.fromSTEB(
                            16,
                            0,
                            6,
                            0,
                          ),
                          child: Row(
                            children: [
                              Expanded(
                                child: Text(
                                  row['name'] as String,
                                  maxLines: 2,
                                  overflow: TextOverflow.ellipsis,
                                  style: Theme.of(
                                    context,
                                  ).textTheme.titleMedium,
                                ),
                              ),
                              if (canAssign)
                                TextButton(
                                  onPressed: working || loading
                                      ? null
                                      : () => _editModels(row),
                                  child: const Text('可见范围'),
                                ),
                              if (!independent &&
                                  row['shared'] == true &&
                                  widget.profileId == null &&
                                  query.isEmpty &&
                                  (data?['accessClients'] as List?)?.contains(
                                        program,
                                      ) ==
                                      true &&
                                  chat.text('agentScope').isNotEmpty &&
                                  _scopeModels(row, program).length <
                                      _channelModels(row).length)
                                Tooltip(
                                  message: '调整${row['name']}的可见范围',
                                  child: TextButton(
                                    onPressed: working || loading || switching
                                        ? null
                                        : () => _editModels(row),
                                    child: Text(
                                      '可选 ${_scopeModels(row, program).length} / ${_channelModels(row).length}',
                                    ),
                                  ),
                                ),
                              if (row['shared'] != true ||
                                  options[row['id']]!.length > 5)
                                Tooltip(
                                  message: '获取${row['name']}的更多模型',
                                  child: TextButton(
                                    onPressed: disabled
                                        ? null
                                        : () => _more(row),
                                    child: Text(
                                      row['shared'] == true
                                          ? '全部 ${independent ? _modelsFor(row).length : _scopeModels(row, program).length} 个'
                                          : saved.length > 1
                                          ? '更多模型'
                                          : '获取更多模型',
                                    ),
                                  ),
                                ),
                            ],
                          ),
                        ),
                        for (final item in options[row['id']]!.take(5)) ...[
                          _HubRow(
                            Icons.auto_awesome_outlined,
                            _channelLabel(item, item['model'] as String),
                            disabled
                                ? null
                                : () => _choose(
                                    item,
                                    saved: true,
                                    model: item['override'] == true
                                        ? item['model'] as String
                                        : null,
                                  ),
                            detail:
                                _channelLabel(item, item['model'] as String) ==
                                    item['model']
                                ? null
                                : item['model'] as String,
                            end: check(item),
                          ),
                          if (records(
                            duplicate[(item['id'], item['model'])]?['efforts'],
                          ).isNotEmpty)
                            _HubRow(
                              Icons.tune_rounded,
                              '推理强度',
                              disabled
                                  ? null
                                  : () => _choose(
                                      duplicate[(item['id'], item['model'])]!,
                                    ),
                            ),
                        ],
                      ]),
                  if (!cli && online && visible.isNotEmpty)
                    _HubGroup('主机模型', [
                      for (final row in visible)
                        _HubRow(
                          Icons.auto_awesome_outlined,
                          row['name'] as String,
                          disabled ? null : () => _choose(row),
                          detail: row['label'] as String,
                          end: check(row),
                        ),
                    ]),
                  if (retryable.isNotEmpty)
                    _HubGroup('已登录，暂无模型', [
                      for (final row in retryable)
                        _HubRow(
                          Icons.refresh_rounded,
                          row['name'] as String,
                          working || loading ? null : () => _load(retry: row),
                          detail: '重新获取模型',
                        ),
                    ]),
                  if (unassigned.isNotEmpty)
                    _HubGroup('授权后可分配模型', [
                      for (final row in unassigned)
                        _HubRow(
                          Icons.group_add_outlined,
                          '选择助手',
                          working || loading ? null : () => _editModels(row),
                          detail: row['name'] as String,
                        ),
                    ]),
                  if (!remote)
                    _HubGroup('', [
                      if (offerDsh)
                        _HubRow(
                          _agentGlyph('DSH'),
                          '为 DSH 选择模型',
                          loading || working ? null : _chooseDsh,
                          detail: '仅用于本机 DSH',
                        ),
                      if (manage)
                        _HubRow(
                          Icons.tune_rounded,
                          '管理渠道',
                          working
                              ? null
                              : () => Navigator.pop(
                                  context,
                                  _AccountView.channels,
                                ),
                          detail: '启用渠道或调整可见范围',
                        ),
                      if (emptyLocal)
                        _HubRow(
                          Icons.login_rounded,
                          '账号登录',
                          working
                              ? null
                              : () =>
                                    Navigator.pop(context, _AccountView.signIn),
                        ),
                      if (cli && !requiresModelChannel(chat.text('program')))
                        _HubRow(
                          Icons.account_circle_outlined,
                          '使用 CLI 自带设置',
                          disabled ? null : () => _choose({'id': ''}),
                        ),
                      if (cli && chat.text('program') == 'ANTIGRAVITY')
                        _HubRow(
                          Icons.account_circle_outlined,
                          'Antigravity 官方账号',
                          working
                              ? null
                              : () => _officialLogin(
                                  context,
                                  chat,
                                  'ANTIGRAVITY',
                                ),
                          detail: '在本机登录终端中授权',
                        ),
                      _HubRow(
                        Icons.add_rounded,
                        '填写 API Key',
                        data == null || working ? null : _add,
                        detail: '添加渠道并从供应商获取模型',
                      ),
                    ]),
                  if (remote && (cli || !online))
                    _HubGroup(
                      cli
                          ? '${chat.text('agent')} · 使用电脑上的账号和额度'
                          : '电脑上的 DSH 尚未连接',
                      [
                        if (_hasSshTerminal(chat) ||
                            _hasComputerDshTerminal(chat))
                          _HubRow(
                            Icons.terminal_rounded,
                            chat.has('sshOnly') ? '打开电脑终端' : '电脑 DSH 终端',
                            () => _leaveFor(_ComputerModelAction.terminal),
                            detail: chat.has('sshOnly')
                                ? '在电脑上登录或配置模型'
                                : '切换到 DSH 后登录或配置电脑助手',
                          ),
                        if (cli && !chat.has('relayOnly'))
                          _HubRow(
                            Icons.swap_horiz_rounded,
                            '选择电脑助手',
                            () => _leaveFor(_ComputerModelAction.agent),
                          ),
                        _HubRow(
                          Icons.dns_outlined,
                          chat.has('relayOnly') ? '返回我的电脑' : '管理连接',
                          () => _leaveFor(_ComputerModelAction.hosts),
                        ),
                      ],
                    ),
                  if (!remote && !cli && !online && !independent)
                    _HubGroup('DSH', [
                      _HubRow(
                        Icons.play_circle_outline_rounded,
                        chat.has('installed') ? '启动 DSH' : '准备本机环境',
                        chat.has('busy') ? null : () => chat.action('start'),
                        detail: '启动后可选用 DSH 已配置的模型',
                      ),
                    ]),
                  if (!loading &&
                      visible.isEmpty &&
                      saved.isEmpty &&
                      problem == null &&
                      (query.isNotEmpty || (remote && !cli && online)))
                    Padding(
                      padding: const EdgeInsets.only(bottom: 20),
                      child: Text(query.isEmpty ? '主机暂未返回可选模型' : '没有找到匹配项'),
                    ),
                ],
              ),
            ),
          ],
        ),
      );
    },
  );
}

// 手填渠道和本机 DeepSeek 只测试本人选定的已存模型。方案账号仍需已分配的助手。
Map<String, String> _probeTargets(Wire row) {
  if (row['enabled'] == false ||
      row['available'] == false ||
      row['revision'] is! String ||
      row['id'] is! String) {
    return {};
  }
  final personal = row['account'] != true
      ? row['hasKey'] == true || row['noAuth'] == true
      : _isDeepSeek(row) && row['signedIn'] == true && row['models'] is List;
  if (personal) {
    return {
      for (final id in _channelModels(row))
        if (id.isNotEmpty) id: '',
    };
  }
  if (!_isPlan(row) || row['signedIn'] != true) return {};
  final targets = <String, String>{};
  for (final agent
      in (row['agents'] as List? ?? const []).whereType<String>()) {
    if (agent == 'DSH' || agent == 'ANTIGRAVITY' || !_canChoose(row, agent))
      continue;
    final model = _choiceFor(row, agent);
    if (model.isNotEmpty && _scopeModels(row, agent).contains(model)) {
      targets.putIfAbsent(model, () => agent);
    }
  }
  return targets;
}

class _TestModelDialog extends StatefulWidget {
  const _TestModelDialog(this.chat, this.row, this.targets);
  final ChatModel chat;
  final Wire row;
  final Map<String, String> targets;

  @override
  State<_TestModelDialog> createState() => _TestModelDialogState();
}

class _TestModelDialogState extends State<_TestModelDialog> {
  late final String scope;
  late final String source;
  late String model = widget.targets.containsKey(widget.row['model'])
      ? widget.row['model'] as String
      : widget.targets.keys.first;
  String? lookup, message;
  bool ok = false;
  bool get current =>
      !_computerSession(widget.chat) &&
      widget.chat.id == source &&
      widget.chat.text('agentScope') == scope;

  @override
  void initState() {
    super.initState();
    scope = widget.chat.text('agentScope');
    source = widget.chat.id;
    widget.chat.addListener(_checkOrigin);
  }

  void _checkOrigin() {
    if (current || message != null) return;
    _cancel();
    setState(() => message = '主机或会话已变化，请重新选择渠道。');
  }

  void _cancel() {
    final id = lookup;
    if (id == null) return;
    lookup = null;
    Future<void> cancel() async {
      try {
        await widget.chat.query('hubCancelModelTest', {'lookup': id});
      } on PlatformException {
        // 旧主机可能已释放本次请求。
      } on MissingPluginException {
        // 页面已被宿主销毁。
      }
    }

    unawaited(cancel());
  }

  @override
  void dispose() {
    widget.chat.removeListener(_checkOrigin);
    _cancel();
    super.dispose();
  }

  Future<void> _choose() async {
    final next = await _selectSavedModel(
      context,
      widget.targets.keys.toList(),
      widget.row,
      '测试模型',
      selectedModel: model,
    );
    if (mounted && current && next != null) setState(() => model = next);
  }

  Future<void> _send() async {
    if (lookup != null || message != null || !current) return;
    final id = DateTime.now().microsecondsSinceEpoch.toString();
    setState(() => lookup = id);
    final row = widget.row;
    try {
      final result = await widget.chat.query('hubTestModel', {
        'scope': scope,
        'lookup': id,
        'profileId': row['id'],
        'revision': row['revision'],
        'editRevision': row['editRevision'] ?? row['revision'],
        'model': model,
        'agent': widget.targets[model],
        'confirmed': true,
      });
      if (!mounted || lookup != id || !current) return;
      if (result is! Map || result['message'] is! String) {
        throw PlatformException(code: 'model_test');
      }
      setState(() {
        lookup = null;
        ok = result['ok'] == true;
        message = result['message'] as String;
      });
    } on PlatformException {
      if (mounted && lookup == id) {
        setState(() {
          lookup = null;
          message = '本机未能完成测试，请核对当前渠道。';
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final running = lookup != null;
    final ready = !running && message == null;
    final agent = widget.targets[model]!;
    final choose = ready && widget.targets.length > 1;
    return AlertDialog(
      scrollable: true,
      title: const Text('测试模型'),
      content: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            widget.row['name'] as String,
            style: Theme.of(context).textTheme.titleSmall,
          ),
          if (choose)
            TextButton.icon(
              onPressed: _choose,
              icon: const Icon(Icons.expand_more_rounded),
              label: Text(model),
            )
          else
            Text(model),
          if (agent.isNotEmpty) Text('使用 ${_sourceName(agent)} 已有的渠道授权'),
          if (_isDeepSeek(widget.row)) const Text('仅测试此账号，不更改助手授权。'),
          const SizedBox(height: 12),
          if (ready)
            const Text('将向此模型发送一次简短测试，可能消耗额度。')
          else if (running) ...[
            const LinearProgressIndicator(),
            const SizedBox(height: 12),
            const Text('等待模型回复…'),
          ] else
            Text(
              message!,
              style: TextStyle(
                color: ok ? null : Theme.of(context).colorScheme.error,
              ),
            ),
        ],
      ),
      actions: [
        TextButton(
          onPressed: () {
            _cancel();
            Navigator.pop(context);
          },
          child: Text(
            ready
                ? '取消'
                : running
                ? '取消测试'
                : '关闭',
          ),
        ),
        if (ready) FilledButton(onPressed: _send, child: const Text('发送测试')),
      ],
    );
  }
}

Future<String?> _selectSavedModel(
  BuildContext context,
  List<String> models,
  Wire row,
  String agent, {
  bool complete = true,
  String? selectedModel,
  _GrantGuard? grant,
}) {
  String filter = '';
  final searchable = models.length > 6;
  return showModalBottomSheet<String>(
    context: context,
    isScrollControlled: true,
    showDragHandle: true,
    useSafeArea: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, change) {
        final matches = models
            .where(
              (id) =>
                  _modelMatches(id, filter) ||
                  _modelMatches(_channelLabel(row, id), filter),
            )
            .toList();
        final theme = Theme.of(ctx);
        return Padding(
          padding: EdgeInsets.only(bottom: MediaQuery.viewInsetsOf(ctx).bottom),
          child: ConstrainedBox(
            constraints: BoxConstraints(maxHeight: _modelPanelHeight(ctx)),
            child: LayoutBuilder(
              builder: (ctx, bounds) {
                // 横屏或输入法只留一小块高度时优先给搜索和列表，避免按屏幕百分比把选项推走。
                final compact = bounds.maxHeight < 230;
                return Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    if (!compact)
                      Padding(
                        padding: const EdgeInsets.fromLTRB(20, 0, 20, 10),
                        child: Align(
                          alignment: AlignmentDirectional.centerStart,
                          child: Text(
                            '${row['name']} · $agent',
                            maxLines: 2,
                            overflow: TextOverflow.ellipsis,
                            style: theme.textTheme.titleMedium,
                          ),
                        ),
                      ),
                    if (!complete && bounds.maxHeight > 126)
                      Text(
                        '仅获取部分模型，可在渠道中手动添加',
                        style: theme.textTheme.bodySmall,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    if (searchable)
                      SizedBox(
                        key: const ValueKey('model-search'),
                        height: math.min(63.0, bounds.maxHeight * .54),
                        child: Padding(
                          padding: const EdgeInsets.fromLTRB(16, 2, 16, 6),
                          child: TextField(
                            decoration: const InputDecoration(
                              hintText: '搜索模型',
                              isDense: true,
                              prefixIcon: Icon(Icons.search_rounded, size: 21),
                            ),
                            textInputAction: TextInputAction.search,
                            onChanged: (value) => change(
                              () => filter = value.toLowerCase().trim(),
                            ),
                          ),
                        ),
                      ),
                    Flexible(
                      child: ListView.builder(
                        padding: const EdgeInsets.fromLTRB(10, 0, 10, 12),
                        keyboardDismissBehavior:
                            ScrollViewKeyboardDismissBehavior.onDrag,
                        shrinkWrap: !searchable,
                        itemCount: math.max(1, matches.length),
                        itemBuilder: (context, i) {
                          if (matches.isEmpty)
                            return const Padding(
                              padding: EdgeInsets.all(16),
                              child: Text('没有找到匹配项'),
                            );
                          final id = matches[i];
                          final name = _channelLabel(row, id);
                          final selected =
                              id == (selectedModel ?? row['model']);
                          return Pressable(
                            child: ListTile(
                              contentPadding: const EdgeInsets.symmetric(
                                horizontal: 12,
                              ),
                              title: Text(name),
                              subtitle: name == id ? null : Text(id),
                              selected: selected,
                              trailing: selected
                                  ? const Icon(Icons.check_rounded)
                                  : null,
                              onTap: () => Navigator.pop(ctx, id),
                            ),
                          );
                        },
                      ),
                    ),
                  ],
                );
              },
            ),
          ),
        );
      },
    )._whileGrantCurrent(grant),
  );
}

/// 空主机可以先看模型目录。仅在明确选中模型或保存并使用时才创建首个对话。
Future<bool> _openFirstSession(ChatModel chat) async {
  if (chat.id.isNotEmpty) return !chat.has('cli');
  final origin = (chat.text('host'), chat.has('remote'));
  final result = Completer<bool>();
  final initialError = chat.text('composeError');
  var creating = chat.has('creating');
  void observe() {
    if (result.isCompleted) return;
    if (!chat.has('online') ||
        chat.has('cli') ||
        origin != (chat.text('host'), chat.has('remote'))) {
      result.complete(false);
    } else if (chat.id.isNotEmpty) {
      result.complete(true);
    } else if (chat.has('creating')) {
      creating = true;
    } else if (creating ||
        (chat.text('composeError').isNotEmpty &&
            chat.text('composeError') != initialError)) {
      result.complete(false);
    }
  }

  chat.addListener(observe);
  try {
    if (!creating && !await chat.tryAction('create', {})) return false;
    observe();
    final ok = await result.future.timeout(
      const Duration(seconds: 20),
      onTimeout: () => false,
    );
    if (!ok) chat.message('暂时无法新建对话，请检查 DSH 连接后重试');
    return ok;
  } finally {
    chat.removeListener(observe);
  }
}
