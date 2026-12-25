part of 'main.dart';

bool _localCustomAvailable(ChatModel chat) =>
    !chat.has('remote') &&
    !chat.has('sshOnly') &&
    !chat.has('relayOnly') &&
    chat.text('agentScope').isNotEmpty;

/// 预览只在当前本机页面保留。确认向宿主交付一次性票据，不把脚本送回对话、终端或工具。
class _CustomCliPage extends StatefulWidget {
  const _CustomCliPage(this.chat);
  final ChatModel chat;
  @override
  State<_CustomCliPage> createState() => _CustomCliPageState();
}

class _CustomCliPageState extends State<_CustomCliPage> {
  ChatModel get chat => widget.chat;
  late final String scope = chat.text('agentScope');
  late final String session = chat.id;
  final scroll = ScrollController();
  Wire state = const {};
  Wire? preview;
  List<String>? folders;
  List<Wire> entries = const [];
  bool truncated = false;
  bool trusted = false;
  bool changed = false;
  String? issue;
  String? stage;
  Timer? timer;
  int elapsed = 0;

  bool get current =>
      mounted &&
      !changed &&
      scope == chat.text('agentScope') &&
      session == chat.id &&
      _localCustomAvailable(chat);
  bool get enabled => state['enabled'] == true;
  bool get installed => state['installed'] == true;
  bool get busy => stage != null;
  Wire get command =>
      chat
          .rows('agentSetup')
          .where((row) => row['program'] == 'CUSTOM')
          .firstOrNull ??
      const {};

  @override
  void initState() {
    super.initState();
    chat.addListener(_observe);
    _read();
  }

  void _observe() {
    if (!mounted || changed) return;
    setState(() {
      if (!current) {
        changed = true;
        preview = null;
        trusted = false;
        folders = null;
        entries = const [];
      }
    });
  }

  Future<void> _discard() async {
    final token = preview?['ticket'];
    if (!current || token == null) return;
    try {
      await chat.query('hubCustomCli', {
        'scope': scope,
        'op': 'discard',
        'revision': state['revision'],
        'ticket': token,
      });
    } on PlatformException {
      // 主机或会话切换也会使票据失效。
    }
  }

  @override
  void dispose() {
    unawaited(_discard());
    timer?.cancel();
    chat.removeListener(_observe);
    scroll.dispose();
    super.dispose();
  }

  void _top() {
    if (scroll.hasClients) scroll.jumpTo(0);
  }

