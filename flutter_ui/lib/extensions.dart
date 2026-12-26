part of 'main.dart';

Future<void> showExtensions(BuildContext context, ChatModel chat) =>
    Navigator.of(
      context,
    ).push<void>(MaterialPageRoute(builder: (_) => _Extensions(chat: chat)));

class _Extensions extends StatefulWidget {
  const _Extensions({required this.chat, this.dsh = false});
  final bool dsh;
  final ChatModel chat;
  @override
  State<_Extensions> createState() => _ExtensionsState();
}

class _ExtensionsState extends State<_Extensions> {
  ChatModel get chat => widget.chat;
  (String, String, bool, bool) get target =>
      (chat.id, chat.text('host'), chat.has('remote'), chat.has('sshOnly'));
  late final (String, String, bool, bool) origin;
  bool get localAvailable =>
      chat.has('localExtensions') &&
      !chat.has('remote') &&
      !chat.has('sshOnly') &&
      !chat.has('relayOnly');
  late final bool local;
  late final String program;
  bool dshMenu = false;
  final probes = <String, String>{};
  bool stale = false;
  bool busy = true;
  String? error;
  Wire data = const {};

  @override
  void initState() {
    super.initState();
    // 监听之前固定目标，切换后再切回来也不能提交旧表单。
    origin = target;
    local = localAvailable && !widget.dsh;
    program = chat.text('program');
    dshMenu = local && chat.has('localDshExtensions');
    chat.addListener(_observe);
    unawaited(_load());
  }

  void _observe() {
    if (stale) return;
    if (origin != target ||
        (local && (!localAvailable || chat.text('program') != program)) ||
        (widget.dsh && (!localAvailable || !chat.has('localDshExtensions')))) {
      setState(() => stale = true);
    } else if (local && dshMenu != chat.has('localDshExtensions')) {
      setState(() => dshMenu = chat.has('localDshExtensions'));
    }
  }

  @override
  void dispose() {
    chat.removeListener(_observe);
    super.dispose();
  }

  Future<void> _load([String? method, Wire args = const {}]) async {
    if (!mounted || stale) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      if (method != null) {
        final result = await chat.query(method, args);
        if (!mounted || stale) return;
        if (args['op'] == 'probe') {
          final probe = Wire.from(result as Map);
          if (local) {
            if (probe['issue'] == 'selection') {
              data = {
                ...data,
                'ready': false,
                'httpReady': false,
                'probeIssue': 'selection',
              };
            }
            probes[args['name'] as String] = probe['ok'] == true
                ? '连接正常 · ${probe['count']} 个工具 · ${probe['ms']} 毫秒'
                : probe['issue'] == 'maintenance'
                ? '请等本机安装、更新或登录结束后重试。'
                : probe['issue'] == 'project'
                ? '请在「运行环境」中重新选择或取消项目映射'
                : probe['issue'] == 'selection'
                ? '请在「运行环境」中确认运行方式'
                : '连接失败，请检查服务配置';
            return;
          }
          chat.message(
            probe['ok'] == true
                ? '连接正常 · ${probe['count']} 个工具 · ${probe['ms']} 毫秒'
                : '连接失败，请检查主机上的服务配置',
          );
          return;
        }
        if (result != true) throw const FormatException();
        if (!local)
          chat.message(switch ((method, args['op'])) {
            ('hubExtServer', 'create') => '服务器已添加，启用后生效',
            ('hubExtServer', 'restart') => '已请求重启',
            ('hubExtSkill', 'create') => '技能已创建，重新打开 DSH 会话可加载',
            _ => '设置已更新',
          });
      }
      final snapshot = await chat.query(
        local ? 'hubExtLocalList' : 'hubExtList',
      );
      if (!mounted || stale) return;
      final next = Wire.from(snapshot as Map);
      if (local) {
        if (next['revision'] is! int ||
            next['agents'] is! List ||
            next['servers'] is! List ||
            next['skills'] is! List)
          throw const FormatException();
        if (next['revision'] != data['revision']) probes.clear();
      }
      data = next;
    } catch (_) {
      if (mounted && !stale)
        error = local
            ? '本机扩展暂不可用或已变化，请刷新'
            : method == null
            ? '加载失败，请检查主机连接'
            : method == 'hubExtSkill'
            ? '操作未完成，请检查同名技能或文件变化'
            : '操作未完成，请刷新并检查主机配置';
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> _add({required bool skill}) async {
    if (busy || stale) return;
    final revision = data['revision'];
    final input = await showDialog<Wire>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (_) => _ExtensionForm(skill: skill, host: _hostLabel(chat)),
    );
    if (!mounted || stale || busy || input == null) return;
    await _load(skill ? 'hubExtSkill' : 'hubExtServer', {
      'op': 'create',
      if (!skill) 'revision': revision,
      ...input,
    });
  }

