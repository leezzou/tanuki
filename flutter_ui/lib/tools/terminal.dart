part of 'tools.dart';

/// 每次点选才申请终端控制权。退出页面仅分离，明确「结束」才请求 Host 收回进程。
class TerminalPage extends StatefulWidget {
  const TerminalPage({
    super.key,
    required this.sessionId,
    required this.onSession,
  });
  final String sessionId;
  final ValueChanged<String> onSession;
  @override
  State<TerminalPage> createState() => _TerminalPageState();
}

class _TerminalPageState extends State<TerminalPage> {
  late final api = _Tools(widget.sessionId);
  late final StreamSubscription<dynamic> subscription;
  final focus = FocusNode();
  final controller = TerminalController();
  final Map<String, _Row> items = {};
  Terminal? emulator;
  String? selected;
  String? ticket;
  int epoch = 0;
  bool writable = false;
  bool responding = false;
  bool connecting = false;
  bool busy = false;
  String? error;
  Timer? resizeDelay;
  _Row? get info => items[selected];

  @override
  void initState() {
    super.initState();
    subscription = _Tools.events.listen(
      event,
      onError: (Object e) {
        if (mounted)
          setState(() {
            error = _error(e);
            writable = connecting = false;
          });
      },
    );
    if (widget.sessionId.isNotEmpty) refresh();
  }

  @override
  void dispose() {
    resizeDelay?.cancel();
    unawaited(subscription.cancel());
    api.close();
    controller.dispose();
    focus.dispose();
    super.dispose();
  }

