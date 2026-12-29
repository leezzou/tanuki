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
  final _pointers = <int>{};
  final _selectedReplies = <_ReplyBodyState>{};
  bool _reading = false;
  bool _away = false;
  int _attempt = 0;
  int _revision = -1;
  List<Wire>? _toolSource;
  List<Wire> _grouped = const [];

  // 外部 CLI 为每次调用独立更新一行。相邻步骤只合并显示，原始序号仍用于恢复、分支和重试。
  List<Wire> _displayHistory() {
    final source = chat.history;
    if (!chat.has('cli') || source.length < 2) return source;
    if (identical(_toolSource, source)) return _grouped;
    final result = <Wire>[];
    List<Wire>? group;
    for (final row in source) {
      final steps = row['steps'];
      if (steps is! List ||
          steps.length != 1 ||
          row['text'] != null ||
          row['user'] == true ||
          row.containsKey('receipts')) {
        group = null;
        result.add(row);
        continue;
      }
      if (group == null || group.length >= 60) {
        group = records(steps).toList(growable: true);
        result.add({...row, 'steps': group});
      } else {
        group.addAll(records(steps));
      }
    }
    _toolSource = source;
    return _grouped = result;
  }

  final _indices = <Key, int>{};
  final _rendered = <int, Widget>{};

  final _answered =
      <Key, List<({int? step, int after, _AnswerReceipt view})>>{};

  // 交互成功后先显示回执，历史到达时按工具序号移交。旧主机没有序号时只匹配本轮相同题目和答案。
  void _adoptAnswers(List<Wire> rows) {
    if (_answered.isEmpty) return;
    final stored = [
      for (final row in rows)
        if (row.containsKey('steps')) ...records(row['receipts']),
    ];
    if (stored.isEmpty) return;
    _answered.removeWhere((key, items) {
      items.removeWhere(
        (item) => stored.any((entry) {
          final seq = entry['step'];
          if (seq is! int) return false;
          if (item.step != null) return item.step == seq;
          return (seq >= item.after || _keyForAnswer(rows, seq) == key) &&
              entry['title'] == item.view.title &&
              entry['answer'] == item.view.answer;
        }),
      );
      return items.isEmpty;
    });
  }

  Key? _keyForAnswer(List<Wire> rows, int step) {
    for (final row in rows.reversed) {
      if (records(row['receipts']).any((entry) => entry['step'] == step))
        return _key(row);
    }
    return null;
  }

  final _adopted = <Key, Key>{};
  final _arriving = <Key>{};
  Key? _live;
  Wire? _shownPrompt;
  String _lastText = '';
  bool _busy = false;
  bool _newStream = false;
  bool _waiting = false;
  Key? _waitingKey;
  int _tail = -1;
  DateTime? _anchoring;

  Key _identity(Wire row) =>
      ValueKey((row['stepKey'] ?? row['seq'], row.containsKey('steps')));
  Key _key(Wire row) {
    if (row['key'] case final Key key) return key;
    final original = _identity(row);
    return _adopted[original] ?? original;
  }

  // 以稳定的行标识把临时回答移交给历史。不能让消息落盘后重新打字或丢失选区。
  void _indexHistory(List<Wire> rows, String stream, bool busy) {
    final changed = _revision != chat.revision;
    final hadLive = _live != null;
    if (!changed && hadLive == stream.isNotEmpty && busy == _busy) {
      _lastText = stream;
      return;
    }
    final initial = _revision < 0;
    final shouldAnimate =
        !initial && !chat.has('loading') && !_reading && _pointers.isEmpty;
    final previousPrompt = _shownPrompt;
    final submitted = chat.preview;
    if (changed && previousPrompt != null && submitted == null) {
      for (final row in rows.reversed) {
        final seq = row['seq'];
        if (seq is! int || seq <= (previousPrompt['after'] as int)) continue;
        if (row['user'] == true && row['text'] == previousPrompt['text']) {
          _adopted[_identity(row)] = previousPrompt['key'] as Key;
          break;
        }
      }
    }
    _shownPrompt = submitted;
    if (changed && hadLive) {
      for (final row in rows.reversed) {
        final seq = row['seq'];
        if (seq is! int ||
            seq <= _tail ||
            row['user'] == true ||
            row['text'] is! String)
          continue;
        final value = row['text'] as String;
        if (stream.isEmpty ||
            value.startsWith(_lastText) && !stream.startsWith(_lastText)) {
          _adopted[_identity(row)] = _live!;
          _live = null;
        }
        break;
      }
    }
    if (stream.isEmpty) {
      _live = null;
    } else if (_live == null) {
      _live = UniqueKey();
      _newStream = shouldAnimate;
    }
    _lastText = stream;
    _revision = chat.revision;
    _busy = busy;
    _indices.clear();
    _rendered.clear();
    _arriving.clear();
    if (shouldAnimate &&
        submitted != null &&
        !identical(previousPrompt, submitted)) {
      _arriving.add(_key(submitted));
    }
    final extra = _live == null ? 0 : 1;
    if (_live != null) _indices[_live!] = 1;
    int maxSeq = -1;
    for (var i = 0; i < rows.length; i++) {
      final row = rows[i];
      final key = _key(row);
      _indices[key] = rows.length - i + extra;
      final seq = row['seq'];
      if (seq is! int) continue;
      if (shouldAnimate &&
          (busy || chat.number('attempt') > 0) &&
          seq > _tail &&
          i >= rows.length - 4 &&
          !_adopted.containsKey(_identity(row))) {
        _arriving.add(key);
      }
      maxSeq = math.max(maxSeq, seq);
    }
    _tail = maxSeq;
    if (_arriving.isNotEmpty || _newStream) {
      // 同一批里未来得及进入视口的行，日后回看也不应再入场。
      WidgetsBinding.instance.addPostFrameCallback((_) {
        _arriving.clear();
        _newStream = false;
      });
    }
    _adopted.removeWhere((_, key) => !_indices.containsKey(key));
    _adoptAnswers(rows);
    _answered.removeWhere((key, _) => !_indices.containsKey(key));
  }

  void _preserveStep() {
    // 反向列表展开卡片时补偿高度变化，用户仍能在原位置看到折叠按钮。
    _anchoring = DateTime.now().add(const Duration(milliseconds: 360));
  }

  // 开始拖动前手指下的文字也应停在原处。多个触点全部离开后再判定跟随状态。
  void _touch(int pointer, bool down) {
    if (down) {
      _pointers.add(pointer);
    } else if (_pointers.remove(pointer) &&
        _pointers.isEmpty &&
        _scroll.hasClients &&
        _scroll.offset > 2) {
      _reading = true;
      _syncViewport();
    }
  }

  // 列表内侧的偏移不包含底部留白。收起步骤时按完整滚动距离限制回退量。
  double? _heldOffset() {
    if (!_scroll.hasClients) return null;
    if (!_reading &&
        _selectedReplies.isEmpty &&
        _pointers.isEmpty &&
        !(_anchoring?.isAfter(DateTime.now()) ?? false))
      return null;
    return math.max(0, _scroll.offset);
  }

  // 只复用最近构建的行，不随输入和流式增量重复排版较早的消息。
  Widget _historyRow(int index, Wire row, {required bool replacesWait}) {
    final cached = _rendered[index];
    if (cached != null) return cached;
    if (_rendered.length >= 64) _rendered.remove(_rendered.keys.first);
    final key = _key(row);
    final animate = _arriving.remove(key);
    final receipts = <_AnswerReceipt>[
      if (row.containsKey('steps') && !chat.has('cli'))
        for (final item in records(row['receipts']))
          if (item case {
            'title': final String title,
            'answer': final String answer,
          })
            _AnswerReceipt(title, answer),
      for (final pending in _answered[key] ?? const []) pending.view,
    ];
    final item = _Arrival(
      replacesWait: replacesWait,
      receipts: receipts.isEmpty ? null : receipts,
      key: key,
      animate: animate,
      outgoing: row['user'] == true,
      child: row.containsKey('steps')
          ? _Steps(
              steps: records(row['steps']),
              live: _busy && index == 1,
              onExpand: _preserveStep,
            )
          : _Message(
              text: row['text'],
              user: row['user'] == true,
              chat: chat,
              reveal: _adopted.containsKey(_identity(row)),
              seq: row['seq'] as int?,
            ),
    );
    // 首帧的入场标记只交给当前元素，离屏回收后直接恢复静态行。
    if (!animate) _rendered[index] = item;
    return item;
  }

  Widget _liveRow(String stream, {required bool replacesWait}) {
    final animate = _newStream;
    _newStream = false;
    return _Arrival(
      key: _live!,
      replacesWait: replacesWait,
      outgoing: false,
      animate: animate,
      child: _Message(
        text: stream,
        user: false,
        streaming: true,
        reveal: true,
        chat: chat,
      ),
    );
  }

  @override
  void initState() {
    super.initState();
    _attempt = chat.number('attempt');
    _scroll.addListener(() {
      _anchoring = null;
      _reading = _scroll.offset > 2;
      _syncViewport();
    });
    chat.addListener(_changed);
  }

  void _syncViewport() {
    if (!mounted || !_scroll.hasClients) return;
    // 只在主动上翻时显示按钮，展开卡片产生的补偿不能遮住折叠入口。
    if (_scroll.offset <= 2) {
      _reading = false;
    } else if (_selectedReplies.isNotEmpty) {
      _reading = true;
    }
    final away = _reading && _scroll.offset > (_away ? 18 : 96);
    if (away != _away) {
      setState(() => _away = away);
      chat.action('viewport', {'reading': away});
    }
  }

  String? _lastQuestion;
  void _changed() {
    final question = _inlineRequest(chat)?['key'] as String?;
    if (question != null &&
        question != _lastQuestion &&
        !_reading &&
        chat.input.text.isEmpty) {
      FocusManager.instance.primaryFocus?.unfocus();
    }
    _lastQuestion = question;
    final next = chat.number('attempt');
    if (_attempt != next) {
      _attempt = next;
      // 宿主补发轮次状态时保留阅读位置。主动发送仍会回到新消息。
      final sending =
          chat.has('sending') || chat.preview != null || _shownPrompt != null;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && _pointers.isEmpty && (sending || !_reading)) _latest();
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

  Future<void> _trustGemini() async {
    final marker = chat.text('trustMarker');
    final id = chat.id;
    if (marker.isEmpty || chat.has('remote')) return;
    FocusManager.instance.primaryFocus?.unfocus();
    final confirmed = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (context) => AlertDialog(
        scrollable: true,
        title: const Text('信任本机工作区？'),
        content: const Text(
          'Gemini 可加载 /workspaces 及其子目录的项目配置和工具。只在你信任这里的文件时继续。\n\n仅本次连接有效，确认后会重试上一条消息。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('信任并重试'),
          ),
        ],
      ),
    );
    if (confirmed != true ||
        !mounted ||
        id != chat.id ||
        marker != chat.text('trustMarker') ||
        chat.has('remote') ||
        !chat.has('live') ||
        chat.has('running') ||
        chat.text('error').isEmpty) {
      return;
    }
    await chat.action('trustGemini', {'marker': marker});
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
    final preview = chat.preview;
    final history = _displayHistory();
    final rows = preview == null ? history : <Wire>[...history, preview];
    final inline = _inlineRequest(chat);
    final anchor = rows.isEmpty ? null : _key(rows.last);
    final anchorSeq = rows.lastOrNull?['seq'] as int? ?? -1;
    final stream = chat.text('stream');
    final busy = chat.has('running') || chat.has('sending');
    _indexHistory(rows, stream, busy);
    final replacesWait =
        _waiting &&
        (stream.isNotEmpty
            ? _newStream
            : _arriving.contains(anchor) &&
                  rows.last['user'] != true &&
                  rows.last['text'] is String);
    final extra = stream.isEmpty ? 0 : 1;
    final starting =
        chat.has('serviceStarting') &&
        !chat.has('cli') &&
        !_computerSession(chat);
    final problem = starting ? '' : chat.text('error');
    final session = chat.id;
    final scope = chat.text('agentScope');
    final attempt = chat.number('attempt');
    bool eligibleForHelp() =>
        chat.has('cli') &&
        !_computerSession(chat) &&
        !chat.has('loading') &&
        !chat.has('running') &&
        !chat.has('sending') &&
        session.isNotEmpty &&
        chat.id == session &&
        chat.text('agentScope') == scope &&
        chat.number('attempt') == attempt &&
        problem.isNotEmpty &&
        chat.text('error') == problem;
    final inspectBrowser = chat.has('errorBrowser');
    final inspectAccount = chat.has('errorAccounts');
    final help = (inspectBrowser || inspectAccount) && eligibleForHelp();
    // 只打开应用现有页面，不把对话、工具输出或错误里的文字当成网址和操作。
    void assist(String method) {
      if (!context.mounted ||
          ModalRoute.of(context)?.isCurrent != true ||
          !eligibleForHelp())
        return;
      if (method == 'openBrowser' && chat.has('errorBrowser') ||
          method == 'accounts' && chat.has('errorAccounts')) {
        widget.open(method);
      }
    }

    Widget failureActions() {
      final recover = chat.canRecover;
      final live = chat.has('live');
      return Wrap(
        alignment: WrapAlignment.center,
        children: [
          if (inspectBrowser)
            TextButton(
              onPressed: () => assist('openBrowser'),
              child: const Text('查看网页'),
            ),
          if (inspectAccount)
            TextButton(
              onPressed: () => assist('accounts'),
              child: const Text('账号与模型'),
            ),
          TextButton(
            onPressed: () {
              if (!context.mounted ||
                  ModalRoute.of(context)?.isCurrent != true ||
                  !eligibleForHelp() ||
                  recover != chat.canRecover ||
                  live != chat.has('live'))
                return;
              if (recover) {
                chat.recoverPrompt();
              } else {
                chat.action('refresh');
              }
            },
            child: Text(
              recover
                  ? '取回提问'
                  : live
                  ? '关闭'
                  : '继续对话',
            ),
          ),
        ],
      );
    }

    bool needsSelection() =>
        chat.has('cliReselect') &&
        chat.has('cli') &&
        !chat.has('live') &&
        !chat.has('loading') &&
        !_computerSession(chat) &&
        !chat.canRecover;
    void reselect() {
      if (context.mounted &&
          ModalRoute.of(context)?.isCurrent == true &&
          session == chat.id &&
          scope == chat.text('agentScope') &&
          needsSelection()) {
        widget.open('agents');
      }
    }

    final contextMarker = chat.text('contextMarker');
    final canRestart =
        chat.effortMarker.isNotEmpty && contextMarker == chat.effortMarker;
    void restart() {
      if (contextMarker.isNotEmpty && contextMarker == chat.effortMarker) {
        chat.action('recoverContext', {'marker': contextMarker});
      }
    }

    if (starting && rows.isEmpty && stream.isEmpty) {
      return const Center(child: _Sprout(size: 54));
    }
    if (rows.isEmpty && !busy && stream.isEmpty && inline == null) {
      if (chat.has('loading')) return const SizedBox.shrink();
      final failed = problem.isNotEmpty;
      final needsSession = chat.id.isEmpty;
      final ssh = chat.has('sshOnly');
      final online = chat.has('online');
      final computer = _computerSession(chat);
      final preparing = chat.has('busy') && !online && !computer;
      // 电脑端 DSH 未连接时，手机上的安装状态不能作为恢复入口。
      final manageFirst =
          _waitingComputerDsh(chat) && !canRestart && !chat.canRecover;
      final progress = preparing && chat.has('preparingComponents');
      final selectAgent = ssh || _chooseAgentFirst(chat);
      final terminalFirst =
          needsSession &&
          !failed &&
          !canRestart &&
          !chat.canRecover &&
          _hasSshTerminal(chat);
      final sshScope = chat.text('agentScope');
      void openTerminal() {
        if (context.mounted &&
            ModalRoute.of(context)?.isCurrent == true &&
            _hasSshTerminal(chat) &&
            chat.text('agentScope') == sshScope) {
          widget.open('terminal');
        }
      }

      final setup = !failed && needsSession && !computer && !_agentReady(chat);
      final supported = chat.text('deviceAbi').isEmpty || chat.has('arm64');
      final repair = setup && !preparing ? _localRuntimeIssue(chat) : null;
      if (!failed && !needsSession && !manageFirst) {
        return LayoutBuilder(
          builder: (context, bounds) {
            final factor = MediaQuery.textScalerOf(context).scale(14) / 14;
            final compact = bounds.maxHeight < 360 * factor.clamp(1.0, 1.6);
            final tiny = bounds.maxHeight < 152;
            return Center(
              child: SingleChildScrollView(
                padding: EdgeInsets.symmetric(
                  horizontal: 14,
                  vertical: tiny ? 0 : 10,
                ),
                child: _QuickTasks(
                  chat,
                  widget.open,
                  compact: compact,
                  height: bounds.maxHeight,
                ),
              ),
            );
          },
        );
      }
      final empty = Center(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (failed)
                Icon(
                  help
                      ? (inspectBrowser
                            ? Icons.language_rounded
                            : Icons.manage_accounts_outlined)
                      : Icons.cloud_off_outlined,
                  size: 38,
                  color: colors.onSurfaceVariant,
                )
              else
                const _Sprout(size: 52),
              const SizedBox(height: 16),
              Text(
                failed
                    ? chat.canRecover
                          ? '尚未确认送达'
                          : help
                          ? '回复未完成'
                          : '暂时无法载入对话'
                    : setup
                    ? (progress ? '正在准备本机环境' : '在哪里运行？')
                    : manageFirst
                    ? '电脑上的 DSH 尚未连接'
                    : needsSession && _hasSshTerminal(chat)
                    ? '已连接 ${chat.text("host")}'
                    : needsSession &&
                          selectAgent &&
                          !computer &&
                          chat.has('baseReady')
                    ? '基础环境已就绪'
                    : needsSession
                    ? '开始对话'
                    : '今天想做点什么？',
                style: Theme.of(context).textTheme.titleLarge,
              ),
              const SizedBox(height: 16),
              if (setup) ...[
                if (progress)
                  ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 380),
                    child: Card(
                      margin: const EdgeInsets.symmetric(vertical: 4),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          _PreparationStatus(chat),
                          const Divider(height: 1),
                          TextButton.icon(
                            onPressed: () => widget.open('runtime'),
                            icon: const Icon(Icons.tune_rounded, size: 18),
                            label: const Text('查看详情或取消'),
                          ),
                        ],
                      ),
                    ),
                  ),
                if (!supported && !preparing && repair == null)
                  Text(
                    '本机运行需要 ARM64 设备',
                    style: Theme.of(context).textTheme.bodySmall,
                  ),
                for (final (icon, title, hint, method) in [
                  if (repair != null)
                    (Icons.layers_outlined, repair.title, '查看运行环境', 'runtime')
                  else if (!progress && (preparing || supported))
                    (
                      Icons.phone_android_rounded,
                      preparing ? '查看准备进度' : '准备本机环境',
                      preparing ? '这台手机' : '初始化环境，再选择助手',
                      preparing ? 'runtime' : 'start',
                    ),
                  (Icons.dns_outlined, '连接电脑', '扫码或查找附近电脑', 'hosts'),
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
                        onTap: () {
                          // 本机环境刚就绪或用户改了主机时，旧的初始化入口不能改为安装助手。
                          if (method == 'start' &&
                              (_agentReady(chat) ||
                                  _computerSession(chat) ||
                                  chat.desktop.isNotEmpty ||
                                  chat.has('busy') ||
                                  chat.id.isNotEmpty ||
                                  chat.text('agentScope') != scope ||
                                  _localRuntimeIssue(chat) != null))
                            return;
                          widget.open(method);
                        },
                      ),
                    ),
                  ),
              ] else if (failed || needsSession || manageFirst) ...[
                if (failed)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 16),
                    child: SelectableText(
                      problem,
                      textAlign: TextAlign.center,
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                  ),
                if (help)
                  failureActions()
                else if (failed && needsSelection())
                  FilledButton.icon(
                    onPressed: reselect,
                    icon: const Icon(Icons.swap_horiz_rounded),
                    label: const Text('重新选择助手'),
                  )
                else if (canRestart)
                  FilledButton.icon(
                    onPressed: restart,
                    icon: const Icon(Icons.add_rounded),
                    label: const Text('新建对话'),
                  )
                else if (chat.canRecover)
                  FilledButton.icon(
                    onPressed: chat.recoverPrompt,
                    icon: const Icon(Icons.undo_rounded),
                    label: const Text('取回提问'),
                  )
                else if (manageFirst)
                  FilledButton.icon(
                    onPressed: () => widget.open('hosts'),
                    icon: const Icon(Icons.dns_outlined),
                    label: Text(chat.has('relayOnly') ? '返回我的电脑' : '管理连接'),
                  )
                else if (terminalFirst)
                  FilledButton.icon(
                    onPressed: openTerminal,
                    icon: const Icon(Icons.terminal_rounded),
                    label: const Text('电脑终端'),
                  )
                else
                  FilledButton.icon(
                    onPressed: chat.has('creating')
                        ? null
                        : preparing
                        ? () => widget.open('runtime')
                        : () => widget.open(
                            failed && !_chooseComputerAgent(chat)
                                ? 'refresh'
                                : selectAgent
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
                          : selectAgent && !preparing
                          ? '选择 Agent'
                          : online
                          ? '新建对话'
                          : preparing
                          ? '查看准备进度'
                          : chat.has('installed')
                          ? '启动 DSH'
                          : '准备本机环境',
                    ),
                  ),
                if (!manageFirst ||
                    (chat.has('agentReady') && !chat.has('relayOnly'))) ...[
                  const SizedBox(height: 8),
                  Wrap(
                    alignment: WrapAlignment.center,
                    children: [
                      if (!terminalFirst && _hasSshTerminal(chat))
                        TextButton.icon(
                          onPressed: openTerminal,
                          icon: const Icon(Icons.terminal_rounded),
                          label: const Text('电脑终端'),
                        ),
                      if (!chat.has('relayOnly') &&
                          (terminalFirst || !selectAgent || failed))
                        TextButton.icon(
                          onPressed: terminalFirst && chat.has('creating')
                              ? null
                              : () => widget.open('agents'),
                          icon: const Icon(Icons.swap_horiz_rounded),
                          label: const Text('选择 Agent'),
                        ),
                      if (!manageFirst)
                        TextButton.icon(
                          onPressed: () => widget.open('hosts'),
                          icon: const Icon(Icons.dns_outlined),
                          label: Text(computer ? '管理连接' : '连接电脑'),
                        ),
                    ],
                  ),
                ],
              ],
            ],
          ),
        ),
      );
      if (!failed &&
          needsSession &&
          !computer &&
          !canRestart &&
          ModalRoute.isCurrentOf(context) == true) {
        _inspectPhoneAfterFrame(context, chat);
        final target = _phoneStartTarget(chat);
        if (target != null) {
          return _PhoneStart(
            key: ValueKey((chat, target)),
            chat: chat,
            open: widget.open,
            target: target,
            fallback: empty,
          );
        }
      }
      return empty;
    }
    return Stack(
      children: [
        Align(
          alignment: Alignment.topCenter,
          child: _ConversationList(
            controller: _scroll,
            heldOffset: _heldOffset,
            onMetrics: _syncViewport,
            onTouch: _touch,
            findChildIndexCallback: (key) => _indices[key],
            padding: EdgeInsets.fromLTRB(16, problem.isEmpty ? 8 : 72, 16, 12),
            itemCount: rows.length + 2 + extra,
            itemBuilder: (context, i) {
              if (i == rows.length + 1 + extra) {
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
                final waiting =
                    busy &&
                    stream.isEmpty &&
                    problem.isEmpty &&
                    !chat.has('stopping') &&
                    chat.text('approval').isEmpty &&
                    chat.rows('questions').isEmpty &&
                    !(rows.lastOrNull?.containsKey('steps') ?? false);
                // 每轮提示首次出现时直接给足高度，切换到回答后沿用原来的布局位置。
                if (waiting && !_waiting) _waitingKey = UniqueKey();
                _waiting = waiting;
                final activity = waiting
                    ? _ReplyActivity(
                        sending: chat.has('sending'),
                        thinking: chat.has('thinking'),
                      )
                    : const SizedBox.shrink();
                return Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    // 问题始终位于列表尾部，晚到的工具行不能重建已经编辑的答案。
                    _QuestionSpace(
                      question: inline == null
                          ? null
                          : _InlineAnswer(
                              key: ValueKey(inline['key']),
                              chat: chat,
                              request: inline,
                              onAccepted: (answer) {
                                if (!mounted || anchor == null) return;
                                setState(() {
                                  (_answered[anchor] ??= []).add((
                                    step: inline['step'] as int?,
                                    after: anchorSeq,
                                    view: _AnswerReceipt(
                                      _questionTitle(inline),
                                      answer,
                                    ),
                                  ));
                                  _adoptAnswers(chat.history);
                                  _rendered.clear();
                                });
                              },
                            ),
                    ),
                    // 正文已接手首行高度时，不再为等待提示重复留白。
                    if (replacesWait ||
                        _reading ||
                        MediaQuery.disableAnimationsOf(context))
                      activity
                    else
                      AnimatedSize(
                        key: _waitingKey,
                        duration: _replyEntrance,
                        curve: _replyGrowth,
                        child: activity,
                      ),
                  ],
                );
              }
              if (extra > 0 && i == 1) {
                return _liveRow(stream, replacesWait: replacesWait);
              }
              final historyIndex = i - extra;
              return _historyRow(
                historyIndex,
                rows[rows.length - historyIndex],
                replacesWait: i == 1 && replacesWait,
              );
            },
          ),
        ),
        if (problem.isNotEmpty)
          Align(
            alignment: Alignment.topCenter,
            child: Material(
              color: colors.surface,
              borderRadius: BorderRadius.circular(16),
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 14),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    if (problem.isNotEmpty &&
                        !chat.has('remote') &&
                        chat.has('live') &&
                        chat.text('trustMarker').isNotEmpty)
                      _Notice(
                        message: problem,
                        label: '查看权限',
                        onTap: _trustGemini,
                      )
                    else if (needsSelection())
                      _Notice(
                        message: problem,
                        label: '重新选择助手',
                        onTap: reselect,
                      )
                    else if (canRestart)
                      _Notice(message: problem, label: '新建对话', onTap: restart)
                    else if (help)
                      Flexible(
                        child: SingleChildScrollView(
                          primary: false,
                          padding: const EdgeInsets.only(top: 10),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Text(
                                problem,
                                style: Theme.of(context).textTheme.bodyMedium,
                              ),
                              failureActions(),
                            ],
                          ),
                        ),
                      )
                    else if (problem.isNotEmpty)
                      _Notice(
                        message: problem,
                        label: chat.canRecover
                            ? '取回提问'
                            : chat.has('cli')
                            ? (chat.has('live') ? '关闭' : '继续对话')
                            : '重连',
                        onTap: chat.canRecover
                            ? chat.recoverPrompt
                            : () => chat.action('refresh'),
                      ),
                  ],
                ),
              ),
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
  final bool reveal;
  final int? seq;
  final ChatModel chat;
  const _Message({
    required this.text,
    required this.user,
    required this.chat,
    this.streaming = false,
    this.reveal = false,
    this.seq,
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
      return Align(
        alignment: Alignment.centerRight,
        child: Container(
          constraints: BoxConstraints(
            maxWidth: math.min(MediaQuery.sizeOf(context).width * .78, 580),
          ),
          margin: const EdgeInsets.only(top: 12, bottom: 8),
          padding: const EdgeInsets.symmetric(horizontal: 15, vertical: 9),
          decoration: BoxDecoration(
            color: Color.alphaBlend(
              colors.primary.withValues(alpha: .085),
              colors.surfaceContainer,
            ),
            borderRadius: BorderRadius.circular(19),
          ),
          child: SelectableText(text, style: style),
        ),
      );
    }
    final reduced = MediaQuery.disableAnimationsOf(context);
    final footer = streaming && !reduced
        ? const StreamingCursor(width: 15, height: 2)
        : !streaming && text.isNotEmpty
        ? _ReplyActions(chat: chat, text: text, seq: seq)
        : const SizedBox.shrink();
    return Padding(
      padding: const EdgeInsets.only(top: 4, bottom: 6),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          _ReplyBody(
            chat: chat,
            text: text,
            streaming: streaming,
            reveal: reveal,
          ),
          if (reveal && !reduced)
            AnimatedSize(
              alignment: Alignment.topLeft,
              duration: _replyEntrance,
              curve: _replyGrowth,
              child: footer,
            )
          else
            footer,
        ],
      ),
    );
  }
}