  Future<void> _edit(
    String op,
    String name, {
    bool? enabled,
    bool skill = false,
  }) async {
    if (busy || stale) return;
    final revision = data['revision'];
    final label = switch (op) {
      'remove' => '删除',
      'probe' => '检测连接',
      'restart' => '重启',
      _ => enabled == true ? '启用' : '停用',
    };
    final confirmed = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: Text('$label「$name」？'),
        content: Text(
          skill
              ? '将删除这台手机上由豆芽创建的技能，无法恢复。'
              : op == 'remove'
              ? '将从「${_hostLabel(chat)}」移除这项 MCP 配置。'
              : enabled == false
              ? '在「${_hostLabel(chat)}」上停用此服务器。'
              : '「${_hostLabel(chat)}」可能启动本地命令或连接网络。请确认信任此服务器。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text('确认$label'),
          ),
        ],
      ),
    );
    if (!mounted || stale || busy || confirmed != true) return;
    await _load(skill ? 'hubExtSkill' : 'hubExtServer', {
      'op': op,
      'name': name,
      if (!skill) 'revision': revision,
      if (enabled != null) 'enabled': enabled,
    });
  }

  String _localMethod(bool skill) =>
      skill ? 'hubExtLocalSkill' : 'hubExtLocalServer';
  List<Wire> get _agents => records(data['agents']);
  List<String> _grants(Wire item) => [
    for (final agent in _agents)
      if ((item['agents'] as List?)?.contains(agent['program']) == true)
        agent['program'] as String,
  ];

  Future<void> _createLocal(bool skill) async {
    final revision = data['revision'];
    await Navigator.of(context).push<bool>(
      MaterialPageRoute(
        builder: (_) => _ExtensionForm(
          host: '本机',
          skill: skill,
          agents: _agents,
          taken: {
            for (final row in records(data[skill ? 'skills' : 'servers']))
              (row['name'] as String).toLowerCase(),
          },
          submit: (input) async {
            if (!mounted || stale || busy) return false;
            final ok = await chat.query(_localMethod(skill), {
              'op': 'create',
              'revision': revision,
              ...input,
            });
            if (!mounted || stale || ok != true) return false;
            unawaited(_load());
            return true;
          },
        ),
      ),
    );
  }

  Future<void> _access(Wire item, bool skill, {bool enable = false}) async {
    if (busy || stale) return;
    final name = item['name'] as String;
    final revision = data['revision'];
    final initial = _grants(item);
    final chosen = initial.toSet();
    final values = await showModalBottomSheet<List<String>>(
      context: context,
      useSafeArea: true,
      isScrollControlled: true,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, update) => SafeArea(
          top: false,
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(20, 0, 20, 20),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(name, style: Theme.of(ctx).textTheme.titleLarge),
                const SizedBox(height: 16),
                _ExtensionAgents(_agents, chosen, () => update(() {})),
                const SizedBox(height: 18),
                FilledButton(
                  onPressed: enable && chosen.isEmpty
                      ? null
                      : () => Navigator.pop(ctx, chosen.toList()),
                  child: Text(enable ? '授权并启用' : '保存'),
                ),
              ],
            ),
          ),
        ),
      ),
    );
    if (!mounted || stale || busy || values == null) return;
    if (initial.length == chosen.length && chosen.containsAll(initial)) return;
    await _load(_localMethod(skill), {
      'op': 'access',
      'name': name,
      'revision': revision,
      'agents': values,
    });
    if (!enable || !mounted || stale || error != null) return;
    // 授权和启用为两次独立写入，仅在读到本人刚确认的清单时继续。
    if (revision is! int || data['revision'] != revision + 1) {
      chat.message('设置已变化，请核对后再启用');
      return;
    }
    final updated = records(
      data[skill ? 'skills' : 'servers'],
    ).where((e) => e['name'] == name).firstOrNull;
    if (updated == null || updated['enabled'] == true) return;
    final actual = _grants(updated);
    if (actual.length != chosen.length || !chosen.containsAll(actual)) return;
    await _load(_localMethod(skill), {
      'op': 'enabled',
      'name': name,
      'enabled': true,
      'revision': data['revision'],
    });
  }

  Future<void> _toggle(Wire item, bool skill) async {
    if (busy || stale) return;
    final enabled = item['enabled'] != true;
    if (enabled && _grants(item).isEmpty) {
      await _access(item, skill, enable: true);
      return;
    }
    await _load(_localMethod(skill), {
      'op': 'enabled',
      'name': item['name'],
      'enabled': enabled,
      'revision': data['revision'],
    });
  }

  bool _canProbe(Wire item) =>
      data['ready'] == true ||
      (item['http'] == true && data['httpReady'] == true);

  Future<void> _confirmLocal(Wire item, bool skill, String op) async {
    final name = item['name'] as String;
    if (busy || stale) return;
    final probe = op == 'probe';
    if (probe && (skill || !_canProbe(item))) return;
    final revision = data['revision'];
    final ok = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: Text(probe ? '检测「$name」？' : '删除「$name」？'),
        content: Text(
          probe
              ? item['http'] == true
                    ? '将连接已保存的地址，读取工具列表。'
                    : '将在本机启动命令，读取工具列表。请确认你信任此服务。'
              : skill
              ? '将从本机删除技能及指令，无法恢复。'
              : '将移除本机配置，所有助手都不能再调用此服务。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: Text(probe ? '确认检测' : '确认删除'),
          ),
        ],
      ),
    );
    if (!mounted || busy || stale || ok != true) return;
    await _load(_localMethod(skill), {
      'op': op,
      'name': name,
      'revision': revision,
    });
  }

  Future<void> _preview(Wire item) async {
    if (busy || stale) return;
    final name = item['name'] as String;
    final args = {'op': 'read', 'name': name, 'revision': data['revision']};
    bool canInsert() =>
        chat.id.isNotEmpty &&
        item['enabled'] == true &&
        _grants(item).contains(chat.text('program'));
    Future<String> read() async {
      final reply = await chat.query(_localMethod(true), args);
      final body = reply['body'] as String;
      if (body.trim().isEmpty || utf8.encode(body).length > 16384)
        throw const FormatException();
      return body;
    }

    setState(() => busy = true);
    try {
      final body = await read();
      if (!mounted || stale) return;
      setState(() => busy = false);
      final insert = await showDialog<bool>(
        context: context,
        animationStyle: panelMotion(context),
        builder: (ctx) => AlertDialog(
          title: Text(name),
          scrollable: true,
          content: SelectableText(body),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('关闭'),
            ),
            if (canInsert())
              FilledButton(
                onPressed: () => Navigator.pop(ctx, true),
                child: const Text('插入草稿'),
              ),
          ],
        ),
      );
      if (!mounted || stale || insert != true || !canInsert()) return;
      // 预览期间可能发生撤权或替换，插入前再次核对同一修订和正文。
      setState(() => busy = true);
      if (await read() != body) throw const FormatException();
      if (!mounted || stale || !canInsert()) return;
      final draft = chat.input.text;
      final value = draft.isEmpty || draft.endsWith('\n') ? body : '\n$body';
      if (draft.length + value.length > ChatModel.maxLength) {
        chat.message('草稿过长，请先精简内容');
        return;
      }
      chat.insert(value, draft.length, draft.length);
      chat.navigator.currentState?.popUntil((route) => route.isFirst);
    } catch (_) {
      if (mounted && !stale) error = '技能已变化或暂时不可用，请刷新';
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  bool get _compact =>
      MediaQuery.sizeOf(context).width /
          MediaQuery.textScalerOf(context).scale(16) <
      21;

  Widget _localRow(Wire item, bool skill) {
    final name = item['name'] as String;
    final on = item['enabled'] == true;
    final grants = _grants(item);
    final labels = [
      for (final a in _agents)
        if (grants.contains(a['program'])) a['title'] as String,
    ];
    final scope = switch (labels.length) {
      0 => '未分配助手',
      1 => labels.single,
      _ => '${labels.length} 个助手',
    };
    final network = item['http'] == true;
    final transport = network ? 'HTTP' : '命令';
    final detail = skill
        ? '$scope\n${item['description']}'
        : probes[name] != null
        ? '${probes[name]}\n$transport · $scope'
        : '$transport · $scope';
    final tap = busy
        ? null
        : () => skill ? _preview(item) : _access(item, skill);
    final toggle = Tooltip(
      message: '${on ? '停用' : '启用'} $name',
      child: Switch.adaptive(
        value: on,
        onChanged: busy ? null : (_) => _toggle(item, skill),
      ),
    );
    final menu = PopupMenuButton<String>(
      tooltip: '管理 $name',
      enabled: !busy,
      onSelected: (op) => op == 'access'
          ? _access(item, skill)
          : _confirmLocal(item, skill, op),
      itemBuilder: (_) => [
        const PopupMenuItem(value: 'access', child: Text('分配助手')),
        if (!skill)
          PopupMenuItem(
            value: 'probe',
            enabled: _canProbe(item),
            child: Text(
              _canProbe(item)
                  ? '检测连接'
                  : data['probeIssue'] == 'selection'
                  ? '确认运行方式后可检测'
                  : data['httpReady'] == true
                  ? '修复 npm 后可检测'
                  : '运行环境就绪后可检测',
            ),
          ),
        const PopupMenuItem(value: 'remove', child: Text('删除')),
      ],
    );
    if (_compact) {
      final theme = Theme.of(context);
      return Pressable(
        enabled: tap != null,
        child: InkWell(
          onTap: tap,
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 4, 10, 10),
            child: Column(
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        name,
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.titleMedium,
                      ),
                    ),
                    menu,
                  ],
                ),
                Row(
                  children: [
                    Expanded(
                      child: Text(
                        detail,
                        maxLines: 4,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.bodySmall,
                      ),
                    ),
                    const SizedBox(width: 8),
                    toggle,
                  ],
                ),
              ],
            ),
          ),
        ),
      );
    }
    return _HubRow(
      skill
          ? Icons.bolt_rounded
          : network
          ? Icons.language_rounded
          : Icons.terminal_rounded,
      name,
      tap,
      detail: detail,
      singleLine: true,
      end: Row(mainAxisSize: MainAxisSize.min, children: [toggle, menu]),
    );
  }

  Widget _localList(bool skill) {
    final key = skill ? 'skills' : 'servers';
    final entries = records(data[key]);
    if (data['revision'] == null) return const SizedBox.shrink();
    final count = entries.where((e) => e['enabled'] == true).length;
    return SafeArea(
      top: false,
      child: ListView(
        key: PageStorageKey('local-$key'),
        padding: const EdgeInsets.fromLTRB(16, 16, 16, 28),
        children: [
          if (entries.isEmpty)
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 32, 12, 20),
              child: Text(
                skill ? '把常用指令保存为技能，按需分配给助手。' : '添加网络服务或本地命令，选择可调用的助手。',
                textAlign: TextAlign.center,
                style: Theme.of(context).textTheme.bodyMedium,
              ),
            ),
          FilledButton.icon(
            onPressed: busy ? null : () => _createLocal(skill),
            icon: const Icon(Icons.add_rounded),
            label: Text(skill ? '新建技能' : '添加 MCP 服务器'),
          ),
          const SizedBox(height: 18),
          if (entries.isNotEmpty)
            _HubGroup('本机 · 已启用 $count / ${entries.length}', [
              for (final item in entries) _localRow(item, skill),
            ]),
          if (!skill && data['ready'] != true)
            Text(
              data['httpReady'] == true
                  ? '网络服务可以检测。检测本地命令前，请在「运行环境」中点「检查并修复环境」。'
                  : '可以先保存，运行环境就绪后再检测和调用。',
              style: Theme.of(context).textTheme.bodySmall,
              textAlign: TextAlign.center,
            ),
        ],
      ),
    );
  }

  Widget _servers() {
    if (local) return _localList(false);
    final list = records(data['servers']);
    final writable = data['writable'] == true;
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        if (writable)
          FilledButton.icon(
            onPressed: busy ? null : () => _add(skill: false),
            icon: const Icon(Icons.add),
            label: const Text('添加 MCP 服务器'),
          ),
        if (!busy && data['servers'] == null)
          const Text('当前主机未提供 MCP 设置，请检查 DSH 连接和插件。')
        else if (!busy && list.isEmpty)
          const Padding(
            padding: EdgeInsets.only(top: 20),
            child: Text('当前主机暂无服务器', textAlign: TextAlign.center),
          )
        else if (list.isNotEmpty)
          _HubGroup(_hostLabel(chat), [
            for (final row in list) _server(row, writable),
          ]),
      ],
    );
  }

  Widget _server(Wire row, bool writable) {
    final name = row['name'] as String;
    final enabled = row['enabled'] == true;
    final transport = row['http'] == true ? 'HTTP' : '本地命令';
    return _HubRow(
      Icons.dns_outlined,
      name,
      null,
      detail: '$transport · ${enabled ? '已启用' : '已停用'}',
      end: PopupMenuButton<String>(
        tooltip: '管理 $name',
        enabled: !busy && row['editable'] == true,
        onSelected: (op) =>
            _edit(op, name, enabled: op == 'enabled' ? !enabled : null),
        itemBuilder: (_) => [
          const PopupMenuItem(value: 'probe', child: Text('检测连接')),
          if (enabled) const PopupMenuItem(value: 'restart', child: Text('重启')),
          if (writable)
            PopupMenuItem(value: 'enabled', child: Text(enabled ? '停用' : '启用')),
          if (writable && row['own'] == true)
            const PopupMenuItem(value: 'remove', child: Text('删除')),
        ],
      ),
    );
  }

  Widget _skills() {
    if (this.local) return _localList(true);
    final list = records(data['skills']);
    final own = (data['managed'] as List?)?.whereType<String>().toList();
    final local = !chat.has('remote') && !chat.has('sshOnly');
    final canUse = chat.id.isNotEmpty && !chat.has('cli') && chat.has('online');
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        if (local && own != null) ...[
          FilledButton.icon(
            onPressed: busy ? null : () => _add(skill: true),
            icon: const Icon(Icons.add),
            label: const Text('新建本机技能'),
          ),
          if (own.isNotEmpty)
            _HubGroup('豆芽创建', [
              for (final name in own)
                _HubRow(
                  Icons.description_outlined,
                  name,
                  null,
                  end: IconButton(
                    tooltip: '删除技能 $name',
                    icon: const Icon(Icons.delete_outline_rounded),
                    onPressed: busy
                        ? null
                        : () => _edit('remove', name, skill: true),
                  ),
                ),
            ]),
        ],
        if (!local) const Text('远程技能由所在主机管理。'),
        if (!busy && data['skills'] == null)
          const Padding(
            padding: EdgeInsets.symmetric(vertical: 16),
            child: Text('打开 DSH 对话后可查看可用技能。'),
          )
        else if (!busy && list.isEmpty)
          const Padding(
            padding: EdgeInsets.symmetric(vertical: 16),
            child: Text('当前对话暂无可用技能。'),
          )
        else if (list.isNotEmpty)
          _HubGroup('DSH 可用技能', [
            for (final row in list)
              _HubRow(
                Icons.bolt_outlined,
                '/${row['name']}',
                !canUse ||
                        busy ||
                        !RegExp(
                          r'^[a-zA-Z0-9_.:-]{1,128}$',
                        ).hasMatch(row['name'])
                    ? null
                    : () {
                        if (stale) return;
                        chat.insert('/${row['name']} ');
                        chat.navigator.currentState?.popUntil(
                          (route) => route.isFirst,
                        );
                      },
                detail: row['description'],
                end: canUse ? const Icon(Icons.edit_note_outlined) : null,
              ),
          ]),
      ],
    );
  }

  @override
  Widget build(BuildContext context) => DefaultTabController(
    length: 2,
    animationDuration: MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 220),
    child: StudioToolPage(
      title: Text(widget.dsh ? 'DSH 专属扩展' : 'MCP 与技能'),
      actions: [
        if (!dshMenu || !_compact)
          IconButton(
            tooltip: '刷新扩展',
            onPressed: busy || stale ? null : () => _load(),
            icon: const Icon(Icons.refresh_rounded),
          ),
        if (dshMenu)
          PopupMenuButton<String>(
            tooltip: '更多扩展',
            enabled: !busy && !stale,
            itemBuilder: (_) => [
              if (_compact)
                const PopupMenuItem(value: 'refresh', child: Text('刷新扩展')),
              const PopupMenuItem(value: 'dsh', child: Text('DSH 专属扩展')),
            ],
            onSelected: (key) {
              if (!mounted || stale || !dshMenu) return;
              if (key == 'refresh') {
                unawaited(_load());
                return;
              }
              _pushHub(context, _Extensions(chat: chat, dsh: true));
            },
          ),
      ],
      bottom: const TabBar(
        tabs: [
          Tab(text: 'MCP'),
          Tab(text: '技能'),
        ],
      ),
      body: stale
          ? const Center(child: Text('主机或会话已切换，请重新进入。'))
          : Column(
              children: [
                SizedBox(
                  height: 2,
                  child: busy ? const LinearProgressIndicator() : null,
                ),
                Expanded(
                  child: error != null
                      ? Center(
                          child: SingleChildScrollView(
                            padding: const EdgeInsets.all(16),
                            child: Column(
                              children: [
                                Text(error!),
                                TextButton(
                                  onPressed: () => _load(),
                                  child: const Text('刷新'),
                                ),
                              ],
                            ),
                          ),
                        )
                      : TabBarView(children: [_servers(), _skills()]),
                ),
              ],
            ),
    ),
  );
}

