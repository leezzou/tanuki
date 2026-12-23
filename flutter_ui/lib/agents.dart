part of 'main.dart';

Future<void> chooseAgent(BuildContext context, ChatModel chat) async {
  final id = chat.id;
  final ssh = chat.has('sshOnly');
  final local = !ssh && !chat.has('online') && !chat.has('installed');
  final result = await showModalBottomSheet<String>(
    context: context,
    showDragHandle: true,
    isScrollControlled: true,
    constraints: BoxConstraints(
      maxHeight: MediaQuery.sizeOf(context).height * .9,
    ),
    builder: (ctx) => ListView(
      shrinkWrap: true,
      padding: const EdgeInsets.fromLTRB(8, 0, 8, 20),
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
          child: Text('选择 Agent', style: Theme.of(ctx).textTheme.titleLarge),
        ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16),
          child: Text(
            local
                ? '先准备本机运行环境，也可以通过 SSH 连接电脑。'
                : '在 ${chat.text('host')} 上运行。请先安装对应命令并完成登录。外部 Agent 会按自身设置使用主机权限。',
          ),
        ),
        const SizedBox(height: 12),
        if (!ssh)
          ListTile(
            leading: const _Sprout(size: 26),
            title: const Text('DSH'),
            subtitle: Text(
              local
                  ? '准备本机环境'
                  : chat.has('online')
                  ? '返回已有对话'
                  : '启动本机服务',
            ),
            onTap: () => Navigator.pop(ctx, 'DSH'),
          ),
        for (final (program, label, command) in [
          ('CODEX', 'Codex', 'codex-acp'),
          ('CLAUDE', 'Claude Code', 'claude-agent-acp'),
          ('GEMINI', 'Gemini CLI', 'gemini --acp'),
          ('OPENCODE', 'OpenCode', 'opencode acp'),
          ('CUSTOM', '其他 ACP', 'tanuki-acp'),
        ])
          ListTile(
            leading: const Icon(Icons.terminal_rounded),
            title: Text(label),
            subtitle: Text(
              command,
              style: const TextStyle(fontFamily: 'monospace', fontSize: 13),
            ),
            trailing: const Icon(Icons.add),
            enabled: !local,
            onTap: () => Navigator.pop(ctx, program),
          ),
        const Divider(),
        ListTile(
          leading: const Icon(Icons.devices),
          title: const Text('远程主机'),
          onTap: () => Navigator.pop(ctx, 'hosts'),
        ),
        if (!local)
          const Padding(
            padding: EdgeInsets.symmetric(horizontal: 16),
            child: Text(
              '每次启动都会新建独立会话。会话仅在当前应用进程内保留，切换主机或退出会断开。',
              style: TextStyle(fontSize: 12),
            ),
          ),
      ],
    ),
  );
  if (!context.mounted || result == null || chat.id != id) return;
  if (result == 'hosts') {
    await chat.action('hosts');
    return;
  }
  await chat.action('agent', {'program': result});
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
              Text(
                active.isEmpty
                    ? '点击右上角的加号，先启动要协作的 Agent。'
                    : '选择要执行这个任务的会话。每个 Agent 只会收到你在这里填写的内容，分别使用自己的上下文。',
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
