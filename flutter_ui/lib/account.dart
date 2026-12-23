part of 'main.dart';

Future<void> showAccounts(BuildContext context, ChatModel chat) =>
    _pushHub(context, _Accounts(chat));

const _channelNames = <String, String>{
  'openai': 'OpenAI 兼容',
  'magpie': 'Magpie 多协议网关',
  'anthropic': 'Anthropic',
  'google': 'Google Gemini',
  'deepseek': 'DeepSeek',
  'openrouter': 'OpenRouter',
  'groq': 'Groq',
  'mistral': 'Mistral',
};

class _Accounts extends StatefulWidget {
  const _Accounts(this.chat);
  final ChatModel chat;
  @override
  State<_Accounts> createState() => _AccountsState();
}

class _AccountsState extends State<_Accounts> {
  ChatModel get chat => widget.chat;
  int _view = 0;
  Wire? data;
  String? error;
  bool working = false;
  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final result = Wire.from(await chat.query('hubProfiles') as Map);
      if (mounted)
        setState(() {
          data = result;
          error = null;
        });
    } on PlatformException {
      if (mounted) setState(() => error = '读取失败，请解锁设备后重试');
    }
  }

  Future<void> _edit([Wire? profile]) async {
    if (data == null || working) return;
    final saved = await Navigator.of(context).push<bool>(
      MaterialPageRoute(builder: (_) => _ProfileEditor(chat, data!, profile)),
    );
    if (mounted && saved == true) await _load();
  }

  Future<void> _login() async {
    if (!chat.has('installed')) {
      chat.message('请先在本机引擎里准备 DSH 和终端组件');
      return;
    }
    final result = await showModalBottomSheet<(String, String)>(
      context: context,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (context) => ListView(
        shrinkWrap: true,
        children: [
          const ListTile(
            title: Text('本机 CLI 登录'),
            subtitle: Text('先安装对应的 Agent，再打开它的登录终端。退出页面会结束登录进程。'),
          ),
          for (final (id, label, _, _) in _agentPrograms)
            if (id != 'CODEX' && id != 'CUSTOM')
              _HubRow(
                Icons.terminal_rounded,
                label,
                () => Navigator.pop(context, (id, label)),
                detail: switch (id) {
                  'GEMINI' || 'QWEN' => '在终端中输入 /auth',
                  'PI' => '在终端中输入 /login',
                  _ => null,
                },
              ),
        ],
      ),
    );
    if (!mounted || result == null || chat.has('remote')) return;
    await _pushHub(
      context,
      LoginTerminal(program: result.$1, label: result.$2),
    );
  }

  Future<void> _change(String method, Wire row) async {
    if (working) return;
    final remove = method == 'hubDelete';
    final sync = method == 'hubApplyDsh';
    final approved = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(
          remove
              ? '删除渠道？'
              : sync
              ? '应用到本机 DSH？'
              : '从本机 DSH 移除？',
        ),
        content: Text(
          remove
              ? '已启动的 CLI 将在结束会话后停止使用这份配置。'
              : sync
              ? '将「${row['name']}」的地址、模型和凭据写入本机 DSH，并切换当前 DSH 对话的模型。'
              : '移除这条渠道及关联凭据。可在豆芽中继续使用。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: Text(
              remove
                  ? '删除'
                  : sync
                  ? '应用'
                  : '移除',
            ),
          ),
        ],
      ),
    );
    if (!mounted || approved != true) return;
    setState(() => working = true);
    try {
      final ok = await chat.tryAction(method, {'profileId': row['id']});
      if (!mounted) return;
      await _load();
      if (ok && mounted)
        chat.message(
          remove
              ? '已删除'
              : sync
              ? '已同步到本机 DSH'
              : '已从 DSH 移除',
        );
    } finally {
      if (mounted) setState(() => working = false);
    }
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      final rows = records(data?['profiles']);
      final remote = chat.has('remote');
      final online = chat.has('online') && !remote;
      final enabled = data != null && !working;
      return Scaffold(
        appBar: AppBar(
          title: const Text('账号与模型'),
          actions: [
            IconButton(
              tooltip: '添加渠道',
              onPressed: enabled ? () => _edit() : null,
              icon: const Icon(Icons.add_rounded),
            ),
          ],
        ),
        body: ListView(
          padding: const EdgeInsets.all(16),
          children: [
            if (working) const LinearProgressIndicator(),
            _HubGroup('账号', [
              _HubRow(
                Icons.vpn_key_outlined,
                '填写 API Key',
                enabled ? () => _edit() : null,
                detail: '添加模型渠道或自定义 API 地址',
              ),
              if (!remote) _DeepSeekLogin(chat, online, key: ValueKey(online)),
              if (!remote)
                _HubRow(
                  Icons.account_circle_outlined,
                  '登录 ChatGPT / Codex',
                  () => showCodexLogin(context, chat),
                  detail: switch (chat.text('codexLogin')) {
                    'pending' => '正在等待授权',
                    'success' => '已登录 ChatGPT',
                    _ => '在手机上使用设备码登录',
                  },
                ),
              if (!remote)
                _HubRow(
                  Icons.login_rounded,
                  '其他 CLI 登录',
                  _login,
                  detail: '在本机打开官方授权流程',
                ),
              _HubRow(
                Icons.smart_toy_outlined,
                'Agent 管理',
                () => chooseAgent(context, chat),
                detail: remote ? '当前仅在远程主机上安装与检测' : '安装、检测和选择 CLI',
              ),
            ]),
            if (remote)
              const Padding(
                padding: EdgeInsets.only(bottom: 16),
                child: Text('以下配置仅用于本机，不会传给远程主机。'),
              ),
            if (error != null)
              _HubRow(Icons.refresh_rounded, error!, _load)
            else if (data == null)
              const Center(child: CircularProgressIndicator())
            else ...[
              if (rows.isNotEmpty)
                _BindingViews(_view, (v) => setState(() => _view = v)),
              if (rows.isNotEmpty && _view == 2)
                AgentRoutes(
                  profiles: rows,
                  onEdit: (row) => _edit(row),
                  onAgents: () => setState(() => _view = 1),
                )
              else if (rows.isNotEmpty && _view == 1)
                _AgentBindings(chat, data!, _load, () => _edit())
              else
                _HubGroup(rows.isEmpty ? '本机模型渠道' : '', [
                  for (final row in rows)
                    _HubRow(
                      Icons.route_outlined,
                      row['name'] as String,
                      working ? null : () => _edit(row),
                      detail: [
                        row['model'],
                        if (row['linked'] == true) 'DSH',
                        for (final (id, name, _, _) in _agentPrograms)
                          if ((row['agents'] as List?)?.contains(id) == true)
                            name,
                      ].join(' · '),
                      end: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Tooltip(
                            message: row['noAuth'] == true
                                ? '无鉴权网关'
                                : row['hasKey'] == true
                                ? '已保存 Key'
                                : '未保存 Key',
                            child: _StatusDot(
                              row['hasKey'] == true || row['noAuth'] == true,
                            ),
                          ),
                          PopupMenuButton<String>(
                            enabled: !working,
                            tooltip: '渠道操作',
                            onSelected: (v) => _change(v, row),
                            itemBuilder: (_) => [
                              if (row['provider'] != 'google')
                                PopupMenuItem(
                                  value: 'hubApplyDsh',
                                  enabled:
                                      online &&
                                      !chat.has('cli') &&
                                      chat.id.isNotEmpty &&
                                      (row['hasKey'] == true ||
                                          row['noAuth'] == true),
                                  child: const Text('应用到本机 DSH'),
                                ),
                              if (row['linked'] == true)
                                PopupMenuItem(
                                  value: 'hubRemoveDsh',
                                  enabled: online,
                                  child: const Text('从本机 DSH 移除'),
                                ),
                              PopupMenuItem(
                                value: 'hubDelete',
                                enabled: row['linked'] != true,
                                child: Text(
                                  row['linked'] == true ? '请先从 DSH 移除' : '删除渠道',
                                ),
                              ),
                            ],
                          ),
                        ],
                      ),
                    ),
                  _HubRow(
                    Icons.swap_horiz_rounded,
                    '切换模型',
                    () => showModelPicker(context, chat),
                    detail: chat.text('currentModel'),
                  ),
                ]),
            ],
          ],
        ),
      );
    },
  );
}