class _ExtensionAgents extends StatelessWidget {
  const _ExtensionAgents(
    this.agents,
    this.selected,
    this.update, {
    this.creating = false,
  });
  final List<Wire> agents;
  final Set<String> selected;
  final VoidCallback update;
  final bool creating;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text('可用助手', style: theme.textTheme.titleSmall),
        const SizedBox(height: 8),
        Wrap(
          spacing: 8,
          runSpacing: 4,
          children: [
            for (final agent in agents)
              FilterChip(
                label: Text(
                  agent['title'],
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
                showCheckmark: false,
                avatar: Icon(
                  selected.contains(agent['program'])
                      ? Icons.check_rounded
                      : _agentGlyph(agent['program']),
                  size: 18,
                ),
                selected: selected.contains(agent['program']),
                onSelected: (on) {
                  if (on) {
                    selected.add(agent['program']);
                  } else {
                    selected.remove(agent['program']);
                  }
                  update();
                },
              ),
          ],
        ),
        const SizedBox(height: 8),
        Text(
          creating ? '选中后启用，留空则仅保存。' : '取消所有授权将停用此项。',
          style: theme.textTheme.bodySmall,
        ),
      ],
    );
  }
}

class _ExtensionForm extends StatefulWidget {
  const _ExtensionForm({
    required this.skill,
    required this.host,
    this.agents = const [],
    this.taken = const {},
    this.submit,
  });
  final List<Wire> agents;
  final Set<String> taken;
  final Future<bool> Function(Wire input)? submit;
  final bool skill;
  final String host;
  @override
  State<_ExtensionForm> createState() => _ExtensionFormState();
}

