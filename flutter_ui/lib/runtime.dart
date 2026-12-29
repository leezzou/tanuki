part of 'main.dart';

/// 只在运行环境页可见时取样。切换、修复和停止由宿主在环境锁内复核。
class _RuntimePanel extends StatefulWidget {
  const _RuntimePanel(this.chat, {required this.busy});
  final ChatModel chat;
  final bool busy;
  @override
  State<_RuntimePanel> createState() => _RuntimePanelState();
}

typedef _StopPlan = ({String ticket, int terminals, int agents, int running});

_StopPlan? _stopPlan(dynamic raw) {
  if (raw is! Map) return null;
  final ticket = raw['ticket'];
  final terminals = raw['terminals'];
  final agents = raw['agents'];
  final running = raw['running'];
  if (ticket is! String ||
      ticket.isEmpty ||
      terminals is! int ||
      terminals < 0 ||
      terminals > 6 ||
      agents is! int ||
      agents < 0 ||
      agents > 5 ||
      agents + terminals == 0 ||
      running is! int ||
      running < 0 ||
      running > agents)
    return null;
  return (
    ticket: ticket,
    terminals: terminals,
    agents: agents,
    running: running,
  );
}

class _RuntimePanelState extends State<_RuntimePanel>
    with WidgetsBindingObserver {
  Wire state = {};
  String action = '';
  String? issue;
  bool blocked = false;
  String? blocker;
  _StopPlan? plan;
  DialogRoute<bool>? review;
  int lifecycle = 0;
  bool get here =>
      !chat.has('remote') && !chat.has('sshOnly') && !chat.has('relayOnly');
  Timer? timer;
  bool sampling = false;
  int epoch = 0;
  bool advanced = false;
  bool get busy => action.isNotEmpty || widget.busy;
  ChatModel get chat => widget.chat;
  bool get needsChoice =>
      state['requested'] != null && state['requested'] != state['active'];

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(run('read', {'enabled': true}));
    timer = Timer.periodic(const Duration(seconds: 3), (_) {
      if (!mounted ||
          busy ||
          sampling ||
          state.isEmpty ||
          ModalRoute.of(context)?.isCurrent != true ||
          WidgetsBinding.instance.lifecycleState != AppLifecycleState.resumed)
        return;
      unawaited(sample());
    });
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (review == null && ModalRoute.of(context)?.isCurrent != true) {
      lifecycle++;
      forgetPlan();
    }
  }

  @override
  void didUpdateWidget(_RuntimePanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.chat != chat || !here) plan = null;
    if (widget.busy) forgetPlan();
    if (oldWidget.busy && !widget.busy && action.isEmpty)
      unawaited(run('read'));
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) return;
    lifecycle++;
    if (plan == null) return;
    setState(forgetPlan);
    final dialog = review;
    if (dialog != null && dialog.isCurrent)
      dialog.navigator?.removeRoute(dialog);
  }

  void forgetPlan() {
    final old = plan;
    plan = null;
    if (old != null) unawaited(discard(old.ticket));
  }

  Future<void> discard(String ticket) async {
    try {
      await query('discardStop', {'ticket': ticket});
    } catch (_) {
      // 宿主也在失焦、重新进入和超时后拒绝旧票据。页面不重放请求。
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    forgetPlan();
    epoch++;
    timer?.cancel();
    super.dispose();
  }

  Future<Wire> query(String command, [Wire args = const {}]) async {
    final answer = await chat.query('hubRuntime', {'action': command, ...args});
    return Wire.from(answer as Map);
  }

  bool selectionChanged(Wire row) => const [
    'rootStatus',
    'ubuntuReinstall',
    'active',
    'requested',
    'boot',
    'bootTarget',
  ].any((key) => row.containsKey(key) && row[key] != state[key]);

  Future<void> sample() async {
    final version = epoch;
    sampling = true;
    try {
      final result = await query('sample');
      if (mounted && epoch == version && result['error'] == null) {
        if (selectionChanged(result)) {
          await run('read');
          return;
        }
        setState(() {
          state.addAll(result);
          if (plan != null &&
              (result['stopped'] == true ||
                  result['occupied'] != true ||
                  result['blocker'] != blocker ||
                  (result['terminals'] is int &&
                      result['terminals'] != plan!.terminals)))
            forgetPlan();
          if (blocked && result['occupied'] == false) {
            blocked = false;
            issue = null;
            blocker = null;
          } else if (blocked && result['blockerText'] is String) {
            issue = result['blockerText'] as String;
            blocker = result['blocker'] as String?;
          }
        });
      }
    } catch (_) {
      // 页面离开、连接变化或采样失败时不打断其他操作。
    } finally {
      sampling = false;
    }
  }

  Future<void> run(String command, [Wire args = const {}]) async {
    if (!mounted || action.isNotEmpty) return;
    final version = ++epoch;
    final page = lifecycle;
    setState(() {
      plan = null;
      action = command;
      issue = null;
      blocked = false;
      blocker = null;
    });
    try {
      final result = await query(command, args);
      if (!mounted || epoch != version) return;
      if (command == 'confirmStop' &&
          result['error'] == null &&
          (result['stopped'] is! bool || result['ready'] is! bool)) {
        throw StateError('未收到完整的停止结果');
      }
      final error = result['error'] as String?;
      Wire? refreshed;
      if (error != null &&
          result['occupied'] != true &&
          selectionChanged(result)) {
        // 操作中授权可能已失效。仅读取当前选择，不重试操作、不重新申请授权。
        try {
          final latest = await query('read');
          if (latest['error'] == null &&
              latest['ready'] is bool &&
              latest['stopped'] is bool)
            refreshed = latest;
        } catch (_) {
          // 保留原操作的结果，下次采样再核对运行方式。
        }
        if (!mounted || epoch != version) return;
      }
      setState(() {
        if (error == null) {
          state = result;
        } else {
          issue = error;
          final latest = refreshed;
          if (latest != null) {
            state = latest;
          } else if (result['stopped'] is bool) {
            state['stopped'] = result['stopped'];
          }
          if (command == 'mount' && result['mappedExists'] is bool) {
            state['mapped'] = result['mapped'];
            state['mappedExists'] = result['mappedExists'];
          }
          blocked = result['occupied'] == true;
          blocker = blocked ? result['blocker'] as String? : null;
          if (command == 'stop' &&
              page == lifecycle &&
              here &&
              !widget.busy &&
              (blocker == 'TERMINAL' || blocker == 'CLIENTS')) {
            plan = _stopPlan(result['stopPlan']);
          }
        }
      });
    } catch (_) {
      if (mounted && epoch == version)
        setState(
          () => issue = command == 'confirmStop'
              ? '无法确认停止结果，请查看运行状态。'
              : '暂时无法读取本机环境，请重试。',
        );
    } finally {
      if (mounted && epoch == version) setState(() => action = '');
    }
  }

  Future<void> reviewStop() async {
    final offer = plan;
    if (offer == null || review != null || busy || !here) return;
    final description = [
      if (offer.terminals > 0) '${offer.terminals} 个终端',
      if (offer.agents > 0) '${offer.agents} 个本机助手会话',
    ].join('、');
    final dialog = DialogRoute<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('结束任务并停止环境？'),
        scrollable: true,
        content: Text(
          [
            '将关闭$description。',
            if (offer.terminals > 0) '终端内的前台和后台进程都会结束。',
            if (offer.running > 0) '${offer.running} 个正在回答的助手将中断。',
            '未保存的工作可能丢失。已保存的项目、聊天记录和输入草稿会保留。',
          ].join('\n\n'),
        ),
        actions: [
          TextButton(
            onPressed: () {
              if (ModalRoute.of(ctx)?.isCurrent == true)
                Navigator.pop(ctx, false);
            },
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () {
              if (ModalRoute.of(ctx)?.isCurrent == true)
                Navigator.pop(ctx, true);
            },
            child: const Text('确认停止'),
          ),
        ],
      ),
    );
    review = dialog;
    final confirmed = await Navigator.of(context).push(dialog);
    review = null;
    if (!mounted || plan != offer) return;
    if (confirmed != true ||
        busy ||
        !here ||
        ModalRoute.of(context)?.isCurrent != true ||
        WidgetsBinding.instance.lifecycleState != AppLifecycleState.resumed) {
      setState(forgetPlan);
      return;
    }
    await run('confirmStop', {'ticket': offer.ticket});
  }

  Widget blockerRow() {
    if (here && blocker == 'DSH' && chat.has('online')) {
      return _HubRow(
        Icons.stop_circle_outlined,
        '停止 DSH',
        busy
            ? null
            : () {
                if (chat.has('online') && !chat.has('remote'))
                  chat.action('hubStop');
              },
        detail: issue,
      );
    }
    if (here && blocker == 'TERMINAL') {
      return _HubRow(
        Icons.terminal_rounded,
        '查看终端',
        busy
            ? null
            : () {
                setState(forgetPlan);
                _localTerminal(context, chat);
              },
        detail: issue,
      );
    }
    if (here && blocker == 'CLIENTS' && _openAgents(chat).isNotEmpty) {
      return _HubRow(
        Icons.hub_outlined,
        '查看运行中的助手',
        busy
            ? null
            : () {
                setState(forgetPlan);
                showModalBottomSheet<void>(
                  context: context,
                  showDragHandle: true,
                  isScrollControlled: true,
                  sheetAnimationStyle: panelMotion(context),
                  constraints: BoxConstraints(
                    maxHeight: MediaQuery.sizeOf(context).height * .80,
                  ),
                  builder: (context) => SafeArea(
                    child: SingleChildScrollView(
                      padding: const EdgeInsets.symmetric(horizontal: 16),
                      child: ListenableBuilder(
                        listenable: chat,
                        builder: (context, _) =>
                            chat.has('remote') ||
                                chat.has('sshOnly') ||
                                chat.has('relayOnly') ||
                                _openAgents(chat).isEmpty
                            ? const Padding(
                                padding: EdgeInsets.all(16),
                                child: Text('没有正在运行的本机助手'),
                              )
                            : _RunningAgents(chat),
                      ),
                    ),
                  ),
                );
              },
        detail: issue,
      );
    }
    return _HubRow(
      Icons.info_outline,
      issue!,
      busy ? null : () => run('read'),
      end: const Icon(Icons.refresh_rounded),
    );
  }

  String bytes(String name) {
    final value = state[name] as int?;
    return value == null ? '—' : _transferSize(value);
  }

  Future<void> openUbuntuMaintenance() async {
    if (busy || !here || ModalRoute.of(context)?.isCurrent != true) return;
    setState(() => action = 'maintenance');
    try {
      await chat.action('maintenance');
    } finally {
      if (mounted) setState(() => action = '');
    }
  }

  Future<void> confirmRepair() async {
    if (busy) return;
    final agreed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('修复基础环境？'),
        content: const Text('检查 Ubuntu、Node.js 和开发工具，按需下载缺少的组件。保留项目和对话。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认修复'),
          ),
        ],
      ),
    );
    if (agreed == true && mounted && !busy) await run('repair');
  }

  Future<void> changeRoot() async {
    if (busy) return;
    final enable = state['rootEnabled'] != true;
    if (enable) {
      final agreed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('检测 Root 环境？'),
          content: const Text(
            '豆芽会请求 Root 管理挂载和进程。助手仍以普通用户运行。自动模式会优先选择通过检查的容器。\n\n本次授权仅在应用进程内使用，可随时停用。只运行你信任的程序。',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('继续检测'),
            ),
          ],
        ),
      );
      if (agreed != true || !mounted || busy) return;
    }
    await run('root', {'enabled': enable});
  }

  Future<void> changeEngine() async {
    if (busy) return;
    final engines = records(state['engines']);
    // 后端标识可能与面板动作同名。只把明确点击的操作当成授权或检测请求。
    final choice = await showModalBottomSheet<({String action, String? id})>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      isScrollControlled: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(12, 0, 12, 14),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                child: Text(
                  '选择运行方式',
                  style: Theme.of(ctx).textTheme.titleLarge,
                ),
              ),
              _HubRow(
                Icons.auto_awesome_outlined,
                '自动选择',
                () => Navigator.pop(ctx, (action: 'automatic', id: null)),
                detail: state['rootEnabled'] == true
                    ? '重新检测，优先已授权的 Root 方式'
                    : state['ready'] == true
                    ? '重新实测免 Root 方式'
                    : '安装后按实测结果选择',
                end: state['requested'] == null
                    ? Icon(
                        Icons.check_circle_rounded,
                        color: Theme.of(ctx).colorScheme.primary,
                      )
                    : const SizedBox.shrink(),
              ),
              for (final engine in engines)
                _HubRow(
                  Icons.layers_outlined,
                  [
                    engine['label'],
                    if (engine['id'] == state['recommended'])
                      state['recommendationVerified'] == false ? '初步推荐' : '推荐',
                  ].join(' · '),
                  engine['available'] == true && engine['id'] is String
                      ? () => Navigator.pop(ctx, (
                          action: 'select',
                          id: engine['id'] as String,
                        ))
                      : null,
                  detail: engine['available'] != true
                      ? engine['detail'] as String?
                      : [
                          if (engine['description'] is String)
                            engine['description']
                          else if (engine['detail'] is String &&
                              (engine['detail'] as String).isNotEmpty)
                            engine['detail'],
                          if (engine['ms'] != null) '自检 ${engine['ms']} ms',
                        ].join(' · '),
                  end: engine['id'] == state['requested'] && !needsChoice
                      ? Icon(
                          Icons.check_circle_rounded,
                          color: Theme.of(ctx).colorScheme.primary,
                        )
                      : const SizedBox.shrink(),
                ),
              if (state['canAskRoot'] == true && state['rootEnabled'] != true)
                _HubRow(
                  Icons.admin_panel_settings_outlined,
                  '检测 Root 环境',
                  () => Navigator.pop(ctx, (action: 'root', id: null)),
                  detail: '检查设备是否支持其他运行方式',
                ),
              _HubRow(
                Icons.speed_rounded,
                '重新检测',
                () => Navigator.pop(ctx, (action: 'inspect', id: null)),
                detail: state['ready'] == true
                    ? '验证 Node.js、文件读写和子进程'
                    : '安装后可实测运行时间',
              ),
            ],
          ),
        ),
      ),
    );
    if (!mounted || busy || choice == null) return;
    if (choice.action == 'automatic') {
      await run('automatic', {'enabled': state['rootEnabled'] == true});
    } else if (choice.action == 'root') {
      await changeRoot();
    } else if (choice.action == 'inspect') {
      await run('inspect');
    } else if (choice.action == 'select' && choice.id != null) {
      // 手选方式失效后，点按当前可用的免 Root 方式也算一次明确确认。
      if (choice.id == state['requested'] && !needsChoice) return;
      await run('select', {'value': choice.id});
    }
  }

  Future<void> chooseProject() async {
    if (busy) return;
    final version = ++epoch;
    List<Wire> projects;
    String remove;
    String? mapped;
    bool valid;
    try {
      final result = await query('projects');
      mapped = result['mapped'] as String?;
      valid = result['mappedExists'] == true;
      projects = records(result['projects']);
      remove = result['remove'] as String;
      final tickets = {remove};
      if (remove.isEmpty ||
          projects.any(
            (row) =>
                row['name'] is! String ||
                row['ticket'] is! String ||
                (row['ticket'] as String).isEmpty ||
                !tickets.add(row['ticket'] as String),
          )) {
        throw const FormatException();
      }
    } catch (_) {
      if (mounted && epoch == version) setState(() => issue = '无法读取项目目录。');
      return;
    }
    if (!mounted || busy || epoch != version) return;
    setState(() {
      state['mapped'] = mapped;
      state['mappedExists'] = valid;
    });
    final project = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      isScrollControlled: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => SafeArea(
        child: ListView.builder(
          shrinkWrap: true,
          itemCount: projects.length + 2,
          padding: const EdgeInsets.fromLTRB(12, 0, 12, 14),
          itemBuilder: (context, i) {
            if (i == 0)
              return Padding(
                padding: const EdgeInsets.symmetric(horizontal: 16),
                child: Text(
                  '映射到 /mnt/project',
                  style: Theme.of(ctx).textTheme.titleLarge,
                ),
              );
            final row = i == 1 ? null : projects[i - 2];
            final name = row?['name'] as String?;
            final same = name == mapped;
            final stale = name != null && same && !valid;
            return _HubRow(
              name == null ? Icons.link_off : Icons.folder_outlined,
              name ?? (mapped == null ? '不映射' : '取消映射'),
              () => Navigator.pop(ctx, row?['ticket'] as String? ?? remove),
              detail: stale
                  ? '同名目录，点按确认重新映射'
                  : name == null && projects.isEmpty
                  ? '可在文件管理器中新建项目'
                  : null,
              end: same && !stale
                  ? Icon(
                      Icons.check_rounded,
                      color: Theme.of(ctx).colorScheme.primary,
                    )
                  : const SizedBox.shrink(),
            );
          },
        ),
      ),
    );
    if (!mounted || busy || project == null || epoch != version) return;
    // 宿主复核本次选择时看到的目录，不用目录名称代替一次性选择凭据。
    await run('mount', {'value': project});
  }

  Widget toggle(
    IconData icon,
    String label,
    String field, {
    String? detail,
    String? target,
    bool available = true,
  }) {
    final value = state[field] == true;
    final disabled = busy || !available;
    void change(bool v) =>
        run(field, {'enabled': v, if (v && target != null) 'value': target});
    return _HubRow(
      icon,
      label,
      disabled ? null : () => change(!value),
      detail: detail,
      end: Switch.adaptive(value: value, onChanged: disabled ? null : change),
    );
  }

  @override
  Widget build(BuildContext context) {
    if (state.isEmpty) {
      if (issue != null)
        return _HubGroup('', [
          _HubRow(Icons.refresh_rounded, issue!, () => run('read')),
        ]);
      return const Padding(
        padding: EdgeInsets.all(16),
        child: LinearProgressIndicator(),
      );
    }
    final ready = state['ready'] == true;
    final reinstall = !ready && state['ubuntuReinstall'] == true;
    final repairable = !reinstall && state['repairable'] == true;
    final repair = _HubRow(
      Icons.build_circle_outlined,
      '检查并修复环境',
      busy ? null : confirmRepair,
      detail: state['npmMissing'] == true
          ? 'npm 需要修复，优先使用已装 Node.js 的原版本'
          : null,
    );
    final stopped = state['stopped'] == true;
    final unavailable = state.containsKey('active') && state['active'] == null;
    final clientOnly =
        !ready &&
        !reinstall &&
        state['clientOnly'] == true &&
        state['npmMissing'] == true;
    final canStart = ready || clientOnly;
    final active = canStart && !stopped && !unavailable;
    final engines = records(state['engines']);
    final rootNames = engines
        .where((e) => e['privileged'] == true && e['available'] == true)
        .map((e) => e['label'])
        .whereType<String>()
        .join(' · ');
    final recommended = engines
        .where((e) => e['id'] == state['recommended'])
        .firstOrNull?['label'];
    final requested = engines
        .where((e) => e['id'] == state['requested'])
        .firstOrNull?['label'];
    final usage = state['cpu'] as num?;
    final name = state['mapped'] as String?;
    final status =
        !ready && widget.busy && widget.chat.has('preparingComponents')
        ? '准备中'
        : reinstall
        ? '需重装 Ubuntu'
        : clientOnly && stopped
        ? '已停止'
        : !ready && repairable
        ? '待修复'
        : !ready
        ? '未安装'
        : unavailable
        ? '需重新检测'
        : stopped
        ? '已停止'
        : needsChoice || (name != null && state['mappedExists'] != true)
        ? '待确认'
        : state['baseStatus'] == 'CHECKING'
        ? '检查中'
        : (state['count'] as int? ?? 0) > 0
        ? '运行中'
        : switch (state['baseStatus']) {
            'VERIFIED' => '已就绪',
            'FAILED' => '检查未通过',
            _ => '待检查',
          };
    final color = Theme.of(context).colorScheme.primary;
    final network = switch (state['online']) {
      true => '在线',
      false => '未连接互联网',
      _ => '未知',
    };
    final bootResult = state['bootResult'] as String?;
    final startsAtBoot = state['bootStart'] == true;
    final bootTarget = state['active'] as String?;
    final bootName = engines
        .where(
          (e) =>
              e['id'] == bootTarget &&
              e['available'] == true &&
              e['privileged'] != true,
        )
        .firstOrNull?['label'];
    final canStartAtBoot =
        state['canBootStart'] == true &&
        !needsChoice &&
        active &&
        ready &&
        bootTarget != null &&
        bootName is String;
    final bootDetail = startsAtBoot && state['bootTarget'] != bootTarget
        ? '启动方式已变化，关闭后可重新选择'
        : stopped
        ? '已手动停止，开机将跳过启动'
        : !canStartAtBoot
        ? '请先选择已就绪的免 Root 方式'
        : startsAtBoot && bootResult != null
        ? '上次启动 · $bootResult'
        : '启动 $bootName 并检查开发工具，空闲时不驻留，不启动助手';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _HubGroup('', [
          _HubRow(
            Icons.layers_outlined,
            '${state['title']} · $status',
            busy ? null : changeEngine,
            detail: [
              if (!needsChoice) state['requested'] == null ? '自动选择' : '手动选择',
              if (needsChoice)
                requested == null ? '手动选择暂不可用' : '手选 $requested 暂不可用',
              if (needsChoice && !unavailable) '点按重新选择',
              if (recommended != null)
                state['recommendationVerified'] == false
                    ? '初步推荐 $recommended'
                    : '推荐 $recommended',
            ].join(' · '),
            end: action.isEmpty
                ? null
                : const SizedBox.square(
                    dimension: 18,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
          ),
          if (active)
            Padding(
              padding: const EdgeInsets.fromLTRB(12, 14, 12, 14),
              child: Row(
                children: [
                  _UsageCell(
                    'CPU',
                    usage == null ? '—' : '${usage.toStringAsFixed(1)}%',
                  ),
                  _UsageCell('内存', bytes('rss')),
                  _UsageCell('可用空间', bytes('free')),
                ],
              ),
            ),
          if (needsChoice && !unavailable && state['rootEnabled'] != true)
            _HubRow(
              Icons.auto_awesome_outlined,
              '自动选择免 Root 方式',
              busy ? null : () => run('automatic', {'enabled': false}),
              detail: ready ? '按本次实测选择，保留项目与会话' : '安装后按实测结果选择',
            ),
          if (reinstall && !widget.busy)
            _HubRow(
              Icons.build_circle_outlined,
              '前往重装 Ubuntu',
              busy ? null : openUbuntuMaintenance,
              detail: 'Ubuntu Base 安装记录无效。确认后替换 Ubuntu 内的软件和改动，保留项目。',
            ),
          if (!ready && repairable && !widget.busy) repair,
          if (canStart && unavailable)
            _HubRow(
              Icons.speed_rounded,
              '重新检测',
              busy ? null : () => run('inspect'),
            )
          else if (canStart && (active || !needsChoice))
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
              child: Wrap(
                alignment: WrapAlignment.spaceEvenly,
                children: [
                  if (active && !needsChoice)
                    TextButton.icon(
                      onPressed: busy
                          ? null
                          : () => _localTerminal(context, chat),
                      icon: const Icon(Icons.terminal_rounded),
                      label: const Text('终端'),
                    ),
                  if (ready && active && !needsChoice)
                    TextButton.icon(
                      onPressed: busy ? null : () => run('restart'),
                      icon: const Icon(Icons.restart_alt_rounded),
                      label: const Text('重启'),
                    ),
                  TextButton.icon(
                    onPressed: busy
                        ? null
                        : () => run(active ? 'stop' : 'start'),
                    icon: Icon(
                      active
                          ? Icons.stop_circle_outlined
                          : Icons.play_circle_outline_rounded,
                    ),
                    label: Text(active ? '停止' : '启动环境'),
                  ),
                ],
              ),
            ),
          if (issue != null) blockerRow(),
          if (here && plan != null)
            _HubRow(
              Icons.stop_circle_outlined,
              '结束占用并停止',
              busy ? null : reviewStop,
            ),
          if (action == 'confirmStop')
            _HubRow(Icons.hourglass_top_rounded, '正在等待本机进程退出…', null),
        ]),
        _HubGroup('', [
          if (ready || name != null)
            _HubRow(
              Icons.folder_open_outlined,
              '项目映射',
              busy ? null : chooseProject,
              detail: name == null
                  ? '项目目录 · /workspaces'
                  : state['mappedExists'] == true
                  ? '$name → /mnt/project'
                  : '$name · 已失效，点按重选或取消',
            ),
          if (state['canAskRoot'] == true || state['rootEnabled'] == true)
            _HubRow(
              Icons.admin_panel_settings_outlined,
              action == 'root'
                  ? '正在检测 Root 环境…'
                  : state['rootEnabled'] == true
                  ? '停用 Root 环境'
                  : '检测 Root 环境',
              busy ? null : changeRoot,
              detail: state['rootEnabled'] == true
                  ? (rootNames.isEmpty
                        ? '本次已授权，暂无可用的 Root 方式'
                        : '本次已授权 · $rootNames')
                  : state['rootStatus'] == 'UNASKED'
                  ? '可选 · 检查内核兼容性'
                  : state['root'] as String?,
            ),
          _HubRow(
            Icons.tune_rounded,
            '高级与诊断',
            () => setState(() => advanced = !advanced),
            end: Icon(
              advanced ? Icons.expand_less : Icons.expand_more,
              color: color,
            ),
          ),
          if (advanced) ...[
            if (ready) ...[
              _HubRow(
                Icons.restore_page_outlined,
                '恢复项目文件',
                busy ? null : () => _pushHub(context, _RecoveryPage(chat)),
                detail: '检查写入中断时保留的副本',
              ),
              toggle(
                Icons.notifications_none_rounded,
                '后台运行',
                'background',
                detail: '有本机终端或工具运行时显示通知',
              ),
              toggle(
                Icons.power_settings_new_rounded,
                '开机检查环境',
                'boot',
                detail: startsAtBoot
                    ? '关闭后也会取消开机启动'
                    : state['boot'] == true && bootResult != null
                    ? '上次检查 · $bootResult'
                    : '仅检查免 Root 基础环境，不启动 Agent',
              ),
              if (state.containsKey('bootStart'))
                toggle(
                  Icons.play_circle_outline_rounded,
                  '开机启动环境',
                  'bootStart',
                  target: bootTarget,
                  available:
                      startsAtBoot || state['boot'] == true && canStartAtBoot,
                  detail: state['boot'] == true
                      ? bootDetail
                      : '开启开机检查后，可启动指定的免 Root 环境',
                ),
            ],
            _HubRow(
              Icons.fact_check_outlined,
              '检测兼容性',
              busy ? null : () => run('inspect'),
              detail: state['hasChecks'] == true || state['verified'] == true
                  ? engines
                        .map(
                          (e) =>
                              "${e['label']} ${e['ms'] == null ? (e['available'] == true ? '未检测' : '未通过') : "${e['ms']} ms"}",
                        )
                        .join(' · ')
                  : ready
                  ? '点按检测各运行方式'
                  : '安装后可以实测',
            ),
            _HubRow(
              Icons.storage_rounded,
              '环境占用',
              busy ? null : () => run('usage'),
              detail: state['storage'] == null
                  ? '点按统计系统与工具文件'
                  : bytes('storage'),
            ),
            _HubRow(
              Icons.wifi_rounded,
              network,
              null,
              detail: '系统可用内存 ${bytes('memory')}',
            ),
            _HubRow(
              Icons.terminal_rounded,
              '终端 ${state['pty']}',
              null,
              detail: switch (state['ptyChecked']) {
                true => '收发与窗口调整正常 · 基础组件维护 ${state['tools']}',
                false => '终端检查未通过 · 请检查 Python 与 PTY 支持',
                _ => '终端待检测 · 基础组件维护 ${state['tools']}',
              },
            ),
            _HubRow(
              Icons.smartphone_outlined,
              state['android'] as String,
              null,
              detail: "${state['abi']} · ${state['kernel']}",
            ),
            _HubRow(
              Icons.shield_outlined,
              'Root · ${state['root']}',
              null,
              detail:
                  "SELinux ${state['selinux']} · cgroups ${state['cgroups']}",
            ),
            _HubRow(
              Icons.account_tree_outlined,
              state['rootNamespaces'] == null ? '可见命名空间' : '内核支持的命名空间',
              null,
              detail: ((state['rootNamespaces'] ?? state['ns']) as List).join(
                ' · ',
              ),
            ),
            if (state['rootEnabled'] == true &&
                state['requiredNamespaces'] is List &&
                (state['requiredNamespaces'] as List).isNotEmpty)
              _HubRow(
                Icons.hub_outlined,
                '当前方式使用的命名空间',
                null,
                detail:
                    "${(state['requiredNamespaces'] as List).join(' · ')} · 网络与手机共用",
              ),
            if (state['rootEnabled'] == true &&
                state['activePrivateProc'] is bool)
              _HubRow(
                Icons.folder_special_outlined,
                '进程目录',
                null,
                detail: state['activePrivateProc'] == true
                    ? '已验证独立 PID 和私有 /proc'
                    : '进程目录受限，部分 CLI 可能无法打开项目',
              ),
            if (state['overlay'] != null)
              _HubRow(
                Icons.layers_outlined,
                'OverlayFS',
                null,
                detail: state['overlay'] == true ? '可见' : '未检测到',
              ),
            if (ready && repairable) repair,
          ],
        ]),
      ],
    );
  }
}

class _UsageCell extends StatelessWidget {
  const _UsageCell(this.label, this.value);
  final String label, value;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Expanded(
      child: Column(
        children: [
          FittedBox(
            fit: BoxFit.scaleDown,
            child: Text(
              value,
              style: theme.textTheme.titleMedium?.copyWith(
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
          const SizedBox(height: 3),
          Text(
            label,
            style: theme.textTheme.bodySmall?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
        ],
      ),
    );
  }
}