class _DeepSeekLogin extends StatefulWidget {
  const _DeepSeekLogin(this.chat, this.online, {super.key});
  final ChatModel chat;
  final bool online;

  @override
  State<_DeepSeekLogin> createState() => _DeepSeekLoginState();
}

class _DeepSeekLoginState extends State<_DeepSeekLogin>
    with WidgetsBindingObserver {
  String status = 'ready';
  bool busy = false;
  Timer? poll;
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    if (widget.online) _request('hubAccountState');
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && widget.online) {
      _request('hubAccountState');
    }
  }

  Future<void> _request(String method) async {
    if (busy || !mounted || widget.chat.has('remote')) return;
    poll?.cancel();
    busy = true;
    if (method != 'hubAccountState') setState(() => status = 'opening');
    try {
      final response = await widget.chat.query(method);
      if (!mounted) return;
      final next = response is Map ? response['status'] as String? : null;
      setState(() => status = next ?? 'ready');
      if (status == 'pending') {
        poll = Timer(
          const Duration(seconds: 2),
          () => _request('hubAccountState'),
        );
      }
    } on PlatformException {
      if (mounted) setState(() => status = 'failed');
    } finally {
      busy = false;
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    poll?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final chat = widget.chat;
    final signedIn = status == 'signedIn';
    final waiting = status == 'pending';
    return _HubRow(
      Icons.person_outline_rounded,
      signedIn ? '已登录 DeepSeek' : '登录 DeepSeek',
      status == 'opening' || (!widget.online && chat.has('busy'))
          ? null
          : () {
              if (!widget.online) {
                Navigator.of(context).popUntil((route) => route.isFirst);
                chat.action('start');
              } else if (signedIn) {
                showModelPicker(context, chat);
              } else {
                _request(waiting ? 'hubAccountCancel' : 'hubAccountStart');
              }
            },
      detail: !widget.online
          ? (chat.has('installed') ? '先启动本机 DSH' : '先准备本机环境')
          : switch (status) {
              'opening' => '正在连接本机 DSH',
              'pending' => '等待浏览器授权，点此取消',
              'signedIn' => '选择 DSH 模型',
              'failed' => '未完成登录，点此重试',
              _ => '通过手机浏览器授权本机 DSH',
            },
    );
  }
}