class _ExtensionFormState extends State<_ExtensionForm> {
  final form = GlobalKey<FormState>();
  bool http = true;
  String name = '', value = '', details = '';

  final selected = <String>{};
  bool saving = false;
  bool get local => widget.submit != null;
  String? error;

  Future<void> _submit() async {
    if (saving || !(form.currentState?.validate() ?? false)) return;
    final input = <String, dynamic>{
      'name': name,
      if (local) 'agents': selected.toList(),
      if (widget.skill) ...{
        'description': value,
        'body': details,
      } else ...{
        'http': http,
        if (http)
          'url': value
        else ...{
          'command': value,
          'args': _arguments(details),
        },
      },
    };
    if (!local) {
      Navigator.pop(context, input);
      return;
    }
    FocusManager.instance.primaryFocus?.unfocus();
    setState(() {
      saving = true;
      error = null;
    });
    bool ok = false;
    try {
      ok = await widget.submit!(input);
    } catch (_) {}
    if (!mounted || ModalRoute.of(context)?.isCurrent != true) return;
    if (ok) {
      Navigator.pop(context, true);
      return;
    }
    setState(() {
      saving = false;
      error = '未能保存，请检查名称、内容或返回刷新。';
    });
  }

  List<String> _arguments(String input) => const LineSplitter()
      .convert(input)
      .where((s) => local ? s.trim().isNotEmpty : s.isNotEmpty)
      .toList();

