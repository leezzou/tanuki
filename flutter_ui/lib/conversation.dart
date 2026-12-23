part of 'main.dart';

class Conversation extends StatefulWidget {
  const Conversation({super.key, required this.chat, required this.open});
  final ChatModel chat;
  final ValueChanged<String> open;
  @override
  State<Conversation> createState() => _ConversationState();
}

class _ConversationState extends State<Conversation> {
  ChatModel get chat => widget.chat;
  final _scroll = ScrollController();
  bool _away = false;
  int _attempt = 0;
  int _revision = -1;
  final _indices = <Key, int>{};
  final _rendered = <int, Widget>{};

  Key _key(Wire row) => ValueKey((row['seq'], row.containsKey('steps')));

  // 第 0 行显示流式回复。新消息插入时，展开的工具详情和选区跟随原行移动。
  void _indexHistory(List<Wire> rows) {
    if (_revision == chat.revision) return;
    _revision = chat.revision;
    _indices.clear();
    _rendered.clear();
    for (var i = 0; i < rows.length; i++) {
      _indices[_key(rows[i])] = rows.length - i;
    }
  }

  // 仅复用按需渲染的近期行。输入草稿或更新流式内容时不重复构建历史 Markdown。
  Widget _historyRow(int index, Wire row) {
    final cached = _rendered[index];
    if (cached != null) return cached;
    if (_rendered.length >= 64) _rendered.remove(_rendered.keys.first);
    return _rendered[index] = KeyedSubtree(
      key: _key(row),
      child: row.containsKey('steps')
          ? _Steps(steps: records(row['steps']))
          : _Message(text: row['text'], user: row['user'] == true, chat: chat),
    );
  }

  @override
  void initState() {
    super.initState();
    _attempt = chat.number('attempt');
    _scroll.addListener(() {
      final away = _scroll.offset > 96;
      if (away != _away) {
        setState(() => _away = away);
        chat.action('viewport', {'reading': away});
      }
    });
    chat.addListener(_changed);
  }

