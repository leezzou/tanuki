part of 'main.dart';

Future<void> showAgentTools(BuildContext context, ChatModel chat) =>
    _pushHub(context, _AgentToolsPage(chat));

class _AgentToolsPage extends StatefulWidget {
  const _AgentToolsPage(this.chat);
  final ChatModel chat;
  @override
  State<_AgentToolsPage> createState() => _AgentToolsPageState();
}

class _AgentToolsPageState extends State<_AgentToolsPage> {
  ChatModel get chat => widget.chat;
  bool busy = true;
  bool failed = false;
  bool browserAvailable = true;
  bool switched = false;
  List<Wire> items = [];
  late String selected;
  bool get local =>
      !chat.has('remote') && !chat.has('sshOnly') && !chat.has('relayOnly');

  @override
  void initState() {
    super.initState();
    selected = chat.text('program');
    chat.addListener(_observe);
    _observe();
    if (!switched) unawaited(_load());
  }

  void _observe() {
    if (!local && !switched) setState(() => switched = true);
  }

  @override
  void dispose() {
    chat.removeListener(_observe);
    super.dispose();
  }

  Future<void> _load([String? kind, String? mode]) async {
    if (switched || !mounted) return;
    setState(() {
      busy = true;
      failed = false;
    });
    try {
      final response = kind == null
          ? await chat.query('hubExtDevices')
          : await chat.query('hubExtAccess', {
              'program': selected,
              'revision': items.firstWhere(
                (row) => row['program'] == selected,
              )['revision'],
              'kind': kind,
              'mode': mode,
            });
      if (!mounted || switched) return;
      final next = records(response['items']);
      final first = next.first['program'] as String;
      setState(() {
        items = next;
        browserAvailable = response['browserAvailable'] != false;
        if (!next.any((row) => row['program'] == selected)) selected = first;
      });
    } catch (_) {
      if (mounted && !switched) setState(() => failed = true);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> _toggle(Wire row, String kind, String mode) async {
    if (busy || switched) return;
    if (mode != 'off') {
      final files = kind == 'files';
      final allowed = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text('允许 ${row['title']} ${files ? '读取共享文件' : '请求手机协助'}？'),
          content: Text(
            files
                ? '仅限豆芽已获准读取的手机共享存储。文件内容可能发给所选模型。'
                : '还需在手机控制中选择目标应用并限时授权。每次读屏和点击都由你确认。',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('允许'),
            ),
          ],
        ),
      );
      if (!mounted || allowed != true || row['program'] != selected) return;
    }
    await _load(kind, mode);
  }

  Widget _toggleRow(
    Wire row,
    String kind,
    String mode,
    String title,
    String hint,
    IconData icon,
  ) {
    final on = row[kind] == mode;
    void change() => _toggle(row, kind, on ? 'off' : mode);
    return _HubRow(
      icon,
      title,
      busy ? null : change,
      detail: hint,
      end: Switch.adaptive(value: on, onChanged: busy ? null : (_) => change()),
    );
  }

  @override
  Widget build(BuildContext context) {
    final row = items.where((e) => e['program'] == selected).firstOrNull;
    return StudioToolPage(
      title: const Text('Agent 工具权限'),
      body: switched
          ? const Center(child: Text('已切换主机，请回到这台手机后重新打开。'))
          : failed
          ? Center(
              child: TextButton.icon(
                onPressed: () => _load(),
                icon: const Icon(Icons.refresh_rounded),
                label: const Text('权限已变化或暂时不可用，点此刷新'),
              ),
            )
          : row == null
          ? const Center(child: CircularProgressIndicator())
          : ListView(
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 28),
              children: [
                Wrap(
                  spacing: 8,
                  runSpacing: 4,
                  children: [
                    for (final item in items)
                      ChoiceChip(
                        showCheckmark: false,
                        avatar: Icon(_agentGlyph(item['program']), size: 18),
                        label: Text(item['title']),
                        selected: selected == item['program'],
                        onSelected: busy
                            ? null
                            : (_) => setState(() => selected = item['program']),
                      ),
                  ],
                ),
                const SizedBox(height: 18),
                if (!browserAvailable)
                  const Padding(
                    padding: EdgeInsets.only(bottom: 12),
                    child: Text(
                      '浏览器需要独立的浏览数据。请更新 Android System WebView 和 Chrome，再重新打开豆芽。',
                    ),
                  ),
                _HubGroup('${row['title']} · 本机工具', [
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 16, 16, 16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Row(
                          children: [
                            const _HubIcon(Icons.language_rounded),
                            const SizedBox(width: 14),
                            Text(
                              '浏览器',
                              style: Theme.of(context).textTheme.titleMedium,
                            ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        SegmentedButton<String>(
                          showSelectedIcon: false,
                          segments: const [
                            ButtonSegment(value: 'off', label: Text('关闭')),
                            ButtonSegment(value: 'view', label: Text('仅查看')),
                            ButtonSegment(value: 'control', label: Text('可操作')),
                          ],
                          selected: {row['browser'] as String},
                          onSelectionChanged: busy
                              ? null
                              : (values) => _load('browser', values.single),
                        ),
                        const SizedBox(height: 12),
                        // 由当前字号下最长的说明撑开，切换权限时下方开关保持位置。
                        IndexedStack(
                          index: const [
                            'off',
                            'view',
                            'control',
                          ].indexOf(row['browser']),
                          children: [
                            for (final hint in const [
                              '不向该助手提供豆芽浏览器工具。',
                              '可查看普通标签、页面文字和截图，无法点击或输入。',
                              '可查看普通页面。你接管或撤销浏览器操作权后，助手只能查看。',
                            ])
                              Text(
                                hint,
                                style: Theme.of(context).textTheme.bodySmall,
                              ),
                          ],
                        ),
                      ],
                    ),
                  ),
                  _toggleRow(
                    row,
                    'files',
                    'view',
                    '共享文件',
                    '只读已授权的手机共享存储',
                    Icons.folder_open_rounded,
                  ),
                  _toggleRow(
                    row,
                    'phone',
                    'confirm',
                    '手机协助',
                    '读屏和点击均需逐次确认',
                    Icons.touch_app_outlined,
                  ),
                ]),
                _HubGroup('手机设置', [
                  _HubRow(
                    Icons.language_rounded,
                    '浏览器设置',
                    () => chat.action('browserPrefs'),
                  ),
                  _HubRow(
                    Icons.phone_android_rounded,
                    '手机控制',
                    () => chat.action('phone'),
                  ),
                ]),
                Text(
                  '关闭立即生效。新增工具从下一条消息开始可用。',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ],
            ),
    );
  }
}