  String? _validateDetails(String? raw) {
    final body = raw ?? '';
    if (widget.skill && body.trim().isEmpty) return '请填写技能指令';
    if (!local) return null;
    if (body.contains('\u0000')) return '包含无效字符';
    if (widget.skill) {
      if (utf8.encode(body).length > 16384) return '正文不能超过 16 KiB';
    } else {
      final params = _arguments(body);
      if (params.length > 64) return '最多可填 64 个参数';
      int total = 0;
      for (final param in params) {
        final size = utf8.encode(param).length;
        if (size > 4096) return '每项参数最多 4 KiB';
        total += size;
      }
      if (total > 32768) return '参数总长不能超过 32 KiB';
    }
    return null;
  }

  String? _validateName(String? raw) {
    final key = raw?.trim().toLowerCase() ?? '';
    if (local && const {'constructor', 'prototype', '__proto__'}.contains(key))
      return '请换一个名称';
    if (local && widget.taken.contains(key)) return '名称已存在';
    final valid = widget.skill && !local
        ? RegExp(r'^[a-z][a-z0-9-]{0,47}$')
        : RegExp(r'^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$');
    if (!valid.hasMatch(raw?.trim() ?? ''))
      return widget.skill && !local
          ? '用小写字母开头，可含数字和短横线'
          : '用字母或数字开头，可含点、短横线和下划线';
    return null;
  }

