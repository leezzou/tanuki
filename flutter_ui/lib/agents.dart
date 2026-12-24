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
    'MISSING' => '未找到 $command',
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

Future<void> showCodexLogin(BuildContext context, ChatModel chat) =>
    chooseAgent(context, chat, codexOnly: true);

Future<void> chooseAgent(
  BuildContext context,
  ChatModel chat, {
  bool codexOnly = false,
}) async {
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
      builder: (ctx) => _AgentPicker(
        chat: chat,
        current: () => !changed,
        codexOnly: codexOnly,
      ),
    );
    if (!context.mounted || result == null || changed) return;
    if (result == 'accounts') {
      await showAccounts(context, chat);
    } else if (result == 'hosts' || result == 'start') {
      await chat.action(result);
    } else if (result == 'DSH' || _agentReady(chat)) {
      final launched = await chat.tryAction('agent', {'program': result});
      if (launched && context.mounted) {
        Navigator.of(context).popUntil((route) => route.isFirst);
      }
    }
  } finally {
    chat.removeListener(observe);
  }
}

class _AgentPicker extends StatefulWidget {
  const _AgentPicker({
    required this.chat,
    required this.current,
    required this.codexOnly,
  });
  final bool codexOnly;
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

  @override
  void initState() {
    super.initState();
    // 从账号页登录时先检测本机，避免已安装的用户再次手动寻找检测按钮。
    if (widget.codexOnly && !remote && _agentReady(chat)) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted || busy || remote || !widget.current()) return;
        if (!chat
            .rows('agentSetup')
            .any(
              (row) => row['program'] == 'CODEX' && row['state'] == 'INSTALLED',
            )) {
          setup('CODEX', 'Codex');
        }
      });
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
                    widget.codexOnly ? 'Codex 登录' : '选择 Agent',
                    style: Theme.of(ctx).textTheme.titleLarge,
                  ),
                ),
                if (!widget.codexOnly)
                  TextButton(
                    onPressed: () => Navigator.pop(ctx, 'accounts'),
                    child: const Text('账号与模型'),
                  ),
              ],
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
                if (chat.has('agentBusy')) const Text('维护中'),
              ],
            ),
            const SizedBox(height: 8),
            if (widget.codexOnly && remote)
              const Padding(
                padding: EdgeInsets.symmetric(vertical: 14),
                child: Text('请切换到这台手机后登录 Codex。'),
              ),
            if (!ssh && (!widget.codexOnly || (!ready && !remote)))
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
                if (!widget.codexOnly || (program == 'CODEX' && !remote))
                  _option(
                    ctx,
                    program,
                    label,
                    command,
                    package,
                    states[program] ?? const {},
                    locked,
                  ),
            if (!widget.codexOnly || remote) ...[
              const Divider(),
              ListTile(
                contentPadding: EdgeInsets.zero,
                leading: const Icon(Icons.devices),
                title: const Text('远程主机'),
                trailing: const Icon(Icons.chevron_right),
                onTap: () => Navigator.pop(ctx, 'hosts'),
              ),
            ],
            if (ready && !widget.codexOnly)
              Text(
                'CLI 使用当前主机的权限。已归档的会话可在对话列表继续。',
                style: Theme.of(ctx).textTheme.bodySmall,
              ),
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
  ) {
    final colors = Theme.of(ctx).colorScheme;
    final active = _inProgress(state);
    final installed = state['state'] == 'INSTALLED';
    final ok = installed || state['state'] == 'AVAILABLE';
    final localCodex = program == 'CODEX' && !remote;
    final auth = chat.text('codexLogin');
    final waiting = localCodex && installed && auth == 'pending';
    final launch =
        locked ||
            waiting ||
            (widget.codexOnly && auth != 'success') ||
            state['state'] == 'MISSING'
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
            else if (!widget.codexOnly || auth == 'success')
              TextButton(onPressed: launch, child: const Text('启动')),
          ],
        ),
        SizedBox(
          height: 2,
          child: active ? const LinearProgressIndicator() : null,
        ),
        if (localCodex && installed && chat.has('codexInUse') && !waiting)
          const Padding(
            padding: EdgeInsets.only(bottom: 12),
            child: Text('登录前，请先到对话列表为本机 Codex 选择「结束并保留历史」。'),
          )
        else if (localCodex && installed) ...[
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

Future<void> closeExternal(
  BuildContext context,
  ChatModel chat,
  Wire item,
) async {
  final archived = item['archived'] == true;
  final origin = chat.id;
  final action = await showDialog<String>(
    context: context,
    animationStyle: panelMotion(context),
    builder: (ctx) => AlertDialog(
      scrollable: true,
      title: Text(archived ? '删除归档？' : '结束会话？'),
      content: Text(
        archived
            ? '彻底删除「${item['title']}」的对话记录后无法恢复。主机上的文件会保留。'
            : '「${item['title']}」的进程将停止。保留历史后可以从对话列表继续，彻底删除后无法恢复。',
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx),
          child: const Text('取消'),
        ),
        TextButton(
          style: TextButton.styleFrom(
            foregroundColor: Theme.of(ctx).colorScheme.error,
          ),
          onPressed: () => Navigator.pop(ctx, 'closeAgent'),
          child: const Text('彻底删除'),
        ),
        if (!archived)
          FilledButton(
            onPressed: () => Navigator.pop(ctx, 'archiveAgent'),
            child: const Text('结束并保留历史'),
          ),
      ],
    ),
  );
  if (action != null &&
      context.mounted &&
      chat.id == origin &&
      chat.sessions.any(
        (row) => row['id'] == item['id'] && row['archived'] == item['archived'],
      )) {
    await chat.action(action, {'target': item['id']});
  }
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
  bool submitting = false;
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
              .where((s) => s['external'] == true && s['archived'] != true)
              .toList();
          final ready = active
              .where(
                (s) =>
                    s['live'] == true &&
                    s['running'] != true &&
                    s['pending'] != true,
              )
              .map((s) => s['id'] as String)
              .toSet();
          final valid = ready.where(chosen.contains).toList();
          final all = valid.length == ready.length;
          final running = active.where((s) => s['running'] == true).length;
          return ListView(
            padding: const EdgeInsets.all(16),
            children: [
              if (active.isEmpty)
                FilledButton.icon(
                  onPressed: () => chooseAgent(context, chat),
                  icon: const Icon(Icons.add),
                  label: const Text('启动 Agent'),
                )
              else ...[
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        '${ready.length} 个空闲 · $running 个执行中',
                        style: Theme.of(context).textTheme.titleMedium,
                      ),
                    ),
                    TextButton(
                      onPressed: ready.isEmpty || submitting
                          ? null
                          : () => setState(() {
                              chosen.clear();
                              if (!all) chosen.addAll(ready);
                            }),
                      child: Text(all && ready.isNotEmpty ? '取消全选' : '全选空闲'),
                    ),
                  ],
                ),
                Text(
                  '仅发送本次任务，历史对话互不共享。',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
                const SizedBox(height: 8),
              ],
              for (final session in active)
                Row(
                  children: [
                    Checkbox(
                      value: valid.contains(session['id']),
                      onChanged: submitting || !ready.contains(session['id'])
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
                  onPressed:
                      submitting || valid.isEmpty || prompt.text.trim().isEmpty
                      ? null
                      : () async {
                          if (submitting) return;
                          final value = prompt.text;
                          setState(() => submitting = true);
                          try {
                            final sent = await chat.tryAction('parallel', {
                              'targets': valid,
                              'text': value,
                            });
                            if (mounted && sent && prompt.text == value) {
                              prompt.clear();
                              chosen.clear();
                            }
                          } finally {
                            if (mounted) setState(() => submitting = false);
                          }
                        },
                  child: Text(
                    submitting ? '正在分发…' : '发送给 ${valid.length} 个 Agent',
                  ),
                ),
              ],
            ],
          );
        },
      ),
    );
  }
}
