part of 'main.dart';

// 展示和搜索只用宿主提供的摘要。票据、设备编号和原始动作不进入文案、路由或调试键。
final _taskSecret = RegExp(
  r'\b(?:bearer\s+\S+|(?:api[-_]?key|(?:access[-_]?)?token|cookie|authorization)\s*[:=]|sk-[a-z0-9_-]{10,})',
  caseSensitive: false,
);
String _inboxText(dynamic value) {
  if (value is! String || value.length > 512 || _taskSecret.hasMatch(value))
    return '';
  return value
      .replaceAll(RegExp(r'[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]'), ' ')
      .trim();
}

const _inboxFilters = {
  'all': '全部',
  'waiting': '待确认',
  'running': '运行中',
  'completed': '已完成',
  'failed': '失败',
};
const _inboxModes = {'attention': '仅待确认', 'results': '待确认和结果', 'off': '关闭通知'};
const _inheritLabel = {'session': '跟随助手', 'agent': '跟随设备', 'host': '跟随默认'};

class _InboxTask {
  _InboxTask(this.data);
  final Wire data;
  String get key => data['key'] as String;
  String get host => data['host'] as String;
  String get state => data['state'] as String;
  String get group => state == 'interrupted' ? 'failed' : state;
  bool get waiting => state == 'waiting';
  bool get highlighted => data['highlight'] == true;
  int get rank => highlighted
      ? -1
      : waiting
      ? 0
      : state == 'running'
      ? 1
      : 2;
  bool get canOpen => data['canOpen'] == true;
  bool get online => data['online'] == true;
  bool get unread => data['unread'] == true;
  int get time => data['time'] is int ? data['time'] as int : 0;
  late final title = _inboxText(data['title']);
  late final device = _inboxText(data['device']);
  late final agent = _inboxText(data['agent']);
  late final detail = _inboxText(data['detail']);
  String get label => state == 'interrupted' ? '已中断' : _inboxFilters[state]!;
  String mode(String level) {
    final value =
        data[switch (level) {
          'session' => 'mode',
          'host' => 'hostMode',
          'agent' => 'agentMode',
          _ => 'effective',
        }];
    if (value == 'quiet') return 'off';
    return _inboxModes.containsKey(value) ? value as String : 'inherit';
  }

  String get clock {
    if (time <= 0 || time > 8640000000000000) return '';
    final date = DateTime.fromMillisecondsSinceEpoch(time);
    final now = DateTime.now();
    String two(int n) => n.toString().padLeft(2, '0');
    final day = DateUtils.isSameDay(now, date)
        ? ''
        : [
            if (date.year != now.year) date.year,
            date.month,
            date.day,
          ].join('/');
    return [
      if (day.isNotEmpty) day,
      '${two(date.hour)}:${two(date.minute)}',
    ].join(' ');
  }
}

List<_InboxTask> _inboxRows(Wire board) {
  final unique = <String, _InboxTask?>{};
  for (final row in records(board['items'])) {
    final id = row['key'];
    if (id is! String ||
        id.trim().isEmpty ||
        row['host'] is! String ||
        (row['host'] as String).trim().isEmpty ||
        !const {
          'waiting',
          'running',
          'completed',
          'interrupted',
          'failed',
        }.contains(row['state']))
      continue;
    // 同一票据对应多条记录时不猜测要打开的会话。
    unique[id] = unique.containsKey(id) ? null : _InboxTask(row);
  }
  return unique.values.whereType<_InboxTask>().toList();
}

_InboxTask? _currentTask(ChatModel chat, _InboxTask shown) =>
    _inboxRows(chat.taskBoard)
        .where(
          (row) =>
              row.key == shown.key &&
              row.host == shown.host &&
              row.agent == shown.agent,
        )
        .firstOrNull;

Map<String, String> _deviceNames(List<_InboxTask> tasks) {
  final devices = {
    for (final task in tasks)
      task.host: task.device.isEmpty ? '设备' : task.device,
  };
  final counts = <String, int>{};
  final seen = <String, int>{};
  for (final name in devices.values) {
    counts[name] = (counts[name] ?? 0) + 1;
  }
  final result = <String, String>{};
  for (final host in devices.keys.toList()..sort()) {
    final name = devices[host]!;
    seen[name] = (seen[name] ?? 0) + 1;
    result[host] = counts[name] == 1 ? name : '$name · ${seen[name]}';
  }
  return result;
}

