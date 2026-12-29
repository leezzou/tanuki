part of 'main.dart';

// 仅列出宿主能够启动的原生命令，空下载源表示使用主机 PATH 中的程序。
const _agentPrograms = [
  ('CODEX', 'Codex', 'codex', '@openai/codex'),
  ('CLAUDE', 'Claude Code', 'claude', '@anthropic-ai/claude-code'),
  ('GEMINI', 'Gemini CLI', 'gemini', '@google/gemini-cli'),
  ('OPENCODE', 'OpenCode', 'opencode', 'opencode-ai'),
  ('QWEN', 'Qwen Code', 'qwen', '@qwen-code/qwen-code'),
  ('GOOSE', 'Goose', 'goose', 'https://github.com/aaif-goose/goose/releases'),
  ('PI', 'Pi', 'pi', 'https://github.com/earendil-works/pi/releases'),
  (
    'ANTIGRAVITY',
    'Antigravity',
    'agy',
    'https://storage.googleapis.com/antigravity-public/antigravity-cli/',
  ),
  ('CUSTOM', '自定义 CLI', 'douya-agent', null),
];

IconData _agentGlyph(String program) => switch (program) {
  'DSH' => Icons.eco_outlined,
  'CODEX' => Icons.terminal_rounded,
  'CLAUDE' => Icons.brightness_high_rounded,
  'GEMINI' => Icons.auto_awesome_rounded,
  'OPENCODE' => Icons.code_rounded,
  'QWEN' => Icons.hub_outlined,
  'GOOSE' => Icons.draw_outlined,
  'PI' => Icons.functions_rounded,
  'ANTIGRAVITY' => Icons.change_history_rounded,
  _ => Icons.extension_outlined,
};

class _AgentMark extends StatelessWidget {
  const _AgentMark(this.program);
  final String program;

  @override
  Widget build(BuildContext context) {
    final tint = _sourceColor(program, Theme.of(context).colorScheme);
    return Container(
      width: 32,
      height: 32,
      decoration: BoxDecoration(
        color: tint.withValues(alpha: .13),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Icon(_agentGlyph(program), color: tint, size: 19),
    );
  }
}

bool _agentReady(ChatModel chat) =>
    chat.has('agentReady') ||
    chat.has('sshOnly') ||
    chat.has('installed') ||
    chat.has('online');

// 运行许可和已安装的程序是两种状态。缺少 npm 只限制需要它的安装，不拦截已有 CLI。
String? _agentRuntimeIssue(ChatModel chat, {bool receipt = true}) {
  if (!_agentReady(chat) ||
      chat.has('remote') ||
      chat.has('sshOnly') ||
      chat.has('relayOnly'))
    return null;
  if (chat.has('engineUnavailable')) return _RuntimeIssue.unavailable.title;
  if (chat.has('engineFallback')) return _RuntimeIssue.manual.title;
  if (chat.has('runtimeStopped')) return _RuntimeIssue.stopped.title;
  if (!receipt) return null;
  // 宿主在打开管道前再次核验。回执可能比设备状态先到，只有重新获取清单才能清除。
  return switch (chat.text('agentRuntimeIssue')) {
    'STOPPED' => _RuntimeIssue.stopped.title,
    'SELECTION' => _RuntimeIssue.manual.title,
    'PROJECT' => '项目映射已失效',
    _ => null,
  };
}

bool _dshInstalled(ChatModel chat) =>
    chat.has('online') ||
    (chat.has('remote') || !chat.has('dshNeedsRepair')) &&
        (chat.has('installed') ||
            RegExp(r'^\d+\.\d+\.\d+').hasMatch(chat.text('dsh')));
bool _chooseAgentFirst(ChatModel chat) =>
    !chat.has('cli') &&
    !chat.has('remote') &&
    !chat.has('sshOnly') &&
    !chat.has('relayOnly') &&
    _agentReady(chat) &&
    !_dshInstalled(chat);

// 只有完整清单中的每个程序都返回同一种诊断，才收起逐项安装入口。
({String title, String detail})? _sshInventoryProblem(List<Wire> rows) {
  if (rows.length != _agentPrograms.length ||
      !_agentPrograms.every(
        (entry) => rows.any((row) => row['program'] == entry.$1),
      )) {
    return null;
  }
  if (rows.every((row) => row['state'] == 'NO_NODE')) {
    return (
      title: 'SSH 找不到 Node.js',
      detail:
          '请在电脑上安装 Node.js，或确认非交互式 SSH 的 PATH 能找到 node。Mac 可检查 Homebrew 的安装路径。',
    );
  }
  if (rows.every(
    (row) => row['state'] == 'FAILED' && row['invalidInventory'] == true,
  )) {
    return (
      title: '未收到有效的助手清单',
      detail:
          'Windows 原生助手请在「连接电脑」里扫码配对豆芽电脑端。SSH 助手需要 POSIX Shell 和 Node.js，也可以连接 WSL 中的 SSH 服务。',
    );
  }
  return null;
}

bool _inProgress(Wire row) =>
    const {'START', 'DOWNLOAD', 'VERIFY', 'RETRY'}.contains(row['state']);

double? _fraction(Wire row) {
  final size = row['total'];
  final received = row['received'];
  if (row['state'] != 'DOWNLOAD' ||
      size is! int ||
      size <= 0 ||
      received is! int ||
      received < 0 ||
      received > size)
    return null;
  return received / size;
}

String _setupLabel(Wire row, String command) {
  final label = switch (row['state']) {
    'START' => '准备中',
    'DOWNLOAD' => switch (_fraction(row)) {
      final double value => '下载 ${(value * 100).floor()}%',
      null => '正在下载',
    },
    'RETRY' => '下载中断，正在重试',
    'NETWORK_ERROR' => '下载中断，请检查网络后重试',
    'SERVER_ERROR' => '下载源暂不可用，请稍后重试',
    'TLS_ERROR' => '无法验证下载源证书，请检查系统时间和网络',
    'DOWNLOAD_TIMEOUT' => '下载超时，请换用稳定网络',
    'NPM_FAILED' => 'npm 下载失败，请检查网络和存储空间',
    'HASH_MISMATCH' => '安装包校验不一致，已停止安装',
    'NO_SPACE' => '存储不足，请先清理空间',
    'UNPACK_FAILED' => '解压失败，请检查存储空间和 tar 命令',
    'VERIFY' => '正在校验',
    'INSTALLED' => _managedVersion(row),
    'CHANGED' => '版本已变化，请重新检查更新',
    'AVAILABLE' => '已找到命令',
    'MISSING' => command == 'douya-agent' ? '未找到 $command' : '未安装',
    'NO_NODE' || 'OLD_NODE' =>
      command == 'qwen' ? '需要 Node.js 22 或更高版本' : '需要 Node.js 20 或更高版本',
    'NO_NPM' => '请在主机上安装 npm',
    'UNSUPPORTED' => '当前系统或架构不支持安装',
    'FAILED' => '检查未通过，请核对安装目录和权限',
    'TIMEOUT' => '操作超时，请重新检测',
    'BUSY' => '主机正忙，请稍后重试',
    _ => '',
  };
  if (label.isEmpty) return command;
  final elapsed = row['elapsed'];
  return elapsed is int && elapsed >= 0 ? '$label · $elapsed 秒' : label;
}

Future<void> showCodexLogin(BuildContext context, ChatModel chat) =>
    chooseAgent(context, chat, loginProgram: 'CODEX');

/// 登录入口只选择手机上的受管程序，和普通对话选择器共用安装确认与实时进度。
Future<void> _officialLogin(
  BuildContext context,
  ChatModel chat,
  String program,
) async {
  if (chat.has('remote') || chat.has('sshOnly') || chat.has('relayOnly'))
    return;
  if (program != 'CODEX' && !allowsLoginTerminal(program)) return;
  if (!_agentReady(chat)) {
    await _pushHub(context, _RuntimePage(chat));
  } else {
    await chooseAgent(context, chat, loginProgram: program);
  }
}

Future<void> chooseAgent(
  BuildContext context,
  ChatModel chat, {
  String? loginProgram,
  String? updateProgram,
  bool forParallel = false,
  void Function(String program, String? customRevision)? onPrepared,
}) async {
  if (loginProgram != null &&
      loginProgram != 'CODEX' &&
      !allowsLoginTerminal(loginProgram)) {
    chat.message('请在「账号与模型」选择已授权的模型');
    return;
  }
  (String, String, bool, bool, String) currentTarget() => (
    chat.id,
    chat.text('host'),
    chat.has('sshOnly'),
    chat.has('remote'),
    chat.text('agentScope'),
  );
  var target = currentTarget();
  // 本机冷启动先展示空会话，慢一些才恢复上次 DSH 对话。只接纳本次启动的首次绑定。
  final restoring =
      target.$1.isEmpty &&
      !target.$3 &&
      !target.$4 &&
      target.$5.isNotEmpty &&
      !chat.has('cli') &&
      (chat.has('serviceStarting') || chat.has('agentBusy'));
  var changed = false;
  void observe() {
    final now = currentTarget();
    if (changed || target == now) return;
    if (restoring &&
        target.$1.isEmpty &&
        now.$1.isNotEmpty &&
        now.$2 == target.$2 &&
        now.$5 == target.$5 &&
        !now.$3 &&
        !now.$4 &&
        !chat.has('cli') &&
        chat.has('online')) {
      target = now;
      return;
    }
    changed = true;
  }

  Wire? selectedModel;
  chat.addListener(observe);
  try {
    final result = await showModalBottomSheet<String>(
      context: context,
      sheetAnimationStyle: panelMotion(context),
      showDragHandle: true,
      isScrollControlled: true,
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .9,
      ),
      builder: (ctx) => _AgentPicker(
        chat: chat,
        onSelect: (selection) => selectedModel = selection,
        preparing: onPrepared != null,
        current: () => !changed,
        loginProgram: loginProgram,
        updateProgram: updateProgram,
        forParallel: forParallel,
      ),
    );
    if (!context.mounted || result == null || changed) return;
    if (_agentRuntimeIssue(chat) != null &&
        result != 'accounts' &&
        result != 'hosts')
      return;
    if (result == 'codexReady') {
      // 登录不改变渠道。回到普通选择器重新查询分配，用户再决定是否启动。
      if (loginProgram != 'CODEX' ||
          chat.text('codexLogin') != 'success' ||
          chat.has('remote') ||
          chat.has('sshOnly') ||
          chat.has('relayOnly') ||
          !_agentReady(chat))
        return;
      await chooseAgent(context, chat);
    } else if (result == 'login') {
      if (loginProgram == null ||
          !allowsLoginTerminal(loginProgram) ||
          chat.has('remote') ||
          chat.has('sshOnly') ||
          chat.has('relayOnly') ||
          !_agentReady(chat) ||
          chat.has('agentBusy') ||
          !chat
              .rows('agentSetup')
              .any(
                (row) =>
                    row['program'] == loginProgram &&
                    row['state'] == 'INSTALLED',
              ))
        return;
      await _pushHub(
        context,
        LoginTerminal(program: loginProgram, label: _sourceName(loginProgram)),
      );
    } else if (result == 'dshUpdate' &&
        !chat.has('remote') &&
        !chat.has('sshOnly')) {
      _pushHub(context, _RuntimePage(chat));
      if (!chat.has('busy')) await chat.action('hubCheck');
    } else if (result == 'repairDsh') {
      if (!chat.has('remote') &&
          !chat.has('sshOnly') &&
          !chat.has('busy') &&
          chat.has('dshNeedsRepair')) {
        await chat.action('maintenance');
      }
    } else if (result == 'installDsh') {
      if (!chat.has('remote') && chat.has('agentReady') && !chat.has('busy')) {
        await chat.action('hubInstallDsh');
      }
    } else if (result == 'sshTerminal') {
      if (_hasSshTerminal(chat)) _computerTerminal(context, chat);
    } else if (result == 'accounts') {
      await showAccounts(context, chat);
    } else if (result == 'hosts' || result == 'start') {
      await chat.action(result);
    } else if (onPrepared != null && _agentReady(chat)) {
      onPrepared(result, selectedModel?['customRevision'] as String?);
    } else if (forParallel && result != 'DSH' && _agentReady(chat)) {
      await chat.tryAction('parallelAdd', {
        'program': result,
        ...?selectedModel,
      });
    } else if (result == 'DSH' || _agentReady(chat)) {
      final launched = await chat.tryAction('agent', {
        'program': result,
        ...?selectedModel,
      });
      if (launched && context.mounted) {
        Navigator.of(context).popUntil((route) => route.isFirst);
      }
    }
  } finally {
    chat.removeListener(observe);
  }
}

