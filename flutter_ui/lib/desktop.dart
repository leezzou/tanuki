part of 'main.dart';

// 电脑返回的链接只有在用户确认后才会复制。不会在手机内启动带登录态的网页。
Future<void> _desktopLink(ChatModel chat, String method, Wire args) async {
  if (method != 'link') return;
  final url = args['url'];
  final context = chat.navigator.currentContext;
  if (context == null || url is! String || url.length > 4096) return;
  final parsed = Uri.tryParse(url);
  if (parsed == null ||
      !{'https', 'http'}.contains(parsed.scheme) ||
      parsed.host.isEmpty ||
      parsed.userInfo.isNotEmpty ||
      url.contains(RegExp(r'[\x00-\x1f\x7f]'))) {
    chat.confirmed('无法复制此链接');
    return;
  }
  if (await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('电脑发来的链接'),
          content: SingleChildScrollView(child: Text(url)),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('复制链接'),
            ),
          ],
        ),
      ) ==
      true) {
    await Clipboard.setData(ClipboardData(text: url));
    chat.confirmed('已复制链接');
  }
}

const _desktopPrograms = {
  'codex': 'Codex',
  'claude': 'Claude Code',
  'dsh': 'DSH',
};

String _desktopStatus(Wire? row, String id) {
  if (id == 'dsh') return '启动或连接电脑上的 DSH';
  if (row == null) return id == 'codex' ? '只读会话' : '默认或规划模式';
  final version = row['version'] as String?;
  final detail = switch (row['state']) {
    'NOT_INSTALLED' => '请先在电脑上安装',
    'NEEDS_COMPONENT' => '请在电脑上补齐组件',
    'NEEDS_CHECK' => '等待电脑完成检测',
    'BROKEN' => '请在电脑上修复',
    'STALE' => '状态已过期，请重新检测',
    'READY' when row['auth'] == 'MISSING' => '请在电脑上登录或配置渠道',
    'READY' when row['auth'] == 'DETECTED' => '已检测到授权',
    'READY' => '未确认电脑授权',
    _ => '未能确认，请检查桌面版',
  };
  return [
    if (version != null) version,
    detail,
    if (row['mismatch'] == true) '版本不同',
  ].join(' · ');
}

class DesktopPage extends StatefulWidget {
  const DesktopPage({
    super.key,
    required this.chat,
    this.channel = const MethodChannel('douya/desktop'),
  });
  final ChatModel chat;
  final MethodChannel channel;
  @override
  State<DesktopPage> createState() => _DesktopPageState();
}

class _DesktopPageState extends State<DesktopPage> {
  final _directory = TextEditingController(text: '~');
  final _scroll = ScrollController();
  final _input = TextEditingController();
  final _waiting = <String>{};
  Wire _snapshot = const {};
  Wire? _session;
  Wire? _theme;
  String? _chosen;
  String? _error;
  bool _dialog = false;
  bool _following = true;
  bool _closing = false;
  bool _scrollQueued = false;
  bool _unconfirmed = false;

  @override
  void initState() {
    super.initState();
    widget.channel.setMethodCallHandler(_host);
    unawaited(_attach());
  }

  @override
  void dispose() {
    widget.channel.setMethodCallHandler(null);
    _input.dispose();
    _scroll.dispose();
    _directory.dispose();
    super.dispose();
  }

  Future<void> _attach() async {
    try {
      _accept(await widget.channel.invokeMethod<dynamic>('attach'));
    } on PlatformException {
      if (mounted) setState(() => _error = '未能读取电脑连接，请返回重试');
    }
  }

  Future<dynamic> _host(MethodCall call) async {
    if (!mounted) return false;
    if (call.method == 'state') _accept(call.arguments);
    if (call.method == 'back') {
      if (await widget.chat.navigator.currentState?.maybePop() != true &&
          mounted) {
        unawaited(_disconnect());
      }
      return true;
    }
    return null;
  }