class _ProfileEditor extends StatefulWidget {
  const _ProfileEditor(this.chat, this.data, this.profile);
  final ChatModel chat;
  final Wire data;
  final Wire? profile;
  @override
  State<_ProfileEditor> createState() => _ProfileEditorState();
}

class _ProfileEditorState extends State<_ProfileEditor> {
  late final name = TextEditingController(
    text: widget.profile?['name'] as String?,
  );
  late final model = TextEditingController(
    text: widget.profile?['model'] as String?,
  );
  late final base = TextEditingController(
    text: widget.profile?['baseUrl'] as String?,
  );
  final secret = TextEditingController();
  late String provider = widget.profile?['provider'] as String? ?? 'openai';
  late bool noAuth = widget.profile?['noAuth'] == true;
  bool clear = false, working = false;
  late bool useDsh =
      !widget.chat.has('cli') &&
      !widget.chat.has('remote') &&
      (widget.profile == null || widget.profile?['linked'] == true);
  bool get canDsh =>
      !widget.chat.has('remote') &&
      !widget.chat.has('cli') &&
      provider != 'google';
  late final assigned = <String>{
    ...?(widget.profile?['agents'] as List?)?.cast<String>(),
  };
  List<String> get allowed =>
      ((widget.data['compatible'] as Map)[provider] as List)
          .cast<String>()
          .where(
            (agent) =>
                base.text.trim().isEmpty ||
                (agent != 'PI' &&
                    (agent != 'GOOSE' ||
                        provider == 'openai' ||
                        provider == 'magpie' ||
                        provider == 'anthropic')),
          )
          .toList();
  @override
  void dispose() {
    for (final c in [name, model, base, secret]) {
      c.dispose();
    }
    super.dispose();
  }