// DSH 内已有的旧授权依赖本机服务，新登录的 DeepSeek 账号由手机直接管理。
bool _usesDshLogin(Wire row) =>
    row['account'] == true && row['provider'] == 'deepseek-account';

// 首次使用须明确选中计费渠道。多个账号即使有同名模型，也各自列出。
Future<(Wire, String)?> _pickLaunchModel(
  BuildContext context,
  String label,
  String program,
  List<Wire> options,
) {
  var query = '';
  final models = [
    for (final row in options)
      for (final id in _scopeModels(row, program)) (row, id),
  ];
  return showModalBottomSheet<(Wire, String)>(
    context: context,
    isScrollControlled: true,
    showDragHandle: true,
    sheetAnimationStyle: panelMotion(context),
    useSafeArea: true,
    builder: (ctx) => Padding(
      padding: EdgeInsets.only(bottom: MediaQuery.viewInsetsOf(ctx).bottom),
      child: StatefulBuilder(
        builder: (ctx, refresh) {
          final results = query.isEmpty
              ? models
              : models
                    .where(
                      (entry) =>
                          _modelMatches(entry.$2, query) ||
                          _modelMatches(
                            _channelLabel(entry.$1, entry.$2),
                            query,
                          ) ||
                          _modelMatches(entry.$1['name'] as String, query),
                    )
                    .toList();
          return ConstrainedBox(
            constraints: BoxConstraints(
              maxHeight: MediaQuery.sizeOf(ctx).height * .74,
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(20, 0, 20, 14),
                  child: Align(
                    alignment: Alignment.centerLeft,
                    child: Text(
                      '$label · 选择模型',
                      style: Theme.of(ctx).textTheme.titleLarge,
                    ),
                  ),
                ),
                if (models.length > 7)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                    child: TextField(
                      decoration: const InputDecoration(
                        prefixIcon: Icon(Icons.search),
                        hintText: '搜索模型或渠道',
                      ),
                      onChanged: (value) => refresh(() => query = value.trim()),
                    ),
                  ),
                if (results.isEmpty)
                  const Padding(
                    padding: EdgeInsets.all(20),
                    child: Text('没有匹配的模型'),
                  ),
                Flexible(
                  child: ListView.builder(
                    shrinkWrap: true,
                    itemCount: results.length,
                    keyboardDismissBehavior:
                        ScrollViewKeyboardDismissBehavior.onDrag,
                    itemBuilder: (context, index) {
                      final (row, id) = results[index];
                      final selected =
                          (row['agents'] as List?)?.contains(program) == true &&
                          _choiceFor(row, program) == id;
                      final name = _channelLabel(row, id);
                      return ListTile(
                        contentPadding: const EdgeInsets.symmetric(
                          horizontal: 20,
                        ),
                        leading: Icon(
                          selected
                              ? Icons.check_circle
                              : Icons.auto_awesome_outlined,
                        ),
                        title: Text(name),
                        subtitle: Text(
                          [row['name'], if (id != name) id].join(' · '),
                        ),
                        selected: selected,
                        onTap: () => Navigator.pop(ctx, (row, id)),
                      );
                    },
                  ),
                ),
                const SizedBox(height: 12),
              ],
            ),
          );
        },
      ),
    ),
  );
}