  void _accept(dynamic raw) {
    if (!mounted || raw is! Map) return;
    final frame = Wire.from(raw);
    if (frame['scope'] is! String ||
        frame['serial'] is! int ||
        (_snapshot.isNotEmpty &&
            (frame['scope'] != _snapshot['scope'] ||
                frame['serial'] <= _snapshot['serial'])))
      return;
    final skin = frame['appearance'];
    if (skin is Map) {
      final next = Wire.from(skin);
      if (_theme == null || !mapEquals(next, _theme)) {
        _theme = next;
        widget.chat.apply(next);
      }
    }
    final state = frame['chat'];
    // 宿主核对原配对、实例和历史后只回一次草稿。后续状态不能改写用户正在编辑的文字。
    final restored = frame['restoredDraft'];
    if (state is Map &&
        _session == null &&
        restored is String &&
        restored.isNotEmpty &&
        restored.length <= 65536 &&
        _input.text.isEmpty) {
      _input.value = TextEditingValue(
        text: restored,
        selection: TextSelection.collapsed(offset: restored.length),
      );
      widget.chat.confirmed('草稿已恢复，发送前请核对电脑上的记录');
    }
    setState(() {
      // 电脑创建会话的回执可能在打开页失败后才落盘。关闭已经失效的新建表单。
      _snapshot = frame;
      _session = state is Map ? Wire.from(state) : null;
      if (_offline ||
          _session != null ||
          (_chosen != null && !_selectable(_chosen!)))
        _chosen = null;
    });
    if (_session != null) _follow();
  }