  String? _validateValue(String? raw) {
    final input = raw?.trim() ?? '';
    if (input.isEmpty) return '请填写';
    if (local) {
      if (widget.skill) {
        if (input.length > 256 ||
            RegExp(r'[\x00-\x1f\x7f-\x9f]').hasMatch(input))
          return '请填写 256 字以内的单行说明';
      } else if (!http &&
          (!RegExp(r'^[a-zA-Z0-9_+/.-]{1,2048}$').hasMatch(input) ||
              input.split('/').contains('..'))) {
        return '仅填程序或路径，参数请另起一行';
      } else if (utf8.encode(input).length > 2048) {
        return '地址或命令不能超过 2 KiB';
      }
    }
    if (!widget.skill && http) {
      final uri = Uri.tryParse(input);
      if (uri == null ||
          uri.host.isEmpty ||
          (local &&
              (RegExp(
                    r'^https?://[^/]*@',
                    caseSensitive: false,
                  ).hasMatch(input) ||
                  uri.hasPort && (uri.port < 1 || uri.port > 65535))) ||
          uri.userInfo.isNotEmpty ||
          (local &&
              (RegExp(r'\s|\\').hasMatch(input) ||
                  uri.authority.contains('@'))) ||
          uri.hasFragment ||
          uri.hasQuery ||
          !(uri.scheme == 'https' ||
              (uri.scheme == 'http' &&
                  const {
                    'localhost',
                    '127.0.0.1',
                    '::1',
                  }.contains(uri.host)))) {
        return '请填写无凭据的 HTTPS 地址或本地回环地址';
      }
    }
    return null;
  }