class _AgentPicker extends StatefulWidget {
  const _AgentPicker({
    required this.chat,
    required this.current,
    required this.loginProgram,
    required this.updateProgram,
    required this.onSelect,
    required this.preparing,
    required this.forParallel,
  });
  final String? loginProgram;
  final String? updateProgram;
  final ValueChanged<Wire> onSelect;
  final bool preparing;
  bool get updateOnly => updateProgram != null;
  bool get loginOnly => loginProgram != null;
  bool get codexOnly => loginProgram == 'CODEX';
  final bool forParallel;
  final ChatModel chat;
  final bool Function() current;
  @override
  State<_AgentPicker> createState() => _AgentPickerState();
}

class _AgentPickerState extends State<_AgentPicker> {
  ChatModel get chat => widget.chat;
  bool sending = false;
  bool scanning = false;
  bool loadingOptions = false;
  bool optionsFailed = false;
  bool refreshing = false;
  String? refreshIssue;
  Wire options = const {};
  (Object?, Object?)? _agySeen;

  (Object?, Object?) _agyVersion() {
    final row = chat
        .rows('agentSetup')
        .where((item) => item['program'] == 'ANTIGRAVITY')
        .firstOrNull;
    return (row?['state'], row?['version']);
  }

  // 安装或更新结束后，重新读取这台设备当前版本获准使用的渠道。
  void _onAgyVersion() {
    if (!mounted ||
        _agySeen == null ||
        scanning ||
        busy ||
        loadingOptions ||
        refreshing ||
        remote ||
        !widget.current() ||
        _agySeen == _agyVersion())
      return;
    _readOptions();
  }

  bool _assigned(String program) => records(
    options['profiles'],
  ).any((row) => (row['agents'] as List?)?.contains(program) == true);

  bool _refreshable(Wire row, String program) {
    final compatible = options['compatible'] as Map?;
    final supported = compatible?[row['provider']] as List?;
    if ((row['localCustom'] == true && program != 'CUSTOM') ||
        supported?.contains(program) != true) {
      return false;
    }
    if (program == 'ANTIGRAVITY' &&
        (options['managedAntigravity'] != true || row['antigravity'] != true))
      return false;
    final visible = row['visible'];
    final limit = (row['modelAccess'] as Map?)?[program];
    return (_isDeepSeek(row) || _isPlan(row)) &&
        row['signedIn'] == true &&
        row['enabled'] != false &&
        (row['available'] == false || _channelModels(row).isEmpty) &&
        visible is List &&
        visible.contains(program) &&
        (limit is! List || limit.isNotEmpty);
  }

  // 区分从未配置渠道和已有账号暂时拿不到模型。后者不应引导用户重复登录 ChatGPT。
  bool _needsModels(String program, Wire state) {
    if (remote ||
        widget.loginOnly ||
        widget.updateOnly ||
        widget.preparing ||
        optionsFailed ||
        !const {'INSTALLED', 'AVAILABLE'}.contains(state['state']))
      return false;
    if (program == 'ANTIGRAVITY' && options['managedAntigravity'] != true)
      return false;
    final empty = _agentOptions(options, program).isEmpty;
    if (empty && _assigned(program)) return true;
    final compatible = options['compatible'] as Map?;
    return records(options['profiles']).any(
      (row) =>
          (row['localCustom'] != true || program == 'CUSTOM') &&
          (compatible?[row['provider']] as List?)?.contains(program) == true &&
          (empty || _refreshable(row, program)),
    );
  }

  Future<void> _refreshModels(Set<String> programs) async {
    bool current() =>
        mounted &&
        widget.current() &&
        !remote &&
        !chat.has('relayOnly') &&
        _agentReady(chat);
    if (!current() || refreshing || busy || loadingOptions) return;
    setState(() {
      refreshing = true;
      refreshIssue = null;
    });
    String? issue;
    try {
      // 先重读可见范围，再逐账号请求。刷新只更新目录，不分配模型和启动 Agent。
      await _readOptions();
      if (!current() || optionsFailed) return;
      var requested = false;
      for (final row in records(options['profiles'])) {
        if (!programs.any((program) => _refreshable(row, program))) continue;
        requested = true;
        try {
          final result = await chat.query(
            _isDeepSeek(row) ? 'hubDeepSeekRefresh' : 'hubPlanRefresh',
            {'profileId': row['id']},
          );
          if (result is Map &&
              result['issue'] is String &&
              result['issue'] != '') {
            issue ??= result['issue'] as String;
          }
        } on PlatformException {
          issue ??= '获取模型失败，请稍后重试';
        }
        if (!current()) return;
      }
      if (requested) await _readOptions();
      if (current()) refreshIssue = issue ?? '请检查渠道开关与 Agent 可见范围';
    } finally {
      if (mounted) setState(() => refreshing = false);
    }
  }

  Future<void> _readOptions() async {
    final scope = chat.text('agentScope');
    if (remote || widget.loginOnly || widget.updateOnly || scope.isEmpty)
      return;
    setState(() {
      loadingOptions = true;
      optionsFailed = false;
    });
    try {
      final response = await chat.query('hubLaunchOptions', {'scope': scope});
      if (!mounted || !widget.current() || scope != chat.text('agentScope'))
        return;
      if (response is! Map || response['profiles'] is! List) {
        options = const {};
        optionsFailed = true;
        return;
      }
      options = Wire.from(response);
      _agySeen = _agyVersion();
    } on PlatformException {
      if (!mounted || !widget.current() || scope != chat.text('agentScope')) {
        return;
      }
      options = const {};
      optionsFailed = true;
    } finally {
      if (mounted) setState(() => loadingOptions = false);
    }
  }

  Wire? get _custom {
    final row = options['customCli'];
    if (!_localCustomAvailable(chat)) return null;
    if (optionsFailed) return {'error': '管理本机脚本'};
    return row is Map ? Wire.from(row) : null;
  }

  Future<void> _manageCustom() async {
    if (!mounted || !widget.current() || busy || !_localCustomAvailable(chat))
      return;
    await _pushHub(context, _CustomCliPage(chat));
    if (mounted && widget.current()) await _readOptions();
  }

  Future<bool> _confirmDshLogin(
    BuildContext ctx,
    String label,
    String model,
  ) async {
    final online = chat.has('online');
    final ready = online || chat.has('installed');
    final message = !ready
        ? '需要先安装本机 DSH。'
        : online
        ? '将使用本机 DSH 中已登录的 DeepSeek 账号。'
        : '将启动本机 DSH，使用其中的 DeepSeek 账号。';
    final action = await showDialog<String>(
      context: ctx,
      animationStyle: panelMotion(ctx),
      builder: (dialog) => AlertDialog(
        scrollable: true,
        title: const Text('使用本机 DSH 账号？'),
        content: Text(
          '$label · $model\n\n'
          '${message}也可独立登录 DeepSeek，无需启动 DSH。原分配会保留。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(dialog),
            child: const Text('取消'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(dialog, 'login'),
            child: const Text('独立登录'),
          ),
          if (ready)
            FilledButton(
              onPressed: () => Navigator.pop(dialog, 'use'),
              child: Text(online ? '继续使用' : '启动并使用'),
            ),
        ],
      ),
    );
    if (!mounted ||
        !ctx.mounted ||
        !widget.current() ||
        remote ||
        chat.has('relayOnly'))
      return false;
    if (action == 'login') {
      await _pushHub(ctx, _Accounts(chat, initial: _AccountView.signIn));
      if (mounted && widget.current()) await _readOptions();
      return false;
    }
    // 确认期间启动条件发生变化，不能把用户同意“继续使用”解释为同意重启。
    if (action != 'use' || busy || loadingOptions || refreshing) return false;
    if (online != chat.has('online') || !online && !chat.has('installed')) {
      chat.message('本机 DSH 状态已变化，请重新选择助手');
      return false;
    }
    return true;
  }

