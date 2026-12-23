part of 'main.dart';

const _agentPrograms = [
  ('CODEX', 'Codex', 'codex-acp', '@zed-industries/codex-acp'),
  (
    'CLAUDE',
    'Claude Code',
    'claude-agent-acp',
    '@zed-industries/claude-agent-acp',
  ),
  ('GEMINI', 'Gemini CLI', 'gemini --acp', '@google/gemini-cli'),
  ('OPENCODE', 'OpenCode', 'opencode acp', 'opencode-ai'),
  ('CUSTOM', '其他 ACP', 'tanuki-acp', null),
];

bool _agentReady(ChatModel chat) =>
    chat.has('agentReady') ||
    chat.has('sshOnly') ||
    chat.has('installed') ||
    chat.has('online');

bool _inProgress(Wire row) =>
    const {'START', 'DOWNLOAD', 'VERIFY'}.contains(row['state']);

String _setupLabel(Wire row, String command) {
  final label = switch (row['state']) {
    'START' => '准备中',
    'DOWNLOAD' => '正在下载',
    'VERIFY' => '正在校验',
    'INSTALLED' => '已安装',
    'AVAILABLE' => '已找到命令',
    'MISSING' => row['program'] == 'CUSTOM' ? '请先在主机上配置 tanuki-acp' : '未找到命令',
    'NO_NODE' || 'OLD_NODE' => '需要 Node.js 20 或更高版本',
    'NO_NPM' => '请在主机上安装 npm',
    'UNSUPPORTED' => '当前系统或架构不支持安装',
    'FAILED' => '操作失败，请检查网络和主机权限',
    'TIMEOUT' => '操作超时，请重新检测',
    'BUSY' => '主机正忙，请稍后重试',
    _ => '',
  };
  if (label.isEmpty) return command;
  final elapsed = row['elapsed'];
  return elapsed is int && elapsed >= 0 ? '$label · $elapsed 秒' : label;
}

Future<void> chooseAgent(BuildContext context, ChatModel chat) async {
  (String, String, bool, bool) currentTarget() =>
      (chat.id, chat.text('host'), chat.has('sshOnly'), chat.has('remote'));
  final target = currentTarget();
  // 即使切回同名主机，也不能继续执行旧弹窗里的操作。
  var changed = false;
  void observe() {
    if (target != currentTarget()) changed = true;
  }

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
      builder: (ctx) => _AgentPicker(chat: chat, current: () => !changed),
    );
    if (!context.mounted || result == null || changed) return;
    if (result == 'hosts' || result == 'start') {
      await chat.action(result);
    } else if (result == 'DSH' || _agentReady(chat)) {
      await chat.action('agent', {'program': result});
    }
  } finally {
    chat.removeListener(observe);
  }
}

class _AgentPicker extends StatefulWidget {
  const _AgentPicker({required this.chat, required this.current});
  final ChatModel chat;
  final bool Function() current;
  @override
  State<_AgentPicker> createState() => _AgentPickerState();
}

class _AgentPickerState extends State<_AgentPicker> {
  ChatModel get chat => widget.chat;
  bool sending = false;
  bool get busy =>
      chat.has('agentBusy') ||
      sending ||
      chat.rows('agentSetup').any(_inProgress);
  bool get remote => chat.has('remote') || chat.has('sshOnly');
  String get host => _hostLabel(chat);

