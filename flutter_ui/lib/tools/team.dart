part of 'tools.dart';

/// 主会话的官方团队投影与直接子代理目录。成员、任务和状态全部来自 Host。
class TeamPage extends StatefulWidget {
  const TeamPage({super.key, required this.sessionId, required this.onSession});
  final String sessionId;
  final ValueChanged<String> onSession;

  @override
  State<TeamPage> createState() => _TeamPageState();
}

class _TeamPageState extends State<TeamPage> {
  late final api = _Tools(widget.sessionId);
  Timer? poll;
  bool busy = false;
  String? error;
  _Row? board;

  @override
  void initState() {
    super.initState();
    if (widget.sessionId.isEmpty) return;
    refresh();
    poll = Timer.periodic(const Duration(seconds: 8), (_) {
      if (mounted &&
          error == null &&
          ModalRoute.of(context)?.isCurrent == true &&
          WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed) {
        refresh(silent: true);
      }
    });
  }

  @override
  void dispose() {
    poll?.cancel();
    api.close();
    super.dispose();
  }

  Future<void> refresh({bool silent = false}) async {
    if (busy) return;
    busy = true;
    if (!silent) setState(() => error = null);
    try {
      board = await api.call<_Row>('team');
      error = null;
    } catch (e) {
      error = _error(e);
    } finally {
      busy = false;
      if (mounted) setState(() {});
    }
  }

  Future<void> changeMode(bool enabled) async {
    final previous = board?['teamEnabled'];
    if (previous is! bool ||
        previous == enabled ||
        board?['teamAvailable'] != true)
      return;
    final confirmed = await _confirm(
      context,
      enabled ? '开启共享任务板？' : '关闭共享任务板？',
      enabled
          ? '主助手和成员可以在当前对话中分配任务、跟踪进度。所有成员使用同一工作目录。'
          : '保留任务记录，已在执行的工作会继续。只影响当前主对话。',
      enabled ? '开启' : '关闭',
    );
    if (!mounted || !confirmed) return;
    if (busy ||
        error != null ||
        previous != board?['teamEnabled'] ||
        board?['teamAvailable'] != true) {
      _toast(context, '团队状态有变化，请重新确认');
      return;
    }
    setState(() => busy = true);
    try {
      final result = await api.call<_Row>('teamMode', {'previous': previous});
      if (!mounted) return;
      board = result;
      if (result['teamAvailable'] != true || result['teamEnabled'] != enabled) {
        error = '主机尚未确认任务板状态';
      }
    } catch (e) {
      if (!mounted) return;
      // 写入失败时也可能已有部分变更，仅重新读取，不重发开关操作。
      error = _error(e);
      try {
        board = await api.call<_Row>('team');
      } catch (_) {
        // 原错误保留，交给用户下拉刷新。
      }
    } finally {
      busy = false;
      if (mounted) setState(() {});
    }
  }

  Future<void> askLead() async {
    if (await _compose(context, api) == true && mounted) {
      _toast(context, '已提交给主助手');
      await refresh();
    }
  }

  Future<void> openMember(_Row member) async {
    await Navigator.push<void>(
      context,
      MaterialPageRoute(
        builder: (_) => _MemberPage(api: api, member: member),
      ),
    );
    if (mounted) refresh();
  }