  Future<Wire?> _call(
    String op,
    String stageName, [
    Wire params = const {},
  ]) async {
    if (!current || busy) return null;
    setState(() {
      stage = stageName;
      issue = null;
      elapsed = 0;
    });
    final watch = Stopwatch()..start();
    timer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted) setState(() => elapsed = watch.elapsed.inSeconds);
    });
    try {
      final response = await chat.query('hubCustomCli', {
        'op': op,
        'scope': scope,
        if (op != 'state') 'revision': state['revision'],
        ...params,
      });
      if (!current) return null;
      if (response is Map && response['error'] == null)
        return Wire.from(response);
      issue = response is Map ? response['error'] as String? : null;
      issue ??= '未能完成操作，请重新检测';
    } on PlatformException {
      if (current) issue = '当前连接已变化，请返回后重试';
    } finally {
      timer?.cancel();
      if (mounted) setState(() => stage = null);
      if (issue != null) _top();
    }
    return null;
  }

  Future<void> _read() async {
    final row = await _call('state', '正在检查本机程序');
    if (current) setState(() => state = row ?? const {});
  }

  Future<void> _browse(List<String> target) async {
    if (!current || busy) return;
    final projects = target.isEmpty;
    final response = projects
        ? await _call('projects', '正在读取项目')
        : await _call('list', '正在读取目录', {
            'project': target.first,
            'path': target.skip(1).join('/'),
          });
    if (!current) return;
    if (response == null) {
      // 后退时上级目录也可能刚被移除。允许直接回到管理页，不能把返回键困在失效目录中。
      if (folders != null && target.length < folders!.length) {
        setState(() {
          folders = null;
          entries = const [];
        });
        await _read();
      }
      return;
    }
    _top();
    setState(() {
      folders = target;
      entries = projects
          ? [
              for (final name in (response['projects'] as List).cast<String>())
                {'name': name, 'folder': true},
            ]
          : records(response['entries']);
      truncated = response['truncated'] == true;
    });
  }

  Future<void> _open(Wire item) async {
    if (!current || busy || folders == null) return;
    final path = [...folders!, item['name'] as String];
    if (item['folder'] == true) return _browse(path);
    final row = await _call('preview', '正在校验脚本', {
      'project': path.first,
      'path': path.skip(1).join('/'),
    });
    if (!current || row == null) return;
    _top();
    setState(() {
      preview = row;
      trusted = false;
    });
  }

  Future<void> _apply(String op) async {
    if (!current || busy) return;
    final importing = op == 'import';
    final copy = preview;
    if (importing) {
      if (!trusted || copy == null) return;
      setState(() {
        preview = null;
        trusted = false;
      });
      _top();
    } else {
      final (title, body, action) = switch (op) {
        'enable' => (
          '启用自定义 CLI？',
          installed
              ? '继续使用已确认的加密副本。'
              : '下次发送消息将运行本机 PATH 中的 douya-agent。请确认命令来源可信。',
          '确认启用',
        ),
        'disable' => ('停用自定义 CLI？', '保留已有对话与程序，重新启用前无法发送消息。', '确认停用'),
        _ => ('移除脚本副本？', '项目原件和对话历史会保留。移除后停用自定义 CLI，需手动启用 PATH 命令。', '确认移除'),
      };
      final ok = await showDialog<bool>(
        context: context,
        animationStyle: panelMotion(context),
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: Text(title),
          content: Text(body),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(action),
            ),
          ],
        ),
      );
      if (!current || ok != true) return;
    }
    final row = await _call(op, importing ? '正在加密保存副本' : '正在保存设置', {
      if (importing) 'ticket': copy!['ticket'],
    });
    if (!current || row == null) return;
    _top();
    setState(() {
      state = row;
      folders = null;
      entries = const [];
    });
  }

  void _back() {
    if (busy && current) return;
    _top();
    if (preview != null) {
      unawaited(_discard());
      setState(() {
        preview = null;
        trusted = false;
        issue = null;
      });
    } else if (folders?.isNotEmpty == true) {
      _browse(folders!.sublist(0, folders!.length - 1));
    } else if (folders != null) {
      setState(() {
        folders = null;
        entries = const [];
        issue = null;
      });
      _read();
    } else {
      Navigator.pop(context);
    }
  }

  @override
  Widget build(BuildContext context) {
    final copy = preview;
    final browsing = folders != null;
    final title = copy != null
        ? '预览脚本'
        : browsing
        ? '选择脚本'
        : '自定义 CLI';
    return PopScope(
      canPop: !current || !busy && !browsing,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _back();
      },
      child: Scaffold(
        appBar: AppBar(
          title: Text(title, maxLines: 1, overflow: TextOverflow.ellipsis),
          leading: BackButton(onPressed: _back),
        ),
        body: SafeArea(
          child: ListView(
            controller: scroll,
            padding: const EdgeInsets.fromLTRB(18, 8, 18, 28),
            children: [
              if (!current)
                const Text('主机或会话已切换，请返回后重新选择。')
              else if (busy) ...[
                const LinearProgressIndicator(),
                const SizedBox(height: 12),
                Text('$stage · $elapsed 秒'),
              ] else ...[
                if (issue != null)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 16),
                    child: Text(
                      issue!,
                      style: TextStyle(
                        color: Theme.of(context).colorScheme.error,
                      ),
                    ),
                  ),
                if (copy != null)
                  ..._preview(copy)
                else if (browsing)
                  ..._files()
                else
                  ..._manage(),
              ],
            ],
          ),
        ),
      ),
    );
  }

  List<Widget> _files() => [
    Text(
      folders!.isEmpty ? '选择本机项目' : folders!.join(' / '),
      style: Theme.of(context).textTheme.titleMedium,
    ),
    const SizedBox(height: 6),
    const Text('支持 .py、.js、.cjs、.mjs、.sh 和 .bash，单个 UTF-8 文件不超过 64 KiB。'),
    const SizedBox(height: 16),
    if (entries.isEmpty)
      Text(folders!.isEmpty ? '请先在文件管理器创建或导入项目。' : '没有可导入的脚本或子目录。'),
    if (truncated) const Text('目录较大，只显示部分条目。可将脚本放在单独的项目目录再选择。'),
    _HubGroup('', [
      for (final item in entries)
        _HubRow(
          item['folder'] == true
              ? Icons.folder_open_rounded
              : Icons.code_rounded,
          item['name'] as String,
          () => _open(item),
        ),
    ]),
  ];

  List<Widget> _preview(Wire copy) => [
    Text(copy['name'] as String, style: Theme.of(context).textTheme.titleLarge),
    Text([_language(copy), copy['bytes'].toString() + ' 字节'].join(' · ')),
    const SizedBox(height: 16),
    Text('SHA-256', style: Theme.of(context).textTheme.labelMedium),
    SelectableText(
      copy['sha256'] as String,
      style: const TextStyle(fontFamily: 'monospace', fontSize: 13),
    ),
    const SizedBox(height: 12),
    ExpansionTile(
      tilePadding: EdgeInsets.zero,
      title: const Text('查看完整脚本'),
      children: [
        Align(
          alignment: AlignmentDirectional.centerStart,
          child: Text(
            copy['body'] as String,
            style: const TextStyle(fontFamily: 'monospace', fontSize: 13),
          ),
        ),
      ],
    ),
    const SizedBox(height: 14),
    if (installed) const Text('替换后请新建对话，旧记录仍可查看。'),
    const Text('确认后保存并启用加密副本，发送消息时才运行。此环境没有安全沙箱，脚本可以读写环境文件、联网，并可能消耗所选渠道的额度。'),
    CheckboxListTile(
      contentPadding: EdgeInsets.zero,
      controlAffinity: ListTileControlAffinity.leading,
      value: trusted,
      title: const Text('我信任这份脚本'),
      onChanged: (v) => setState(() => trusted = v == true),
    ),
    FilledButton(
      onPressed: trusted ? () => _apply('import') : null,
      child: Text(installed ? '确认更换' : '确认导入'),
    ),
  ];

  String _language(Wire row) => switch (row['kind']) {
    'python' => 'Python 3',
    'cjs' => 'Node.js · CommonJS',
    'mjs' => 'Node.js · ES 模块',
    'bash' => 'Bash',
    _ => 'sh',
  };

  List<Widget> _manage() {
    if (state.isEmpty)
      return [OutlinedButton(onPressed: _read, child: const Text('重新检测'))];
    final available = command['state'] == 'AVAILABLE';
    final running = _openAgents(chat).any((row) => row['program'] == 'CUSTOM');
    final checking =
        chat.has('checkingAgents') || chat.rows('agentSetup').any(_inProgress);
    return [
      _HubGroup('当前程序', [
        _HubRow(
          Icons.terminal_rounded,
          installed ? state['name'] as String : 'douya-agent',
          null,
          detail: [
            installed ? _language(state) : 'PATH',
            !enabled
                ? '已停用'
                : installed
                ? '已启用'
                : _setupLabel(command, 'douya-agent'),
          ].join(' · '),
        ),
        if (installed)
          ExpansionTile(
            title: const Text('副本信息'),
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                child: SelectableText(
                  state['bytes'].toString() +
                      ' 字节\nSHA-256\n' +
                      state['sha256'].toString(),
                ),
              ),
            ],
          ),
      ]),
      if (running) ...[
        _RunningAgents(chat, filter: 'CUSTOM'),
        const Padding(
          padding: EdgeInsets.only(bottom: 14),
          child: Text('请先关闭上面的会话，再更换、停用或移除程序。'),
        ),
      ],
      _HubGroup('本机管理', [
        _HubRow(
          Icons.file_open_outlined,
          installed ? '更新或更换脚本' : '从项目导入',
          running ? null : () => _browse([]),
        ),
        if (enabled && (installed || available))
          _HubRow(
            Icons.pause_circle_outline_rounded,
            '停用',
            running ? null : () => _apply('disable'),
          ),
        if (!enabled && (installed || available))
          _HubRow(
            Icons.play_circle_outline_rounded,
            installed ? '启用副本' : '启用 PATH 命令',
            () => _apply('enable'),
          ),
        if (installed)
          _HubRow(
            Icons.delete_outline_rounded,
            '移除副本',
            running ? null : () => _apply('remove'),
          ),
        _HubRow(
          Icons.manage_search_rounded,
          checking ? '正在检测' : '检测 PATH 命令',
          checking
              ? null
              : () => chat.action('checkAgent', {'program': 'CUSTOM'}),
          detail: _setupLabel(command, 'douya-agent'),
        ),
      ]),
      const Text('每条消息启动一次。标准输入提供当前问题与已确认的上下文，标准输出作为回复。'),
      const SizedBox(height: 12),
      const Text(
        '选用渠道后，脚本可用 DOUYA_BASE_URL、DOUYA_API_KEY 和 DOUYA_MODEL 调用本轮网关。请勿把密钥写入脚本。',
      ),
    ];
  }
}