class _ReplyActions extends StatefulWidget {
  const _ReplyActions({
    required this.chat,
    required this.text,
    required this.seq,
  });
  final ChatModel chat;
  final String text;
  final int? seq;
  @override
  State<_ReplyActions> createState() => _ReplyActionsState();
}

class _ReplyActionsState extends State<_ReplyActions> {
  Timer? _timer;
  bool _copied = false;

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  Future<void> _copy() async {
    try {
      await Clipboard.setData(ClipboardData(text: widget.text));
    } on PlatformException {
      if (mounted) widget.chat.message('无法访问剪贴板，请选择文字后复制');
      return;
    }
    if (!mounted) return;
    _timer?.cancel();
    setState(() => _copied = true);
    _timer = Timer(const Duration(milliseconds: 1500), () {
      if (mounted) setState(() => _copied = false);
    });
  }

  void _quote(String body) {
    final chat = widget.chat;
    final session = chat.id;
    final before = chat.input.value;
    final quote = body.split('\n').map((s) => '> $s').join('\n');
    final draft = '$quote\n\n${before.text}';
    if (draft.length > ChatModel.maxLength) {
      chat.message('引用过长，请点「选择文字」引用一部分');
      return;
    }
    // 引用固定放在草稿顶部。输入框已有选区时也不会替换用户原文。
    chat.edit(draft);
    var edited = false;
    void guard() {
      if (chat.id != session || chat.input.text != draft) edited = true;
    }

    final messenger = chat.scaffold.currentState;
    if (messenger == null) return;
    chat.input.addListener(guard);
    messenger.removeCurrentSnackBar();
    messenger
        .showSnackBar(
          SnackBar(
            content: const Text('已加入草稿'),
            action: SnackBarAction(
              label: '撤销引用',
              onPressed: () {
                if (edited || chat.id != session || chat.input.text != draft) {
                  chat.message('草稿已变更，已保留当前内容');
                  return;
                }
                chat.input.value = before.copyWith(composing: TextRange.empty);
                chat.edit(before.text);
              },
            ),
          ),
        )
        .closed
        .whenComplete(() => chat.input.removeListener(guard));
  }