  Future<void> _submit({bool discover = false}) async {
    if (working) return;
    final chat = widget.chat;
    if (provider == 'magpie' && base.text.trim().isEmpty) {
      chat.message('请填写手机可访问的 Magpie 地址');
      return;
    }
    if (!discover &&
        widget.profile?['linked'] == true &&
        (!canDsh || !useDsh) &&
        (clear ||
            noAuth != widget.profile?['noAuth'] ||
            secret.text.trim().isNotEmpty ||
            widget.profile?['provider'] != provider ||
            widget.profile?['baseUrl'] != base.text.trim())) {
      chat.message('此渠道已同步。请同时更新本机 DSH，或先从渠道菜单移除 DSH 配置');
      return;
    }
    if (!discover && model.text.trim().isEmpty) {
      chat.message('请填写模型 ID');
      return;
    }
    if ((base.text.trim().isNotEmpty || (!discover && canDsh && useDsh)) &&
        secret.text.trim().isEmpty &&
        !noAuth &&
        (clear || widget.profile?['hasKey'] != true)) {
      chat.message(
        base.text.trim().isEmpty ? '请填写 API Key' : '请填写 API Key 或选择无鉴权',
      );
      return;
    }
    if (!noAuth &&
        !clear &&
        secret.text.trim().isEmpty &&
        widget.profile?['hasKey'] == true &&
        (widget.profile?['provider'] != provider ||
            widget.profile?['baseUrl'] != base.text.trim())) {
      chat.message('更改供应商或地址后，请重新填写 API Key');
      return;
    }
    final data = {
      if (!discover) 'useDsh': canDsh && useDsh,
      'profile': {
        if (widget.profile != null) 'id': widget.profile!['id'],
        'name': name.text.trim().isEmpty
            ? _channelNames[provider]
            : name.text.trim(),
        'provider': provider,
        'model': model.text.trim(),
        'baseUrl': base.text.trim(),
        'apiKey': secret.text.trim(),
        'noAuth': noAuth,
        'clearKey': clear,
        'agents': assigned.where(allowed.contains).toList(),
      },
    };
    setState(() => working = true);
    try {
      if (discover) {
        final models = (await chat.query('hubModels', data) as List)
            .cast<String>();
        if (!mounted) return;
        if (models.isEmpty) {
          chat.message('渠道没有返回可用模型');
          return;
        }
        setState(() => working = false);
        final result = await showModalBottomSheet<String>(
          context: context,
          showDragHandle: true,
          sheetAnimationStyle: panelMotion(context),
          builder: (context) => ListView.builder(
            itemCount: models.length,
            itemBuilder: (_, i) => ListTile(
              leading: const Icon(Icons.auto_awesome_outlined),
              title: Text(models[i]),
              onTap: () => Navigator.pop(context, models[i]),
            ),
          ),
        );
        if (mounted && result != null) model.text = result;
      } else {
        final status = await chat.query('hubSave', data);
        chat.message(
          status == 'saved'
              ? '已保存，模型同步失败。请点切换模型重试'
              : !canDsh || !useDsh
              ? '渠道已保存'
              : chat.has('online') && chat.id.isNotEmpty
              ? '已应用到本机 DSH'
              : '已保存，首次连接本机 DSH 时自动应用',
        );
        if (mounted) Navigator.pop(context, true);
      }
    } on PlatformException catch (e) {
      chat.message(e.message ?? '请检查模型配置');
    } finally {
      if (mounted) setState(() => working = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final hasKey = widget.profile?['hasKey'] == true;
    return Scaffold(
      appBar: AppBar(
        title: Text(widget.profile == null ? '填写 API Key' : '编辑渠道'),
        actions: [
          TextButton(
            onPressed: working ? null : () => _submit(),
            child: Text(canDsh && useDsh ? '保存并使用' : '保存'),
          ),
        ],
      ),
      body: AbsorbPointer(
        absorbing: working,
        child: ListView(
          padding: const EdgeInsets.fromLTRB(18, 20, 18, 48),
          keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
          children: [
            if (working) const LinearProgressIndicator(),
            DropdownButtonFormField<String>(
              initialValue: provider,
              decoration: const InputDecoration(labelText: '供应商 / 协议'),
              items: [
                for (final e in _channelNames.entries)
                  DropdownMenuItem(value: e.key, child: Text(e.value)),
              ],
              onChanged: (v) => setState(() {
                if (provider == 'magpie' &&
                    base.text == 'http://127.0.0.1:3425/v1') {
                  base.clear();
                }
                provider = v!;
                if (provider == 'magpie' && base.text.trim().isEmpty) {
                  base.text = 'http://127.0.0.1:3425/v1';
                }
                noAuth = false;
                assigned.removeWhere((id) => !allowed.contains(id));
                secret.clear();
              }),
            ),
            const SizedBox(height: 18),
            TextField(
              controller: name,
              decoration: InputDecoration(
                labelText: '渠道名称',
                hintText: _channelNames[provider],
              ),
            ),
            const SizedBox(height: 18),
            TextField(
              controller: base,
              keyboardType: TextInputType.url,
              autocorrect: false,
              enableSuggestions: false,
              onChanged: (v) => setState(() {
                // 已输入的密钥不能跟随地址变动，避免误发给其他服务。
                secret.clear();
                if (v.trim().isEmpty) noAuth = false;
                assigned.removeWhere((id) => !allowed.contains(id));
              }),
              decoration: InputDecoration(
                labelText: '自定义 API 地址',
                hintText: (widget.data['defaults'] as Map)[provider] as String?,
                helperText: provider == 'magpie'
                    ? '127.0.0.1 指这台手机。连接电脑时请使用可访问的 HTTPS 网关或端口转发。'
                    : '留空使用官方地址。支持 HTTPS 和本机回环地址。',
                helperMaxLines: 3,
              ),
            ),
            if (base.text.trim().isNotEmpty)
              SwitchListTile.adaptive(
                contentPadding: EdgeInsets.zero,
                title: const Text('无鉴权网关'),
                value: noAuth,
                onChanged: (v) => setState(() {
                  noAuth = v;
                  if (v) secret.clear();
                }),
              ),
            if (!noAuth) ...[
              const SizedBox(height: 18),
              TextField(
                controller: secret,
                obscureText: true,
                enableSuggestions: false,
                autocorrect: false,
                keyboardType: TextInputType.visiblePassword,
                enableIMEPersonalizedLearning: false,
                decoration: InputDecoration(
                  labelText: 'API Key',
                  hintText: hasKey && !clear ? '已保存，留空保持不变' : '输入密钥',
                ),
              ),
              if (hasKey)
                CheckboxListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('清除原密钥'),
                  value: clear,
                  onChanged: (v) => setState(() => clear = v == true),
                ),
            ],
            const SizedBox(height: 18),
            TextField(
              controller: model,
              autocorrect: false,
              enableSuggestions: false,
              decoration: InputDecoration(
                labelText: '模型 ID',
                suffixIcon: TextButton(
                  onPressed: working ? null : () => _submit(discover: true),
                  child: const Text('获取模型'),
                ),
              ),
            ),
            const SizedBox(height: 24),
            if (canDsh)
              SwitchListTile.adaptive(
                contentPadding: EdgeInsets.zero,
                title: const Text('用于本机 DSH'),
                subtitle: Text(
                  widget.profile?['linked'] == true
                      ? '关闭仅跳过本次同步。要撤销已同步的凭据，请从渠道菜单移除。'
                      : '把渠道和凭据同步到本机 DSH，并在就绪后切换模型。',
                ),
                value: useDsh,
                onChanged: (value) => setState(() => useDsh = value),
              ),
            const SizedBox(height: 12),
            Text('共享给本机 Agent', style: theme.textTheme.titleMedium),
            const SizedBox(height: 6),
            Text('已勾选的 Agent 将在下次连接时使用此渠道。', style: theme.textTheme.bodySmall),
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 4,
              children: [
                for (final (id, label, _, _) in _agentPrograms)
                  if (allowed.contains(id))
                    FilterChip(
                      label: Text(label),
                      selected: assigned.contains(id),
                      onSelected: (v) => setState(() {
                        if (v) {
                          assigned.add(id);
                        } else {
                          assigned.remove(id);
                        }
                      }),
                    ),
              ],
            ),
            const SizedBox(height: 24),
            FilledButton(
              onPressed: working ? null : () => _submit(),
              child: Text(canDsh && useDsh ? '保存并使用' : '保存渠道'),
            ),
          ],
        ),
      ),
    );
  }
}