  Future<void> request(Future<void> Function() run) async {
    if (busy || !mounted) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await run();
    } catch (e) {
      if (mounted)
        setState(() {
          connecting = false;
          error = _error(e);
        });
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> refresh() => request(() async {
    final rows = (await api.call<List>('terminals')).cast<_Row>();
    if (!mounted) return;
    items
      ..clear()
      ..addEntries(rows.map((row) => MapEntry(row['id'] as String, row)));
    if (!items.containsKey(selected)) clearScreen();
  });

  void clearScreen() {
    resizeDelay?.cancel();
    controller.clearSelection();
    writable = connecting = false;
    emulator = null;
    ticket = selected = null;
  }

  Future<void> create() async {
    if (!await _confirm(
          context,
          '新建终端？',
          '命令以当前执行环境的用户权限运行，不经过助手审批。退出页面会保留进程。',
          '新建',
        ) ||
        !mounted)
      return;
    await request(() async {
      final item = await api.call<_Row>('create', {'cols': 80, 'rows': 24});
      if (!mounted) return;
      final id = item['id'] as String;
      items[id] = item;
      await attach(id);
    });
  }

  Future<void> attach(String id) async {
    clearScreen();
    setState(() {
      connecting = true;
      selected = id;
      ticket = '${api.page}-${++epoch}';
    });
    await api.call<void>('attach', {'id': id, 'attachment': ticket});
  }

  void event(dynamic value) {
    if (!mounted || value is! _Row || value['attachment'] != ticket) return;
    if (value['type'] == 'output') {
      // xterm 解析终端状态查询时会同步回写。回包不能代替用户接管 Agent 的终端。
      responding = true;
      try {
        emulator?.write(value['data'] as String);
      } finally {
        responding = false;
      }
      return;
    }
    setState(() {
      switch (value['type']) {
        case 'snapshot':
        case 'state':
          final row = value['info'] as _Row;
          items[row['id'] as String] = row;
          if (value['type'] == 'snapshot') {
            final newTerminal = Terminal(maxLines: 3000)
              ..resize(row['cols'] as int, row['rows'] as int)
              ..write(value['screen'] as String);
            newTerminal.onOutput = (data) {
              if (emulator == newTerminal && writable) write(data);
            };
            newTerminal.onResize = (cols, rows, _, _) {
              resizeDelay?.cancel();
              resizeDelay = Timer(const Duration(milliseconds: 80), () {
                if (mounted && emulator == newTerminal && writable) {
                  send('resize', {'cols': cols, 'rows': rows});
                }
              });
            };
            emulator = newTerminal;
            connecting = false;
          }
          writable = value['writable'] == true;
        case 'refused':
          writable = false;
        case 'disconnected':
          writable = connecting = false;
          if (info?['state'] == 'running') error = '终端连接已断开。重连不会重发之前的输入。';
      }
    });
  }

  Future<void> send(String method, _Row fields) async {
    final current = ticket;
    if (!writable || current == null) return;
    try {
      await api.call<void>(method, {'attachment': current, ...fields});
    } catch (e) {
      if (mounted && current == ticket) {
        setState(() {
          writable = false;
          error = '输入未确认，请重连后核对终端内容。';
        });
      }
    }
  }

  void write(String data) {
    if (data.isEmpty || !writable) return;
    if (utf8.encode(data).length > 4096) {
      _toast(context, '每次最多输入 4096 字节，请分段粘贴。');
      return;
    }
    send('write', {'data': data, 'typed': !responding});
  }

  Future<void> paste() async {
    final current = ticket;
    final value = (await Clipboard.getData(Clipboard.kTextPlain))?.text;
    if (!mounted || current != ticket || value == null || value.isEmpty) return;
    if (value.contains(RegExp(r'[\x00-\x1f\x7f]')) &&
        !await _confirm(context, '粘贴多行或控制字符？', '这些内容可能立即执行命令。请确认来源可信。', '粘贴'))
      return;
    if (mounted && current == ticket && writable) emulator?.paste(value);
  }

  Future<void> copy() async {
    final range = controller.selection;
    if (range == null || emulator == null) {
      _toast(context, '请长按并选中需要复制的内容');
      return;
    }
    await Clipboard.setData(
      ClipboardData(text: emulator!.buffer.getText(range)),
    );
    if (mounted) _toast(context, '已复制');
  }

  Future<void> closeTerminal() async {
    final id = selected;
    if (id == null ||
        !await _confirm(context, '结束终端？', '这会终止这个终端及其运行的进程。', '结束') ||
        !mounted)
      return;
    await request(() async {
      await api.call<void>('close', {'id': id});
      if (!mounted) return;
      items.remove(id);
      clearScreen();
      error = null;
    });
  }

  Future<void> rename() async {
    final id = selected;
    if (id == null) return;
    var title = info!['title'] as String;
    final next = await showDialog<String>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('重命名终端'),
        content: TextFormField(
          initialValue: title,
          autofocus: true,
          maxLength: 120,
          onChanged: (v) => title = v,
          onFieldSubmitted: (v) => Navigator.pop(context, v),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, title),
            child: const Text('保存'),
          ),
        ],
      ),
    );
    if (!mounted || next == null || next.trim().isEmpty) return;
    await request(() async {
      await api.call<void>('rename', {'id': id, 'title': next.trim()});
      if (mounted && items.containsKey(id))
        items[id] = {...items[id]!, 'title': next.trim()};
    });
  }

  String get status {
    if (connecting) return '正在连接…';
    if (emulator == null) return '未连接';
    if (info?['state'] == 'failed') return '已失败';
    if (info?['state'] == 'exited') {
      final code = info?['exitCode'];
      return code == null ? '已退出' : '已退出 · $code';
    }
    return writable ? '可输入' : '只读';
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final disabled = busy || widget.sessionId.isEmpty;
    return Scaffold(
      appBar: AppBar(
        title: const Text('会话终端'),
        actions: [
          IconButton(
            tooltip: '刷新列表',
            icon: const Icon(Icons.refresh),
            onPressed: disabled ? null : refresh,
          ),
          IconButton(
            tooltip: '新建终端',
            icon: const Icon(Icons.add_box_outlined),
            onPressed: disabled ? null : create,
          ),
          if (selected != null)
            PopupMenuButton<String>(
              enabled: !disabled,
              onSelected: (action) {
                switch (action) {
                  case 'rename':
                    rename();
                  case 'attach':
                    request(() => attach(selected!));
                  case 'close':
                    closeTerminal();
                }
              },
              itemBuilder: (_) => const [
                PopupMenuItem(value: 'attach', child: Text('重新连接')),
                PopupMenuItem(value: 'rename', child: Text('重命名')),
                PopupMenuItem(value: 'close', child: Text('结束终端')),
              ],
            ),
        ],
      ),
      body: SafeArea(
        child: Column(
          children: [
            if (busy || connecting) const LinearProgressIndicator(minHeight: 2),
            if (items.isNotEmpty)
              SizedBox(
                height: 54,
                child: ListView.separated(
                  padding: const EdgeInsets.symmetric(horizontal: 14),
                  scrollDirection: Axis.horizontal,
                  itemCount: items.length,
                  separatorBuilder: (_, _) => const SizedBox(width: 8),
                  itemBuilder: (_, i) {
                    final id = items.keys.elementAt(i);
                    final row = items[id]!;
                    return ChoiceChip(
                      selected: id == selected,
                      showCheckmark: false,
                      avatar: Icon(
                        row['state'] == 'running'
                            ? Icons.terminal
                            : Icons.stop_circle_outlined,
                        size: 17,
                      ),
                      label: ConstrainedBox(
                        constraints: const BoxConstraints(maxWidth: 180),
                        child: Text(
                          row['title'] as String,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      onSelected: disabled
                          ? null
                          : (_) => request(() => attach(id)),
                    );
                  },
                ),
              ),
            if (error != null)
              _Notice(
                error!,
                retry: selected == null
                    ? refresh
                    : () => request(() => attach(selected!)),
              ),
            if (info != null)
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 0, 10, 6),
                child: Row(
                  children: [
                    Expanded(
                      child: Text(
                        info!['cwd'] as String,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 13,
                        ),
                      ),
                    ),
                    if (writable)
                      Icon(Icons.circle, color: colors.primary, size: 8),
                    const SizedBox(width: 6),
                    Text(status),
                    if (!writable && !connecting && info!['state'] == 'running')
                      TextButton(
                        onPressed: disabled
                            ? null
                            : () => request(() => attach(selected!)),
                        child: const Text('重连'),
                      ),
                  ],
                ),
              ),
            Expanded(
              child: emulator != null
                  ? TerminalView(
                      emulator!,
                      key: ObjectKey(emulator),
                      controller: controller,
                      focusNode: focus,
                      readOnly: !writable,
                      padding: const EdgeInsets.all(8),
                      keyboardType: TextInputType.visiblePassword,
                      textStyle: const TerminalStyle(
                        fontSize: 13,
                        height: 1.24,
                      ),
                    )
                  : Center(
                      child: SingleChildScrollView(
                        child: Padding(
                          padding: const EdgeInsets.all(26),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(
                                Icons.terminal_rounded,
                                size: 46,
                                color: colors.primary,
                              ),
                              const SizedBox(height: 18),
                              Text(
                                widget.sessionId.isEmpty
                                    ? '请先打开一个会话'
                                    : connecting
                                    ? '正在连接终端…'
                                    : items.isEmpty
                                    ? '当前会话没有打开的终端'
                                    : '选择上方终端以连接',
                                textAlign: TextAlign.center,
                                style: Theme.of(context).textTheme.titleMedium,
                              ),
                              const SizedBox(height: 8),
                              const Text(
                                '输出仅显示在终端中，不会加入对话。',
                                textAlign: TextAlign.center,
                              ),
                              const SizedBox(height: 20),
                              if (!connecting)
                                FilledButton.icon(
                                  onPressed: disabled ? null : create,
                                  icon: const Icon(Icons.add),
                                  label: const Text('新建终端'),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
            ),
            if (emulator != null)
              SizedBox(
                height: 50,
                child: ListView(
                  padding: const EdgeInsets.symmetric(horizontal: 6),
                  scrollDirection: Axis.horizontal,
                  children: [
                    IconButton(
                      tooltip: '复制选区',
                      onPressed: copy,
                      icon: const Icon(Icons.copy_outlined, size: 20),
                    ),
                    IconButton(
                      tooltip: '粘贴',
                      onPressed: writable ? paste : null,
                      icon: const Icon(Icons.content_paste, size: 20),
                    ),
                    for (final entry in const {
                      'Esc': '\x1b',
                      'Tab': '\t',
                      'Ctrl C': '\x03',
                      'Ctrl D': '\x04',
                      'Ctrl L': '\x0c',
                      '←': '\x1b[D',
                      '↑': '\x1b[A',
                      '↓': '\x1b[B',
                      '→': '\x1b[C',
                      'Enter': '\r',
                    }.entries)
                      TextButton(
                        style: TextButton.styleFrom(
                          minimumSize: const Size(44, 44),
                        ),
                        onPressed: writable ? () => write(entry.value) : null,
                        child: Text(entry.key),
                      ),
                  ],
                ),
              ),
          ],
        ),
      ),
    );
  }
}