  Future<void> _sshKeyHelp(String program, String label) async {
    final filename = program.toLowerCase();
    final refresh = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        title: Text('$label · SSH 渠道'),
        scrollable: true,
        content: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text('在 SSH 主机用普通用户创建以下文件。目录权限设为 700，文件设为 600。'),
            const SizedBox(height: 12),
            SelectableText('~/.douya-ssh/$filename.json'),
            const SizedBox(height: 8),
            const SelectableText(
              '{"apiKey":"专用密钥","model":"模型 ID"}',
              style: TextStyle(fontFamily: 'monospace', fontSize: 13),
            ),
            const SizedBox(height: 12),
            const Text(
              '默认使用官方 API。可添加 baseUrl 指向同协议的 HTTPS 或主机回环地址。密钥只保留在电脑上，请勿粘贴到聊天。',
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('关闭'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('重新检测'),
          ),
        ],
      ),
    );
    if (refresh == true && mounted && widget.current() && remote)
      await _inspect();
  }

  Future<void> _launch(
    BuildContext ctx,
    String program,
    String label,
    List<Wire> channels, {
    Wire? bound,
    String? sshRevision,
  }) async {
    final epoch = runtimeEpoch;
    if (_agentRuntimeIssue(chat) != null ||
        widget.loginOnly ||
        loadingOptions ||
        refreshing ||
        busy ||
        !widget.current())
      return;
    if (remote && requiresModelChannel(program)) {
      if (sshRevision == null) {
        await _sshKeyHelp(program, label);
        return;
      }
      final scope = chat.text('agentScope');
      if (scope.isEmpty || widget.preparing || chat.has('relayOnly')) return;
      widget.onSelect({'sshScope': scope, 'sshRevision': sshRevision});
      Navigator.pop(ctx, program);
      return;
    }
    final custom = program == 'CUSTOM' ? _custom : null;
    if (custom != null &&
        (custom['enabled'] != true || custom['revision'] is! String))
      return;
    final selection = <String, dynamic>{
      if (custom != null) ...{
        'scope': chat.text('agentScope'),
        'customRevision': custom['revision'],
      },
    };
    if (widget.preparing) {
      if (custom != null) widget.onSelect(selection);
      Navigator.pop(ctx, program);
      return;
    }
    final scope = chat.text('agentScope');
    if (!remote && scope.isEmpty) {
      chat.message('尚未确认当前主机，请重新打开助手列表');
      return;
    }
    if (!remote && (optionsFailed || options['profiles'] is! List)) {
      await _readOptions();
      if (!mounted || !widget.current()) return;
      if (optionsFailed) chat.message('账号读取失败，请重试');
      return;
    }
    if (!remote && channels.isEmpty) {
      // 没有可用渠道不能等同于同意使用稍后出现的账号。仅在本机确实未绑定时使用 CLI 自带设置。
      if (requiresModelChannel(program) || _assigned(program)) {
        Navigator.pop(ctx, 'accounts');
        return;
      }
      widget.onSelect({...selection, 'scope': scope, 'useDefault': true});
    } else if (channels.isNotEmpty) {
      final selected = bound == null || _needsChoice(bound, program)
          ? await _pickLaunchModel(ctx, label, program, channels)
          : (bound, _choiceFor(bound, program));
      if (selected == null ||
          epoch != runtimeEpoch ||
          _agentRuntimeIssue(chat) != null ||
          !ctx.mounted ||
          !mounted ||
          !widget.current() ||
          busy ||
          remote)
        return;
      final row = selected.$1;
      if (_usesDshLogin(row)) {
        final requested = chat.has('online') ? null : options['dshStartId'];
        if (!await _confirmDshLogin(
              ctx,
              label,
              _channelLabel(row, selected.$2),
            ) ||
            !mounted ||
            !ctx.mounted ||
            epoch != runtimeEpoch ||
            _agentRuntimeIssue(chat) != null ||
            !widget.current())
          return;
        if (!chat.has('online')) {
          if (requested is! String || requested != options['dshStartId']) {
            chat.message('启动条件已变化，请重新选择助手');
            return;
          }
          selection['startBoundDsh'] = requested;
        }
      }
      widget.onSelect({
        ...selection,
        'profileId': row['id'],
        'revision': row['revision'],
        'model': selected.$2,
        'scope': scope,
      });
    }
    if (ctx.mounted && widget.current()) Navigator.pop(ctx, program);
  }

  bool get busy =>
      chat.has('agentBusy') ||
      chat.has('checkingAgents') ||
      sending ||
      chat.rows('agentSetup').any(_inProgress);
  bool get remote => chat.has('remote') || chat.has('sshOnly');
  String get host => _hostLabel(chat);

  @override
  void initState() {
    super.initState();
    // 首次可用和每次恢复后各检查一次，不随对话帧重复发请求。
    chat.addListener(_whenReady);
    chat.addListener(_onAgyVersion);
    _whenReady();
  }

  Object? scheduled;
  bool inRuntime = false;
  bool recovering = false;
  bool wasBlocked = false;
  int runtimeEpoch = 0;

  void _whenReady() {
    if (!mounted || !widget.current()) return;
    // 同一主机短暂失去运行许可，也要让旧的安装、更新和选模确认失效。
    final blocked = _agentRuntimeIssue(chat) != null;
    if (blocked && !wasBlocked) runtimeEpoch++;
    wasBlocked = blocked;
    if (_agentRuntimeIssue(chat, receipt: false) != null) {
      recovering = true;
      scheduled = null;
      return;
    }
    if (inRuntime ||
        scheduled != null ||
        busy ||
        !_agentReady(chat) ||
        chat.has('relayOnly') ||
        chat.text('codexLogin') == 'pending' ||
        (widget.loginOnly && remote))
      return;
    final ticket = Object();
    scheduled = ticket;
    final epoch = runtimeEpoch;
    final recheck = recovering || blocked;
    scanning = recheck || !widget.loginOnly;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || scheduled != ticket || inRuntime) return;
      if (busy ||
          !widget.current() ||
          !_agentReady(chat) ||
          chat.text('codexLogin') == 'pending') {
        setState(() {
          scheduled = null;
          scanning = false;
        });
        return;
      }
      recovering = false;
      final readOnly = recheck || epoch != runtimeEpoch;
      if (readOnly || !widget.loginOnly) {
        // 恢复后只重读本机清单，不重放之前的更新、登录、选模或对话。
        _inspect(online: widget.updateOnly && !readOnly);
      } else if (!remote) {
        final target = widget.loginProgram!;
        if (!chat
            .rows('agentSetup')
            .any(
              (row) => row['program'] == target && row['state'] == 'INSTALLED',
            )) {
          setup(target, _sourceName(target));
        }
      }
    });
  }

  @override
  void dispose() {
    chat.removeListener(_whenReady);
    chat.removeListener(_onAgyVersion);
    super.dispose();
  }

  Future<void> _inspect({bool online = false}) async {
    if (!mounted ||
        !widget.current() ||
        busy ||
        !_agentReady(chat) ||
        _agentRuntimeIssue(chat, receipt: online) != null)
      return;
    setState(() => scanning = true);
    try {
      if (online) {
        await chat.action('agentUpdates', {
          'scope': chat.text('agentScope'),
          if (widget.updateOnly) 'program': widget.updateProgram,
        });
      } else {
        // 受管渠道以这次安装清单核验的版本为准。
        await chat.action('agentInventory');
        if (mounted && widget.current()) await _readOptions();
      }
    } finally {
      if (mounted) setState(() => scanning = false);
    }
  }

  bool get _npmMissing => !remote && chat.has('npmMissing');

  bool _requiresRepair(String? name) =>
      _npmMissing &&
      name != null &&
      name.isNotEmpty &&
      !name.startsWith('https://');

  Future<void> _openRepair() => _pushHub(context, _RuntimePage(chat));

  Future<void> _recoverRuntime() async {
    if (inRuntime || !widget.current() || remote || chat.has('relayOnly'))
      return;
    inRuntime = true;
    runtimeEpoch++;
    try {
      await _openRepair();
    } finally {
      inRuntime = false;
      if (mounted && widget.current()) {
        recovering = true;
        scheduled = null;
        _whenReady();
      }
    }
  }

  Future<void> updateProgram(Wire row, String label) async {
    final program = row['program'];
    final epoch = runtimeEpoch;
    bool valid() =>
        mounted &&
        epoch == runtimeEpoch &&
        _agentRuntimeIssue(chat) == null &&
        widget.current() &&
        !busy &&
        !scanning &&
        _agentReady(chat) &&
        chat.text('codexLogin') != 'pending' &&
        program != 'CUSTOM' &&
        chat
            .rows('agentSetup')
            .any(
              (now) =>
                  now['program'] == program &&
                  _hasUpgrade(now) &&
                  now['version'] == row['version'] &&
                  now['targetVersion'] == row['targetVersion'],
            );
    if (!valid()) return;
    final source = _agentPrograms
        .where((item) => item.$1 == program)
        .firstOrNull
        ?.$4;
    if (_requiresRepair(source)) return _openRepair();
    final count = _openAgents(
      chat,
    ).where((s) => s['program'] == program).length;
    final ok = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: Text('更新 $label？'),
        content: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              '$host · ${row['version']} → ${row['targetVersion']}',
              style: Theme.of(ctx).textTheme.titleSmall,
            ),
            const SizedBox(height: 12),
            Text(
              count == 0
                  ? '下载并校验官方发布包。登录和模型设置会保留。'
                  : '更新成功后，$count 个已打开的对话会在下一条消息使用新版。正在生成的回复不会中断。',
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认更新'),
          ),
        ],
      ),
    );
    if (ok != true || !valid()) return;
    if (_requiresRepair(source)) return _openRepair();
    setState(() => sending = true);
    try {
      await chat.action('updateAgent', {
        'scope': chat.text('agentScope'),
        'program': program,
        'version': row['version'],
        'targetVersion': row['targetVersion'],
      });
    } finally {
      if (mounted) setState(() => sending = false);
    }
  }

  // 仅请求宿主打开独立授权页。登录结果、取消确认都由宿主回传。
  Future<void> login({bool cancel = false}) async {
    if (remote ||
        !widget.current() ||
        sending ||
        !chat
            .rows('agentSetup')
            .any(
              (row) => row['program'] == 'CODEX' && row['state'] == 'INSTALLED',
            ) ||
        cancel != (chat.text('codexLogin') == 'pending'))
      return;
    if (!cancel &&
        (!_agentReady(chat) || busy || _agentRuntimeIssue(chat) != null))
      return;
    setState(() => sending = true);
    try {
      await chat.action(cancel ? 'cancelCodexLogin' : 'loginCodex');
    } finally {
      if (mounted) setState(() => sending = false);
    }
  }

  Future<void> setup(String program, String label, [String? package]) async {
    final epoch = runtimeEpoch;
    bool valid() =>
        mounted &&
        widget.current() &&
        _agentReady(chat) &&
        !busy &&
        epoch == runtimeEpoch &&
        _agentRuntimeIssue(chat) == null;
    if (!valid()) return;
    if (package != null) {
      if (_requiresRepair(package)) return _openRepair();
      final name = host;
      final confirmed = await showDialog<bool>(
        context: context,
        animationStyle: panelMotion(context),
        builder: (ctx) => AlertDialog(
          title: Text('安装 $label？'),
          scrollable: true,
          content: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                package.startsWith('https://')
                    ? '将在「$name」上下载官方发布包。\n$package'
                    : '将在「$name」上通过 npm 从 https://registry.npmjs.org 下载 $package 及其依赖。',
              ),
              const SizedBox(height: 12),
              const Text('独立命令目录'),
              SelectableText(
                '~/.local/share/douya-cli/$program/current/node_modules/.bin',
                style: const TextStyle(fontFamily: 'monospace', fontSize: 13),
              ),
              const SizedBox(height: 12),
              Text(
                requiresModelChannel(program)
                    ? remote
                          ? '安装后在 SSH 主机配置豆芽专用 API Key 和模型。'
                          : '安装后请在「账号与模型」选择已授权的模型或填写 API Key。'
                    : remote
                    ? '可在「$host」上登录。请勿在对话中发送凭证。'
                    : program == 'CODEX'
                    ? '可使用已配置的 DeepSeek、API Key 或 ChatGPT 账号。'
                    : '安装后可选择兼容的模型渠道或使用官方登录。',
              ),
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('确认安装'),
            ),
          ],
        ),
      );
      if (confirmed != true || !valid()) return;
      if (_requiresRepair(package)) return _openRepair();
    }
    setState(() => sending = true);
    try {
      await chat.action(package == null ? 'checkAgent' : 'installAgent', {
        'program': program,
      });
    } finally {
      if (mounted) setState(() => sending = false);
    }
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (ctx, _) {
      if (!widget.current()) {
        return const Padding(
          padding: EdgeInsets.all(24),
          child: Text('主机或会话已切换，请重新选择 Agent。'),
        );
      }
      final issue = _agentRuntimeIssue(chat);
      final ready = _agentReady(chat) && issue == null;
      final ssh = chat.has('sshOnly');
      final installDsh = ready && !remote && !_dshInstalled(chat);
      final repairDsh = installDsh && !ssh && chat.has('dshNeedsRepair');
      final dshAction = repairDsh ? 'repairDsh' : 'installDsh';
      final colors = Theme.of(ctx).colorScheme;
      final inventory = chat.rows('agentSetup');
      final problem =
          !widget.loginOnly && !widget.updateOnly && _hasSshTerminal(chat)
          ? _sshInventoryProblem(inventory)
          : null;
      // 弹窗开始退出后，上一帧的按钮不能再发起检测或打开另一个终端。
      bool canUseSsh() =>
          ctx.mounted &&
          widget.current() &&
          _hasSshTerminal(chat) &&
          ModalRoute.of(ctx)?.isCurrent == true;

      final states = {for (final row in inventory) row['program']: row};
      final custom = _custom;
      if (custom != null) {
        final path = states['CUSTOM'] ?? const <String, dynamic>{};
        states['CUSTOM'] = {
          ...path,
          'state': custom['enabled'] != true
              ? 'MISSING'
              : custom['installed'] == true
              ? 'AVAILABLE'
              : path['state'],
          'custom': custom,
        };
      }
      bool inScope(String program) =>
          (!widget.updateOnly || program == widget.updateProgram) &&
          (!widget.loginOnly || (program == widget.loginProgram && !remote));
      final installed = [
        if (issue != null)
          for (final (program, label, _, _) in _agentPrograms)
            if (inScope(program) && states[program]?['state'] == 'INSTALLED')
              label,
      ];
      // 真实停机期间不显示无效的重试按钮。若只剩上次准入回执，允许主动做一次离线检测。
      final canRecheck =
          issue != null && _agentRuntimeIssue(chat, receipt: false) == null;
      final checkingLocked = busy || scanning || refreshing;
      final locked = checkingLocked || issue != null;
      final missingModels = <String>{
        if (ready)
          for (final (program, _, _, _) in _agentPrograms)
            if (_needsModels(program, states[program] ?? const {})) program,
      };
      // 未获授权的助手仍需用户选择渠道，不能因为其他助手拥有模型就提示全局刷新。
      final canRefreshModels =
          refreshing ||
          missingModels.any(
            (program) => records(
              options['profiles'],
            ).any((row) => _refreshable(row, program)),
          );
      // 已分配的渠道被暂停或收回时只重读本机。重新开放后须再次点击才访问模型服务。
      final recheckAssignment =
          !canRefreshModels && missingModels.any(_assigned);
      return SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(16, 0, 16, 20),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    widget.updateOnly
                        ? '更新 ${_sourceName(widget.updateProgram!)}'
                        : widget.loginOnly
                        ? '${_sourceName(widget.loginProgram!)} 登录'
                        : widget.forParallel
                        ? '添加成员'
                        : '选择 Agent',
                    style: Theme.of(ctx).textTheme.titleLarge,
                  ),
                ),
                if (!widget.loginOnly && !widget.updateOnly && !remote)
                  TextButton(
                    onPressed: () => Navigator.pop(ctx, 'accounts'),
                    child: const Text('账号与模型'),
                  ),
                if (!widget.loginOnly &&
                    !widget.updateOnly &&
                    !widget.forParallel &&
                    _hasSshTerminal(chat) &&
                    problem == null)
                  TextButton.icon(
                    onPressed: () {
                      if (canUseSsh()) Navigator.pop(ctx, 'sshTerminal');
                    },
                    icon: const Icon(Icons.terminal_rounded, size: 18),
                    label: const Text('电脑终端'),
                  ),
              ],
            ),
            if (issue != null) ...[
              _HubRow(
                Icons.settings_suggest_outlined,
                issue,
                _recoverRuntime,
                detail: '前往运行环境',
              ),
              if (installed.isNotEmpty)
                Text(
                  '上次检测到 ${installed.join('、')} 已安装',
                  style: Theme.of(ctx).textTheme.bodySmall?.copyWith(
                    color: colors.onSurfaceVariant,
                  ),
                ),
            ] else if (_npmMissing)
              _HubRow(
                Icons.build_outlined,
                'npm 需要修复',
                locked ? null : _openRepair,
                detail: '前往运行环境',
              ),
            const SizedBox(height: 6),
            Row(
              children: [
                Icon(
                  remote ? Icons.dns_outlined : Icons.phone_android_rounded,
                  size: 16,
                  color: colors.onSurfaceVariant,
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    host,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: Theme.of(ctx).textTheme.bodySmall,
                  ),
                ),
                if (ready &&
                    problem == null &&
                    !widget.loginOnly &&
                    !widget.forParallel &&
                    !locked)
                  TextButton(
                    onPressed: chat.text('codexLogin') == 'pending'
                        ? null
                        : () => _inspect(online: true),
                    child: const Text('检查更新'),
                  ),
                if ((ready && !widget.loginOnly || canRecheck) &&
                    problem == null)
                  SizedBox(
                    height: 44,
                    child: Center(
                      child: chat.has('agentBusy')
                          ? const Text('维护中')
                          : scanning || chat.has('checkingAgents')
                          ? Text(
                              chat.has('checkingUpdates') ? '正在检查更新' : '正在检测',
                            )
                          : IconButton(
                              tooltip: '重新检测全部 Agent',
                              icon: const Icon(Icons.refresh_rounded, size: 20),
                              onPressed:
                                  checkingLocked ||
                                      chat.text('codexLogin') == 'pending'
                                  ? null
                                  : _inspect,
                            ),
                    ),
                  ),
              ],
            ),
            if (issue == null && optionsFailed && !remote && problem == null)
              Row(
                children: [
                  Expanded(
                    child: Semantics(
                      liveRegion: true,
                      child: Text(
                        '账号读取失败，暂时无法启动助手',
                        style: Theme.of(
                          ctx,
                        ).textTheme.bodyMedium?.copyWith(color: colors.error),
                      ),
                    ),
                  ),
                  TextButton(
                    onPressed: loadingOptions || locked ? null : _readOptions,
                    child: const Text('重试'),
                  ),
                ],
              )
            else if (issue == null && (canRefreshModels || recheckAssignment))
              Row(
                children: [
                  Expanded(
                    child: Text(
                      recheckAssignment
                          ? '请检查已选渠道的开关和可见范围'
                          : refreshing
                          ? '正在刷新模型…'
                          : refreshIssue ?? '部分渠道暂无可用模型',
                      style: Theme.of(ctx).textTheme.bodySmall,
                    ),
                  ),
                  TextButton(
                    onPressed: locked || loadingOptions
                        ? null
                        : recheckAssignment
                        ? _readOptions
                        : () => _refreshModels(missingModels),
                    child: Text(recheckAssignment ? '重新检查' : '刷新模型'),
                  ),
                ],
              ),
            const SizedBox(height: 4),
            if (!widget.forParallel && (!widget.updateOnly || issue != null))
              _RunningAgents(chat, filter: widget.loginProgram),
            if (problem != null) ...[
              const SizedBox(height: 12),
              Text(problem.title, style: Theme.of(ctx).textTheme.titleMedium),
              const SizedBox(height: 6),
              Text(
                problem.detail,
                style: Theme.of(ctx).textTheme.bodyMedium?.copyWith(
                  color: colors.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 16),
              Wrap(
                spacing: 12,
                runSpacing: 8,
                children: [
                  FilledButton.icon(
                    onPressed: () {
                      if (canUseSsh()) Navigator.pop(ctx, 'sshTerminal');
                    },
                    icon: const Icon(Icons.terminal_rounded),
                    label: const Text('打开电脑终端'),
                  ),
                  OutlinedButton.icon(
                    onPressed: locked || chat.text('codexLogin') == 'pending'
                        ? null
                        : () {
                            if (!scanning && canUseSsh()) _inspect();
                          },
                    icon: const Icon(Icons.refresh_rounded),
                    label: Text(
                      scanning || chat.has('checkingAgents') ? '正在检测' : '重新检测',
                    ),
                  ),
                ],
              ),
            ] else if (!widget.loginOnly && remote)
              Padding(
                padding: const EdgeInsets.only(bottom: 8),
                child: Text(
                  '助手使用电脑上的账号和额度。',
                  style: Theme.of(ctx).textTheme.bodySmall?.copyWith(
                    color: colors.onSurfaceVariant,
                  ),
                ),
              ),
            if (widget.loginOnly && remote)
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 14),
                child: Text(
                  '请切换到这台手机后登录 ${_sourceName(widget.loginProgram!)}。',
                ),
              ),
            if (issue == null &&
                !ssh &&
                (!remote || chat.has('online')) &&
                !widget.updateOnly &&
                !(widget.forParallel && ready) &&
                (!widget.loginOnly || (!ready && !remote)))
              ListTile(
                contentPadding: EdgeInsets.zero,
                leading: const _Sprout(size: 26),
                title: Text(ready ? 'DSH' : '准备本机环境'),
                subtitle: installDsh
                    ? Text(repairDsh ? '前往组件维护' : 'DeepSeek Harness')
                    : ready
                    ? Text(chat.has('online') ? '返回已有对话' : '启动本机服务')
                    : null,
                trailing: installDsh
                    ? TextButton(
                        onPressed: locked
                            ? null
                            : () => Navigator.pop(ctx, dshAction),
                        child: Text(repairDsh ? '修复 DSH' : '安装'),
                      )
                    : ready && !remote && chat.text('dsh').isNotEmpty
                    ? TextButton(
                        onPressed: () => Navigator.pop(ctx, 'dshUpdate'),
                        child: Text(
                          chat.has('updateAvailable') ? '更新 DSH' : '管理 DSH',
                        ),
                      )
                    : null,
                onTap: !ready && chat.has('busy') || installDsh && locked
                    ? null
                    : () => Navigator.pop(
                        ctx,
                        installDsh
                            ? dshAction
                            : ready
                            ? 'DSH'
                            : 'start',
                      ),
              ),
            if (problem == null)
              for (final (program, label, command, package) in _agentPrograms)
                if ((ready ||
                        (issue != null &&
                            program == 'CODEX' &&
                            chat.text('codexLogin') == 'pending' &&
                            states['CODEX']?['state'] == 'INSTALLED')) &&
                    inScope(program))
                  _option(
                    ctx,
                    program,
                    label,
                    command,
                    package,
                    states[program] ?? const {},
                    locked,
                    missingModels.contains(program),
                  ),
            if (ready &&
                !remote &&
                widget.loginOnly &&
                !widget.codexOnly &&
                states[widget.loginProgram]?['state'] == 'INSTALLED')
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 12),
                child: Text(switch (widget.loginProgram) {
                  'QWEN' => '在登录终端中输入 /auth，退出页面会结束登录。',
                  'PI' => '在登录终端中输入 /login，退出页面会结束登录。',
                  _ => '退出登录终端会结束登录进程。',
                }, style: Theme.of(ctx).textTheme.bodySmall),
              ),
            if (!widget.updateOnly && (!widget.loginOnly || remote)) ...[
              const Divider(),
              ListTile(
                contentPadding: EdgeInsets.zero,
                leading: const Icon(Icons.devices),
                title: Text(remote ? '管理连接' : '连接电脑'),
                trailing: const Icon(Icons.chevron_right),
                onTap: () => Navigator.pop(ctx, 'hosts'),
              ),
            ],
          ],
        ),
      );
    },
  );

  Widget _option(
    BuildContext ctx,
    String program,
    String label,
    String command,
    String? package,
    Wire state,
    bool locked,
    bool missingModels,
  ) {
    final colors = Theme.of(ctx).colorScheme;
    final active = _inProgress(state);
    final installed = state['state'] == 'INSTALLED';
    final missing = state['state'] == 'MISSING';
    final checking =
        scanning || chat.has('checkingAgents') || chat.has('agentBusy');
    final ok = installed || state['state'] == 'AVAILABLE';
    final custom = state['custom'] as Wire?;
    final manage = custom == null || locked || loadingOptions
        ? null
        : _manageCustom;
    final customLabel = custom == null
        ? null
        : custom['error'] as String? ??
              (custom['enabled'] != true
                  ? '已停用'
                  : custom['installed'] == true
                  ? custom['name'] as String?
                  : _setupLabel(state, command));
    final channels = _agentOptions(options, program);
    final selected = channels
        .where((p) => (p['agents'] as List?)?.contains(program) == true)
        .firstOrNull;
    final auth = chat.text('codexLogin');
    final waiting =
        program == 'CODEX' && !remote && installed && auth == 'pending';
    final localCodex =
        program == 'CODEX' &&
        !remote &&
        !widget.updateOnly &&
        (widget.loginOnly ||
            waiting ||
            (!widget.preparing &&
                !loadingOptions &&
                !optionsFailed &&
                !missingModels &&
                channels.isEmpty));
    final model = selected == null ? '' : _choiceFor(selected, program);
    final personalAgy =
        program == 'ANTIGRAVITY' &&
        !remote &&
        !widget.loginOnly &&
        !widget.updateOnly &&
        ok &&
        options['managedAntigravity'] != true;
    // 已装程序的专用登录页只显示本次登录结果，不沿用先前的更新提示。
    final maintenanceBlocked =
        !remote &&
        !(widget.loginOnly && installed) &&
        chat.text('agentMaintenanceBlocked') == program;
    final needsChannel =
        !remote &&
        !widget.preparing &&
        !widget.updateOnly &&
        requiresModelChannel(program) &&
        channels.isEmpty &&
        ok;
    final sshKey = remote && requiresModelChannel(program);
    final revision = state['sshRevision'];
    final sshRevision =
        sshKey &&
            ok &&
            revision is String &&
            RegExp(r'^[A-F0-9]{32}$').hasMatch(revision)
        ? revision
        : null;
    final noSshChannel = sshKey && ok && sshRevision == null;
    final unavailable = missingModels && channels.isEmpty;
    final blocked = (unavailable || personalAgy) && _assigned(program);
    final launch =
        locked ||
            (sshKey &&
                (!ok ||
                    checking ||
                    widget.preparing ||
                    chat.has('relayOnly'))) ||
            (!remote &&
                !widget.preparing &&
                (optionsFailed || loadingOptions)) ||
            widget.updateOnly ||
            waiting ||
            widget.loginOnly ||
            missing ||
            (widget.preparing && !ok)
        ? null
        : blocked
        ? () => Navigator.pop(ctx, 'accounts')
        : () => _launch(
            ctx,
            program,
            label,
            channels,
            bound: selected,
            sshRevision: sshRevision,
          );
    return Column(
      children: [
        Row(
          children: [
            _AgentMark(program),
            const SizedBox(width: 12),
            Expanded(
              child: InkWell(
                onTap: custom != null && !ok
                    ? manage
                    : unavailable && launch != null
                    ? () => Navigator.pop(ctx, 'accounts')
                    : launch,
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 10),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(label, style: Theme.of(ctx).textTheme.titleMedium),
                      if (custom?['installed'] == true &&
                          ok &&
                          (channels.isNotEmpty || unavailable))
                        Text(
                          custom!['name'] as String,
                          style: Theme.of(ctx).textTheme.bodySmall,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                        ),
                      Text(
                        ok && optionsFailed
                            ? _setupLabel(state, command)
                            : noSshChannel
                            ? '需要在 SSH 主机配置 API Key'
                            : sshRevision != null
                            ? 'SSH 专用渠道 · 仅对话'
                            : personalAgy
                            ? '本机渠道需要豆芽安装的 1.6.4 或更高版本'
                            : blocked
                            ? '已选渠道不可用'
                            : needsChannel || unavailable
                            ? '点此配置渠道'
                            : ok && channels.isNotEmpty
                            ? selected == null
                                  ? '选择模型 · ${channels.length} 个渠道'
                                  : _needsChoice(selected, program)
                                  ? '原模型不可用，重新选择'
                                  : _usesDshLogin(selected)
                                  ? '本机 DSH · ${_channelLabel(selected, model)}'
                                  : "${selected['name']} · ${_channelLabel(selected, model)}"
                            : localCodex &&
                                  installed &&
                                  !widget.loginOnly &&
                                  auth == 'success'
                            ? 'ChatGPT · Codex 专用'
                            : (localCodex || widget.loginOnly) &&
                                  state['state'] == 'AVAILABLE'
                            ? localCodex
                                  ? '检测到外部命令，安装内置版后可用 ChatGPT 登录'
                                  : '检测到外部命令，安装内置版后可登录'
                            : customLabel ?? _setupLabel(state, command),
                        style: TextStyle(
                          fontSize: 13,
                          color: ok && optionsFailed
                              ? colors.onSurfaceVariant
                              : ok || active
                              ? colors.primary
                              : state.isEmpty || missing
                              ? colors.onSurfaceVariant
                              : colors.error,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ),
            if (custom != null && ok)
              IconButton(
                tooltip: '管理自定义 CLI',
                onPressed: manage,
                icon: const Icon(Icons.settings_outlined, size: 20),
              ),
            if (ok && selected != null)
              IconButton(
                tooltip: '切换 $label 模型',
                onPressed: launch == null
                    ? null
                    : () => _launch(ctx, program, label, channels),
                icon: const Icon(Icons.tune_rounded, size: 20),
              ),
            if (_hasUpgrade(state) && !widget.loginOnly && !widget.forParallel)
              Tooltip(
                message: '更新 $label',
                child: TextButton(
                  onPressed: locked || chat.text('codexLogin') == 'pending'
                      ? null
                      : () => updateProgram(state, label),
                  child: const Text('更新'),
                ),
              ),
            if (!checking &&
                !active &&
                !installed &&
                !missing &&
                package != null)
              IconButton(
                tooltip: '检测 $label',
                icon: const Icon(Icons.manage_search_rounded),
                onPressed: locked || waiting
                    ? null
                    : () => setup(program, label),
              ),
            if ((checking && state.isEmpty) || active)
              const SizedBox(width: 64)
            else if (custom != null && !ok)
              Tooltip(
                message: '管理自定义 CLI',
                child: TextButton(
                  onPressed: manage,
                  child: Text(custom['enabled'] == true ? '导入' : '管理'),
                ),
              )
            else if (package == null && !ok)
              Tooltip(
                message: '检测 $label',
                child: TextButton(
                  onPressed: locked ? null : () => setup(program, label),
                  child: const Text('检测'),
                ),
              )
            else if (package != null &&
                !installed &&
                (!ok || localCodex || personalAgy || widget.loginOnly))
              Tooltip(
                message: '安装 $label',
                child: TextButton(
                  onPressed: locked || waiting
                      ? null
                      : () => setup(program, label, package),
                  child: Text(state.isEmpty || missing || ok ? '安装' : '重试'),
                ),
              )
            else if (widget.loginOnly && !widget.codexOnly && installed)
              TextButton(
                onPressed: locked ? null : () => Navigator.pop(ctx, 'login'),
                child: const Text('登录终端'),
              )
            else if (widget.codexOnly && installed && auth == 'success')
              TextButton(
                onPressed: locked
                    ? null
                    : () => Navigator.pop(ctx, 'codexReady'),
                child: const Text('完成'),
              )
            else if (!widget.updateOnly && !widget.loginOnly)
              TextButton(
                onPressed: launch,
                child: Text(
                  widget.preparing
                      ? '选用'
                      : noSshChannel
                      ? '配置方式'
                      : needsChannel
                      ? '配置渠道'
                      : blocked
                      ? '管理'
                      : unavailable || personalAgy
                      ? '自带设置'
                      : '启动',
                ),
              ),
          ],
        ),
        SizedBox(
          height: 2,
          child: active
              ? LinearProgressIndicator(value: _fraction(state))
              : null,
        ),
        if (maintenanceBlocked)
          Align(
            alignment: Alignment.centerLeft,
            child: Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text(
                '${installed ? "更新" : "安装"}未开始。$cliMaintenanceNotice',
                style: TextStyle(color: colors.error),
              ),
            ),
          )
        else if (state['updateError'] case final String code)
          Align(
            alignment: Alignment.centerLeft,
            child: Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text(
                _setupLabel({'state': code}, command),
                style: TextStyle(color: colors.error),
              ),
            ),
          ),
        if (widget.codexOnly && installed && auth == 'success')
          const Padding(
            padding: EdgeInsets.only(bottom: 8),
            child: Text('专用登录已完成，原渠道保持不变。请在助手列表确认渠道。'),
          ),
        if (localCodex && installed && chat.has('codexInUse') && !waiting) ...[
          if (widget.loginOnly || _openAgents(chat).isEmpty)
            const Padding(
              padding: EdgeInsets.only(bottom: 12),
              child: Text('请先关闭已打开的 Codex，再登录。'),
            ),
        ] else if (localCodex && installed) ...[
          Container(
            decoration: BoxDecoration(
              color: colors.primaryContainer,
              borderRadius: BorderRadius.circular(12),
            ),
            margin: const EdgeInsets.only(bottom: 8),
            padding: const EdgeInsets.symmetric(horizontal: 12),
            constraints: const BoxConstraints(minHeight: 44),
            child: Row(
              children: [
                Icon(
                  auth == 'success'
                      ? Icons.check_circle_outline
                      : Icons.account_circle_outlined,
                  color: colors.primary,
                  size: 19,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    switch (auth) {
                      'success' => '已登录',
                      'pending' =>
                        chat.text('codexDeviceCode').isEmpty
                            ? '正在获取设备码'
                            : '等待授权',
                      cliMaintenanceBusy => '登录未开始',
                      'failed' => '登录未完成',
                      _ => '账号',
                    },
                    style: Theme.of(
                      ctx,
                    ).textTheme.bodySmall?.copyWith(color: colors.primary),
                  ),
                ),
                if (waiting)
                  TextButton(
                    onPressed: sending ? null : () => login(cancel: true),
                    child: const Text('取消登录'),
                  )
                else if (auth != 'success')
                  TextButton(
                    onPressed: locked ? null : () => login(),
                    child: Text(
                      auth == 'failed' || auth == cliMaintenanceBusy
                          ? '重试登录'
                          : '用 ChatGPT 登录',
                    ),
                  ),
              ],
            ),
          ),
          if (auth == cliMaintenanceBusy && !maintenanceBlocked)
            const Padding(
              padding: EdgeInsets.only(bottom: 8),
              child: Text(cliMaintenanceNotice),
            ),
          if (waiting && chat.text('codexDeviceCode').isNotEmpty)
            CodexDeviceCode(chat: chat, current: widget.current),
        ],
      ],
    );
  }
}