Future<void> showModelPicker(BuildContext context, ChatModel chat) =>
    _pushHub(context, _ModelPicker(chat));

class _ModelPicker extends StatefulWidget {
  const _ModelPicker(this.chat);
  final ChatModel chat;
  @override
  State<_ModelPicker> createState() => _ModelPickerState();
}

class _ModelPickerState extends State<_ModelPicker> {
  ChatModel get chat => widget.chat;
  Wire? data;
  List<Wire> catalog = [];
  bool loading = true, working = false;
  String? problem;
  String query = '';
  bool get cli => chat.has('cli');
  bool get remote => chat.has('remote');
  bool get online => chat.has('online') && chat.id.isNotEmpty;
  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final channels = Wire.from(await chat.query('hubProfiles') as Map);
      if (!mounted) return;
      setState(() {
        data = channels;
        problem = null;
      });
      if (!cli && online) {
        final models = records(await chat.query('hubCatalog'));
        if (mounted) setState(() => catalog = models);
      }
    } on PlatformException {
      if (mounted) setState(() => problem = '无法读取模型，请检查主机与账号');
    } finally {
      if (mounted) setState(() => loading = false);
    }
  }

  Future<void> _add() async {
    if (data == null) return;
    final saved = await Navigator.of(context).push<bool>(
      MaterialPageRoute(builder: (_) => _ProfileEditor(chat, data!, null)),
    );
    if (saved == true && mounted) await _load();
  }

  bool _compatible(Wire row) {
    if (!cli)
      return row['provider'] != 'google' &&
          (row['hasKey'] == true || row['noAuth'] == true);
    final program = chat.text('program');
    if ((row['baseUrl'] as String? ?? '').isNotEmpty) {
      if (program == 'PI') return false;
      if (program == 'GOOSE' &&
          !{'openai', 'anthropic', 'magpie'}.contains(row['provider']))
        return false;
    }
    return ((data?['compatible'] as Map?)?[row['provider']] as List? ?? [])
        .contains(program);
  }

  Future<void> _more(Wire row) async {
    if (working) return;
    final source = chat.id;
    setState(() => working = true);
    List<String> models;
    try {
      models =
          (await chat.query('hubSavedModels', {'profileId': row['id']}) as List)
              .cast<String>();
    } on PlatformException catch (error) {
      chat.message(error.message ?? '获取模型失败');
      return;
    } finally {
      if (mounted) setState(() => working = false);
    }
    if (!mounted || chat.id != source) return;
    if (models.isEmpty) {
      chat.message('此渠道没有返回模型');
      return;
    }
    final selected = await _selectSavedModel(
      context,
      models,
      row,
      cli ? chat.text('agent') : 'DSH',
    );
    if (selected == null || !mounted || chat.id != source) return;
    await _choose({...row, 'model': selected}, saved: true, model: selected);
  }

  Future<void> _choose(Wire row, {bool saved = false, String? model}) async {
    if (working) return;
    final source = chat.id;
    String? effort;
    final levels = records(row['efforts']);
    if (!cli && !saved && levels.isNotEmpty) {
      effort = await showModalBottomSheet<String>(
        context: context,
        showDragHandle: true,
        sheetAnimationStyle: panelMotion(context),
        builder: (ctx) => ListView(
          shrinkWrap: true,
          children: [
            ListTile(
              title: Text(row['name'] as String),
              subtitle: const Text('推理强度'),
            ),
            for (final level in levels)
              ListTile(
                title: Text(level['name'] as String),
                trailing: level['id'] == row['defaultEffort']
                    ? const Text('默认')
                    : null,
                onTap: () => Navigator.pop(ctx, level['id']),
              ),
          ],
        ),
      );
      if (effort == null || !mounted || chat.id != source) return;
    }
    if (cli || saved) {
      final allowed = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(cli ? '切换并新建对话？' : '使用这个模型？'),
          content: Text(
            cli
                ? '将保留原对话，使用${row['model'] ?? '默认设置'}重新连接 ${chat.text('agent')}。'
                : '把「${row['name']}」的地址、${row['model']} 和凭据同步到本机 DSH。${online ? '当前对话将切换模型。' : '就绪后自动切换。'}',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, true),
              child: const Text('确认切换'),
            ),
          ],
        ),
      );
      if (allowed != true || !mounted || chat.id != source) return;
    }
    setState(() => working = true);
    final ok = await chat.tryAction(
      cli
          ? 'hubSelectCli'
          : saved
          ? 'hubApplyDsh'
          : 'hubSelectModel',
      cli || saved
          ? {'profileId': row['id'], if (model != null) 'model': model}
          : {
              'provider': row['provider'],
              'model': row['model'],
              if (effort != null) 'effort': effort,
            },
    );
    if (!mounted) return;
    setState(() => working = false);
    if (ok) {
      Navigator.of(context).pop();
      chat.message(saved && !online ? '已选择，连接本机 DSH 后自动应用' : '已切换模型');
    }
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      bool matches(Wire row) => [
        'name',
        'model',
        'label',
      ].any((k) => row[k]?.toString().toLowerCase().contains(query) == true);
      final channels = records(data?['profiles'])
          .where(_compatible)
          .map((row) {
            final choice =
                (row['choices'] as Map?)?[cli ? chat.text('program') : 'DSH'];
            return choice is String
                ? {...row, 'model': choice, 'override': true}
                : row;
          })
          .where(matches);
      final current = chat.text('currentModel');
      final disabled = working || chat.has('running') || chat.has('sending');
      final visible = catalog.where(matches);
      final provider = chat.text('currentProvider');
      Widget? check(Wire row) =>
          row['model'] == current &&
              (cli
                  ? ((row['agents'] as List?)?.contains(chat.text('program')) ??
                        false)
                  : provider.isEmpty ||
                        provider ==
                            (row['id'] == null
                                ? row['provider']
                                : 'douya-${row['id']}'))
          ? Icon(
              Icons.check_circle_rounded,
              color: Theme.of(context).colorScheme.primary,
            )
          : null;
      return Scaffold(
        appBar: AppBar(
          title: const Text('切换模型'),
          actions: [
            IconButton(
              tooltip: '刷新模型',
              onPressed: loading || working ? null : _load,
              icon: const Icon(Icons.refresh_rounded),
            ),
          ],
        ),
        body: ListView(
          padding: const EdgeInsets.all(16),
          children: [
            if (loading || working) const LinearProgressIndicator(),
            if (problem != null) Text(problem!),
            if (current.isNotEmpty)
              Padding(
                padding: const EdgeInsets.only(bottom: 16),
                child: Text(
                  '当前模型  $current',
                  style: Theme.of(context).textTheme.titleMedium,
                ),
              ),
            if (!working && disabled) const Text('本轮回复结束后可切换模型'),
            if (catalog.length > 6)
              Padding(
                padding: const EdgeInsets.only(bottom: 16),
                child: TextField(
                  decoration: const InputDecoration(
                    hintText: '搜索供应商或模型',
                    prefixIcon: Icon(Icons.search_rounded),
                  ),
                  onChanged: (v) =>
                      setState(() => query = v.trim().toLowerCase()),
                ),
              ),
            if (!remote)
              _HubGroup('已保存的渠道', [
                for (final row in channels) ...[
                  _HubRow(
                    Icons.route_outlined,
                    row['model'] as String,
                    disabled
                        ? null
                        : () => _choose(
                            row,
                            saved: true,
                            model: row['override'] == true
                                ? row['model'] as String
                                : null,
                          ),
                    detail: row['name'] as String,
                    end: check(row),
                  ),
                  _HubRow(
                    Icons.list_alt_rounded,
                    '获取更多模型',
                    disabled ? null : () => _more(row),
                    detail: '复用该渠道的凭据，仅切换 ${cli ? chat.text('agent') : 'DSH'}',
                  ),
                ],
                if (cli)
                  _HubRow(
                    Icons.account_circle_outlined,
                    '使用 CLI 自带设置',
                    disabled ? null : () => _choose({'id': ''}),
                  ),
                _HubRow(
                  Icons.add_rounded,
                  '填写 API Key',
                  data == null || working ? null : _add,
                  detail: '添加渠道并从供应商获取模型',
                ),
              ]),
            if (cli && remote) const Text('远程 CLI 使用目标主机的模型配置。'),
            if (!cli && !online)
              _HubGroup('DSH', [
                _HubRow(
                  Icons.play_circle_outline_rounded,
                  chat.has('installed') ? '启动 DSH' : '准备本机环境',
                  chat.has('busy') ? null : () => chat.action('start'),
                  detail: '启动后可选用 DSH 已配置的模型',
                ),
              ]),
            if (!cli && online && visible.isNotEmpty)
              _HubGroup('主机模型', [
                for (final row in visible)
                  _HubRow(
                    Icons.auto_awesome_outlined,
                    row['name'] as String,
                    disabled ? null : () => _choose(row),
                    detail: row['label'] as String,
                    end: check(row),
                  ),
              ]),
            if (!cli &&
                online &&
                !loading &&
                visible.isEmpty &&
                problem == null)
              Text(query.isEmpty ? '主机暂未返回可选模型' : '没有找到匹配项'),
          ],
        ),
      );
    },
  );
}

