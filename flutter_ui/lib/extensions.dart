part of 'main.dart';

Future<void> showExtensions(BuildContext context, ChatModel chat) =>
    Navigator.of(
      context,
    ).push<void>(MaterialPageRoute(builder: (_) => _Extensions(chat: chat)));

class _Extensions extends StatefulWidget {
  const _Extensions({required this.chat});
  final ChatModel chat;
  @override
  State<_Extensions> createState() => _ExtensionsState();
}

class _ExtensionsState extends State<_Extensions> {
  ChatModel get chat => widget.chat;
  (String, String, bool, bool) get target =>
      (chat.id, chat.text('host'), chat.has('remote'), chat.has('sshOnly'));
  late final (String, String, bool, bool) origin;
  bool stale = false;
  bool busy = true;
  String? error;
  Wire data = const {};

  @override
  void initState() {
    super.initState();
    // 监听之前固定目标，切换后再切回来也不能提交旧表单。
    origin = target;
    chat.addListener(_observe);
    unawaited(_load());
  }

  void _observe() {
    if (!stale && origin != target) setState(() => stale = true);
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
          chat.message(
            probe['ok'] == true
                ? '连接正常 · ${probe['count']} 个工具 · ${probe['ms']} 毫秒'
                : '连接失败，请检查主机上的服务配置',
          );
          return;
        }
        if (result != true) throw const FormatException();
        chat.message(switch ((method, args['op'])) {
          ('hubExtServer', 'create') => '服务器已添加，启用后生效',
          ('hubExtServer', 'restart') => '已请求重启',
          ('hubExtSkill', 'create') => '技能已创建，重新打开 DSH 会话可加载',
          _ => '设置已更新',
        });
      }
      final snapshot = await chat.query('hubExtList');
      if (!mounted || stale) return;
      data = Wire.from(snapshot as Map);
    } catch (_) {
      if (mounted && !stale)
        error = method == null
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

  Widget _servers() {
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
    child: Scaffold(
      appBar: AppBar(
        title: const Text('MCP 与技能'),
        actions: [
          IconButton(
            tooltip: '刷新扩展',
            onPressed: busy || stale ? null : () => _load(),
            icon: const Icon(Icons.refresh_rounded),
          ),
        ],
        bottom: const TabBar(
          tabs: [
            Tab(text: 'MCP'),
            Tab(text: '技能'),
          ],
        ),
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

class _ExtensionForm extends StatefulWidget {
  const _ExtensionForm({required this.skill, required this.host});
  final bool skill;
  final String host;
  @override
  State<_ExtensionForm> createState() => _ExtensionFormState();
}

class _ExtensionFormState extends State<_ExtensionForm> {
  final form = GlobalKey<FormState>();
  bool http = true;
  String name = '', value = '', details = '';

  String? _validateName(String? raw) {
    final valid = widget.skill
        ? RegExp(r'^[a-z][a-z0-9-]{0,47}$')
        : RegExp(r'^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$');
    if (!valid.hasMatch(raw?.trim() ?? ''))
      return widget.skill ? '用小写字母开头，可含数字和短横线' : '用字母或数字开头，可含点、短横线和下划线';
    return null;
  }

  String? _validateValue(String? raw) {
    final input = raw?.trim() ?? '';
    if (input.isEmpty) return '请填写';
    if (!widget.skill && http) {
      final uri = Uri.tryParse(input);
      if (uri == null ||
          uri.host.isEmpty ||
          uri.userInfo.isNotEmpty ||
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
    return AlertDialog(
      title: Text(skill ? '新建本机技能' : '添加 MCP 服务器'),
      scrollable: true,
      content: Form(
        key: form,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(widget.host, style: Theme.of(context).textTheme.bodySmall),
            const SizedBox(height: 12),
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
              decoration: const InputDecoration(labelText: '名称'),
              validator: _validateName,
              maxLength: skill ? 48 : 64,
              onChanged: (text) => name = text.trim(),
            ),
            TextFormField(
              key: ValueKey(http),
              decoration: InputDecoration(
                labelText: skill
                    ? '说明'
                    : http
                    ? '服务器地址'
                    : '程序路径或命令',
              ),
              maxLength: skill
                  ? 256
                  : http
                  ? 2048
                  : 512,
              autocorrect: false,
              enableSuggestions: false,
              validator: _validateValue,
              onChanged: (text) => value = text.trim(),
            ),
            if (skill || !http)
              TextFormField(
                decoration: InputDecoration(
                  labelText: skill ? '技能指令' : '参数，每行一项',
                ),
                minLines: 3,
                maxLines: 8,
                maxLength: skill ? 16000 : 4096,
                autocorrect: false,
                enableSuggestions: false,
                validator: (text) =>
                    skill && (text?.trim().isEmpty ?? true) ? '请填写技能指令' : null,
                onChanged: (text) => details = text,
              ),
            Text(
              skill ? '请勿在技能中写入密钥。' : '添加后默认停用。请勿填入令牌或密钥。',
              style: Theme.of(context).textTheme.bodySmall,
            ),
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('取消'),
        ),
        FilledButton(
          onPressed: () {
            if (!(form.currentState?.validate() ?? false)) return;
            Navigator.pop(context, <String, dynamic>{
              'name': name,
              if (skill) ...{
                'description': value,
                'body': details,
              } else ...{
                'http': http,
                if (http)
                  'url': value
                else ...{
                  'command': value,
                  'args': const LineSplitter()
                      .convert(details)
                      .where((s) => s.isNotEmpty)
                      .toList(),
                },
              },
            });
          },
          child: Text(skill ? '创建' : '添加'),
        ),
      ],
    );
  }
}