  Future<void> _select() async {
    FocusManager.instance.primaryFocus?.unfocus();
    final session = widget.chat.id;
    final text = widget.text;
    var selection = const TextSelection.collapsed(offset: 0);
    final result = await showModalBottomSheet<String>(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (sheet) => StatefulBuilder(
        builder: (context, refresh) {
          final part = !selection.isCollapsed && selection.isValid;
          return SafeArea(
            top: false,
            child: ConstrainedBox(
              constraints: BoxConstraints(
                maxHeight: MediaQuery.sizeOf(context).height * .72,
              ),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(20, 0, 12, 8),
                    child: Row(
                      children: [
                        Expanded(
                          child: Text(
                            '回答原文',
                            style: Theme.of(context).textTheme.titleMedium,
                          ),
                        ),
                        TextButton.icon(
                          onPressed: () => Navigator.pop(
                            sheet,
                            part ? selection.textInside(text) : text,
                          ),
                          icon: const Icon(
                            Icons.format_quote_rounded,
                            size: 18,
                          ),
                          label: Text(part ? '引用选段' : '引用全文'),
                        ),
                      ],
                    ),
                  ),
                  Flexible(
                    child: SingleChildScrollView(
                      padding: const EdgeInsets.fromLTRB(20, 4, 20, 24),
                      child: SizedBox(
                        width: double.infinity,
                        child: SelectableText(
                          text,
                          onSelectionChanged: (value, _) {
                            final changed =
                                selection.isCollapsed != value.isCollapsed;
                            selection = value;
                            if (changed && context.mounted) refresh(() {});
                          },
                        ),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          );
        },
      ),
    );
    if (!mounted || result == null || widget.chat.id != session) return;
    _quote(result);
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final chat = widget.chat;
    final seq = widget.seq;
    final facts = seq == null ? null : _ReplyFacts.forSeq(chat, seq);
    Widget button(
      String label,
      IconData icon,
      VoidCallback tap, {
      bool active = false,
    }) => IconButton(
      tooltip: label,
      onPressed: tap,
      style: IconButton.styleFrom(
        minimumSize: const Size.square(40),
        padding: EdgeInsets.zero,
        tapTargetSize: MaterialTapTargetSize.shrinkWrap,
        foregroundColor: active ? colors.primary : colors.onSurfaceVariant,
      ),
      icon: AnimatedSwitcher(
        duration: MediaQuery.disableAnimationsOf(context)
            ? Duration.zero
            : const Duration(milliseconds: 140),
        child: Icon(icon, key: ValueKey(icon), size: 19),
      ),
    );
    return Padding(
      padding: const EdgeInsets.only(top: 3),
      child: Wrap(
        crossAxisAlignment: WrapCrossAlignment.center,
        children: [
          button(
            '复制回答',
            _copied ? Icons.check_rounded : Icons.copy_rounded,
            _copy,
            active: _copied,
          ),
          button('引用回答', Icons.format_quote_rounded, () => _quote(widget.text)),
          if (seq != null && seq > 0)
            ListenableBuilder(
              listenable: chat,
              builder: (context, _) => chat.number('readingSeq') == seq
                  ? button(
                      '停止朗读',
                      Icons.stop_circle_outlined,
                      () => chat.action('stopReading'),
                      active: true,
                    )
                  : button(
                      '朗读回答',
                      Icons.volume_up_outlined,
                      () => chat.action('readAloud', {'seq': seq}),
                    ),
            ),
          button('选择文字', Icons.text_fields_rounded, _select),
          if (seq != null && seq > 0 && facts != null) ...[
            if (MediaQuery.sizeOf(context).width >= 350 &&
                MediaQuery.textScalerOf(context).scale(14) <= 17)
              button(
                '分享回答',
                Icons.ios_share_rounded,
                () => _performReply(context, chat, seq, 'shareReply'),
              ),
            button(
              '回答操作',
              Icons.more_horiz_rounded,
              () => _showReplyMenu(context, chat, seq),
            ),
            if (facts.caption.isNotEmpty)
              TextButton(
                onPressed: () => _showReplyMenu(context, chat, seq),
                style: TextButton.styleFrom(
                  minimumSize: const Size(36, 40),
                  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                ),
                child: Text(
                  facts.caption,
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ),
          ],
        ],
      ),
    );
  }
}

class _CodeCard extends StatefulWidget {
  const _CodeCard({
    required this.chat,
    required this.text,
    required this.language,
    required this.closed,
  });
  final String language;
  final bool closed;
  final ChatModel chat;
  final String text;

  @override
  State<_CodeCard> createState() => _CodeCardState();
}

class _CodeCardState extends State<_CodeCard> {
  bool expanded = false;
  bool wrap = true;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final lines = '\n'.allMatches(widget.text).length + 1;
    final long = lines > 10 || widget.text.length > 500;
    final ready =
        widget.closed ||
        context.dependOnInheritedWidgetOfExactType<_ReplyPhase>()?.streaming ==
            false;
    final source = ConstrainedBox(
      constraints: BoxConstraints(maxHeight: expanded ? 480 : 220),
      child: SingleChildScrollView(
        primary: false,
        padding: const EdgeInsets.all(12),
        child: _SourceListing(
          text: widget.text,
          language: widget.language,
          ready: ready,
          wrap: wrap,
        ),
      ),
    );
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
                  '${widget.language.isEmpty ? '代码' : widget.language} · $lines 行',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: theme.textTheme.bodySmall,
                ),
              ),
              IconButton(
                tooltip: wrap ? '关闭自动换行' : '开启自动换行',
                icon: Icon(
                  wrap
                      ? Icons.wrap_text_rounded
                      : Icons.arrow_right_alt_rounded,
                  size: 18,
                ),
                style: IconButton.styleFrom(
                  minimumSize: const Size.square(40),
                  padding: EdgeInsets.zero,
                  tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                ),
                onPressed: () => setState(() => wrap = !wrap),
              ),
              IconButton(
                tooltip: '插入草稿',
                icon: const Icon(Icons.edit_note_rounded, size: 20),
                onPressed: !ready
                    ? null
                    : () {
                        widget.chat.insert(widget.text);
                        widget.chat.message('已插入草稿');
                      },
              ),
              IconButton(
                tooltip: '复制代码',
                icon: const Icon(Icons.copy_rounded, size: 17),
                onPressed: !ready
                    ? null
                    : () async {
                        await Clipboard.setData(
                          ClipboardData(text: widget.text),
                        );
                        if (mounted) widget.chat.message('已复制代码');
                      },
              ),
            ],
          ),
        ),
        const Divider(),
        // 低动态时直接布局。零时长的尺寸动画在换行或改字号时会同步触发二次布局。
        if (MediaQuery.disableAnimationsOf(context))
          source
        else
          AnimatedSize(
            duration: const Duration(milliseconds: 160),
            alignment: Alignment.topCenter,
            curve: Curves.easeOutCubic,
            child: source,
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
  const _Steps({required this.steps, this.live = false, this.onExpand});
  final bool live;
  final VoidCallback? onExpand;
  @override
  State<_Steps> createState() => _StepsState();
}