  void _changed() {
    final next = chat.number('attempt');
    if (_attempt != next) {
      _attempt = next;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _latest();
      });
    }
  }

  void _latest() {
    if (!_scroll.hasClients) return;
    if (MediaQuery.disableAnimationsOf(context)) {
      _scroll.jumpTo(0);
    } else {
      _scroll.animateTo(
        0,
        duration: const Duration(milliseconds: 200),
        curve: Curves.easeOutCubic,
      );
    }
  }

  @override
  void dispose() {
    chat.removeListener(_changed);
    _scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final rows = chat.history;
    _indexHistory(rows);
    final stream = chat.text('stream');
    final busy = chat.has('running') || chat.has('sending');
    final problem = chat.text('error');
    if (rows.isEmpty && !busy && stream.isEmpty) {
      if (chat.has('loading')) return const SizedBox.shrink();
      final failed = problem.isNotEmpty;
      final needsSession = chat.id.isEmpty;
      final ssh = chat.has('sshOnly');
      final online = chat.has('online');
      final preparing = chat.has('busy') && !online && !ssh;
      final setup =
          !failed && needsSession && !chat.has('remote') && !_agentReady(chat);
      return Center(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (failed)
                Icon(
                  Icons.cloud_off_outlined,
                  size: 38,
                  color: colors.onSurfaceVariant,
                )
              else
                const _Sprout(size: 52),
              const SizedBox(height: 16),
              Text(
                failed
                    ? '暂时无法载入对话'
                    : setup
                    ? '在哪里运行？'
                    : needsSession
                    ? '开始对话'
                    : '今天想做点什么？',
                style: Theme.of(context).textTheme.titleLarge,
              ),
              const SizedBox(height: 16),
              if (setup) ...[
                for (final (icon, title, hint, method) in [
                  (
                    Icons.phone_android_rounded,
                    '这台手机',
                    preparing ? '查看准备进度' : '准备本机环境',
                    preparing ? 'runtime' : 'start',
                  ),
                  (Icons.dns_outlined, '远程主机', '连接电脑或服务器', 'hosts'),
                ])
                  ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 380),
                    child: Card(
                      margin: const EdgeInsets.symmetric(vertical: 4),
                      clipBehavior: Clip.antiAlias,
                      child: ListTile(
                        leading: Icon(icon, color: colors.primary),
                        title: Text(title),
                        subtitle: Text(hint),
                        trailing: const Icon(Icons.chevron_right_rounded),
                        onTap: () => widget.open(method),
                      ),
                    ),
                  ),
                TextButton.icon(
                  onPressed: () => widget.open('agents'),
                  icon: const Icon(Icons.swap_horiz_rounded),
                  label: const Text('选择 Agent'),
                ),
              ] else if (failed || needsSession) ...[
                if (failed)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 16),
                    child: SelectableText(
                      problem,
                      textAlign: TextAlign.center,
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                  ),
                FilledButton.icon(
                  onPressed: preparing || chat.has('creating')
                      ? null
                      : () => widget.open(
                          failed
                              ? 'refresh'
                              : ssh
                              ? 'agents'
                              : 'create',
                        ),
                  icon: Icon(
                    failed
                        ? Icons.refresh
                        : ssh
                        ? Icons.swap_horiz_rounded
                        : Icons.add,
                  ),
                  label: Text(
                    failed
                        ? '重试'
                        : ssh
                        ? '选择 Agent'
                        : online
                        ? '新建对话'
                        : preparing
                        ? '正在准备环境'
                        : chat.has('installed')
                        ? '启动 DSH'
                        : '准备本机环境',
                  ),
                ),
                const SizedBox(height: 8),
                Wrap(
                  alignment: WrapAlignment.center,
                  children: [
                    if (!ssh || failed)
                      TextButton.icon(
                        onPressed: () => widget.open('agents'),
                        icon: const Icon(Icons.swap_horiz_rounded),
                        label: const Text('选择 Agent'),
                      ),
                    TextButton.icon(
                      onPressed: () => widget.open('hosts'),
                      icon: const Icon(Icons.dns_outlined),
                      label: const Text('远程主机'),
                    ),
                  ],
                ),
              ] else
                Wrap(
                  alignment: WrapAlignment.center,
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    ActionChip(
                      avatar: const Icon(Icons.folder_open_rounded, size: 18),
                      label: const Text('梳理项目'),
                      onPressed: () =>
                          chat.insert('帮我阅读当前项目，梳理目录结构、运行方式和主要模块。'),
                    ),
                    ActionChip(
                      avatar: const Icon(Icons.difference_outlined, size: 18),
                      label: const Text('检查改动'),
                      onPressed: () =>
                          chat.insert('检查工作区里尚未提交的改动，按风险列出问题和验证建议。'),
                    ),
                  ],
                ),
            ],
          ),
        ),
      );
    }
    return Stack(
      children: [
        Align(
          alignment: Alignment.topCenter,
          child: ListView.builder(
            // 父级限定了可见高度。短列表从顶部开始，长列表仍按视口构建，不按条数切换布局。
            shrinkWrap: true,
            controller: _scroll,
            reverse: true,
            findChildIndexCallback: (key) => _indices[key],
            keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
            itemCount: rows.length + 2,
            itemBuilder: (context, i) {
              if (i == rows.length + 1) {
                if (!chat.has('older') && !chat.has('loadingOlder'))
                  return const SizedBox.shrink();
                return Center(
                  child: TextButton(
                    onPressed: chat.has('loadingOlder')
                        ? null
                        : () => chat.action('older'),
                    child: Text(chat.has('loadingOlder') ? '正在载入…' : '查看更早的消息'),
                  ),
                );
              }
              if (i == 0) {
                return Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    if (stream.isNotEmpty)
                      _Message(
                        text: stream,
                        user: false,
                        streaming: true,
                        chat: chat,
                      )
                    else if (busy)
                      Row(
                        children: [
                          SizedBox.square(
                            dimension: 14,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: colors.primary,
                            ),
                          ),
                          const SizedBox(width: 9),
                          Text(
                            chat.has('sending') ? '正在发送' : '正在处理',
                            style: TextStyle(
                              fontSize: 13,
                              color: colors.onSurfaceVariant,
                            ),
                          ),
                        ],
                      ),
                    if (problem.isNotEmpty)
                      _Notice(
                        message: problem,
                        label: chat.has('cli')
                            ? (chat.has('live') ? '关闭' : '另开会话')
                            : '重连',
                        onTap: () => chat.action('refresh'),
                      ),
                  ],
                );
              }
              return _historyRow(i, rows[rows.length - i]);
            },
          ),
        ),
        if (_away)
          Align(
            alignment: Alignment.bottomCenter,
            child: Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: FloatingActionButton.small(
                heroTag: null,
                tooltip: '回到最新消息',
                onPressed: _latest,
                child: const Icon(Icons.arrow_downward),
              ),
            ),
          ),
      ],
    );
  }
}

