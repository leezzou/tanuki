part of 'main.dart';

Future<void> showAgentTools(BuildContext context, ChatModel chat) =>
    _pushHub(context, _AgentToolsPage(chat));

// 防止打开对话框时的连续点按落在肯定按钮上。
void _confirmAccess(BuildContext context) {
  final route = ModalRoute.of(context);
  if (route?.isCurrent == true && route?.animation?.isCompleted == true) {
    Navigator.pop(context, true);
  }
}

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
  late final (String, String, String, bool) origin;
  (String, String, String, bool) get scope => (
    chat.id,
    chat.text('host'),
    chat.text('program'),
    chat.has('localExtensions'),
  );
  bool get local =>
      !chat.has('remote') && !chat.has('sshOnly') && !chat.has('relayOnly');

  @override
  void initState() {
    super.initState();
    origin = scope;
    selected = chat.text('program');
    chat.addListener(_observe);
    _observe();
    if (!switched) unawaited(_load());
  }

  void _observe() {
    if ((!local || origin != scope) && !switched)
      setState(() => switched = true);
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
      if (next.isEmpty) throw const FormatException();
      setState(() {
        items = next;
        browserAvailable = response['browserAvailable'] != false;
        if (!next.any((row) => row['program'] == selected)) selected = '';
      });
    } catch (_) {
      if (mounted && !switched) setState(() => failed = true);
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Widget _guard(Widget child) => ListenableBuilder(
    listenable: chat,
    child: child,
    builder: (ctx, content) => !mounted || switched
        ? AlertDialog(
            scrollable: true,
            title: const Text('会话已切换'),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx),
                child: const Text('关闭'),
              ),
            ],
          )
        : content!,
  );

  Future<String?> _pick({
    required String title,
    required String? current,
    required List<(String, String, IconData)> choices,
  }) {
    var filter = '';
    return showModalBottomSheet<String>(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => _guard(
        SafeArea(
          child: ConstrainedBox(
            constraints: BoxConstraints(
              maxHeight: MediaQuery.sizeOf(ctx).height * .78,
            ),
            child: StatefulBuilder(
              builder: (context, update) {
                final matches = filter.isEmpty
                    ? choices
                    : choices
                          .where(
                            (item) => item.$2.toLowerCase().contains(filter),
                          )
                          .toList();
                return CustomScrollView(
                  shrinkWrap: true,
                  slivers: [
                    SliverToBoxAdapter(
                      child: Padding(
                        padding: const EdgeInsets.fromLTRB(20, 0, 20, 12),
                        child: Text(
                          title,
                          style: Theme.of(context).textTheme.titleLarge,
                        ),
                      ),
                    ),
                    if (choices.length > 10)
                      SliverToBoxAdapter(
                        child: Padding(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 16,
                            vertical: 6,
                          ),
                          child: TextField(
                            decoration: const InputDecoration(
                              prefixIcon: Icon(Icons.search_rounded),
                              hintText: '搜索项目',
                            ),
                            onChanged: (value) => update(
                              () => filter = value.trim().toLowerCase(),
                            ),
                          ),
                        ),
                      ),
                    if (choices.isEmpty)
                      SliverToBoxAdapter(
                        child: Padding(
                          padding: const EdgeInsets.all(16),
                          child: Column(
                            children: [
                              const Text('在工作区新建项目后即可选择。'),
                              TextButton.icon(
                                onPressed: () => Navigator.pop(ctx, ''),
                                icon: const Icon(
                                  Icons.create_new_folder_outlined,
                                ),
                                label: const Text('打开文件管理器'),
                              ),
                            ],
                          ),
                        ),
                      )
                    else if (matches.isEmpty)
                      const SliverToBoxAdapter(
                        child: Padding(
                          padding: EdgeInsets.all(20),
                          child: Text('没有匹配的项目'),
                        ),
                      )
                    else
                      SliverList.builder(
                        itemCount: matches.length,
                        itemBuilder: (context, index) {
                          final (value, label, icon) = matches[index];
                          return ListTile(
                            selected: value == current,
                            leading: Icon(icon),
                            title: Text(
                              label,
                              textDirection: TextDirection.ltr,
                            ),
                            trailing: value == current
                                ? const Icon(Icons.check_rounded)
                                : null,
                            onTap: () {
                              if (ModalRoute.isCurrentOf(ctx) == true)
                                Navigator.pop(ctx, value);
                            },
                          );
                        },
                      ),
                  ],
                );
              },
            ),
          ),
        ),
      ),
    );
  }

  Future<void> _chooseAgent() async {
    if (busy || switched) return;
    final next = await _pick(
      title: '选择助手',
      current: selected,
      choices: [
        for (final entry in items)
          (
            entry['program'] as String,
            entry['title'] as String,
            _agentGlyph(entry['program']),
          ),
      ],
    );
    if (mounted &&
        !switched &&
        next != null &&
        items.any((it) => it['program'] == next)) {
      setState(() => selected = next);
    }
  }

  Future<void> _project(Wire row, {bool revoke = false}) async {
    if (!mounted || busy || switched || !chat.has('localExtensions')) return;
    final program = selected;
    bool current() =>
        mounted &&
        !switched &&
        selected == program &&
        chat.has('localExtensions');
    setState(() => busy = true);
    try {
      String? project;
      var revision = row['projectRevision'];
      if (!revoke) {
        final initial = await chat.query('hubExtLocalProjects', {
          'program': program,
        });
        if (!current()) return;
        final projects = (initial['projects'] as List)
            .whereType<String>()
            .where((p) => p.isNotEmpty)
            .toList();
        revision = initial['projectRevision'];
        final chosen = await _pick(
          title: '为 ${row['title']} 选择项目',
          current: initial['project'] as String?,
          choices: [
            for (final name in projects) (name, name, Icons.folder_outlined),
          ],
        );
        if (!current() || chosen == null) return;
        if (chosen.isEmpty) {
          await chat.action('files');
          return;
        }
        if (!projects.contains(chosen)) return;
        if (chosen == initial['project']) {
          await _load();
          return;
        }
        final allowed = await showDialog<bool>(
          context: context,
          animationStyle: panelMotion(context),
          builder: (ctx) => _guard(
            AlertDialog(
              insetPadding: const EdgeInsets.symmetric(
                horizontal: 16,
                vertical: 14,
              ),
              scrollable: true,
              title: Text('允许 ${row['title']} 访问项目？'),
              content: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Text(
                    chosen,
                    textDirection: TextDirection.ltr,
                    style: Theme.of(ctx).textTheme.titleMedium,
                  ),
                  const SizedBox(height: 12),
                  const Text(
                    '查看目录、读取和新建文件都需逐次确认。对已有文件的修改需你审核后才能应用。应用进程结束后授权失效。',
                  ),
                ],
              ),
              actions: [
                TextButton(
                  onPressed: () => Navigator.pop(ctx),
                  child: const Text('取消'),
                ),
                FilledButton(
                  onPressed: () => _confirmAccess(ctx),
                  child: const Text('确认授权'),
                ),
              ],
            ),
          ),
        );
        if (!current() || allowed != true) return;
        project = chosen;
      }
      if (revision is! int) throw const FormatException();
      final result = await chat.query('hubExtLocalProject', {
        'program': program,
        'revision': revision,
        'project': project,
      });
      if (result is! Map ||
          result['project'] != project ||
          result['projectRevision'] is! int)
        throw const FormatException();
      if (current()) await _load();
    } catch (_) {
      if (current()) {
        chat.message('项目已变化，请重新选择');
        await _load();
      }
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> _toggle(Wire row, String kind, String mode) async {
    if (busy || switched) return;
    if (mode != 'off') {
      final (action, explanation) = switch (kind) {
        'files' => ('读取共享文件', '仅限豆芽已获准读取的手机共享存储。文件内容可能发给所选模型。'),
        'runtime' => (
          '查询开发工具版本',
          '只可在手机的免 Root 环境查询 Node.js、Python 和 Git。每次都要你确认，版本号会发给所选模型。',
        ),
        _ => ('请求手机协助', '还需在手机控制中选择目标应用并限时授权。每次读屏和点击都由你确认。'),
      };
      final allowed = await showDialog<bool>(
        context: context,
        builder: (context) => _guard(
          AlertDialog(
            scrollable: true,
            insetPadding: const EdgeInsets.symmetric(
              horizontal: 16,
              vertical: 14,
            ),
            title: Text('允许 ${row['title']} $action？'),
            content: Text(explanation),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(context),
                child: const Text('取消'),
              ),
              FilledButton(
                onPressed: () => _confirmAccess(context),
                child: const Text('允许'),
              ),
            ],
          ),
        ),
      );
      if (!mounted || switched || allowed != true || row['program'] != selected)
        return;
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
          ? const Center(child: Text('已切换主机或助手，请重新打开工具权限。'))
          : failed
          ? Center(
              child: TextButton.icon(
                onPressed: () => _load(),
                icon: const Icon(Icons.refresh_rounded),
                label: const Text('权限已变化或暂时不可用，点此刷新'),
              ),
            )
          : items.isEmpty
          ? const Center(child: CircularProgressIndicator())
          : row == null
          ? ListView(
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 28),
              children: [
                _HubGroup('选择助手', [
                  for (final item in items)
                    _HubRow(
                      _agentGlyph(item['program']),
                      item['title'],
                      busy
                          ? null
                          : () => setState(() => selected = item['program']),
                    ),
                ]),
              ],
            )
          : ListView(
              padding: const EdgeInsets.fromLTRB(16, 10, 16, 28),
              children: [
                if (items.length > 3)
                  _HubGroup('授权对象', [
                    _HubRow(
                      _agentGlyph(selected),
                      row['title'],
                      busy ? null : _chooseAgent,
                      end: const Icon(Icons.unfold_more_rounded),
                    ),
                  ])
                else ...[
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
                              : (_) =>
                                    setState(() => selected = item['program']),
                        ),
                    ],
                  ),
                  const SizedBox(height: 18),
                ],
                if (chat.has('localExtensions'))
                  _HubGroup('工作区', [
                    _HubRow(
                      Icons.folder_copy_outlined,
                      '项目文件',
                      busy ? null : () => _project(row),
                      detail: row['project'] as String? ?? '选择一个项目',
                      end: row['project'] == null
                          ? null
                          : TextButton(
                              onPressed: busy
                                  ? null
                                  : () => _project(row, revoke: true),
                              child: const Text('撤销'),
                            ),
                    ),
                    _HubRow(
                      Icons.extension_outlined,
                      'MCP 与技能',
                      busy ? null : () => showExtensions(context, chat),
                    ),
                  ]),
                if (selected == 'GEMINI' ||
                    selected == 'GOOSE' ||
                    selected == 'ANTIGRAVITY')
                  const Padding(
                    padding: EdgeInsets.only(bottom: 12),
                    child: Text('使用豆芽中配置的模型渠道时可接入本机工具。'),
                  ),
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
                  if (row.containsKey('runtime'))
                    _toggleRow(
                      row,
                      'runtime',
                      'confirm',
                      '版本查询',
                      'Node.js、Python、Git，逐次确认',
                      Icons.terminal_rounded,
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