Future<String?> _selectSavedModel(
  BuildContext context,
  List<String> models,
  Wire row,
  String agent,
) {
  String filter = '';
  return showModalBottomSheet<String>(
    context: context,
    isScrollControlled: true,
    showDragHandle: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, change) {
        final items = models
            .where((id) => id.toLowerCase().contains(filter))
            .toList();
        return Padding(
          padding: EdgeInsets.only(bottom: MediaQuery.viewInsetsOf(ctx).bottom),
          child: SizedBox(
            height: MediaQuery.sizeOf(ctx).height * .68,
            child: Column(
              children: [
                Text(
                  '${row['name']} · $agent',
                  style: Theme.of(ctx).textTheme.titleMedium,
                ),
                if (models.length > 6)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
                    child: TextField(
                      decoration: const InputDecoration(
                        hintText: '搜索模型',
                        prefixIcon: Icon(Icons.search_rounded),
                      ),
                      onChanged: (value) =>
                          change(() => filter = value.toLowerCase().trim()),
                    ),
                  ),
                Expanded(
                  child: ListView.builder(
                    itemCount: items.length,
                    itemBuilder: (context, i) => ListTile(
                      title: Text(items[i]),
                      trailing: items[i] == row['model']
                          ? const Icon(Icons.check_rounded)
                          : null,
                      onTap: () => Navigator.pop(ctx, items[i]),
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
}
