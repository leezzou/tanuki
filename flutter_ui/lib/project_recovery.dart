part of 'main.dart';

/// 仅使用本轮确认生成的标识。列表没有文件正文，退出预览或切换工作区即作废。
class _RecoveryPage extends StatefulWidget {
  const _RecoveryPage(this.chat);
  final ChatModel chat;
  @override
  State<_RecoveryPage> createState() => _RecoveryPageState();
}

class _RecoveryPageState extends State<_RecoveryPage>
    with WidgetsBindingObserver {
  int epoch = 0;
  String state = 'loading';
  String? ticket;
  String? output;
  String? body;
  String? source;
  List<Wire> files = const [];
  bool truncated = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.chat.addListener(_checkHost);
    _load('list');
  }

  bool get _local =>
      !widget.chat.has('remote') &&
      !widget.chat.has('sshOnly') &&
      !widget.chat.has('relayOnly');

  void _checkHost() {
    if (!_local && state != 'inactive') _leave();
  }

  void _clear() {
    ticket = body = source = null;
    files = const [];
    truncated = false;
  }

  Future<void> _dismiss() async {
    try {
      await widget.chat.query('hubRecovery', {'action': 'dismiss'});
    } catch (_) {
      // 宿主在暂停或会话关闭时也会撤销本次预览。
    }
  }

  void _leave() {
    epoch++;
    unawaited(_dismiss());
    if (!mounted) return;
    setState(() {
      _clear();
      state = state == 'saving' || state == 'uncertain'
          ? 'uncertain'
          : 'inactive';
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState next) {
    if (next != AppLifecycleState.resumed &&
        state != 'inactive' &&
        state != 'saved' &&
        state != 'uncertain')
      _leave();
  }

  @override
  void dispose() {
    epoch++;
    _clear();
    widget.chat.removeListener(_checkHost);
    WidgetsBinding.instance.removeObserver(this);
    unawaited(_dismiss());
    super.dispose();
  }

  String _label(Wire item) =>
      item['kind'] == 'unknown' ||
          item['project'] is! String ||
          item['path'] is! String
      ? '来源未确认'
      : _reviewLocation(item);

  String _details(Wire item) {
    final kind = switch (item['kind']) {
      'staged' => '待写入的内容',
      'original' => '修改前的内容',
      _ => '独立文件',
    };
    final ms = item['modifiedMs'];
    final date = ms is int && ms > 0
        ? DateTime.fromMillisecondsSinceEpoch(ms)
        : null;
    return [
      kind,
      '${item['bytes']} B',
      if (date != null) date.toString().substring(0, 16),
    ].join(' · ');
  }

  Future<void> _load(String action, [Wire? selected]) async {
    if (!_local || action == 'save' && (ticket == null || state != 'preview'))
      return;
    final serial = ++epoch;
    final token = ticket;
    setState(() {
      _clear();
      if (action != 'save') output = null;
      if (selected != null) source = _label(selected);
      state = action == 'save' ? 'saving' : 'loading';
    });
    try {
      final result = await widget.chat.query('hubRecovery', {
        'action': action,
        if (selected != null) 'item': selected['id'],
        if (action == 'save') 'ticket': token,
      });
      if (!mounted || serial != epoch || !_local) return;
      final response = Map<String, dynamic>.from(result as Map);
      setState(() {
        final status = response['status'];
        if (action == 'list' && status == 'ok') {
          files = records(response['items']);
          truncated = response['truncated'] == true;
          state = 'list';
        } else if (action == 'preview' &&
            status == 'ok' &&
            response['ticket'] is String &&
            response['text'] is String &&
            response['name'] is String) {
          ticket = response['ticket'];
          output = response['name'];
          body = response['text'];
          state = 'preview';
        } else if (action == 'save' &&
            (status == 'saved' || status == 'uncertain')) {
          state = status;
        } else {
          state = status is String && status != 'ok' ? status : 'unavailable';
        }
      });
    } catch (_) {
      if (mounted && serial == epoch)
        setState(() {
          _clear();
          state = action == 'save' ? 'uncertain' : 'unavailable';
        });
    }
  }

  String get message => switch (state) {
    'busy' => '工作区正被使用，请先结束任务和终端，再重新检查。',
    'saved' => '已另存到项目根目录\n$output',
    'uncertain' => '保存状态未确认，请先核对项目根目录中的文件\n$output',
    'changed' => '文件或运行环境有变化，请重新检查。',
    'untracked_children' => '无法确认后台进程已结束。请另存为新文件，再手动核对原件。',
    'insufficient_storage' => '存储空间不足，请清理后再试。',
    'inactive' => '已关闭预览，请重新检查。',
    _ => '暂时无法查看，请检查本机运行环境。',
  };

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return StudioBackdrop(
      child: Scaffold(
        backgroundColor: Colors.transparent,
        appBar: AppBar(
          title: const Text('恢复项目文件'),
          centerTitle: true,
          backgroundColor: Colors.transparent,
          surfaceTintColor: Colors.transparent,
        ),
        body: SafeArea(
          child: ListView(
            key: ValueKey(state),
            padding: const EdgeInsets.all(16),
            children: [
              if (state == 'loading' || state == 'saving') ...[
                const LinearProgressIndicator(),
                const SizedBox(height: 16),
                Text(state == 'saving' ? '正在另存副本' : '正在检查项目文件'),
              ] else if (state == 'list') ...[
                if (files.isEmpty) const Text('暂无可恢复的文件'),
                if (files.isNotEmpty)
                  _HubGroup('点开预览，另存时保留原文件', [
                    for (final item in files)
                      _HubRow(
                        Icons.description_outlined,
                        _label(item),
                        () => _load('preview', item),
                        detail: _details(item),
                      ),
                  ]),
                if (truncated) const Text('本次检查最多显示 64 项。'),
              ] else if (state == 'preview') ...[
                Text(
                  source!,
                  textDirection: TextDirection.ltr,
                  style: theme.textTheme.titleSmall,
                ),
                const SizedBox(height: 10),
                Text('另存到项目根目录\n$output', textDirection: TextDirection.ltr),
                const SizedBox(height: 14),
                Container(
                  padding: const EdgeInsets.all(16),
                  decoration: BoxDecoration(
                    color: theme.colorScheme.surface,
                    borderRadius: BorderRadius.circular(18),
                  ),
                  child: Text(
                    body!.isEmpty ? '空文件' : _reviewPlain(body!),
                    textDirection: TextDirection.ltr,
                    style: const TextStyle(fontFamily: 'monospace'),
                  ),
                ),
                const SizedBox(height: 16),
                FilledButton(
                  onPressed: () => _load('save'),
                  child: const Text('另存副本'),
                ),
                TextButton(
                  onPressed: () => _load('list'),
                  child: const Text('返回列表'),
                ),
              ] else ...[
                Text(message, style: theme.textTheme.bodyLarge),
                const SizedBox(height: 16),
                if (_local)
                  OutlinedButton(
                    onPressed: () => _load('list'),
                    child: Text(state == 'saved' ? '返回列表' : '重新检查'),
                  ),
              ],
            ],
          ),
        ),
      ),
    );
  }
}