// 只有本机命令事件使用这些固定状态。进程退出值本身不能证明工具沙箱是否可用。
bool _codexCommand(Wire step) => step['name'] == 'Codex 命令';

String _codexLabel(Wire step) => switch (step['status']) {
  'RUNNING' => '执行中',
  'SUCCESS' => '已完成',
  'NONZERO' => '非零退出',
  'DENIED' => '已拒绝，未执行',
  'CANCELLED' => '已中断',
  'FAILED' => '执行失败',
  _ => '结果未确认',
};

String? _sandboxNotice(Wire step) {
  if (_codexCommand(step)) {
    return switch (step['status']) {
      'NONZERO' || 'FAILED' => '仅凭进程状态，无法区分沙箱启动失败和命令本身出错。',
      _ => null,
    };
  }
  if (step['status'] != 'FAILED') return null;
  return switch (step['error']) {
    '工具返回错误（SANDBOX_UNAVAILABLE）' => '当前环境无法启动沙箱，命令未执行',
    '工具返回错误（SANDBOX_ESCALATION_REJECTED）' => '已拒绝提升权限，命令未执行',
    _ => null,
  };
}

class _StepsState extends State<_Steps> {
  bool showDetails = false;
  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final steps = widget.steps;
    final command = steps.length == 1 && _codexCommand(steps.single);
    // 单个命令的标题已含结果。只有额外说明可看时才提供展开入口。
    final canExpand = !command || _sandboxNotice(steps.single) != null;
    final expanded = canExpand && showDetails;
    final busy = steps.any((item) => item['status'] == 'RUNNING');
    final current = widget.live && !expanded && steps.isNotEmpty;
    final failures = steps.where((item) => item['status'] == 'FAILED').length;
    final nonzero = steps.where((item) => item['status'] == 'NONZERO').length;
    final errors = failures + nonzero;
    final unknown = steps.any((item) => item['status'] == 'UNCONFIRMED');
    final stopped = steps.any((item) => item['status'] == 'CANCELLED');
    final denied = steps.where((item) => item['status'] == 'DENIED').length;
    final reason = command
        ? 'Codex 命令 · ${_codexLabel(steps.single)}'
        : !busy &&
              errors == steps.length &&
              steps.isNotEmpty &&
              !_codexCommand(steps.last)
        ? _sandboxNotice(steps.last)
        : null;
    final summary =
        reason ??
        [
          '${steps.length} 个步骤',
          if (busy) '执行中' else if (stopped) '已中断',
          if (denied > 0) '$denied 项未授权',
          if (failures > 0) '$failures 项失败',
          if (nonzero > 0) '$nonzero 项非零退出',
          if (unknown) '结果未确认',
        ].join(' · ');
    final motion = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 160);
    Widget resize(Widget child) => motion == Duration.zero
        ? child
        : AnimatedSize(
            duration: motion,
            alignment: Alignment.topCenter,
            curve: Curves.easeOutCubic,
            child: child,
          );
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: Material(
        color: expanded
            ? colors.surface.withValues(alpha: .68)
            : Colors.transparent,
        shape: RoundedRectangleBorder(
          side: expanded
              ? BorderSide(color: colors.outlineVariant.withValues(alpha: .7))
              : BorderSide.none,
          borderRadius: BorderRadius.circular(16),
        ),
        clipBehavior: expanded ? Clip.antiAlias : Clip.none,
        child: resize(
          Padding(
            padding: EdgeInsets.symmetric(horizontal: expanded ? 12 : 0),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Semantics(
                  expanded: canExpand ? expanded : null,
                  button: canExpand,
                  child: InkWell(
                    onTap: canExpand
                        ? () {
                            widget.onExpand?.call();
                            setState(() => showDetails = !expanded);
                          }
                        : null,
                    borderRadius: BorderRadius.circular(12),
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 48),
                      child: Row(
                        children: [
                          if (current)
                            Expanded(
                              child: _LiveSteps(
                                steps: steps,
                                summary: summary,
                                failed: errors > 0,
                              ),
                            )
                          else ...[
                            _ActionMark(
                              icon: busy
                                  ? Icons.pending_outlined
                                  : errors > 0
                                  ? Icons.error_outline
                                  : unknown
                                  ? Icons.help_outline
                                  : stopped
                                  ? Icons.stop_circle_outlined
                                  : denied > 0
                                  ? Icons.block_rounded
                                  : Icons.done_all_rounded,
                              running: busy,
                              failed: errors > 0,
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: Text(
                                summary,
                                style: Theme.of(context).textTheme.bodyMedium
                                    ?.copyWith(
                                      color: errors > 0
                                          ? colors.error
                                          : colors.onSurfaceVariant,
                                    ),
                              ),
                            ),
                          ],
                          if (canExpand) ...[
                            const SizedBox(width: 8),
                            AnimatedRotation(
                              turns: expanded ? .5 : 0,
                              duration: motion,
                              curve: Curves.easeInOutCubic,
                              child: Icon(
                                Icons.expand_more_rounded,
                                size: 19,
                                color: colors.onSurfaceVariant,
                              ),
                            ),
                          ],
                        ],
                      ),
                    ),
                  ),
                ),
                if (!expanded) _ToolChanges(steps, widget.onExpand),
                if (expanded)
                  for (final step in steps)
                    Padding(
                      padding: const EdgeInsets.only(bottom: 12),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          if (!command)
                            Text(
                              [
                                step['name'],
                                if (_codexCommand(step))
                                  _codexLabel(step)
                                else
                                  switch (step['status']) {
                                    'FAILED' => '失败',
                                    'SUCCESS' || 'DONE' => '完成',
                                    'CANCELLED' => '已中断',
                                    'DENIED' => '未授权',
                                    'RUNNING' => '进行中',
                                    _ => '等待结果',
                                  },
                                if (step['ms'] != null) '${step['ms']} ms',
                              ].join(' · '),
                              style: const TextStyle(
                                fontWeight: FontWeight.w600,
                              ),
                            ),
                          if (_sandboxNotice(step) case final String notice)
                            Padding(
                              padding: const EdgeInsets.only(top: 4),
                              child: Text(
                                notice,
                                style: TextStyle(
                                  color: colors.error,
                                  fontSize: 13,
                                ),
                              ),
                            ),
                          if (!_codexCommand(step) &&
                              (step['command'] != null ||
                                  step['output'] != null ||
                                  step['error'] != null ||
                                  step['args'] != null))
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
                          for (final diff in _validChanges(step))
                            _ChangeTile(diff, onExpand: widget.onExpand),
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

// 只展示工具实际附带的文本片段。按命令、路径或聊天正文猜测改动会误报。
Iterable<Wire> _validChanges(Wire step) sync* {
  if (_codexCommand(step)) return;
  for (final diff in records(step['diffs'])) {
    if (diff['path'] is String &&
        (diff['path'] as String).trim().isNotEmpty &&
        diff['new'] is String &&
        (diff['old'] == null || diff['old'] is String))
      yield diff;
  }
}

class _ToolChanges extends StatelessWidget {
  const _ToolChanges(this.steps, this.onExpand);
  final List<Wire> steps;
  final VoidCallback? onExpand;
  @override
  Widget build(BuildContext context) {
    final changes = [
      for (final step in steps)
        if (step['status'] == 'SUCCESS' || step['status'] == 'DONE')
          ..._validChanges(step),
    ];
    if (changes.isEmpty) return const SizedBox.shrink();
    if (changes.length == 1)
      return _ChangeTile(changes.single, onExpand: onExpand);
    final files = changes.map((d) => d['path']).toSet().length;
    return _FileDisclosure(
      label: '$files 个文件 · ${changes.length} 份差异',
      onExpand: onExpand,
      child: Column(
        children: [
          for (final diff in changes) _ChangeTile(diff, onExpand: onExpand),
        ],
      ),
    );
  }
}

class _FileDisclosure extends StatelessWidget {
  const _FileDisclosure({
    required this.label,
    required this.child,
    this.onExpand,
  });
  final String label;
  final Widget child;
  final VoidCallback? onExpand;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final neutral = theme.colorScheme.onSurfaceVariant;
    const shape = RoundedRectangleBorder(
      borderRadius: BorderRadius.all(Radius.circular(12)),
    );
    return ExpansionTile(
      onExpansionChanged: (_) => onExpand?.call(),
      tilePadding: const EdgeInsets.symmetric(horizontal: 4),
      expandedAlignment: Alignment.centerLeft,
      shape: shape,
      collapsedShape: shape,
      minTileHeight: 48,
      expansionAnimationStyle: MediaQuery.disableAnimationsOf(context)
          ? AnimationStyle.noAnimation
          : const AnimationStyle(
              duration: Duration(milliseconds: 160),
              curve: Curves.easeOutCubic,
            ),
      title: Row(
        children: [
          Icon(Icons.difference_outlined, color: neutral, size: 18),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              label,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: theme.textTheme.bodyMedium,
            ),
          ),
        ],
      ),
      children: [child],
    );
  }
}