  // 仅请求宿主打开系统浏览器。登录结果、取消确认都由宿主回传。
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
    if (!cancel && (!_agentReady(chat) || busy)) return;
    setState(() => sending = true);
    try {
      await chat.action(cancel ? 'cancelCodexLogin' : 'loginCodex');
    } finally {
      if (mounted) setState(() => sending = false);
    }
  }

  Future<void> setup(String program, String label, [String? package]) async {
    bool valid() => mounted && widget.current() && _agentReady(chat) && !busy;
    if (!valid()) return;
    if (package != null) {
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
                '将在「$name」上通过 npm 从 https://registry.npmjs.org 下载 $package 及其依赖。',
              ),
              const SizedBox(height: 12),
              const Text('独立命令目录'),
              SelectableText(
                '~/.local/share/douya-agents/$program/current/node_modules/.bin',
                style: const TextStyle(fontFamily: 'monospace', fontSize: 13),
              ),
              const SizedBox(height: 12),
              Text(
                !remote && program == 'CODEX'
                    ? '安装后可用 ChatGPT 登录。请勿在对话中发送凭证。'
                    : '安装后需在「$host」上登录。请勿在对话中发送凭证。',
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
      final ready = _agentReady(chat);
      final ssh = chat.has('sshOnly');
      final colors = Theme.of(ctx).colorScheme;
      final states = {
        for (final row in chat.rows('agentSetup')) row['program']: row,
      };
      final locked = busy;
      return ListView(
        shrinkWrap: true,
        padding: const EdgeInsets.fromLTRB(16, 0, 16, 20),
        children: [
          Text('选择 Agent', style: Theme.of(ctx).textTheme.titleLarge),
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
              if (chat.has('agentBusy')) const Text('维护中'),
            ],
          ),
          const SizedBox(height: 8),
          if (!ssh)
            ListTile(
              contentPadding: EdgeInsets.zero,
              leading: const _Sprout(size: 26),
              title: Text(ready ? 'DSH' : '准备本机环境'),
              subtitle: ready
                  ? Text(chat.has('online') ? '返回已有对话' : '启动本机服务')
                  : null,
              onTap: !ready && chat.has('busy')
                  ? null
                  : () => Navigator.pop(ctx, ready ? 'DSH' : 'start'),
            ),
          if (ready)
            for (final (program, label, command, package) in _agentPrograms)
              _option(
                ctx,
                program,
                label,
                command,
                package,
                states[program] ?? const {},
                locked,
              ),
          const Divider(),
          ListTile(
            contentPadding: EdgeInsets.zero,
            leading: const Icon(Icons.devices),
            title: const Text('远程主机'),
            trailing: const Icon(Icons.chevron_right),
            onTap: () => Navigator.pop(ctx, 'hosts'),
          ),
          if (ready)
            Text(
              'Agent 使用所在设备的权限。切换主机或退出后，临时会话断开。',
              style: Theme.of(ctx).textTheme.bodySmall,
            ),
        ],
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
  ) {
    final colors = Theme.of(ctx).colorScheme;
    final active = _inProgress(state);
    final installed = state['state'] == 'INSTALLED';
    final ok = installed || state['state'] == 'AVAILABLE';
    final localCodex = program == 'CODEX' && !remote;
    final auth = chat.text('codexLogin');
    final waiting = localCodex && installed && auth == 'pending';
    final launch = locked || waiting || state['state'] == 'MISSING'
        ? null
        : () => Navigator.pop(ctx, program);
    return Column(
      children: [
        Row(
          children: [
            Expanded(
              child: InkWell(
                onTap: launch,
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 12),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(label, style: Theme.of(ctx).textTheme.titleMedium),
                      Text(
                        localCodex && state['state'] == 'AVAILABLE'
                            ? '检测到外部命令，安装内置版后可用 ChatGPT 登录'
                            : _setupLabel(state, command),
                        style: TextStyle(
                          fontSize: 13,
                          color: ok || active
                              ? colors.primary
                              : state.isEmpty
                              ? colors.onSurfaceVariant
                              : colors.error,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ),
            IconButton(
              tooltip: '检测 $label',
              icon: const Icon(Icons.manage_search_rounded),
              onPressed: locked || waiting ? null : () => setup(program, label),
            ),
            if (package != null && !installed)
              Tooltip(
                message: '安装 $label',
                child: TextButton(
                  onPressed: locked || waiting
                      ? null
                      : () => setup(program, label, package),
                  child: const Text('安装'),
                ),
              )
            else
              TextButton(onPressed: launch, child: const Text('启动')),
          ],
        ),
        SizedBox(
          height: 2,
          child: active ? const LinearProgressIndicator() : null,
        ),
        if (localCodex && installed)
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
                      'pending' => '等待浏览器登录',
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
                    child: Text(auth == 'failed' ? '重试登录' : '用 ChatGPT 登录'),
                  ),
              ],
            ),
          ),
      ],
    );
  }
}

Future<void> reviewPermission(BuildContext context, ChatModel chat) async {
  if (!chat.has('acp')) {
    await chat.action('approval');
    return;
  }
  final request = chat.permission;
  final id = chat.id;
  if (request == null) return;
  final choice = await showDialog<Wire>(
    context: context,
    animationStyle: panelMotion(context),
    builder: (ctx) => AlertDialog(
      title: Text('${chat.text('agent')} 请求授权'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            SelectableText(request['title']),
            const SizedBox(height: 16),
            for (final option in records(request['options']))
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(switch (option['kind']) {
                  'allow_once' => '仅允许这一次',
                  'allow_always' => '始终允许',
                  'reject_once' => '拒绝这一次',
                  _ => '始终拒绝',
                }),
                subtitle: Text(option['name']),
                onTap: () => Navigator.pop(ctx, option),
              ),
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, <String, dynamic>{}),
          child: const Text('取消请求'),
        ),
      ],
    ),
  );
  if (choice == null ||
      chat.id != id ||
      request['request'] != chat.permission?['request'])
    return;
  await chat.action('permission', {
    'request': request['request'],
    'option': choice['id'],
  });
}