class _Message extends StatelessWidget {
  final String text;
  final bool user;
  final bool streaming;
  final ChatModel chat;
  const _Message({
    required this.text,
    required this.user,
    required this.chat,
    this.streaming = false,
  });

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final style = TextStyle(
      fontSize: 16,
      height: 1.58,
      color: colors.onSurface,
    );
    if (user) {
      final width = MediaQuery.sizeOf(context).width;
      return Align(
        alignment: Alignment.centerRight,
        child: Container(
          constraints: BoxConstraints(maxWidth: math.min(width * .79, 610)),
          margin: const EdgeInsets.only(top: 12, bottom: 20),
          padding: const EdgeInsets.symmetric(horizontal: 15, vertical: 10),
          decoration: BoxDecoration(
            color: colors.surfaceContainer,
            borderRadius: BorderRadius.circular(16),
          ),
          child: SelectableText(text, style: style),
        ),
      );
    }
    return Padding(
      padding: const EdgeInsets.only(top: 8, bottom: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const _Sprout(size: 24),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  chat.has('cli') ? chat.text('agent') : '豆芽',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    color: colors.onSurface,
                    fontSize: 15,
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          // 流式文本用轻量渲染，落盘后解析 Markdown。远端图片必须由用户明确打开。
          if (streaming)
            Text(text, style: style)
          else
            MarkdownBody(
              selectable: true,
              data: text,
              shrinkWrap: true,
              builders: {'pre': _CodeBuilder(chat)},
              styleSheet: MarkdownStyleSheet.fromTheme(Theme.of(context))
                  .copyWith(
                    p: style,
                    blockSpacing: 12,
                    h1: style.copyWith(
                      fontSize: 22,
                      fontWeight: FontWeight.w700,
                    ),
                    h2: style.copyWith(
                      fontSize: 19,
                      fontWeight: FontWeight.w600,
                    ),
                    code: TextStyle(
                      fontFamily: 'monospace',
                      color: colors.onSurface,
                      backgroundColor: colors.surfaceContainerLow,
                      fontSize: 13,
                    ),
                    codeblockDecoration: BoxDecoration(
                      color: colors.surface,
                      border: Border.all(color: colors.outlineVariant),
                      borderRadius: BorderRadius.circular(12),
                    ),
                  ),
              imageBuilder: (uri, title, alt) => Text(alt ?? title ?? '图片'),
              onTapLink: (_, href, _) {
                if (href != null) chat.action('link', {'url': href});
              },
            ),
          if (!streaming)
            Row(
              children: [
                IconButton(
                  tooltip: '复制回答',
                  onPressed: () async {
                    await Clipboard.setData(ClipboardData(text: text));
                    chat.message('已复制回答');
                  },
                  color: colors.onSurfaceVariant,
                  icon: const Icon(Icons.copy_rounded, size: 17),
                ),
                IconButton(
                  tooltip: '引用回答',
                  onPressed: () => chat.insert(
                    '${text.split('\n').map((s) => '> $s').join('\n')}\n\n',
                  ),
                  color: colors.onSurfaceVariant,
                  icon: const Icon(Icons.format_quote_rounded, size: 21),
                ),
              ],
            ),
        ],
      ),
    );
  }
}