  @override
  Widget build(BuildContext context) {
    final members = (board?['members'] as List? ?? const []).cast<_Row>();
    final tasks = (board?['tasks'] as List? ?? const []).cast<_Row>();
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final available = board?['teamAvailable'] == true;
    final enabled = board?['teamEnabled'] == true;
    final done = tasks.where((task) => task['status'] == 'completed').length;
    return StudioToolPage(
      title: const Text('DSH 团队'),
      actions: [
        IconButton(
          tooltip: '刷新团队',
          icon: const Icon(Icons.refresh_rounded),
          onPressed: widget.sessionId.isEmpty || busy ? null : refresh,
        ),
      ],
      body: widget.sessionId.isEmpty
          ? const Center(child: Text('请先打开主会话'))
          : RefreshIndicator(
              onRefresh: refresh,
              child: ListView(
                padding: const EdgeInsets.fromLTRB(16, 8, 16, 32),
                physics: const AlwaysScrollableScrollPhysics(),
                children: [
                  if ((board == null || busy) && error == null)
                    const LinearProgressIndicator(),
                  if (error != null) _Notice(error!, retry: refresh),
                  if (board != null) ...[
                    if (board?['incomplete'] == true)
                      const _Notice('部分协作记录暂不可用'),
                    Material(
                      color: colors.surface,
                      borderRadius: BorderRadius.circular(20),
                      child: Padding(
                        padding: const EdgeInsets.fromLTRB(18, 16, 14, 12),
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Row(
                              children: [
                                Icon(Icons.hub_outlined, color: colors.primary),
                                const SizedBox(width: 10),
                                Expanded(
                                  child: Text(
                                    '主助手',
                                    style: theme.textTheme.titleMedium
                                        ?.copyWith(
                                          color: colors.onSurface,
                                          fontWeight: FontWeight.bold,
                                        ),
                                  ),
                                ),
                                IconButton(
                                  tooltip: '返回主会话',
                                  icon: const Icon(
                                    Icons.chat_bubble_outline_rounded,
                                  ),
                                  color: colors.primary,
                                  onPressed: () {
                                    Navigator.pop(context);
                                    widget.onSession(widget.sessionId);
                                  },
                                ),
                              ],
                            ),
                            Text(
                              members.isEmpty
                                  ? '让主助手拆分任务，安排成员协作。'
                                  : '${members.length} 位成员  ·  ${tasks.isEmpty ? "暂无任务" : "已完成 $done / ${tasks.length} 项任务"}',
                              style: theme.textTheme.bodyMedium?.copyWith(
                                color: colors.onSurfaceVariant,
                              ),
                            ),
                            if (tasks.isNotEmpty) ...[
                              const SizedBox(height: 14),
                              LinearProgressIndicator(
                                value: done / tasks.length,
                                borderRadius: BorderRadius.circular(6),
                              ),
                            ],
                            const SizedBox(height: 14),
                            FilledButton.icon(
                              onPressed: error == null ? askLead : null,
                              icon: const Icon(Icons.add_rounded),
                              label: const Text('委派任务'),
                            ),
                          ],
                        ),
                      ),
                    ),
                    if (available) ...[
                      const SizedBox(height: 12),
                      Material(
                        color: colors.surface,
                        borderRadius: BorderRadius.circular(20),
                        clipBehavior: Clip.antiAlias,
                        child: SwitchListTile(
                          title: const Text('共享任务板'),
                          secondary: Icon(
                            Icons.view_kanban_outlined,
                            color: colors.primary,
                          ),
                          value: enabled,
                          onChanged: busy || error != null ? null : changeMode,
                        ),
                      ),
                    ],
                    const SizedBox(height: 20),
                    Text('成员', style: theme.textTheme.titleMedium),
                    if (members.isEmpty)
                      const Padding(
                        padding: EdgeInsets.symmetric(vertical: 18),
                        child: Text('还没有子代理'),
                      ),
                    for (final member in members)
                      ListTile(
                        contentPadding: EdgeInsets.zero,
                        leading: CircleAvatar(
                          backgroundColor: colors.surfaceContainerHighest,
                          child: Icon(
                            Icons.smart_toy_outlined,
                            color: colors.onSurfaceVariant,
                          ),
                        ),
                        title: Text(
                          member['name'] as String,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                        ),
                        subtitle: Text(_memberLabel(member)),
                        trailing: member['mode'] == 'external'
                            ? null
                            : const Icon(Icons.chevron_right),
                        onTap: member['mode'] == 'external' || error != null
                            ? null
                            : () => openMember(member),
                      ),
                    if (enabled || tasks.isNotEmpty || !available) ...[
                      const SizedBox(height: 18),
                      Text('任务板', style: theme.textTheme.titleMedium),
                      if (tasks.isEmpty && board?['incomplete'] != true)
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 18),
                          child: Text(enabled ? '暂无任务' : '当前主机未提供共享任务板'),
                        ),
                      for (final task in tasks) _TaskTile(task),
                    ],
                  ],
                ],
              ),
            ),
    );
  }
}