Future<void> closeExternal(
  BuildContext context,
  ChatModel chat,
  Wire item,
) async {
  final yes = await showDialog<bool>(
    context: context,
    animationStyle: panelMotion(context),
    builder: (ctx) => AlertDialog(
      title: const Text('关闭 Agent 会话？'),
      content: Text('将停止「${item['title']}」的进程，并清除本页的临时对话。主机上的文件会保留。'),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, false),
          child: const Text('取消'),
        ),
        FilledButton(
          onPressed: () => Navigator.pop(ctx, true),
          child: const Text('关闭会话'),
        ),
      ],
    ),
  );
  if (yes == true && context.mounted)
    await chat.action('closeAgent', {'target': item['id']});
}

/// 只把本次填写的任务发给勾选的 Agent，不共享历史或工具输出。
class PeerPage extends StatefulWidget {
  const PeerPage({super.key, required this.chat});
  final ChatModel chat;
  @override
  State<PeerPage> createState() => _PeerPageState();
}

class _PeerPageState extends State<PeerPage> {
  final chosen = <String>{};
  final prompt = TextEditingController();

  String preview(Map session) {
    final text = (session['preview'] as String? ?? '')
        .replaceAll(RegExp(r'\*\*|`{1,3}'), '')
        .replaceAll(RegExp(r'\s+'), ' ')
        .trim();
    return text.isEmpty ? '可接收任务' : text;
  }

  @override
  void dispose() {
    prompt.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final chat = widget.chat;
    return Scaffold(
      appBar: AppBar(
        title: const Text('并行协作'),
        actions: [
          IconButton(
            tooltip: '启动 Agent',
            onPressed: () => chooseAgent(context, chat),
            icon: const Icon(Icons.add),
          ),
        ],
      ),
      body: ListenableBuilder(
        listenable: chat,
        builder: (context, _) {
          final active = chat.sessions
              .where((s) => s['external'] == true)
              .toList();
          final valid = active
              .where(
                (s) =>
                    s['live'] == true &&
                    s['running'] != true &&
                    chosen.contains(s['id']),
              )
              .map((s) => s['id'] as String)
              .toList();
          return ListView(
            padding: const EdgeInsets.all(16),
            children: [
              if (active.isEmpty)
                FilledButton.icon(
                  onPressed: () => chooseAgent(context, chat),
                  icon: const Icon(Icons.add),
                  label: const Text('启动 Agent'),
                )
              else
                Text(
                  '仅发送本次任务，历史对话互不共享。',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              for (final session in active)
                Row(
                  children: [
                    Checkbox(
                      value: chosen.contains(session['id']),
                      onChanged:
                          session['live'] != true || session['running'] == true
                          ? null
                          : (on) => setState(() {
                              if (on == true) {
                                chosen.add(session['id']);
                              } else {
                                chosen.remove(session['id']);
                              }
                            }),
                    ),
                    Expanded(
                      child: ListTile(
                        contentPadding: EdgeInsets.zero,
                        title: Text(
                          session['cwd'] == session['title']
                              ? session['title']
                              : '${session['cwd']} · ${session['title']}',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                        subtitle: Text(
                          session['pending'] == true
                              ? '等待授权'
                              : session['running'] == true
                              ? '正在执行'
                              : session['live'] != true
                              ? '未就绪'
                              : preview(session),
                          maxLines: 3,
                          overflow: TextOverflow.ellipsis,
                        ),
                        trailing: const Icon(Icons.chevron_right),
                        onTap: () {
                          Navigator.pop(context);
                          chat.action('select', {'target': session['id']});
                        },
                      ),
                    ),
                  ],
                ),
              if (active.isNotEmpty) ...[
                const SizedBox(height: 20),
                TextField(
                  controller: prompt,
                  minLines: 3,
                  maxLines: 8,
                  onChanged: (_) => setState(() {}),
                  decoration: const InputDecoration(
                    hintText: '描述需要分别完成的任务…',
                    border: OutlineInputBorder(),
                  ),
                ),
                const SizedBox(height: 16),
                FilledButton(
                  onPressed: valid.isEmpty || prompt.text.trim().isEmpty
                      ? null
                      : () async {
                          final value = prompt.text;
                          final sent = await chat.tryAction('parallel', {
                            'targets': valid,
                            'text': value,
                          });
                          if (mounted && sent && prompt.text == value) {
                            prompt.clear();
                            setState(chosen.clear);
                          }
                        },
                  child: Text('发送给 ${valid.length} 个 Agent'),
                ),
              ],
            ],
          );
        },
      ),
    );
  }
}