/// 使用已解析的 Markdown 代码节点。远程内容只能复制或加入草稿，不执行。
class _CodeBuilder extends MarkdownElementBuilder {
  _CodeBuilder(this.chat);
  final ChatModel chat;

  @override
  Widget visitElementAfterWithContext(
    BuildContext context,
    element,
    TextStyle? preferredStyle,
    TextStyle? parentStyle,
  ) {
    final String text = element.textContent;
    return _CodeCard(
      chat: chat,
      text: text.endsWith('\n') ? text.substring(0, text.length - 1) : text,
    );
  }
}

class _CodeCard extends StatefulWidget {
  const _CodeCard({required this.chat, required this.text});
  final ChatModel chat;
  final String text;

  @override
  State<_CodeCard> createState() => _CodeCardState();
}

class _CodeCardState extends State<_CodeCard> {
  bool expanded = false;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final lines = '\n'.allMatches(widget.text).length + 1;
    final long = lines > 10 || widget.text.length > 500;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        Padding(
          padding: const EdgeInsets.only(left: 12, right: 4),
          child: Row(
            children: [
              Expanded(
                child: Text(
                  '代码 · $lines 行',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: theme.textTheme.bodySmall,
                ),
              ),
              IconButton(
                tooltip: '插入草稿',
                icon: const Icon(Icons.edit_note_rounded, size: 20),
                onPressed: () {
                  widget.chat.insert(widget.text);
                  widget.chat.message('已插入草稿');
                },
              ),
              IconButton(
                tooltip: '复制代码',
                icon: const Icon(Icons.copy_rounded, size: 17),
                onPressed: () async {
                  await Clipboard.setData(ClipboardData(text: widget.text));
                  if (mounted) widget.chat.message('已复制代码');
                },
              ),
            ],
          ),
        ),
        const Divider(),
        AnimatedSize(
          duration: MediaQuery.disableAnimationsOf(context)
              ? Duration.zero
              : const Duration(milliseconds: 160),
          alignment: Alignment.topCenter,
          curve: Curves.easeOutCubic,
          child: ConstrainedBox(
            constraints: BoxConstraints(maxHeight: expanded ? 480 : 220),
            child: SingleChildScrollView(
              primary: false,
              padding: const EdgeInsets.all(12),
              child: SelectableText(
                widget.text,
                style: TextStyle(
                  fontFamily: 'monospace',
                  fontSize: 13,
                  height: 1.5,
                  color: theme.colorScheme.onSurface,
                ),
              ),
            ),
          ),
        ),
        if (long)
          TextButton.icon(
            icon: Icon(expanded ? Icons.expand_less : Icons.expand_more),
            label: Text(expanded ? '收起代码' : '展开代码'),
            onPressed: () => setState(() => expanded = !expanded),
          ),
      ],
    );
  }
}

class _Steps extends StatefulWidget {
  final List<Wire> steps;
  const _Steps({required this.steps});
  @override
  State<_Steps> createState() => _StepsState();
}