  void _follow() {
    if (!_following || _scrollQueued) return;
    _scrollQueued = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _scrollQueued = false;
      if (!mounted || !_following || !_scroll.hasClients) return;
      final end = _scroll.position.maxScrollExtent;
      if (_scroll.offset != end) _scroll.jumpTo(end);
    });
  }

  bool get _offline =>
      _snapshot['offline'] == true || _session?['closed'] == true;
  bool get _busy => _session?['busy'] == true || _waiting.contains('send');
  bool get _handling =>
      _waiting.any(const {'cancel', 'answer', 'finish'}.contains);

  Future<bool> _call(String method, [Wire data = const {}]) async {
    if (_closing || !mounted || _snapshot.isEmpty || !_waiting.add(method))
      return false;
    setState(() => _error = null);
    try {
      await widget.channel.invokeMethod<dynamic>(method, {
        ...data,
        'scope': _snapshot['scope'],
      });
      return true;
    } on PlatformException catch (e) {
      if (mounted) setState(() => _error = e.message ?? '操作未得到确认，请先查看电脑');
      return false;
    } finally {
      if (mounted) setState(() => _waiting.remove(method));
    }
  }

  Future<void> _send() async {
    final text = _input.text;
    if (_busy ||
        _handling ||
        _offline ||
        _session?['sendBlocked'] == true ||
        text.trim().isEmpty)
      return;
    _following = true;
    _unconfirmed = true;
    if (await _call('send', {'text': text}) &&
        mounted &&
        _unconfirmed &&
        _input.text == text) {
      _unconfirmed = false;
      _input.clear();
    }
  }

  Future<void> _disconnect({bool finish = false}) async {
    if (_dialog || _closing) return;
    final hasTask = _session != null || _snapshot['opening'] != null;
    String? decision = 'disconnect';
    final hasDraft = _input.text.isNotEmpty;
    if (hasDraft || (hasTask && !_offline)) {
      final offline = _offline;
      final canEnd = !offline && _session != null && !_busy && !_handling;
      final message = offline
          ? '离开后草稿会丢失。取消后可以复制草稿或重新连接。'
          : finish
          ? '将关闭这次会话。之后无法在手机上继续。'
          : canEnd
          ? '仅断开会保留电脑会话。电脑回收会话后，手机将无法继续。'
          : '断开不会停止电脑上的任务。请在电脑上核对执行结果。';
      _dialog = true;
      decision = await showDialog<String>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(
            offline
                ? '放弃本机草稿？'
                : finish
                ? '结束电脑上的会话？'
                : '返回手机',
          ),
          scrollable: true,
          content: Text(
            hasDraft && !offline ? '$message\n\n离开后草稿会丢失。取消后可以先复制草稿。' : message,
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('取消'),
            ),
            if (!finish && canEnd)
              TextButton(
                onPressed: () => Navigator.pop(context, 'finish'),
                child: const Text('结束并返回'),
              ),
            FilledButton(
              onPressed: () =>
                  Navigator.pop(context, finish ? 'finish' : 'disconnect'),
              child: Text(
                offline
                    ? '放弃草稿'
                    : finish
                    ? '结束会话'
                    : '断开',
              ),
            ),
          ],
        ),
      );
      _dialog = false;
    }
    if (!mounted ||
        decision == null ||
        decision == 'finish' && (_busy || _handling || _offline))
      return;
    if (await _call(decision)) _closing = true;
  }

  Future<void> _forget() async {
    if (_dialog || _closing) return;
    _dialog = true;
    final yes = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('移除本机记录？'),
        content: const Text('下次将无法从手机找回这次会话。此操作不会关闭电脑上的程序或删除配对。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('移除'),
          ),
        ],
      ),
    );
    _dialog = false;
    if (yes == true && mounted) await _call('forget');
  }

  Widget _previous(Wire item, bool locked) {
    final theme = Theme.of(context);
    final name = _desktopPrograms[item['agent']] ?? '电脑助手';
    return Container(
      margin: const EdgeInsets.only(bottom: 16),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: theme.colorScheme.surface.withValues(alpha: .82),
        borderRadius: BorderRadius.circular(20),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              _AgentMark((item['agent'] as String).toUpperCase()),
              const SizedBox(width: 10),
              Expanded(
                child: Text('上次的 $name 会话', style: theme.textTheme.titleMedium),
              ),
              IconButton(
                tooltip: '移除本机记录',
                onPressed: locked ? null : _forget,
                icon: const Icon(Icons.link_off_rounded),
              ),
            ],
          ),
          const SizedBox(height: 6),
          Text(item['cwd'] as String, style: theme.textTheme.bodyMedium),
          const SizedBox(height: 6),
          Text(
            '电脑会话空闲时可继续。若已关闭，移除此记录即可新建。',
            style: theme.textTheme.bodySmall?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 14),
          FilledButton.icon(
            onPressed: locked ? null : () => _call('resume'),
            icon: const Icon(Icons.history_rounded),
            label: Text(_waiting.contains('resume') ? '正在核对会话' : '继续上次会话'),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final session = _session;
    final host = _snapshot['host'] as String? ?? '连接电脑';
    final agent = _desktopPrograms[session?['agent']];
    final title = agent == null ? host : agent;
    final mark = _snapshot['hostMark'] as String?;
    final subtitle = _offline || session == null
        ? [_offline ? '连接已断开' : '已连接电脑', ?mark].join(' · ')
        : [
            ?mark,
            host,
            if (session['model'] != null) session['model'],
            switch (session['mode']) {
              'plan' => '规划',
              'default' => '默认',
              _ => '只读',
            },
          ].join(' · ');
    final issue =
        _error ??
        _snapshot['notice'] as String? ??
        session?['notice'] as String?;
    final colors = Theme.of(context).colorScheme;
    return StudioBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          centerTitle: false,
          backgroundColor: Colors.transparent,
          surfaceTintColor: Colors.transparent,
          scrolledUnderElevation: 0,
          leading: IconButton(
            tooltip: '断开连接',
            onPressed: () => _disconnect(),
            icon: const Icon(Icons.arrow_back_rounded),
          ),
          titleSpacing: 0,
          title: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                title,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: Theme.of(context).textTheme.titleMedium,
              ),
              if (_snapshot.isNotEmpty)
                Text(
                  subtitle,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: colors.onSurfaceVariant,
                  ),
                ),
            ],
          ),
          actions: [
            if (session != null && !_offline)
              IconButton(
                tooltip: '结束会话',
                onPressed: _busy || _handling
                    ? null
                    : () => _disconnect(finish: true),
                icon: const Icon(Icons.stop_circle_outlined),
              ),
          ],
        ),
        body: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 760),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                if (issue != null || _offline)
                  _status(issue ?? '电脑已断开，请在电脑上确认任务状态'),
                Expanded(
                  child: _snapshot.isEmpty
                      ? Center(
                          child: _error == null
                              ? const CircularProgressIndicator()
                              : const Text('请返回后重新连接'),
                        )
                      : session == null
                      ? _picker()
                      : _conversation(session, agent ?? '助手'),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _status(String message) {
    final colors = Theme.of(context).colorScheme;
    return Container(
      margin: const EdgeInsets.fromLTRB(16, 4, 16, 8),
      padding: const EdgeInsets.fromLTRB(14, 6, 10, 6),
      decoration: BoxDecoration(
        color: colors.errorContainer.withValues(alpha: .8),
        borderRadius: BorderRadius.circular(16),
      ),
      child: Row(
        children: [
          Expanded(
            child: ConstrainedBox(
              constraints: BoxConstraints(
                maxHeight: MediaQuery.sizeOf(context).height * .18,
              ),
              child: SingleChildScrollView(
                child: Text(
                  message,
                  style: TextStyle(color: colors.onErrorContainer),
                ),
              ),
            ),
          ),
          if (_offline)
            TextButton(
              onPressed: _waiting.contains('retry')
                  ? null
                  : () => _call('retry', {
                      if (_session != null && _input.text.isNotEmpty) ...{
                        'draft': _input.text,
                        if (_unconfirmed) 'unconfirmed': true,
                      },
                    }),
              child: const Text('重新连接'),
            ),
        ],
      ),
    );
  }

  // 未检测时允许用户主动选择，宿主会在打开前完整核验。已知缺少授权时只能重新检测。
  bool _selectable(String id) {
    if (id == 'dsh') return true;
    if (_snapshot['previous'] is Map) return false;
    final programs = records(_snapshot['programs']);
    return programs.isEmpty ||
        programs.any(
          (row) =>
              row['id'] == id &&
              row['state'] == 'READY' &&
              row['auth'] == 'DETECTED',
        );
  }

  Widget _picker() {
    final colors = Theme.of(context).colorScheme;
    final checking =
        _snapshot['checking'] == true || _waiting.contains('probe');
    final opening = _snapshot['opening'] != null || _waiting.contains('open');
    final prior = _snapshot['previous'];
    final locked =
        checking ||
        opening ||
        _offline ||
        _waiting.contains('resume') ||
        _waiting.contains('forget');
    final chosen = _chosen;
    final origin = _snapshot;
    bool current() =>
        mounted &&
        identical(origin, _snapshot) &&
        !locked &&
        !_closing &&
        !_offline &&
        _session == null &&
        _waiting.isEmpty;
    final entries = [
      if (prior == null)
        for (final ready in [true, false])
          ..._desktopPrograms.entries.where(
            (e) => e.key != 'dsh' && _selectable(e.key) == ready,
          ),
      MapEntry('dsh', _desktopPrograms['dsh']!),
    ];
    final rows = {
      for (final row in records(_snapshot['programs'])) row['id']: row,
    };
    final duration = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 180);
    return ListView(
      padding: const EdgeInsets.fromLTRB(20, 12, 20, 20),
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      children: [
        Row(
          children: [
            Expanded(
              child: Text(
                '选择电脑助手',
                style: Theme.of(context).textTheme.titleLarge,
              ),
            ),
            TextButton.icon(
              onPressed: locked
                  ? null
                  : () {
                      if (current()) _call('probe');
                    },
              icon: checking
                  ? const SizedBox.square(
                      dimension: 16,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : const Icon(Icons.refresh_rounded, size: 19),
              label: Text(checking ? '检测中' : '检测程序'),
            ),
          ],
        ),
        const SizedBox(height: 4),
        Text(
          '使用电脑上的账号和额度',
          style: Theme.of(
            context,
          ).textTheme.bodySmall?.copyWith(color: colors.onSurfaceVariant),
        ),
        const SizedBox(height: 16),
        if (prior is Map) _previous(Wire.from(prior), locked),
        for (final entry in entries)
          Padding(
            padding: const EdgeInsets.only(bottom: 10),
            child: Builder(
              builder: (context) {
                final selected = entry.key == chosen;
                final enabled = !locked && _selectable(entry.key);
                final subtitle = _desktopStatus(rows[entry.key], entry.key);
                void choose() {
                  if (enabled && current())
                    setState(() {
                      _chosen = entry.key;
                      _error = null;
                    });
                }

                return Semantics(
                  button: true,
                  enabled: enabled,
                  selected: selected,
                  label: '选择 ${entry.value}',
                  hint: subtitle,
                  onTap: enabled ? choose : null,
                  excludeSemantics: true,
                  child: AnimatedContainer(
                    duration: duration,
                    decoration: BoxDecoration(
                      color: selected
                          ? colors.primaryContainer
                          : colors.surface.withValues(alpha: .86),
                      borderRadius: BorderRadius.circular(20),
                      border: Border.all(
                        color: selected
                            ? colors.primary
                            : colors.outlineVariant.withValues(alpha: .42),
                      ),
                    ),
                    child: Material(
                      color: Colors.transparent,
                      child: InkWell(
                        onTap: enabled ? choose : null,
                        borderRadius: BorderRadius.circular(20),
                        child: Padding(
                          padding: const EdgeInsets.all(14),
                          child: Row(
                            children: [
                              _AgentMark(entry.key.toUpperCase()),
                              const SizedBox(width: 14),
                              Expanded(
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Text(
                                      entry.value,
                                      style: Theme.of(
                                        context,
                                      ).textTheme.titleMedium,
                                    ),
                                    const SizedBox(height: 3),
                                    Text(
                                      subtitle,
                                      style: Theme.of(context)
                                          .textTheme
                                          .bodySmall
                                          ?.copyWith(
                                            color: colors.onSurfaceVariant,
                                          ),
                                    ),
                                  ],
                                ),
                              ),
                              const SizedBox(width: 6),
                              Icon(
                                !enabled && !selected
                                    ? Icons.info_outline_rounded
                                    : selected
                                    ? Icons.check_circle_rounded
                                    : Icons.circle_outlined,
                                color: selected
                                    ? colors.primary
                                    : colors.outlineVariant,
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                );
              },
            ),
          ),
        AnimatedSize(
          duration: duration,
          alignment: Alignment.topCenter,
          child: chosen == null
              ? const SizedBox.shrink()
              : Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    if (chosen != 'dsh')
                      Padding(
                        padding: const EdgeInsets.only(top: 10, bottom: 14),
                        child: TextField(
                          controller: _directory,
                          enabled: !locked,
                          autocorrect: false,
                          enableSuggestions: false,
                          decoration: const InputDecoration(
                            labelText: '项目目录',
                            helperText: '使用完整路径，~ 表示电脑主目录',
                            helperMaxLines: 2,
                          ),
                        ),
                      ),
                    FilledButton(
                      onPressed: locked
                          ? null
                          : () {
                              if (!current() ||
                                  _chosen != chosen ||
                                  !_selectable(chosen))
                                return;
                              FocusManager.instance.primaryFocus?.unfocus();
                              _call('open', {
                                'agent': chosen,
                                'cwd': chosen == 'dsh'
                                    ? ''
                                    : _directory.text.trim(),
                              });
                            },
                      child: Padding(
                        padding: const EdgeInsets.symmetric(vertical: 12),
                        child: Text(
                          opening
                              ? '正在打开 ${_desktopPrograms[chosen]}'
                              : chosen == 'dsh'
                              ? '打开 DSH'
                              : '开始对话',
                        ),
                      ),
                    ),
                    if (opening)
                      const Padding(
                        padding: EdgeInsets.only(top: 10),
                        child: LinearProgressIndicator(),
                      ),
                  ],
                ),
        ),
      ],
    );
  }

  Widget _conversation(Wire session, String agent) {
    final colors = Theme.of(context).colorScheme;
    final messages = records(session['messages']);
    final pending = session['pending'];
    final ticket = session['cancelTicket'];
    final canStop = session['canCancel'] == true && ticket is String;
    final typing =
        pending == null &&
        _busy &&
        (messages.isEmpty || messages.last['user'] == true);
    return LayoutBuilder(
      builder: (context, limits) {
        final compact = limits.maxHeight < 260;
        final approval = pending is Map ? Wire.from(pending) : null;
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            if (!compact)
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 4, 16, 8),
                child: Row(
                  children: [
                    Icon(
                      Icons.folder_open_rounded,
                      color: colors.onSurfaceVariant,
                      size: 16,
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        session['cwd'] as String? ?? '',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                    ),
                  ],
                ),
              ),
            Expanded(
              child: messages.isEmpty && !_busy
                  ? Center(
                      child: SingleChildScrollView(
                        child: Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            _AgentMark(
                              (session['agent'] as String).toUpperCase(),
                            ),
                            const SizedBox(height: 12),
                            Text(
                              '与 $agent 对话',
                              style: Theme.of(context).textTheme.titleMedium,
                            ),
                          ],
                        ),
                      ),
                    )
                  : NotificationListener<ScrollMetricsNotification>(
                      onNotification: (_) {
                        _follow();
                        return false;
                      },
                      child: NotificationListener<ScrollUpdateNotification>(
                        onNotification: (n) {
                          if (n.depth == 0 && n.dragDetails != null)
                            _following = n.metrics.extentAfter < 64;
                          return false;
                        },
                        child: ListView.builder(
                          controller: _scroll,
                          keyboardDismissBehavior:
                              ScrollViewKeyboardDismissBehavior.onDrag,
                          padding: const EdgeInsets.fromLTRB(16, 8, 16, 16),
                          itemCount: messages.length + (typing ? 1 : 0),
                          itemBuilder: (context, index) {
                            if (index == messages.length)
                              return const Align(
                                alignment: Alignment.centerLeft,
                                child: SizedBox(
                                  width: 56,
                                  child: LinearProgressIndicator(minHeight: 2),
                                ),
                              );
                            final row = messages[index];
                            final text = row['text'] as String? ?? '';
                            final isUser = row['user'] == true;
                            final interrupted =
                                !isUser && row['interrupted'] == true;
                            final streaming =
                                !isUser &&
                                !interrupted &&
                                _busy &&
                                index == messages.length - 1;
                            return Padding(
                              key: ValueKey(index),
                              padding: const EdgeInsets.only(bottom: 15),
                              child: isUser
                                  ? Align(
                                      alignment: Alignment.centerRight,
                                      child: Container(
                                        constraints: BoxConstraints(
                                          maxWidth: limits.maxWidth * .81,
                                        ),
                                        padding: const EdgeInsets.symmetric(
                                          vertical: 11,
                                          horizontal: 15,
                                        ),
                                        decoration: BoxDecoration(
                                          color: colors.primaryContainer,
                                          borderRadius: const BorderRadius.only(
                                            topLeft: Radius.circular(20),
                                            topRight: Radius.circular(20),
                                            bottomLeft: Radius.circular(20),
                                            bottomRight: Radius.circular(6),
                                          ),
                                        ),
                                        child: SelectableText(
                                          text,
                                          style: TextStyle(
                                            color: colors.onPrimaryContainer,
                                            fontSize: 16,
                                            height: 1.45,
                                          ),
                                        ),
                                      ),
                                    )
                                  : interrupted
                                  ? Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        _ReplyBody(
                                          text: text,
                                          chat: widget.chat,
                                          streaming: false,
                                          reveal: false,
                                        ),
                                        const SizedBox(height: 5),
                                        Text(
                                          '回复未完成',
                                          style: Theme.of(context)
                                              .textTheme
                                              .labelMedium
                                              ?.copyWith(
                                                color: colors.onSurfaceVariant,
                                              ),
                                        ),
                                      ],
                                    )
                                  : _ReplyBody(
                                      text: text,
                                      chat: widget.chat,
                                      streaming: streaming,
                                      reveal: streaming,
                                    ),
                            );
                          },
                        ),
                      ),
                    ),
            ),
            if (_offline && _input.text.isNotEmpty)
              Container(
                width: double.infinity,
                margin: const EdgeInsets.fromLTRB(16, 6, 16, 12),
                padding: const EdgeInsets.symmetric(
                  horizontal: 16,
                  vertical: 12,
                ),
                decoration: BoxDecoration(
                  color: colors.surface,
                  borderRadius: BorderRadius.circular(20),
                ),
                child: ConstrainedBox(
                  constraints: BoxConstraints(
                    maxHeight: math.max(0, limits.maxHeight * .28 - 30),
                  ),
                  child: SingleChildScrollView(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '草稿 · 不会自动发送',
                          style: Theme.of(context).textTheme.labelMedium
                              ?.copyWith(color: colors.onSurfaceVariant),
                        ),
                        const SizedBox(height: 6),
                        SelectableText(_input.text),
                      ],
                    ),
                  ),
                ),
              ),
            if (!_offline && approval != null)
              ConstrainedBox(
                constraints: BoxConstraints(
                  maxHeight: math.max(
                    0,
                    limits.maxHeight - (compact ? 68 : 110),
                  ),
                ),
                child: SingleChildScrollView(child: _permission(approval)),
              ),
            if (!_offline)
              ConstrainedBox(
                constraints: BoxConstraints(
                  maxHeight: math.max(
                    0,
                    math.min(
                      limits.maxHeight,
                      approval != null ? 68 : limits.maxHeight * .6,
                    ),
                  ),
                ),
                child: SingleChildScrollView(
                  child: Padding(
                    padding: const EdgeInsets.fromLTRB(12, 6, 12, 10),
                    child: Material(
                      color: colors.surface,
                      borderRadius: BorderRadius.circular(25),
                      child: Padding(
                        padding: const EdgeInsets.fromLTRB(16, 2, 5, 2),
                        child: Row(
                          crossAxisAlignment: CrossAxisAlignment.end,
                          children: [
                            Expanded(
                              child: TextField(
                                controller: _input,
                                onChanged: (_) => _unconfirmed = false,
                                enabled:
                                    !_busy &&
                                    !_handling &&
                                    session['sendBlocked'] != true,
                                minLines: 1,
                                maxLines: compact ? 1 : 4,
                                decoration: InputDecoration(
                                  hintText: '给 $agent 发消息',
                                  hintMaxLines: 1,
                                  filled: false,
                                  isDense: true,
                                  contentPadding: const EdgeInsets.symmetric(
                                    vertical: 13,
                                  ),
                                  border: InputBorder.none,
                                  enabledBorder: InputBorder.none,
                                  focusedBorder: InputBorder.none,
                                  disabledBorder: InputBorder.none,
                                ),
                              ),
                            ),
                            if (_busy)
                              IconButton.filledTonal(
                                tooltip: '停止生成',
                                icon: const Icon(Icons.stop_rounded),
                                onPressed: canStop && !_handling
                                    ? () => _call('cancel', {'ticket': ticket})
                                    : null,
                              )
                            else
                              ValueListenableBuilder<TextEditingValue>(
                                valueListenable: _input,
                                builder: (context, value, _) =>
                                    IconButton.filled(
                                      tooltip: '发送',
                                      onPressed:
                                          value.text.trim().isEmpty ||
                                              _handling ||
                                              session['sendBlocked'] == true
                                          ? null
                                          : _send,
                                      icon: const Icon(
                                        Icons.arrow_upward_rounded,
                                      ),
                                    ),
                              ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
              ),
          ],
        );
      },
    );
  }

  Widget _permission(Wire pending) {
    final canAllow = pending['canAllow'] == true && pending['detail'] is String;
    final ticket = pending['ticket'];
    final colors = Theme.of(context).colorScheme;
    void answer(bool allow) {
      if (!mounted ||
          _handling ||
          ticket == null ||
          _session?['pending']?['ticket'] != ticket)
        return;
      _call('answer', {'ticket': ticket, 'allowOnce': allow});
    }

    return Container(
      key: ValueKey(ticket),
      margin: const EdgeInsets.fromLTRB(12, 5, 12, 4),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: colors.surface,
        borderRadius: BorderRadius.circular(20),
        border: Border.all(color: colors.outlineVariant),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            '电脑请求使用 ${pending['tool']}',
            style: Theme.of(context).textTheme.titleSmall,
          ),
          const SizedBox(height: 8),
          if (pending['detail'] != null)
            SelectableText(pending['detail'] as String),
          if (!canAllow)
            Text(
              RegExp(
                    r'^[A-Za-z]:\\',
                  ).hasMatch(_session?['cwd'] as String? ?? '')
                  ? 'Windows 路径请在电脑上核对，手机仅能拒绝。'
                  : '请在电脑上核对操作，手机仅可拒绝。',
            ),
          const SizedBox(height: 10),
          Wrap(
            alignment: WrapAlignment.end,
            spacing: 10,
            children: [
              OutlinedButton(
                onPressed: _handling ? null : () => answer(false),
                child: const Text('拒绝'),
              ),
              if (canAllow)
                FilledButton(
                  onPressed: _handling ? null : () => answer(true),
                  child: const Text('允许一次'),
                ),
            ],
          ),
        ],
      ),
    );
  }
}