/// 设备码只展示在登录面板。用户点击后才复制，不写入会话或日志。
class CodexDeviceCode extends StatelessWidget {
  const CodexDeviceCode({super.key, required this.chat, this.current});
  final ChatModel chat;
  final bool Function()? current;

  bool get _valid =>
      (current?.call() ?? true) &&
      !chat.has('remote') &&
      !chat.has('sshOnly') &&
      chat.text('codexLogin') == 'pending' &&
      chat
          .rows('agentSetup')
          .any(
            (row) => row['program'] == 'CODEX' && row['state'] == 'INSTALLED',
          );

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      final code = chat.text('codexDeviceCode');
      if (!_valid || code.isEmpty) return const SizedBox.shrink();
      final theme = Theme.of(context);
      bool valid() => _valid && chat.text('codexDeviceCode') == code;
      return Card(
        margin: const EdgeInsets.only(bottom: 12),
        color: theme.colorScheme.surfaceContainerLow,
        child: Padding(
          padding: const EdgeInsets.all(12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text(
                '仅在 auth.openai.com 输入此设备码',
                style: theme.textTheme.bodySmall,
              ),
              Row(
                children: [
                  Expanded(
                    child: Text(
                      code,
                      style: theme.textTheme.titleLarge?.copyWith(
                        fontFamily: 'monospace',
                        letterSpacing: 1.5,
                      ),
                    ),
                  ),
                  IconButton(
                    tooltip: '复制设备码',
                    icon: const Icon(Icons.copy_rounded, size: 19),
                    onPressed: () async {
                      if (!valid()) return;
                      try {
                        await Clipboard.setData(ClipboardData(text: code));
                        if (context.mounted && valid()) chat.message('已复制设备码');
                      } on PlatformException {
                        if (context.mounted && valid())
                          chat.message('无法复制，请手动输入设备码');
                      }
                    },
                  ),
                ],
              ),
              FilledButton.icon(
                onPressed: () {
                  if (valid()) chat.action('openCodexDevice');
                },
                icon: const Icon(Icons.open_in_new_rounded, size: 17),
                label: const Text('打开登录页'),
              ),
              TextButton(
                onPressed: () {
                  if (valid())
                    chat.action('openCodexDevice', {'external': true});
                },
                child: const Text('改用外部浏览器'),
              ),
            ],
          ),
        ),
      );
    },
  );
}

Future<void> reviewPermission(BuildContext context, ChatModel chat) async {
  if (!chat.has('cli')) await chat.action('approval');
}