class _ChangeTile extends StatelessWidget {
  const _ChangeTile(this.diff, {this.onExpand});
  final Wire diff;
  final VoidCallback? onExpand;
  @override
  Widget build(BuildContext context) {
    if (diff['old'] != null && diff['old'] is! String)
      return const SizedBox.shrink();
    final path = _reviewPlain(
      diff['path'] as String,
    ).replaceAll('\r', '␍').replaceAll('\n', '␊');
    return _FileDisclosure(
      label: path,
      onExpand: onExpand,
      child: _ToolFileText(path, diff['old'], diff['new']),
    );
  }
}

// 展开后才构造差异。宿主回传的正文可能只有片段，不能冒充完整文件或已写入的回执。
class _ToolFileText extends StatelessWidget {
  const _ToolFileText(this.path, this.before, this.after);
  final String path;
  final String? before;
  final String after;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final spans = <TextSpan>[];
    const limit = 8000;
    final old = before;
    final clipped = after.length > limit || (old?.length ?? 0) > limit;
    String limited(String s) =>
        s.length <= limit ? s : '${s.substring(0, limit)}…';
    String plain(String s) => _reviewPlain(s).replaceAll('\r', '␍');
    void note(String text) => spans.add(
      TextSpan(
        text: '$text\n',
        style: TextStyle(color: colors.onSurfaceVariant),
      ),
    );
    if (path.length > 24) note(path);
    if (clipped) note('内容已截断');
    if (old == null) {
      note('仅有新内容');
      spans.add(TextSpan(text: plain(limited(after))));
    } else if (old == after) {
      note(clipped ? '当前片段相同' : '内容相同');
    } else {
      final code = _ReviewCode(limited(old), limited(after));
      // 相邻同类行共用一段样式，避免为大量短行重复创建元素。
      String? sign;
      final section = StringBuffer();
      void flush() {
        if (section.isEmpty) return;
        spans.add(
          TextSpan(
            text: plain(section.toString()),
            style: TextStyle(
              color: switch (sign) {
                '+' => colors.primary,
                '−' => colors.error,
                _ => colors.onSurfaceVariant,
              },
            ),
          ),
        );
        section.clear();
      }

      for (final line in code.changes) {
        if (line.sign != sign) flush();
        sign = line.sign;
        section.writeln('${line.sign} ${line.text}');
      }
      flush();
      final ending = code.ending(0);
      if (!clipped && ending != null) note(ending);
    }
    return Container(
      width: double.infinity,
      constraints: const BoxConstraints(maxHeight: 300),
      margin: const EdgeInsets.only(bottom: 6),
      decoration: BoxDecoration(
        color: colors.surfaceContainerLow,
        borderRadius: BorderRadius.circular(12),
      ),
      padding: const EdgeInsets.all(12),
      child: SingleChildScrollView(
        primary: false,
        child: SelectableText.rich(
          TextSpan(
            style: const TextStyle(
              fontFamily: 'monospace',
              fontSize: 13,
              height: 1.5,
            ),
            children: spans,
          ),
          textDirection: TextDirection.ltr,
        ),
      ),
    );
  }
}