class _StepsState extends State<_Steps> {
  bool expanded = false;
  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final steps = widget.steps;
    final busy = steps.any((item) => item['status'] == 'RUNNING');
    final errors = steps.where((item) => item['status'] == 'FAILED').length;
    final motion = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 160);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: Material(
        color: colors.surface,
        shape: RoundedRectangleBorder(
          side: BorderSide(color: colors.outlineVariant),
          borderRadius: BorderRadius.circular(16),
        ),
        clipBehavior: Clip.antiAlias,
        child: AnimatedSize(
          duration: motion,
          alignment: Alignment.topCenter,
          curve: Curves.easeOutCubic,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                InkWell(
                  onTap: () => setState(() => expanded = !expanded),
                  borderRadius: BorderRadius.circular(12),
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 48),
                    child: Row(
                      children: [
                        Icon(
                          busy
                              ? Icons.pending_outlined
                              : errors > 0
                              ? Icons.error_outline
                              : Icons.done_all_rounded,
                          size: 19,
                          color: errors > 0
                              ? colors.error
                              : colors.onSurfaceVariant,
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            '${steps.length} 个步骤${busy ? ' · 执行中' : ''}${errors > 0 ? ' · $errors 项失败' : ''}',
                            style: TextStyle(
                              fontSize: 14,
                              color: errors > 0
                                  ? colors.error
                                  : colors.onSurfaceVariant,
                            ),
                          ),
                        ),
                        AnimatedRotation(
                          turns: expanded ? .5 : 0,
                          duration: motion,
                          child: Icon(
                            Icons.expand_more,
                            size: 19,
                            color: colors.onSurfaceVariant,
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
                if (expanded)
                  for (final step in steps)
                    Padding(
                      padding: const EdgeInsets.only(bottom: 12),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Text(
                            [
                              step['name'],
                              switch (step['status']) {
                                'FAILED' => '失败',
                                'SUCCESS' => '完成',
                                _ => '进行中',
                              },
                              if (step['ms'] != null) '${step['ms']} ms',
                            ].join(' · '),
                            style: const TextStyle(fontWeight: FontWeight.w600),
                          ),
                          if (step['command'] != null ||
                              step['output'] != null ||
                              step['error'] != null ||
                              step['args'] != null)
                            Container(
                              padding: const EdgeInsets.all(12),
                              margin: const EdgeInsets.only(top: 6),
                              constraints: const BoxConstraints(maxHeight: 280),
                              decoration: BoxDecoration(
                                color: colors.surfaceContainerLow,
                                borderRadius: BorderRadius.circular(12),
                              ),
                              child: SingleChildScrollView(
                                child: SelectableText(
                                  [
                                    step['command'] ?? step['args'],
                                    step['output'],
                                    step['error'],
                                    if (step['cut'] == true) '… 输出已截断',
                                  ].whereType<String>().join('\n'),
                                  style: const TextStyle(
                                    fontFamily: 'monospace',
                                    height: 1.5,
                                    fontSize: 13,
                                  ),
                                ),
                              ),
                            ),
                          for (final diff in records(step['diffs']))
                            ExpansionTile(
                              title: Text(
                                diff['path'],
                                style: const TextStyle(fontSize: 13),
                              ),
                              children: [
                                ConstrainedBox(
                                  constraints: const BoxConstraints(
                                    maxHeight: 300,
                                  ),
                                  child: SingleChildScrollView(
                                    child: SelectableText.rich(
                                      TextSpan(
                                        style: const TextStyle(
                                          fontFamily: 'monospace',
                                          fontSize: 13,
                                        ),
                                        children: [
                                          if (diff['old'] != null)
                                            TextSpan(
                                              text:
                                                  '- ${diff['old'].replaceAll('\n', '\n- ')}\n',
                                              style: TextStyle(
                                                color: colors.error,
                                              ),
                                            ),
                                          TextSpan(
                                            text:
                                                '+ ${diff['new'].replaceAll('\n', '\n+ ')}',
                                            style: TextStyle(
                                              color: colors.primary,
                                            ),
                                          ),
                                        ],
                                      ),
                                    ),
                                  ),
                                ),
                              ],
                            ),
                        ],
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