  @override
  Widget build(BuildContext context) {
    final skill = widget.skill;
    final content = Form(
      key: form,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (!local) ...[
            Text(widget.host, style: Theme.of(context).textTheme.bodySmall),
            const SizedBox(height: 12),
          ],
          if (!skill) ...[
            Wrap(
              spacing: 8,
              children: [
                for (final mode in [true, false])
                  ChoiceChip(
                    label: Text(mode ? 'HTTP' : '命令'),
                    selected: http == mode,
                    onSelected: (_) {
                      if (mode != http)
                        setState(() {
                          http = mode;
                          value = '';
                          details = '';
                        });
                    },
                  ),
              ],
            ),
            const SizedBox(height: 12),
          ],
          TextFormField(
            decoration: InputDecoration(
              labelText: '名称',
              counterText: local ? '' : null,
            ),
            validator: _validateName,
            maxLength: skill && !local ? 48 : 64,
            onChanged: (text) => name = text.trim(),
          ),
          if (local) const SizedBox(height: 16),
          TextFormField(
            key: ValueKey(http),
            decoration: InputDecoration(
              counterText: local ? '' : null,
              labelText: skill
                  ? '说明'
                  : http
                  ? '服务器地址'
                  : '程序路径或命令',
            ),
            maxLength: skill
                ? 256
                : http || local
                ? 2048
                : 512,
            autocorrect: false,
            enableSuggestions: false,
            validator: _validateValue,
            onChanged: (text) => value = text.trim(),
          ),
          if (local) const SizedBox(height: 16),
          if (skill || !http)
            TextFormField(
              decoration: InputDecoration(
                labelText: skill ? '技能指令' : '参数，每行一项',
              ),
              minLines: 3,
              maxLines: 8,
              maxLength: local
                  ? null
                  : skill
                  ? 16000
                  : 4096,
              autocorrect: false,
              enableSuggestions: false,
              validator: _validateDetails,
              onChanged: (text) => details = text,
            ),
          if (local && (skill || !http)) const SizedBox(height: 8),
          Text(
            skill
                ? '请勿在技能中写入密钥。'
                : local
                ? '仅添加可信服务，勿填密钥。'
                : '添加后默认停用。请勿填入令牌或密钥。',
            style: Theme.of(context).textTheme.bodySmall,
          ),
          if (local) ...[
            const SizedBox(height: 18),
            _ExtensionAgents(
              widget.agents,
              selected,
              () => setState(() {}),
              creating: true,
            ),
          ],
        ],
      ),
    );

    final save = FilledButton(
      onPressed: saving ? null : _submit,
      child: Text(skill ? '创建' : '添加'),
    );
    if (!local) {
      return AlertDialog(
        title: Text(skill ? '新建本机技能' : '添加 MCP 服务器'),
        scrollable: true,
        content: content,
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          save,
        ],
      );
    }
    return StudioToolPage(
      title: Text(skill ? '新建技能' : '添加 MCP'),
      actions: [
        Padding(
          padding: const EdgeInsetsDirectional.only(end: 12),
          child: save,
        ),
      ],
      body: SafeArea(
        top: false,
        child: Column(
          children: [
            SizedBox(
              height: 2,
              child: saving ? const LinearProgressIndicator() : null,
            ),
            if (error != null)
              Padding(
                padding: const EdgeInsets.all(12),
                child: Text(
                  error!,
                  style: TextStyle(color: Theme.of(context).colorScheme.error),
                ),
              ),
            Expanded(
              child: SingleChildScrollView(
                keyboardDismissBehavior:
                    ScrollViewKeyboardDismissBehavior.onDrag,
                padding: const EdgeInsets.fromLTRB(20, 14, 20, 32),
                child: Center(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 640),
                    child: AbsorbPointer(absorbing: saving, child: content),
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