String _memberLabel(_Row m) {
  final mode = switch (m['mode']) {
    'continuable' => '可续聊',
    'one-shot' => '单次任务',
    'external' => '外部执行',
    _ => '仅查看',
  };
  if (m['phase'] == 'failed') return '创建失败';
  if (m['phase'] == 'provisioning') return '正在创建';
  return switch (m['running']) {
    true => '运行中 · $mode',
    false => '空闲 · $mode',
    _ => mode,
  };
}

class _TaskTile extends StatelessWidget {
  const _TaskTile(this.task);
  final _Row task;
  @override
  Widget build(BuildContext context) {
    final (icon, label) = switch (task['status']) {
      'completed' => (Icons.check_circle_outline, '已完成'),
      'in_progress' => (Icons.timelapse, '进行中'),
      _ => (
        Icons.radio_button_unchecked,
        task['ready'] == true ? '待处理' : '等待中',
      ),
    };
    final owner = task['owner'] as String;
    final blocked = task['blocked'] as int;
    return ExpansionTile(
      tilePadding: EdgeInsets.zero,
      leading: Icon(icon),
      title: Text(task['subject'] as String),
      subtitle: Text(
        [
          label,
          if (owner.isNotEmpty) owner,
          if (blocked > 0) '依赖 $blocked 项任务',
        ].join(' · '),
      ),
      expandedCrossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Align(
          alignment: Alignment.centerLeft,
          child: Padding(
            padding: const EdgeInsets.only(bottom: 12),
            child: SelectableText(
              (task['description'] as String).isEmpty
                  ? '无补充说明'
                  : task['description'] as String,
            ),
          ),
        ),
      ],
    );
  }
}

class _MemberPage extends StatefulWidget {
  const _MemberPage({required this.api, required this.member});
  final _Tools api;
  final _Row member;
  @override
  State<_MemberPage> createState() => _MemberPageState();
}

