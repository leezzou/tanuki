part of 'main.dart';

bool _isPlan(Wire row) =>
    row['account'] == true && row['provider'] == 'chatgpt';

bool _isDeepSeek(Wire row) =>
    row['account'] == true && row['provider'] == 'deepseek-login';

bool _usingPlan(ChatModel chat) =>
    !chat.has('remote') &&
    (chat.has('cli')
        ? chat.has('usingPlan')
        : chat.text('currentProvider').startsWith('douya-plan-'));

bool _pendingPlan(Wire frame) => const {
  'opening',
  'pending',
  'verifying',
  'listing',
}.contains(frame['stage']);

class _PlanUsage extends StatelessWidget {
  const _PlanUsage(this.chat);
  final ChatModel chat;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final limit =
        chat.has('planLimited') ||
        RegExp(
          '额度|用量上限|usage limit',
          caseSensitive: false,
        ).hasMatch(chat.text('error'));
    return Padding(
      padding: const EdgeInsets.only(left: 10),
      child: Row(
        children: [
          Expanded(
            child: Text(
              limit ? 'ChatGPT 方案暂时受限' : '正在使用 ChatGPT 方案',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
          ),
          TextButton(
            onPressed: () => chat.action('hubPlanUsage'),
            style: TextButton.styleFrom(
              padding: const EdgeInsets.symmetric(horizontal: 9),
              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
              minimumSize: const Size(48, 36),
            ),
            child: const Text('管理用量', style: TextStyle(fontSize: 13)),
          ),
        ],
      ),
    );
  }
}

// 页面只拿到公开的账号状态。授权地址、回调、凭据和网络请求由 Android 宿主管理。
class _AccountControls extends StatefulWidget {
  const _AccountControls(
    this.chat,
    this.rows,
    this.initial,
    this.reload,
    this.scope, {
    this.deepSeek = false,
  });
  final bool deepSeek;
  final ChatModel chat;
  final List<Wire> rows;
  final Wire initial;
  final Future<void> Function() reload;
  final Future<void> Function(Wire row) scope;

  @override
  State<_AccountControls> createState() => _AccountControlsState();
}

