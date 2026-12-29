part of 'main.dart';

bool _isPlan(Wire row) =>
    row['account'] == true && row['provider'] == 'chatgpt';

bool _isDeepSeek(Wire row) =>
    row['account'] == true && row['provider'] == 'deepseek-login';

bool _needsAudience(Wire row) =>
    (_isDeepSeek(row) || _isPlan(row)) &&
    row['signedIn'] == true &&
    row['visible'] is List &&
    (row['visible'] as List).isEmpty;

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
    this.testModel,
    this.grantActions,
    this.usageItem,
    this.specItem,
  });
  final bool deepSeek;
  final Future<void> Function(Wire row)? testModel;
  final Widget? Function(Wire, bool)? grantActions;
  final PopupMenuItem<String>? Function(Wire)? usageItem;
  final PopupMenuItem<String>? Function(Wire)? specItem;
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
  final _failedRefreshes = <String>{};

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
    if (!mounted || welcoming || widget.deepSeek || chat.has('remote')) return;
    welcoming = true;
    final turn = generation;
    final scope = chat.text('agentScope');
    final id = frame['profileId'];
    bool current() =>
        mounted &&
        turn == generation &&
        !chat.has('remote') &&
        scope == chat.text('agentScope');
    Wire? candidate() => widget.rows
        .where(
          (row) =>
              id is String &&
              id.isNotEmpty &&
              row['id'] == id &&
              row['revision'] is String &&
              (row['revision'] as String).isNotEmpty &&
              row['available'] == true &&
              row['enabled'] != false &&
              _needsAudience(row),
        )
        .firstOrNull;
    try {
      // 先等父页面展示新账号，不用列表顺序猜测刚完成授权的账号。
      if (WidgetsBinding.instance.hasScheduledFrame) {
        await WidgetsBinding.instance.endOfFrame;
      }
      if (!current() || ModalRoute.of(context)?.isCurrent != true) return;
      final target = candidate();
      final audience = target == null
          ? ''
          : '「${target['name']}」尚未开放给任何助手。\n\n';
      final choose = await showDialog<bool>(
        context: context,
        barrierDismissible: false,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: const Text('已连接 ChatGPT 方案'),
          content: Text(
            '${audience}选择这个账号的模型后，请求会使用你的 ChatGPT 方案额度或点数。你可以在 ChatGPT 设置中查看和管理用量。',
          ),
          actions: [
            if (target != null)
              TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: const Text('稍后设置'),
              ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, target != null),
              child: Text(target == null ? '知道了' : '选择助手'),
            ),
          ],
        ),
      );
      if (choose == null || !current()) return;
      final next = await chat.query('hubPlanWelcomed');
      if (!current() || next is! Map) return;
      setState(() => frame = Wire.from(next));
      await widget.reload();
      if (!choose || target == null || !current()) return;
      await WidgetsBinding.instance.endOfFrame;
      if (!current() ||
          frame['profileId'] != id ||
          frame['stage'] != 'connected' ||
          ModalRoute.of(context)?.isCurrent != true)
        return;
      final latest = candidate();
      if (latest != null && latest['revision'] == target['revision']) {
        await widget.scope(latest);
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
        if (widget.deepSeek && method == 'hubPlanStart' && row != null)
          'revision': row['revision'],
        if (name != null) 'name': name,
        if (retry) 'retry': true,
      });
      if (!mounted || turn != generation || chat.has('remote')) return;
      if (reply is! Map) throw PlatformException(code: 'plan_state');
      setState(() {
        frame = Wire.from(reply);
        if (method == 'hubPlanRefresh' || method == 'hubPlanLogout') {
          _failedRefreshes.remove(row?['id']);
        }
      });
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
        setState(() {
          // 有缓存时账号行仍可正常选模，刷新失败的重试入口跟随原账号。
          if (widget.deepSeek &&
              method == 'hubPlanRefresh' &&
              row != null &&
              row['available'] != false) {
            _failedRefreshes.add(row['id'] as String);
            return;
          }
          problem = switch (method) {
            'hubPlanRename' => '请使用不同的账号名称',
            'hubPlanStart' => '无法打开授权页，请检查系统浏览器',
            'hubPlanRefresh' => '获取模型失败，请重试',
            _ => '账号操作未完成，请重试',
          };
        });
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
    if (key == 'login') {
      if (!widget.deepSeek || row['canRenew'] == true) {
        await _execute('hubPlanStart', row: row);
        return;
      }
      // 旧记录没有可验证的账号标识，不能把新凭据交给原来的助手。
      if (widget.rows.length >= 32) {
        chat.message('账号已达上限，请先移除不再使用的已退出记录');
        return;
      }
      final scope = chat.text('agentScope');
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: const Text('添加新的 DeepSeek 账号？'),
          content: Text('无法核对「${row['name']}」的原身份。旧记录和分配保持不变，新账号登录后请重新选择助手。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('添加新账号'),
            ),
          ],
        ),
      );
      if (mounted &&
          confirmed == true &&
          !chat.has('remote') &&
          scope == chat.text('agentScope'))
        await _execute('hubPlanStart');
      return;
    }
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
    if (row['enabled'] == false) return widget.scope(row);
    if (row['available'] == false) return _menu('refresh', row);
    if (_needsAudience(row)) return widget.scope(row);
    final target = chat.has('cli') ? chat.text('program') : 'DSH';
    if (!_idleModelSelection(chat) && !_canChoose(row, target))
      return widget.scope(row);
    await showModelPicker(context, chat, profileId: row['id'] as String);
    if (mounted) await widget.reload();
  }

  Widget _account(Wire row, bool disabled) {
    final active = row['signedIn'] == true;
    final count = _channelModels(row).length;
    final menu = PopupMenuButton<String>(
      enabled: !disabled,
      tooltip: '管理 $provider 账号',
      onSelected: (key) => _menu(key, row),
      itemBuilder: (_) => [
        if (active) const PopupMenuItem(value: 'refresh', child: Text('刷新模型')),
        if (widget.specItem?.call(row) case final item? when active) item,
        if (widget.usageItem?.call(row) case final item?) item,
        const PopupMenuItem(value: 'scope', child: Text('可见范围')),
        const PopupMenuItem(value: 'rename', child: Text('修改名称')),
        if (!widget.deepSeek)
          const PopupMenuItem(value: 'login', child: Text('重新登录')),
        if (widget.deepSeek && !active)
          const PopupMenuItem(value: 'remove', child: Text('移除账号')),
        if (active) const PopupMenuItem(value: 'logout', child: Text('退出登录')),
      ],
    );
    final actions = widget.grantActions?.call(row, disabled);
    final test = actions == null ? widget.testModel : null;
    return _HubRow(
      Icons.account_circle_outlined,
      row['name'] as String,
      disabled ? null : () => _select(row),
      actions: actions,
      detail: !active
          ? widget.deepSeek && row['canRenew'] != true
                ? '已退出 · 点此添加新账号'
                : '已退出 · 点此重新登录'
          : row['enabled'] == false
          ? '已暂停'
          : row['available'] == false
          ? (row['issue'] as String? ?? '点此刷新模型')
          : actions != null
          ? '$count 个模型 · ${(row['visible'] as List).length} 个助手可见'
          : _needsAudience(row)
          ? '$count 个模型 · 点此选择助手'
          : _idleModelSelection(chat)
          ? '$count 个模型 · 分配给助手'
          : '$count 个模型 · 切换模型',
      end:
          test != null &&
              chat.text('agentScope').isNotEmpty &&
              _probeTargets(row).isNotEmpty
          ? Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                TextButton(
                  onPressed: disabled ? null : () => test(row),
                  child: const Text('测试'),
                ),
                menu,
              ],
            )
          : menu,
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
      // 账号自己的目录错误只出现在对应账号，新增入口不重复显示「点此刷新」。
      final owner = frame['profileId'];
      final forAccount = owner is String && owner.isNotEmpty;
      String? retryLabel(Wire row) {
        if (pending ||
            row['signedIn'] != true ||
            row['enabled'] == false ||
            row['available'] == false)
          return null;
        if (_failedRefreshes.contains(row['id'])) return '获取模型失败，请重试';
        return forAccount &&
                row['id'] == owner &&
                problem == null &&
                issue.isNotEmpty
            ? issue
            : null;
      }

      return Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (!pending && problem != null)
            Text(
              problem!,
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.error,
              ),
            ),
          for (final row in widget.rows) ...[
            _account(row, working || pending),
            if (retryLabel(row) case final String label)
              TextButton.icon(
                onPressed: working ? null : () => _menu('refresh', row),
                icon: const Icon(Icons.refresh, size: 18),
                label: Text(label),
              )
            else if (forAccount &&
                row['id'] == owner &&
                row['signedIn'] != true &&
                frame['stage'] == 'idle' &&
                problem == null &&
                issue.isNotEmpty)
              Text(issue, style: theme.textTheme.bodySmall),
          ],
          if (widget.rows.length < 32 || pending)
            _HubRow(
              Icons.person_outline_rounded,
              widget.rows.isNotEmpty ? '添加 DeepSeek 账号' : '登录 DeepSeek',
              working || pending ? null : () => _execute('hubPlanStart'),
              detail: pending
                  ? status
                  : !forAccount && problem == null && issue.isNotEmpty
                  ? issue
                  : '登录后可先测试模型，再选择助手',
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
                    '新账号默认不共享，登录后选择可用助手。',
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