class _MemberPageState extends State<_MemberPage> {
  List<_Row> messages = const [];
  String? error;
  bool busy = false;
  String get id => widget.member['id'] as String;

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final rows = await widget.api.call<List>('history', {
        'child': id,
        'mode': widget.member['mode'],
      });
      messages = rows.cast<_Row>();
    } catch (e) {
      error = _error(e);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> interrupt() async {
    if (!await _confirm(context, '中断当前任务？', '将向该子代理请求中断当前回合，对话仍保留。', '请求中断') ||
        !mounted)
      return;
    setState(() => busy = true);
    try {
      await widget.api.call<void>('interrupt', {'child': id});
      if (mounted) _toast(context, '已提交中断请求');
    } catch (e) {
      if (mounted) _toast(context, _error(e));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> prompt() async {
    if (await _compose(context, widget.api, child: id) == true && mounted) {
      _toast(context, '子代理已接收消息');
      await load();
    }
  }

  @override
  Widget build(BuildContext context) {
    final canWrite = widget.member['mode'] == 'continuable';
    return StudioToolPage(
      title: Text(widget.member['name'] as String),
      actions: [
        IconButton(
          tooltip: '刷新消息',
          icon: const Icon(Icons.refresh_rounded),
          onPressed: busy ? null : load,
        ),
      ],
      body: SafeArea(
        child: Column(
          children: [
            if (error != null) _Notice(error!, retry: load),
            if (busy) const LinearProgressIndicator(),
            Expanded(
              child: messages.isEmpty
                  ? Center(child: Text(busy ? '加载中…' : '暂无可显示的消息'))
                  : ListView.separated(
                      padding: const EdgeInsets.all(18),
                      reverse: true,
                      itemCount: messages.length,
                      separatorBuilder: (_, _) => const SizedBox(height: 18),
                      itemBuilder: (_, index) {
                        final row = messages[messages.length - 1 - index];
                        return Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              row['role'] == 'USER'
                                  ? '你'
                                  : widget.member['name'] as String,
                              style: Theme.of(context).textTheme.labelLarge
                                  ?.copyWith(
                                    color: Theme.of(
                                      context,
                                    ).colorScheme.primary,
                                  ),
                            ),
                            const SizedBox(height: 6),
                            SelectableText(row['text'] as String),
                          ],
                        );
                      },
                    ),
            ),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
              child: Row(
                children: [
                  Expanded(
                    child: Text(canWrite ? '最近 30 条消息' : '只读 · 最近 30 条消息'),
                  ),
                  if (canWrite) ...[
                    IconButton(
                      tooltip: '中断当前任务',
                      onPressed: busy ? null : interrupt,
                      icon: const Icon(Icons.stop_circle_outlined),
                    ),
                    FilledButton(
                      onPressed: busy ? null : prompt,
                      child: const Text('发消息'),
                    ),
                  ],
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// 请求内容始终可见可改，明确提交后才调用模型，失败不清空输入。
Future<bool?> _compose(BuildContext context, _Tools api, {String? child}) =>
    showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      barrierDismissible: false,
      builder: (_) => _PromptDialog(api: api, child: child),
    );

class _PromptDialog extends StatefulWidget {
  const _PromptDialog({required this.api, this.child});
  final _Tools api;
  final String? child;
  @override
  State<_PromptDialog> createState() => _PromptDialogState();
}

class _PromptDialogState extends State<_PromptDialog> {
  late final text = TextEditingController(
    text: widget.child == null ? '请创建可续聊的子代理，分工协作完成以下任务，并汇总结果。\n' : '',
  );
  bool steer = false;
  bool busy = false;
  String? error;
  bool copying = false;
  bool copied = false;
  bool copyFailed = false;

  // 只在用户主动点按时写入剪贴板。输入变化后不再显示上一次复制的结果。
  Future<void> copyDraft() async {
    if (busy || copying || text.text.isEmpty) return;
    final draft = text.text;
    setState(() {
      copying = true;
      copyFailed = copied = false;
    });
    var success = false;
    try {
      await Clipboard.setData(ClipboardData(text: draft));
      success = true;
    } catch (_) {
      // 无权使用系统剪贴板时，原文和计费提示仍保留在输入框内。
    } finally {
      if (mounted) {
        setState(() {
          copying = false;
          if (text.text == draft) {
            copied = success;
            copyFailed = !success;
          }
        });
      }
    }
  }

  @override
  void dispose() {
    text.dispose();
    super.dispose();
  }

  Future<void> submit() async {
    if (text.text.trim().isEmpty) {
      setState(() => error = '请填写消息');
      return;
    }
    setState(() {
      error = null;
      busy = true;
    });
    try {
      await widget.api.call<void>('prompt', {
        'text': text.text,
        'child': widget.child,
        'delivery': steer ? 'steer' : 'queue',
      });
      if (mounted) Navigator.pop(context, true);
    } catch (e) {
      if (mounted)
        setState(() {
          error = _error(e);
          busy = false;
        });
    }
  }

  @override
  Widget build(BuildContext context) => PopScope(
    canPop: !busy,
    child: AlertDialog(
      title: Text(widget.child == null ? '委派给主助手' : '发送给子代理'),
      scrollable: true,
      content: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          TextField(
            controller: text,
            minLines: 4,
            maxLines: 10,
            maxLength: 16000,
            enabled: !busy,
            autofocus: true,
            onChanged: (_) {
              if (error != null) setState(() => copyFailed = copied = false);
            },
            decoration: const InputDecoration(
              hintText: '说明目标与要求',
              border: OutlineInputBorder(),
            ),
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('下一步插话'),
            subtitle: const Text('关闭时排队处理'),
            value: steer,
            onChanged: busy ? null : (v) => setState(() => steer = v),
          ),
          if (error != null) ...[
            _Notice(error!),
            if (copyFailed)
              Text(
                '无法复制，请长按文字手动复制',
                style: Theme.of(context).textTheme.bodySmall,
              ),
          ],
        ],
      ),
      actions: [
        if (error != null && text.text.isNotEmpty)
          TextButton(
            onPressed: busy || copying ? null : copyDraft,
            child: Text(copied ? '已复制' : '复制草稿'),
          ),
        TextButton(
          onPressed: busy ? null : () => Navigator.pop(context),
          child: const Text('取消'),
        ),
        FilledButton(
          onPressed: busy ? null : submit,
          child: Text(busy ? '提交中…' : '发送'),
        ),
      ],
    ),
  );
}