class _AccountControlsState extends State<_AccountControls>
    with WidgetsBindingObserver {
  late Wire frame = widget.initial;
  String get provider => widget.deepSeek ? 'DeepSeek' : 'ChatGPT';
  String _method(String method) =>
      widget.deepSeek ? method.replaceFirst('hubPlan', 'hubDeepSeek') : method;
  ChatModel get chat => widget.chat;
  Timer? timer;
  int generation = 0;
  bool working = false;
  bool reading = false;
  bool welcoming = false;
  String? problem;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _resume();
    });
  }

  @override
  void didUpdateWidget(covariant _AccountControls oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!working &&
        !reading &&
        !_pendingPlan(frame) &&
        !identical(oldWidget.initial, widget.initial)) {
      frame = widget.initial;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _resume();
      });
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _resume();
    } else if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.hidden) {
      timer?.cancel();
    }
  }

  @override
  void dispose() {
    generation++;
    timer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  void _resume() {
    if (chat.has('remote') || working || reading) return;
    if (_pendingPlan(frame)) {
      _read();
    } else if (frame['welcome'] == true && frame['stage'] == 'connected') {
      _welcome();
    }
  }

  void _schedule() {
    timer?.cancel();
    if (WidgetsBinding.instance.lifecycleState == AppLifecycleState.paused ||
        WidgetsBinding.instance.lifecycleState == AppLifecycleState.hidden)
      return;
    timer = Timer(const Duration(milliseconds: 800), _read);
  }

  Future<void> _read() async {
    if (!mounted || working || reading || chat.has('remote')) return;
    final turn = generation;
    reading = true;
    try {
      final result = Wire.from(
        await chat.query(_method('hubPlanState')) as Map,
      );
      if (!mounted || turn != generation || chat.has('remote')) return;
      setState(() {
        frame = result;
        problem = null;
      });
      if (_pendingPlan(result)) {
        _schedule();
      } else {
        await widget.reload();
        if (mounted &&
            result['welcome'] == true &&
            result['stage'] == 'connected')
          await _welcome();
      }
    } on PlatformException {
      if (mounted && turn == generation) setState(() => problem = '暂时无法读取登录结果');
    } finally {
      reading = false;
    }
  }

  Future<void> _welcome() async {
    if (welcoming || chat.has('remote') || !mounted) return;
    welcoming = true;
    try {
      final confirmed = await showDialog<bool>(
        context: context,
        barrierDismissible: false,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: const Text('已连接 ChatGPT 方案'),
          content: const Text(
            '选择这个账号的模型后，请求会使用你的 ChatGPT 方案额度或点数。你可以在 ChatGPT 设置中查看和管理用量。',
          ),
          actions: [
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('知道了'),
            ),
          ],
        ),
      );
      if (confirmed == true && mounted && !chat.has('remote')) {
        final next = await chat.query('hubPlanWelcomed');
        if (mounted && next is Map) {
          setState(() => frame = Wire.from(next));
          await widget.reload();
        }
      }
    } on PlatformException {
      if (mounted) setState(() => problem = '暂时无法保存提示设置');
    } finally {
      welcoming = false;
    }
  }

  Future<void> _execute(
    String method, {
    Wire? row,
    String? name,
    bool retry = false,
  }) async {
    if (working || chat.has('remote')) return;
    timer?.cancel();
    final turn = ++generation;
    setState(() {
      working = true;
      problem = null;
    });
    try {
      final reply = await chat.query(_method(method), {
        if (row != null) 'profileId': row['id'],
        if (name != null) 'name': name,
        if (retry) 'retry': true,
      });
      if (!mounted || turn != generation || chat.has('remote')) return;
      if (reply is! Map) throw PlatformException(code: 'plan_state');
      setState(() => frame = Wire.from(reply));
      if (_pendingPlan(frame)) {
        _schedule();
      } else {
        await widget.reload();
        if (mounted &&
            frame['welcome'] == true &&
            frame['stage'] == 'connected')
          await _welcome();
      }
    } on PlatformException {
      if (mounted && turn == generation)
        setState(
          () => problem = switch (method) {
            'hubPlanRename' => '请使用不同的账号名称',
            'hubPlanStart' => '无法打开授权页，请检查系统浏览器',
            'hubPlanRefresh' => '获取模型失败，请重试',
            _ => '账号操作未完成，请重试',
          },
        );
    } finally {
      if (mounted && turn == generation) setState(() => working = false);
    }
  }

  Future<void> _menu(String key, Wire row) async {
    if (working || _pendingPlan(frame) || chat.has('remote')) return;
    if (key == 'scope') return widget.scope(row);
    if (key == 'rename') {
      String name = row['name'] as String;
      final value = await showDialog<String>(
        context: context,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: const Text('修改名称'),
          content: TextFormField(
            initialValue: name,
            maxLength: 48,
            autofocus: true,
            decoration: const InputDecoration(labelText: '账号名称'),
            onChanged: (v) => name = v,
            onFieldSubmitted: (v) {
              if (v.trim().isNotEmpty) Navigator.pop(ctx, v.trim());
            },
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () {
                if (name.trim().isNotEmpty) Navigator.pop(ctx, name.trim());
              },
              child: const Text('保存'),
            ),
          ],
        ),
      );
      if (mounted && value != null && value != row['name'])
        await _execute('hubPlanRename', row: row, name: value);
      return;
    }
    if (key == 'logout') {
      final ok = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: Text('退出 $provider 账号？'),
          content: Text('本机各助手将停止使用「${row['name']}」。已保存的对话与可见范围会保留。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('退出'),
            ),
          ],
        ),
      );
      if (ok == true && mounted) await _execute('hubPlanLogout', row: row);
      return;
    }
    if (key == 'refresh') await _execute('hubPlanRefresh', row: row);
    if (key == 'login')
      await _execute('hubPlanStart', row: widget.deepSeek ? null : row);
    if (key == 'remove') {
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: Text('移除「${row['name']}」？'),
          content: const Text('会移除此账号的渠道和分配设置，已保存的对话会保留。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('移除'),
            ),
          ],
        ),
      );
      if (confirmed == true && mounted)
        await _execute('hubPlanRemove', row: row);
    }
  }

  Future<void> _select(Wire row) async {
    if (row['signedIn'] != true) return _menu('login', row);
    if (row['available'] == false) return _menu('refresh', row);
    final target = chat.has('cli') ? chat.text('program') : 'DSH';
    if ((chat.has('cli') || _dshInstalled(chat)) && !_canChoose(row, target))
      return widget.scope(row);
    if (row['enabled'] == false) return widget.scope(row);
    await showModelPicker(context, chat, profileId: row['id'] as String);
    if (mounted) await widget.reload();
  }

  Widget _account(Wire row, bool disabled) {
    final active = row['signedIn'] == true;
    final count = _channelModels(row).length;
    return _HubRow(
      Icons.account_circle_outlined,
      row['name'] as String,
      disabled ? null : () => _select(row),
      detail: !active
          ? '已退出 · 点此重新登录'
          : row['enabled'] == false
          ? '已暂停'
          : row['available'] == false
          ? (row['issue'] as String? ?? '点此刷新模型')
          : '$count 个模型 · 切换模型',
      end: PopupMenuButton<String>(
        enabled: !disabled,
        tooltip: '管理 $provider 账号',
        onSelected: (key) => _menu(key, row),
        itemBuilder: (_) => [
          if (active)
            const PopupMenuItem(value: 'refresh', child: Text('刷新模型')),
          const PopupMenuItem(value: 'scope', child: Text('可见范围')),
          const PopupMenuItem(value: 'rename', child: Text('修改名称')),
          if (!widget.deepSeek)
            const PopupMenuItem(value: 'login', child: Text('重新登录')),
          if (widget.deepSeek && !active)
            const PopupMenuItem(value: 'remove', child: Text('移除账号')),
          if (active) const PopupMenuItem(value: 'logout', child: Text('退出登录')),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final pending = _pendingPlan(frame);
    final issue = problem ?? (frame['issue'] as String? ?? '');
    final status = switch (frame['stage']) {
      'opening' => '正在打开授权页',
      'pending' => '等待 $provider 授权',
      'verifying' => '正在验证账号',
      'listing' => '正在获取模型',
      _ => '',
    };
    final connected = widget.rows.any((r) => r['signedIn'] == true);
    if (widget.deepSeek) {
      return Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          for (final row in widget.rows) _account(row, working || pending),
          if (widget.rows.length < 32 || pending)
            _HubRow(
              Icons.person_outline_rounded,
              connected ? '添加 DeepSeek 账号' : '登录 DeepSeek',
              working || pending ? null : () => _execute('hubPlanStart'),
              detail: pending
                  ? status
                  : issue.isNotEmpty
                  ? issue
                  : connected
                  ? null
                  : '可供多个 Agent 使用',
              end: pending && (frame['canCancel'] == true || problem != null)
                  ? TextButton(
                      onPressed: working
                          ? null
                          : problem != null
                          ? _read
                          : () => _execute('hubPlanCancel'),
                      child: Text(problem != null ? '刷新' : '取消授权'),
                    )
                  : null,
            ),
          if (working) const LinearProgressIndicator(minHeight: 2),
        ],
      );
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        for (final row in widget.rows) _account(row, working || pending),
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              if (working) const LinearProgressIndicator(minHeight: 2),
              Row(
                children: [
                  Expanded(
                    child: Text(
                      connected ? 'ChatGPT 方案' : '使用 ChatGPT 方案',
                      style: theme.textTheme.titleSmall,
                    ),
                  ),
                  if (connected || issue.isNotEmpty)
                    TextButton(
                      onPressed: () => chat.action('hubPlanUsage'),
                      child: const Text('管理用量'),
                    ),
                ],
              ),
              if (!connected)
                Padding(
                  padding: const EdgeInsets.only(top: 2, bottom: 6),
                  child: Text(
                    '授权给本机助手，可按渠道调整可见范围。',
                    style: theme.textTheme.bodySmall,
                  ),
                ),
              if (issue.isNotEmpty)
                Text(
                  issue,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: theme.colorScheme.error,
                  ),
                ),
              if (pending)
                Row(
                  children: [
                    Expanded(child: Text(status)),
                    if (problem != null)
                      TextButton(onPressed: _read, child: const Text('刷新')),
                    if (frame['canCancel'] == true)
                      TextButton(
                        onPressed: working
                            ? null
                            : () => _execute('hubPlanCancel'),
                        child: const Text('取消授权'),
                      ),
                  ],
                )
              else if (widget.rows.length < 32) ...[
                const SizedBox(height: 6),
                if (frame['canRetry'] == true)
                  OutlinedButton(
                    onPressed: working
                        ? null
                        : () => _execute('hubPlanStart', retry: true),
                    child: const Text('重试刚才的授权'),
                  ),
                Semantics(
                  label: connected ? '添加 ChatGPT 账号' : '登录 ChatGPT 并使用方案额度',
                  child: FilledButton(
                    style: FilledButton.styleFrom(
                      minimumSize: const Size(72, 46),
                      backgroundColor: theme.brightness == Brightness.dark
                          ? Colors.white
                          : Colors.black,
                      foregroundColor: theme.brightness == Brightness.dark
                          ? Colors.black
                          : Colors.white,
                    ),
                    onPressed: working ? null : () => _execute('hubPlanStart'),
                    child: const Text(
                      'Continue with ChatGPT',
                      textAlign: TextAlign.center,
                    ),
                  ),
                ),
              ],
            ],
          ),
        ),
      ],
    );
  }
}