class TaskInbox extends StatefulWidget {
  const TaskInbox({super.key, required this.chat});
  final ChatModel chat;
  @override
  State<TaskInbox> createState() => _TaskInboxState();
}

class _TaskInboxState extends State<TaskInbox> {
  ChatModel get chat => widget.chat;
  final _query = TextEditingController();
  String? _host, _opening, _notice;
  String _filter = 'all';
  Object _anchor = Object();
  late Wire _board;
  bool _closed = false;

  String? _event(Wire board) {
    final id = board['open'];
    return id is String && id.isNotEmpty ? id : null;
  }

  @override
  void initState() {
    super.initState();
    _attach();
  }

  void _attach() {
    _board = chat.taskBoard;
    _notice = _event(_board);
    chat.addListener(_refresh);
  }

  @override
  void didUpdateWidget(TaskInbox oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.chat == chat) return;
    oldWidget.chat.removeListener(_refresh);
    _reset();
    _attach();
  }

  void _reset() {
    _filter = 'all';
    _host = null;
    _query.clear();
    // 垂直列表和水平筛选条同时复位，键中不携带通知编号。
    _anchor = Object();
  }

  void _refresh() {
    if (_closed) return;
    final next = chat.taskBoard;
    final event = _event(next);
    final incoming = event != null && event != _notice;
    // 会话逐字更新不重建任务列表。宿主仅在任务快照变化时替换 items。
    if (!incoming &&
        identical(next['items'], _board['items']) &&
        next['system'] == _board['system'])
      return;
    setState(() {
      _board = next;
      if (incoming) {
        _notice = event;
        _reset();
      }
    });
  }

  @override
  void dispose() {
    chat.removeListener(_refresh);
    _query.dispose();
    super.dispose();
  }

  Future<void> _open(_InboxTask item) async {
    if (_opening != null || _currentTask(chat, item)?.canOpen != true) return;
    final route = ModalRoute.of(context);
    if (route?.isCurrent != true) return;
    final notice = _notice;
    setState(() => _opening = item.key);
    try {
      final ok = await chat.tryAction('tasks', {'op': 'open', 'key': item.key});
      // 宿主切换主机时也可能已经返回首页，不要再弹出其他页面。
      if (mounted &&
          ok &&
          notice == _notice &&
          route!.isCurrent &&
          Navigator.canPop(context))
        Navigator.pop(context);
    } finally {
      if (mounted) setState(() => _opening = null);
    }
  }

  void _devices() {
    FocusScope.of(context).unfocus();
    showModalBottomSheet<void>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => ListenableBuilder(
        listenable: chat,
        builder: (ctx, _) {
          final names = _deviceNames(_inboxRows(chat.taskBoard));
          Widget choice(String? host, String name) => ListTile(
            title: Text(name, maxLines: 2, overflow: TextOverflow.ellipsis),
            selected: host == _host,
            trailing: host == _host ? const Icon(Icons.check_rounded) : null,
            onTap: () {
              if (!mounted) return;
              setState(() => _host = host);
              Navigator.pop(ctx);
            },
          );
          return SafeArea(
            top: false,
            child: ListView(
              shrinkWrap: true,
              children: [
                choice(null, '全部设备'),
                for (final row in names.entries) choice(row.key, row.value),
              ],
            ),
          );
        },
      ),
    );
  }

  void _notices([_InboxTask? task]) {
    FocusScope.of(context).unfocus();
    showModalBottomSheet<void>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      isScrollControlled: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (_) => _TaskNotices(chat: chat, task: task),
    );
  }

  Widget _search(BuildContext context, String device) {
    final narrow =
        MediaQuery.sizeOf(context).width < 380 &&
        MediaQuery.textScalerOf(context).scale(14) > 18;
    final colors = Theme.of(context).colorScheme;
    return Row(
      children: [
        Expanded(
          child: TextField(
            controller: _query,
            onChanged: (_) => setState(() {}),
            textInputAction: TextInputAction.search,
            autocorrect: false,
            enableSuggestions: false,
            decoration: InputDecoration(
              hintText: narrow ? '搜索' : '搜索任务',
              hintMaxLines: 1,
              prefixIcon: const Icon(Icons.search_rounded, size: 21),
              suffixIcon: _query.text.isEmpty
                  ? null
                  : IconButton(
                      tooltip: '清空搜索',
                      icon: const Icon(Icons.close_rounded, size: 18),
                      onPressed: () => setState(_query.clear),
                    ),
              filled: true,
              fillColor: colors.surface,
              isDense: true,
              border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(24),
                borderSide: BorderSide.none,
              ),
            ),
          ),
        ),
        const SizedBox(width: 8),
        Tooltip(
          message: '筛选设备',
          child: ConstrainedBox(
            constraints: BoxConstraints(
              maxWidth: math.min(205, MediaQuery.sizeOf(context).width * .36),
            ),
            child: TextButton(
              onPressed: _devices,
              style: TextButton.styleFrom(
                backgroundColor: _host == null
                    ? colors.surface
                    : colors.primaryContainer,
                minimumSize: const Size(48, 48),
                padding: const EdgeInsets.symmetric(horizontal: 10),
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Flexible(
                    child: Text(
                      narrow && _host == null ? '设备' : device,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  const Icon(Icons.expand_more_rounded, size: 18),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }

  Widget _filters(int pending) {
    final colors = Theme.of(context).colorScheme;
    return SingleChildScrollView(
      scrollDirection: Axis.horizontal,
      child: Row(
        children: [
          for (final status in _inboxFilters.entries)
            Padding(
              padding: const EdgeInsetsDirectional.only(end: 6),
              child: ChoiceChip(
                showCheckmark: false,
                selected: _filter == status.key,
                onSelected: (_) => setState(() => _filter = status.key),
                selectedColor: colors.primary,
                backgroundColor: colors.surface,
                side: BorderSide.none,
                labelPadding: const EdgeInsets.symmetric(horizontal: 3),
                shape: const StadiumBorder(),
                label: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      status.value,
                      style: TextStyle(
                        color: _filter == status.key
                            ? colors.onPrimary
                            : colors.onSurface,
                      ),
                    ),
                    if (status.key == 'waiting' && pending > 0) ...[
                      const SizedBox(width: 5),
                      Badge.count(count: pending),
                    ],
                  ],
                ),
              ),
            ),
        ],
      ),
    );
  }

  Widget _empty({required bool filtered, required bool removed}) {
    final colors = Theme.of(context).colorScheme;
    return SliverToBoxAdapter(
      child: Padding(
        padding: const EdgeInsets.all(32),
        child: Column(
          children: [
            Icon(
              filtered ? Icons.search_off_rounded : Icons.inbox_outlined,
              size: 36,
              color: colors.onSurfaceVariant,
            ),
            const SizedBox(height: 12),
            Text(
              removed
                  ? '原设备暂无任务'
                  : filtered
                  ? '没有匹配的任务'
                  : '暂无任务',
            ),
            if (filtered)
              TextButton(
                onPressed: () => setState(_reset),
                child: const Text('清除筛选'),
              )
            else
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: Text(
                  '开始对话后，在这里查看手机和电脑上的进度与审批。',
                  textAlign: TextAlign.center,
                  style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                    color: colors.onSurfaceVariant,
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) => PopScope<void>(
    onPopInvokedWithResult: (didPop, _) {
      if (!didPop || _closed) return;
      _closed = true;
      final event = _notice;
      // 成功定位时由宿主清除标记，手动返回只清除这次打开的通知。
      if (event != null && _opening == null) {
        unawaited(chat.tryAction('tasks', {'op': 'dismiss', 'id': event}));
      }
    },
    child: _page(context),
  );

  Widget _page(BuildContext context) {
    final board = _board;
    final items = _inboxRows(board);
    final devices = _deviceNames(items);
    final device = _host == null ? '全部设备' : devices[_host] ?? '原设备';
    final words = _query.text.toLowerCase().trim().split(RegExp(r'\s+'));
    final results = items.where((item) {
      if (_host != null && _host != item.host) return false;
      if (words.first.isEmpty) return true;
      final text = [
        item.title,
        item.agent,
        devices[item.host],
        item.detail,
        item.label,
      ].join(' ').toLowerCase();
      return words.every(text.contains);
    }).toList();
    final pending = results.where((item) => item.waiting).length;
    final visible =
        results
            .where((item) => _filter == 'all' || _filter == item.group)
            .toList()
          ..sort((a, b) {
            if (a.rank != b.rank) return a.rank.compareTo(b.rank);
            final time = b.time.compareTo(a.time);
            return time == 0 ? a.key.compareTo(b.key) : time;
          });
    final filtered =
        _filter != 'all' || _host != null || _query.text.isNotEmpty;
    final theme = Theme.of(context);
    Widget heading(String text) => Padding(
      padding: const EdgeInsets.fromLTRB(4, 8, 4, 9),
      child: Semantics(
        header: true,
        child: Text(
          text,
          style: theme.textTheme.titleMedium?.copyWith(
            fontWeight: FontWeight.w700,
          ),
        ),
      ),
    );
    return StudioToolPage(
      title: const Text('任务中心', maxLines: 1, overflow: TextOverflow.ellipsis),
      actions: [
        IconButton(
          tooltip: '通知设置',
          icon: Icon(
            board['system'] == false
                ? Icons.notifications_off_outlined
                : Icons.notifications_outlined,
          ),
          onPressed: () => _notices(),
        ),
        const SizedBox(width: 6),
      ],
      body: Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 760),
          child: CustomScrollView(
            key: ObjectKey(_anchor),
            keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
            slivers: [
              if (items.isNotEmpty || filtered)
                SliverPadding(
                  padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
                  sliver: SliverToBoxAdapter(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        _search(context, device),
                        const SizedBox(height: 8),
                        _filters(pending),
                      ],
                    ),
                  ),
                ),
              if (visible.isEmpty)
                _empty(
                  filtered: filtered,
                  removed: _host != null && !devices.containsKey(_host),
                ),
              SliverPadding(
                padding: const EdgeInsets.fromLTRB(16, 4, 16, 24),
                sliver: SliverList.builder(
                  itemCount: visible.length,
                  itemBuilder: (context, index) {
                    final row = visible[index];
                    return Column(
                      key: _DrawerKey((row.host, row.key)),
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        if (row.waiting &&
                            (index == 0 || !visible[index - 1].waiting))
                          heading('审批收件箱'),
                        if (index > 0 &&
                            !row.waiting &&
                            visible[index - 1].waiting)
                          heading('其他任务'),
                        _InboxRow(
                          row,
                          first:
                              index == 0 || visible[index - 1].rank != row.rank,
                          last:
                              index + 1 == visible.length ||
                              visible[index + 1].rank != row.rank,
                          device: devices[row.host]!,
                          opening: row.key == _opening,
                          open: row.canOpen && _opening == null
                              ? () => _open(row)
                              : null,
                          notices: () => _notices(row),
                        ),
                      ],
                    );
                  },
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _InboxRow extends StatelessWidget {
  const _InboxRow(
    this.item, {
    required this.first,
    required this.last,
    required this.device,
    required this.opening,
    required this.open,
    required this.notices,
  });
  final _InboxTask item;
  final bool first, last;
  final String device;
  final bool opening;
  final VoidCallback? open;
  final VoidCallback notices;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final (icon, ink) = switch (item.state) {
      'waiting' => (
        Icons.pending_actions_rounded,
        colors.brightness == Brightness.light
            ? const Color(0xff93500e)
            : const Color(0xffffc587),
      ),
      'running' => (Icons.timelapse_rounded, colors.primary),
      'failed' => (Icons.error_outline_rounded, colors.error),
      'interrupted' => (Icons.pause_circle_outline_rounded, colors.error),
      _ => (Icons.check_circle_outline_rounded, colors.primary),
    };
    final details = [
      if (item.highlighted) '来自通知',
      item.label,
      if (item.detail.isNotEmpty && item.detail != item.label) item.detail,
      if (!item.online)
        item.canOpen ? '离线' : '离线，连接后查看'
      else if (!item.canOpen)
        '暂不可打开',
    ];
    final clock = item.clock;
    final meta = [device, if (item.agent.isNotEmpty) item.agent].join(' · ');
    return Padding(
      padding: EdgeInsets.only(bottom: last ? 10 : 0),
      child: Material(
        color: item.highlighted
            ? Color.alphaBlend(
                colors.primaryContainer.withValues(alpha: .45),
                colors.surface,
              )
            : colors.surface,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.vertical(
            top: first ? const Radius.circular(20) : Radius.zero,
            bottom: last ? const Radius.circular(20) : Radius.zero,
          ),
          side: item.highlighted
              ? BorderSide(color: colors.primary.withValues(alpha: .5))
              : BorderSide.none,
        ),
        clipBehavior: Clip.antiAlias,
        child: Column(
          children: [
            if (!first)
              Divider(
                height: 1,
                thickness: .5,
                indent: 46,
                endIndent: 16,
                color: colors.outlineVariant,
              ),
            Row(
              children: [
                Expanded(
                  child: Semantics(
                    button: true,
                    enabled: open != null,
                    hint: item.canOpen ? '打开原会话' : null,
                    child: InkWell(
                      onTap: open,
                      child: Padding(
                        padding: const EdgeInsets.fromLTRB(14, 14, 0, 14),
                        child: Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Semantics(
                              label: item.unread ? '未读' : null,
                              child: Badge(
                                isLabelVisible: item.unread,
                                child: Icon(icon, color: ink, size: 22),
                              ),
                            ),
                            const SizedBox(width: 10),
                            Expanded(
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Text(
                                    item.title.isEmpty ? '未命名会话' : item.title,
                                    maxLines: 2,
                                    overflow: TextOverflow.ellipsis,
                                    style: theme.textTheme.titleMedium
                                        ?.copyWith(
                                          fontWeight: item.unread
                                              ? FontWeight.w700
                                              : FontWeight.w600,
                                        ),
                                  ),
                                  const SizedBox(height: 4),
                                  Text(
                                    meta,
                                    style: theme.textTheme.bodySmall,
                                    maxLines: 2,
                                    overflow: TextOverflow.ellipsis,
                                  ),
                                  const SizedBox(height: 6),
                                  Wrap(
                                    spacing: 10,
                                    runSpacing: 2,
                                    crossAxisAlignment:
                                        WrapCrossAlignment.center,
                                    children: [
                                      Text(
                                        details.join(' · '),
                                        style: theme.textTheme.labelMedium
                                            ?.copyWith(color: ink),
                                      ),
                                      if (clock.isNotEmpty)
                                        Text(
                                          clock,
                                          style: theme.textTheme.bodySmall,
                                        ),
                                    ],
                                  ),
                                  if (opening || item.waiting && item.canOpen)
                                    Padding(
                                      padding: const EdgeInsets.only(top: 6),
                                      child: Row(
                                        children: [
                                          Flexible(
                                            child: Text(
                                              opening ? '正在打开…' : '去会话确认',
                                              style: theme.textTheme.labelLarge
                                                  ?.copyWith(
                                                    color: colors.primary,
                                                  ),
                                            ),
                                          ),
                                          if (!opening)
                                            Icon(
                                              Icons.chevron_right_rounded,
                                              size: 18,
                                              color: colors.primary,
                                            ),
                                        ],
                                      ),
                                    ),
                                ],
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
                IconButton(
                  tooltip: '任务通知',
                  icon: Icon(
                    item.mode('effective') == 'off'
                        ? Icons.notifications_off_outlined
                        : Icons.notifications_none_rounded,
                    size: 20,
                  ),
                  onPressed: notices,
                ),
                const SizedBox(width: 4),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

// 只向宿主提交明确选择。没有回执前，开关和继承关系始终显示宿主最近一次状态。
class _TaskNotices extends StatefulWidget {
  const _TaskNotices({required this.chat, required this.task});
  final ChatModel chat;
  final _InboxTask? task;
  @override
  State<_TaskNotices> createState() => _TaskNoticesState();
}

class _TaskNoticesState extends State<_TaskNotices> {
  ChatModel get chat => widget.chat;
  bool _busy = false;
  String? _level;
  Future<void> _request(Wire args) async {
    if (_busy || ModalRoute.of(context)?.isCurrent != true) return;
    setState(() => _busy = true);
    try {
      final ok = await chat.tryAction('tasks', args);
      if (mounted && ok && args['op'] == 'mode') setState(() => _level = null);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  bool _canChange(Wire board, bool next) =>
      board['starting'] != true &&
      (board['watch'] == true) != next &&
      (!next || board['available'] == true);

  Future<void> _watch(bool next) async {
    if (_busy || !_canChange(chat.taskBoard, next)) return;
    if (next) {
      final approved = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('开启后台接收？'),
          scrollable: true,
          content: const Text('豆芽会在后台接收已连接电脑的任务状态，并显示常驻通知。可随时在这里或通知中关闭。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('开启'),
            ),
          ],
        ),
      );
      if (!mounted || approved != true || !_canChange(chat.taskBoard, true))
        return;
    }
    await _request({'op': 'watch', 'value': next});
  }

  void _setMode(_InboxTask shown, String level, String value) {
    final row = _currentTask(chat, shown);
    if (row == null || row.mode(level) != shown.mode(level)) return;
    if (value == row.mode(level)) {
      setState(() => _level = null);
      return;
    }
    _request({'op': 'mode', 'key': row.key, 'level': level, 'value': value});
  }

  Widget _header(String text) {
    final title = Text(
      text,
      maxLines: 2,
      overflow: TextOverflow.ellipsis,
      style: Theme.of(
        context,
      ).textTheme.titleLarge?.copyWith(fontWeight: FontWeight.w700),
    );
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
      child: Row(
        children: [
          if (_level != null)
            BackButton(onPressed: () => setState(() => _level = null)),
          Expanded(child: Semantics(header: true, child: title)),
        ],
      ),
    );
  }

  List<Widget> _global(Wire board) {
    final watch = board['watch'] == true;
    final starting = board['starting'] == true;
    final available = board['available'] == true;
    final problem = _inboxText(board['problem']);
    return [
      _header('通知设置'),
      ListTile(
        title: const Text('系统通知'),
        subtitle: Text(board['system'] == true ? '已允许' : '前往系统设置开启'),
        trailing: const Icon(Icons.open_in_new_rounded),
        onTap: _busy ? null : () => _request({'op': 'system'}),
      ),
      SwitchListTile.adaptive(
        title: const Text('后台接收'),
        value: watch,
        subtitle: Text(
          starting
              ? '正在开启…'
              : problem.isNotEmpty
              ? problem
              : watch
              ? '运行中 · 显示常驻通知'
              : !available
              ? '请先允许系统通知和后台接收通知渠道'
              : '开启后会显示常驻通知',
        ),
        onChanged: _busy || !_canChange(board, !watch) ? null : _watch,
      ),
      const Padding(
        padding: EdgeInsets.fromLTRB(16, 8, 16, 16),
        child: Text('点任务旁的铃铛，分别设置设备、助手和会话通知。'),
      ),
    ];
  }

  List<Widget> _scope(_InboxTask task) {
    final device =
        _deviceNames(_inboxRows(widget.chat.taskBoard))[task.host] ??
        task.device;
    final titles = {
      'session': '此会话',
      'agent': task.agent.isEmpty ? '此设备上的助手' : '此设备上的 ${task.agent}',
      'host': device.isEmpty ? '此设备' : '此设备 · $device',
    };
    final level = _level;
    if (level != null) {
      return [
        _header(titles[level]!),
        if (level != 'host')
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 6),
            child: Text(
              [
                device,
                if (level == 'session' && task.title.isNotEmpty) task.title,
              ].join(' · '),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
          ),
        for (final option in {
          'inherit': _inheritLabel[level]!,
          ..._inboxModes,
        }.entries)
          ListTile(
            title: Text(option.value),
            selected: option.key == task.mode(level),
            trailing: option.key == task.mode(level)
                ? const Icon(Icons.check_rounded)
                : null,
            onTap: _busy ? null : () => _setMode(task, level, option.key),
          ),
      ];
    }
    return [
      _header('任务通知'),
      Padding(
        padding: const EdgeInsets.fromLTRB(16, 0, 16, 8),
        child: Text(
          '当前生效 · ${_inboxModes[task.mode('effective')] ?? '跟随默认'}',
          style: Theme.of(context).textTheme.bodyMedium?.copyWith(
            color: Theme.of(context).colorScheme.primary,
          ),
        ),
      ),
      for (final entry in titles.entries)
        ListTile(
          title: Text(
            entry.value,
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
          ),
          subtitle: Text(
            _inboxModes[task.mode(entry.key)] ?? _inheritLabel[entry.key]!,
          ),
          trailing: const Icon(Icons.chevron_right_rounded),
          onTap: _busy ? null : () => setState(() => _level = entry.key),
        ),
      if (chat.taskBoard['system'] == false)
        ListTile(
          title: const Text('系统通知已关闭'),
          trailing: const Icon(Icons.open_in_new_rounded),
          onTap: _busy ? null : () => _request({'op': 'system'}),
        ),
    ];
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      final task = widget.task == null
          ? null
          : _currentTask(chat, widget.task!);
      return SafeArea(
        top: false,
        child: SingleChildScrollView(
          padding: const EdgeInsets.only(bottom: 16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: widget.task == null
                ? _global(chat.taskBoard)
                : task == null
                ? [const ListTile(title: Text('任务已失效'))]
                : _scope(task),
          ),
        ),
      );
    },
  );
}
