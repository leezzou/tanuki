part of 'main.dart';

String _prepareLabel(ChatModel chat) => switch (chat.text('prepare')) {
  'RECOVERY' => '恢复上次更新',
  'TOOLS' => '补齐运行工具',
  'CHOOSE_AGENT' => '选择 Agent',
  'START' => '启动 DSH',
  'HEALTH' => '检查服务',
  'OPEN_CHAT' => '进入对话',
  'BUSY' => '准备中',
  _ => '下载并安装',
};

String _transferSize(int bytes) {
  if (bytes < 1024) return '$bytes B';
  if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(1)} KiB';
  if (bytes < 1024 * 1024 * 1024)
    return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MiB';
  return '${(bytes / (1024 * 1024 * 1024)).toStringAsFixed(2)} GiB';
}

class _PreparationStatus extends StatefulWidget {
  const _PreparationStatus(this.chat);
  final ChatModel chat;
  @override
  State<_PreparationStatus> createState() => _PreparationStatusState();
}

class _PreparationStatusState extends State<_PreparationStatus> {
  late final Timer timer;
  final watch = Stopwatch()..start();
  late final int initialSeconds;
  @override
  void initState() {
    super.initState();
    initialSeconds = widget.chat.number('elapsed');
    timer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted) setState(() {});
    });
  }

  @override
  void dispose() {
    timer.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final chat = widget.chat;
    final total = chat.number('total');
    final current = chat.number('received');
    final available = total > 0 && current >= 0;
    final phase = chat.optionalNumber('phasePercent');
    final percent = available
        ? (current * 100 ~/ total).clamp(0, 100)
        : phase != null && phase >= 0 && phase <= 100
        ? phase
        : null;
    final fraction = available
        ? (current / total).clamp(0.0, 1.0)
        : percent == null
        ? null
        : percent / 100;
    final seconds = math.max(
      initialSeconds + watch.elapsed.inSeconds,
      chat.number('elapsed'),
    );
    final elapsed = seconds < 60
        ? '$seconds 秒'
        : '${seconds ~/ 60} 分 ${seconds % 60} 秒';
    final detail = Theme.of(context).textTheme.bodySmall;
    return Padding(
      padding: const EdgeInsets.all(18),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            chat.text('stage').isEmpty ? '正在准备' : chat.text('stage'),
            maxLines: 3,
            overflow: TextOverflow.ellipsis,
          ),
          const SizedBox(height: 12),
          LinearProgressIndicator(
            value: fraction,
            minHeight: 5,
            borderRadius: BorderRadius.circular(4),
          ),
          const SizedBox(height: 6),
          SizedBox(
            width: double.infinity,
            child: Wrap(
              alignment: WrapAlignment.spaceBetween,
              spacing: 12,
              runSpacing: 4,
              children: [
                if (percent != null) Text('当前阶段 $percent%', style: detail),
                Text('已用 $elapsed', style: detail),
              ],
            ),
          ),
          if (available) ...[
            const SizedBox(height: 4),
            Text(
              '${_transferSize(current)} / ${_transferSize(total)}',
              style: detail,
            ),
          ],
        ],
      ),
    );
  }
}

// 组件准备情况与启动许可分开判断。手动选择失效时检测到的候选方式不能代替用户确认。
bool _localBasePrepared(ChatModel chat) =>
    !(chat.has('busy') && chat.has('preparingComponents')) &&
    !chat.has('remote') &&
    !chat.has('sshOnly') &&
    !chat.has('relayOnly') &&
    (chat.has('baseReady') ||
        chat.has('online') ||
        chat.text('prepare') == 'CHOOSE_AGENT');

enum _RuntimeIssue {
  ubuntu('Ubuntu 安装记录无效', '请在运行环境中检查 Ubuntu，原目录已保留。'),
  npm('npm 需要修复', '在运行环境中修复 Node.js，原有项目和账号会保留。'),
  unavailable('重新检测运行方式', '暂时没有可用的运行方式，请重新检测。'),
  manual('已选运行方式不可用', '请重新选择运行方式，或检查授权后继续。'),
  stopped('本机环境已停止', '请先启动已安装的环境，再继续设置。');

  const _RuntimeIssue(this.title, this.detail);
  final String title;
  final String detail;
}

_RuntimeIssue? _localRuntimeIssue(ChatModel chat) {
  if (!chat.has('remote') &&
      !chat.has('sshOnly') &&
      !chat.has('relayOnly') &&
      !chat.has('busy') &&
      chat.text('prepare') != 'RECOVERY') {
    if (chat.has('ubuntuIncomplete')) return _RuntimeIssue.ubuntu;
    if (chat.has('npmMissing')) return _RuntimeIssue.npm;
  }
  if (!_localBasePrepared(chat)) return null;
  if (chat.has('engineUnavailable')) return _RuntimeIssue.unavailable;
  if (chat.has('engineFallback')) return _RuntimeIssue.manual;
  if (chat.has('runtimeStopped')) return _RuntimeIssue.stopped;
  return null;
}

// 用户明确选择 DSH 时直接进入会话，已有会话沿用原来的选择。
Future<void> _startDshConversation(ChatModel chat) async {
  if (!chat.has('online') ||
      _localRuntimeIssue(chat) != null ||
      chat.has('remote') ||
      chat.has('cli') ||
      chat.has('creating'))
    return;
  if (chat.id.isEmpty && !await _openFirstSession(chat)) return;
  if (chat.has('online') &&
      _localRuntimeIssue(chat) == null &&
      !chat.has('remote') &&
      !chat.has('cli') &&
      chat.has('needsGuide')) {
    await chat.action('hubDone');
  }
}

enum _GuideAccount { channels, personal }

// 账号已在手机上并不代表助手可以使用。引导只提示需要授权，不展示隐藏渠道的名称和模型。
bool _hasPhoneChannel(Wire options, String program) {
  final compatible = options['compatible'] as Map?;
  return records(options['profiles']).any((row) {
    if (_usesDshLogin(row) ||
        (row['localCustom'] == true && program != 'CUSTOM')) {
      return false;
    }
    final supported = compatible?[row['provider']];
    return supported is! List || supported.contains(program);
  });
}

Future<_GuideAccount?> _chooseGuideAccount(
  BuildContext context,
  String program,
) {
  final name = _sourceName(program);
  return showModalBottomSheet<_GuideAccount>(
    context: context,
    useSafeArea: true,
    showDragHandle: true,
    isScrollControlled: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (ctx) => SafeArea(
      top: false,
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(8, 0, 8, 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
              child: Text(
                '为 $name 选择账号',
                style: Theme.of(ctx).textTheme.titleLarge,
              ),
            ),
            ListTile(
              leading: const Icon(Icons.tune_rounded),
              title: const Text('设置可用模型'),
              subtitle: Text('已有渠道，$name 暂无可用模型。请检查可见范围或刷新模型。'),
              trailing: const Icon(Icons.chevron_right_rounded),
              onTap: () => Navigator.pop(ctx, _GuideAccount.channels),
            ),
            if (!requiresModelChannel(program))
              ListTile(
                leading: const Icon(Icons.account_circle_outlined),
                title: Text('使用 $name 自带设置'),
                subtitle: Text(
                  program == 'CUSTOM'
                      ? '使用程序自己的授权和额度'
                      : '使用助手自己的账号和额度，可能需要另行登录',
                ),
                onTap: () => Navigator.pop(ctx, _GuideAccount.personal),
              ),
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
          ],
        ),
      ),
    ),
  );
}

// 首页只保留下一步提示，不缓存账号目录、渠道名称或模型，也不把保存当成授权。
typedef _GuideHint = ({String text, _AccountView area});

_GuideHint? _guideHint(Wire data, String? program) {
  for (final state in [data['deepSeekState'], data['planState']]) {
    if (state is Map && _pendingPlan(Wire.from(state))) {
      return (text: '登录中，查看进度', area: _AccountView.signIn);
    }
  }
  final profiles = records(
    data['profiles'],
  ).where((row) => !_usesDshLogin(row) && row['shared'] == true).toList();
  if (profiles.isEmpty) return null;
  final enabled = profiles.where((row) => row['enabled'] == true);
  if (enabled.isEmpty) return (text: '渠道已停用', area: _AccountView.channels);
  final authorized = enabled.where(
    (row) => row['account'] == true
        ? row['signedIn'] == true
        : row['hasKey'] == true || row['noAuth'] == true,
  );
  if (authorized.isEmpty) {
    return enabled.any((row) => row['account'] == true)
        ? (text: '账号需要重新登录', area: _AccountView.signIn)
        : (text: '请检查渠道密钥', area: _AccountView.channels);
  }
  final listed = authorized.where(
    (row) => row['available'] == true && _channelModels(row).isNotEmpty,
  );
  if (listed.isEmpty) {
    return (text: '请刷新模型列表', area: _AccountView.channels);
  }
  // 只认显式分配且仍在可见范围内的模型。目录首项不能替代已撤回的默认选择。
  bool assigned(Wire row) {
    final support = (data['compatible'] as Map?)?[row['provider']];
    if (support is! List || row['visible'] is! List) return false;
    for (final id in (row['agents'] as List? ?? const []).whereType<String>()) {
      if ((program != null && id != program) ||
          !support.contains(id) ||
          !_canChoose(row, id) ||
          _needsChoice(row, id))
        continue;
      final choice = (row['choices'] as Map?)?[id] ?? row['model'];
      if (_scopeModels(row, id).contains(choice)) return true;
    }
    return false;
  }

  final count = listed.length;
  final title = count == 1 && listed.first['account'] == true
      ? '账号已登录'
      : count == profiles.length
      ? '已保存 $count 个渠道'
      : '$count 个渠道有模型';
  final bound = listed.where(assigned).length;
  final status = bound == 0
      ? '待分配'
      : bound == count
      ? '已分配'
      : '$bound 个已分配';
  return (
    text: '$title · $status',
    area: bound == count ? _AccountView.agents : _AccountView.channels,
  );
}

bool _compactGuide(BuildContext context) =>
    MediaQuery.sizeOf(context).height <
    560 * (MediaQuery.textScalerOf(context).scale(14) / 14).clamp(1, 1.6);

/// 首屏直接选择运行位置，准备期间允许同时配置模型。
class DouyaSetup extends StatefulWidget {
  const DouyaSetup({super.key, required this.chat});
  final ChatModel chat;

  @override
  State<DouyaSetup> createState() => _DouyaSetupState();
}

class _DouyaSetupState extends State<DouyaSetup> {
  ChatModel get chat => widget.chat;
  int continuation = 2;
  String? program;
  String? customRevision;
  bool opening = false;
  int _navigation = 0;

  // 账号进度来自本机公开投影。下载每一帧只会重绘进度，不重复访问存储。
  Record? get _phone =>
      chat.has('localExtensions') &&
          !_computerSession(chat) &&
          chat.desktop.isEmpty &&
          chat.id.isEmpty &&
          !chat.has('cli') &&
          chat.text('agentScope').isNotEmpty &&
          chat.has('needsGuide')
      ? (chat, chat.text('agentScope'), chat.text('host'))
      : null;
  Record? _owner;
  int? _revision;
  int _reading = 0;
  _GuideHint? _hint;
  int? _editing;
  int _visit = 0;

  @override
  void initState() {
    super.initState();
    chat.addListener(_follow);
    _follow();
  }

  @override
  void didUpdateWidget(DouyaSetup oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (!identical(chat, oldWidget.chat)) {
      oldWidget.chat.removeListener(_follow);
      chat.addListener(_follow);
      _follow();
    }
  }

  @override
  void dispose() {
    chat.removeListener(_follow);
    super.dispose();
  }

  void _follow() {
    final owner = _phone;
    if (owner != _owner) {
      _visit++;
      _editing = null;
      _owner = owner;
      _revision = null;
      _hint = null;
      _reading++;
    }
    if (owner == null || _revision == chat.number('channelRevision')) return;
    _revision = chat.number('channelRevision');
    _hint = null;
    unawaited(_refresh());
  }

  Future<void> _refresh() async {
    if (_owner == null) return;
    final request = ++_reading;
    _GuideHint? hint;
    try {
      final data = await chat
          .query('hubProfiles')
          .timeout(const Duration(seconds: 5));
      if (data is! Map || data['profiles'] is! List)
        throw const FormatException();
      hint = _guideHint(Wire.from(data), program);
    } catch (_) {
      // 锁屏、目录暂不可读或响应不完整时不能冒充空目录。
      hint = (text: '渠道读取失败，点此重试', area: _AccountView.channels);
    }
    if (mounted && request == _reading && _phone == _owner) {
      setState(() => _hint = hint);
    }
  }

  Future<void> _account(_AccountView? page, {bool key = false}) async {
    if (_computerSession(chat) ||
        chat.desktop.isNotEmpty ||
        ModalRoute.of(context)?.isCurrent != true ||
        key && _editing != null)
      return;
    _leaveStep();
    final token = _visit;
    final site = _owner;
    final revision = _revision;
    bool current() =>
        mounted &&
        token == _visit &&
        _phone == site &&
        !_computerSession(chat) &&
        chat.desktop.isEmpty &&
        ModalRoute.of(context)?.isCurrent == true;
    if (key && site != null) {
      // 仅在点按后读取最新协议目录。退出引导、换设备或选择其他入口后不再打开表单。
      setState(() => _editing = token);
      try {
        final target = chat;
        final response = await target
            .query('hubProfiles')
            .timeout(const Duration(seconds: 5));
        if (!current() || !mounted) return;
        if (response is! Map ||
            response['compatible'] is! Map ||
            (response['compatible'] as Map)['openai'] is! List ||
            response['defaults'] is! Map) {
          chat.message('无法读取渠道设置，请稍后重试');
          return;
        }
        await Navigator.of(context).push<bool>(
          MaterialPageRoute(
            builder: (_) => _ProfileEditor(target, Wire.from(response), null),
          ),
        );
      } on TimeoutException {
        if (current()) chat.message('读取渠道超时，请重试');
        return;
      } on PlatformException {
        if (current()) chat.message('无法读取渠道设置，请解锁设备后重试');
        return;
      } on MissingPluginException {
        if (current()) chat.message('尚未连接 Android 宿主');
        return;
      } finally {
        if (mounted && _editing == token) setState(() => _editing = null);
      }
    } else if (page == null) {
      await showModelPicker(context, chat);
    } else {
      await _pushHub(context, _accountPage(chat, initial: page));
    }
    // 编辑、登录不一定改变当前会话的渠道版本，回到引导后再核对一次。
    if (current() && revision == _revision) await _refresh();
  }

  // 用户另开账号页或选择器后，原查询即便在返回后才完成，也不能接着启动旧助手。
  void _leaveStep() {
    _navigation++;
    _visit++;
    if (_editing != null) setState(() => _editing = null);
  }

  void _back(int step) {
    _leaveStep();
    if (step > 2) {
      if (step == 4) unawaited(_refresh());
      setState(() => continuation = step - 1);
    } else {
      setState(() {
        continuation = 2;
        program = null;
      });
      _hint = null;
      unawaited(_refresh());
      chat.action('hubBack');
    }
  }

  void _prepared(String? selected, String? revision) {
    if (!mounted) return;
    _leaveStep();
    setState(() {
      program = selected;
      customRevision = revision;
      continuation = 3;
      _hint = null;
    });
    unawaited(_refresh());
  }

  void _pick() {
    _leaveStep();
    chooseAgent(context, chat, onPrepared: _prepared);
  }

  Future<void> _finish() async {
    final origin = ModalRoute.of(context);
    if (opening ||
        _localRuntimeIssue(chat) != null ||
        origin == null ||
        !origin.isCurrent)
      return;
    final navigation = _navigation;
    final selected = program;
    if (selected == null) {
      // 宿主可能先推送引导已结束的状态，使本组件早于回执销毁。只在原来的会话页打开工作台。
      final source = chat;
      final scope = source.text('agentScope');
      final navigator = Navigator.of(context);
      setState(() => opening = true);
      try {
        if (await source.tryAction('hubDone', const {}) &&
            navigator.mounted &&
            navigation == _navigation &&
            origin.isCurrent &&
            source.text('agentScope') == scope) {
          unawaited(
            navigator.push(_hubRoute(_HubPage(chat: source, settings: false))),
          );
        }
      } finally {
        if (mounted) setState(() => opening = false);
      }
      return;
    }
    if (selected == 'DSH' && chat.has('online')) {
      await _startDshConversation(chat);
      return;
    }
    final target = chat;
    final scope = target.text('agentScope');
    final source = target.id;
    var interrupted = false;
    bool current() =>
        mounted &&
        !interrupted &&
        navigation == _navigation &&
        identical(chat, target) &&
        continuation == 4 &&
        program == selected &&
        target.has('needsGuide') &&
        target.text('guideStep') == 'ENVIRONMENT' &&
        scope == target.text('agentScope') &&
        target.id == source &&
        _localBasePrepared(target) &&
        _localRuntimeIssue(target) == null &&
        _agentReady(target);
    // 自己打开的授权或选模页会暂时覆盖引导。只在继续操作时要求原页仍在前台。
    bool foreground() => current() && origin.isCurrent;
    // 选模弹窗或查询尚未返回时一旦失去启动条件，即便环境稍后恢复，也必须重新点击。
    void observe() {
      if (!current()) interrupted = true;
    }

    target.addListener(observe);
    setState(() => opening = true);
    try {
      final args = <String, dynamic>{'program': selected};
      if (selected != 'DSH') {
        if (scope.isEmpty) {
          chat.message('尚未确认当前主机，请重新选择助手');
          return;
        }
        if (selected == 'ANTIGRAVITY') {
          await chat.action('agentInventory');
          if (!foreground()) return;
        }
        Future<Wire?> readOptions() async {
          final response = await target.query('hubLaunchOptions', {
            'scope': scope,
          });
          if (!foreground()) return null;
          if (response is! Map || response['profiles'] is! List) {
            target.message('账号读取失败，请重试');
            return null;
          }
          return Wire.from(response);
        }

        // 引导不启动额外的 DSH 服务。保留已分配记录，不能因过滤而改用 CLI 个人账号。
        List<Wire> models(Wire options) => _agentOptions(
          options,
          selected,
        ).where((row) => !_usesDshLogin(row)).toList();

        var options = await readOptions();
        if (!mounted || options == null || !foreground()) return;
        var available = models(options);
        if (available.isEmpty) {
          final required = requiresModelChannel(selected);
          final assigned = records(
            options['profiles'],
          ).any((row) => (row['agents'] as List?)?.contains(selected) == true);
          if (assigned && !required) {
            target.message('已选渠道不可用，请返回「账号与模型」重新选择');
            return;
          }
          if (required || _hasPhoneChannel(options, selected)) {
            final choice = required
                ? _GuideAccount.channels
                : await _chooseGuideAccount(context, selected);
            if (!mounted || !foreground() || choice == null) return;
            if (choice == _GuideAccount.channels) {
              await _pushHub(
                context,
                _accountPage(target, initial: _AccountView.channels),
              );
              if (!mounted || !foreground()) return;
              // 返回时渠道可能被停用、删除或换过账号。只允许从新目录选模型。
              options = await readOptions();
              if (!mounted || options == null || !foreground()) return;
              available = models(options);
              if (available.isEmpty) {
                target.message('暂时没有可用模型，请检查渠道和助手的可见范围');
                return;
              }
            }
          }
        }
        if (selected == 'CUSTOM') {
          final custom = options['customCli'] as Map?;
          if (custom?['enabled'] != true ||
              customRevision == null ||
              custom?['revision'] != customRevision) {
            chat.message('自定义 CLI 已变化，请返回重新选择');
            return;
          }
          args.addAll({'scope': scope, 'customRevision': customRevision});
        }
        if (available.isNotEmpty) {
          if (!mounted) return;
          final pick = await _pickLaunchModel(
            context,
            _sourceName(selected),
            selected,
            available,
          );
          if (pick == null || !foreground()) return;
          args.addAll({
            'profileId': pick.$1['id'],
            'revision': pick.$1['revision'],
            'model': pick.$2,
            'scope': scope,
          });
        } else if (requiresModelChannel(selected)) {
          return;
        } else {
          args.addAll({'scope': scope, 'useDefault': true});
        }
      }
      if (!foreground()) return;
      await chat.tryAction('agent', {...args, 'finishGuide': true});
    } on PlatformException catch (error) {
      if (foreground()) target.reportActionError(error);
    } finally {
      target.removeListener(observe);
      if (mounted) setState(() => opening = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final second = chat.text('guideStep') == 'ENVIRONMENT';
    final issue = _localRuntimeIssue(chat);
    // 运行环境页只负责恢复启动条件。返回后保留已选助手和原步骤，不代用户继续。
    final step = !second
        ? 0
        : issue == null && _localBasePrepared(chat)
        ? continuation
        : 1;
    final motion = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 220);
    final height = MediaQuery.sizeOf(context).height;
    final short = height < 430;
    final inset = MediaQuery.sizeOf(context).width < 310 ? 12.0 : 22.0;
    final showAccounts =
        !_computerSession(chat) &&
        (step == 3 ||
            step == 0 && _owner != null && !_agentReady(chat) && !short);
    final actions = _ModelActions(
      chat: chat,
      guide: true,
      onNavigate: _leaveStep,
      height: 48,
    );
    final mainAction =
        step == 0 || issue != null || step == 2 && !chat.has('online')
        ? null
        : _command(step);
    return PopScope(
      canPop: !second,
      onPopInvokedWithResult: (popped, _) {
        if (!popped && second) _back(step);
      },
      child: StudioBackdrop(
        child: Scaffold(
          backgroundColor: Colors.transparent,
          body: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 482),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  _header(context, step, short, motion),
                  Expanded(
                    child: SingleChildScrollView(
                      key: ValueKey(step),
                      padding: EdgeInsets.fromLTRB(inset, 0, inset, 16),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          if (short && !showAccounts) actions,
                          SizedBox(
                            height: short
                                ? 16
                                : ((height - 595) * .20).clamp(12, 76),
                          ),
                          TweenAnimationBuilder<double>(
                            tween: Tween(begin: 0, end: 1),
                            duration: motion,
                            curve: Curves.easeOutCubic,
                            builder: (_, t, child) => Transform.translate(
                              offset: Offset(0, 10 * (1 - t)),
                              child: Opacity(opacity: t, child: child),
                            ),
                            child: _SetupContents(
                              chat: chat,
                              step: step,
                              program: program,
                              pick: _pick,
                              leave: _leaveStep,
                              accounts: showAccounts ? _accounts(step) : null,
                              skip: () => _prepared(null, null),
                            ),
                          ),
                          if (short && mainAction != null) ...[
                            const SizedBox(height: 16),
                            mainAction,
                          ],
                        ],
                      ),
                    ),
                  ),
                  if (!short && (!showAccounts || mainAction != null))
                    Padding(
                      padding: EdgeInsets.fromLTRB(
                        inset,
                        12,
                        inset,
                        height < 550 ? 12 : 24,
                      ),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          if (!showAccounts) actions,
                          if (mainAction != null) ...[
                            const SizedBox(height: 12),
                            mainAction,
                          ],
                        ],
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _accounts(int step) {
    final hint = _hint;
    final selected = step == 3 && program != null
        ? (program == 'DSH' ? 'DSH' : _sourceName(program!))
        : null;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (step == 0)
          Row(
            children: [
              Expanded(
                child: Text(
                  '账号与模型',
                  style: Theme.of(context).textTheme.titleMedium,
                ),
              ),
              TextButton(
                onPressed: () => _account(null),
                child: const Text('切换模型'),
              ),
            ],
          ),
        _HubGroup('', [
          _HubRow(
            Icons.person_outline_rounded,
            '登录账号',
            () => _account(_AccountView.signIn),
            detail: _compactGuide(context) ? null : 'DeepSeek、ChatGPT',
          ),
          _HubRow(
            Icons.key_outlined,
            '添加 API Key',
            _editing != null
                ? null
                : () => _account(_AccountView.channels, key: true),
            end: _editing != null
                ? const SizedBox.square(
                    dimension: 18,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                : null,
          ),
          if (selected != null)
            _HubRow(
              Icons.tune_rounded,
              '分配模型',
              () => _account(hint?.area ?? _AccountView.agents),
              detail: [selected, ?hint?.text].join(' · '),
            )
          else if (hint != null)
            _HubRow(Icons.tune_rounded, hint.text, () => _account(hint.area)),
        ]),
      ],
    );
  }

  Widget _header(BuildContext context, int step, bool short, Duration motion) {
    final colors = Theme.of(context).colorScheme;
    final side = math.min(76.0, MediaQuery.sizeOf(context).width / 2);
    final second = step > 0;
    return SizedBox(
      height: short ? 48 : 58,
      child: Row(
        children: [
          SizedBox(
            width: side,
            child: second
                ? Center(
                    child: BackButton(
                      style: IconButton.styleFrom(
                        backgroundColor: colors.surface.withValues(alpha: .82),
                      ),
                      onPressed: () => _back(step),
                    ),
                  )
                : Center(
                    child: IconButton(
                      tooltip: '调整外观',
                      icon: const Icon(Icons.palette_outlined),
                      style: IconButton.styleFrom(
                        backgroundColor: colors.surface.withValues(alpha: .82),
                      ),
                      onPressed: () {
                        _leaveStep();
                        showDouyaAppearance(context, chat);
                      },
                    ),
                  ),
          ),
          Expanded(
            child: Semantics(
              label: '第 ${step + 1} 步，共 5 步',
              child: Center(
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 94),
                  child: Row(
                    children: [
                      for (var i = 0; i < 5; i++)
                        Expanded(
                          child: AnimatedContainer(
                            duration: motion,
                            margin: const EdgeInsets.symmetric(horizontal: 3),
                            height: 3,
                            decoration: BoxDecoration(
                              color: colors.primary.withValues(
                                alpha: i <= step ? 1 : .16,
                              ),
                              borderRadius: BorderRadius.circular(2),
                            ),
                          ),
                        ),
                    ],
                  ),
                ),
              ),
            ),
          ),
          SizedBox(
            width: side,
            child: TextButton(
              style: TextButton.styleFrom(
                padding: const EdgeInsets.symmetric(horizontal: 6),
              ),
              onPressed: () {
                _leaveStep();
                chat.action('hubSkip');
              },
              child: const FittedBox(
                fit: BoxFit.scaleDown,
                child: Text('稍后设置'),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _command(int step) {
    if (step == 1 && chat.has('busy')) {
      final batch = chat.number('cancelBatch');
      return OutlinedButton(
        key: ValueKey(batch),
        onPressed: batch > 0
            ? () => chat.action('hubCancel', {'batch': batch})
            : null,
        child: Text(batch > 0 ? '取消准备' : '处理中'),
      );
    }
    final prepare = chat.text('prepare');
    final blocked =
        chat.has('busy') ||
        opening ||
        (step == 1 &&
            (chat.text('prepare') == 'BUSY' ||
                (chat.text('deviceAbi').isNotEmpty && !chat.has('arm64'))));
    return FilledButton(
      style: FilledButton.styleFrom(
        minimumSize: const Size(48, 50),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      ),
      onPressed: blocked
          ? null
          : () {
              if (_localRuntimeIssue(chat) != null) return;
              switch (step) {
                case 1:
                  // 检测结果已变化时让用户先确认新动作，不能把安装环境的点击变成启动服务。
                  if (!_computerSession(chat) &&
                      !chat.has('busy') &&
                      prepare == chat.text('prepare') &&
                      !_localBasePrepared(chat)) {
                    chat.action('hubPrepare');
                  }
                case 2:
                  _startDshConversation(chat);
                case 3:
                  _leaveStep();
                  setState(() => continuation = 4);
                case 4:
                  _finish();
              }
            },
      child: Text(switch (step) {
        2 => '开始对话',
        3 => '下一步',
        4 => program == null ? '进入工作台' : '开始对话',
        _ => _prepareLabel(chat),
      }),
    );
  }
}

class _SetupContents extends StatelessWidget {
  const _SetupContents({
    required this.chat,
    required this.step,
    required this.program,
    required this.pick,
    required this.leave,
    required this.accounts,
    required this.skip,
  });
  final ChatModel chat;
  final int step;
  final String? program;
  final VoidCallback pick;
  final VoidCallback leave;
  final Widget? accounts;
  final VoidCallback skip;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final available = chat.number('space') / 1073741824;
    final online = chat.has('online');
    final ready = _localBasePrepared(chat);
    final initialize = !const {
      'RECOVERY',
      'TOOLS',
      'START',
      'HEALTH',
    }.contains(chat.text('prepare'));
    final issue = _localRuntimeIssue(chat);
    final recovery = step == 0 ? null : issue;
    final abi = chat.text('deviceAbi');
    final memory = chat.number('deviceMemory') / 1073741824;
    final device = [
      if (abi.isNotEmpty) abi,
      if (memory > 0) '${memory.toStringAsFixed(1)} GB 内存',
    ].join(' · ');
    final selected = program == null
        ? ''
        : program == 'DSH'
        ? 'DSH'
        : _sourceName(program!);
    final busy = chat.has('busy');
    final short = _compactGuide(context);
    final inventory = step == 2 ? chat.rows('agentSetup') : const <Wire>[];
    final installed = <String>[
      if (step == 2 && !_computerSession(chat))
        for (final (id, label, _, _) in _agentPrograms)
          if (inventory.any(
            (entry) =>
                entry['program'] == id &&
                entry['state'] == 'INSTALLED' &&
                entry['invalidInventory'] != true,
          ))
            label,
    ];
    final room = available > 0 ? '可用 ${available.toStringAsFixed(1)} GB' : null;
    final engine =
        chat
                .rows('engines')
                .where((e) => e['name'] == chat.text('engine'))
                .firstOrNull?['label']
            as String?;
    final modeHint = chat.has('engineUnavailable')
        ? '请重新检测运行方式'
        : engine == null
        ? null
        : chat.has('engineFallback')
        ? '暂用 $engine'
        : chat.has('engineManual')
        ? '已选 $engine'
        : chat.has('engineRecommended')
        ? chat.has('engineVerified')
              ? '推荐 $engine'
              : '初步推荐 $engine'
        : '当前 $engine';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (!short) ...[
          if (step == 0)
            const _Sprout(size: 56)
          else
            DecoratedBox(
              decoration: BoxDecoration(
                color: colors.primary.withValues(alpha: .09),
                borderRadius: BorderRadius.circular(16),
              ),
              child: Padding(
                padding: const EdgeInsets.all(13),
                child: Icon(
                  step == 1
                      ? Icons.developer_mode_rounded
                      : Icons.task_alt_rounded,
                  color: colors.primary,
                  size: 25,
                ),
              ),
            ),
          const SizedBox(height: 14),
        ],
        Text(
          recovery?.title ??
              [
                '欢迎使用豆芽',
                initialize ? '初始化环境' : '准备本机环境',
                '选择你的助手',
                '账号与模型',
                '准备就绪',
              ][step],
          style: theme.textTheme.headlineSmall?.copyWith(
            fontWeight: FontWeight.w700,
          ),
        ),
        if (!(short && step == 0)) ...[
          const SizedBox(height: 8),
          Text(
            recovery?.detail ??
                [
                  '在哪里运行助手？',
                  busy
                      ? '准备期间可以先登录或添加 API Key。'
                      : initialize
                      ? '只安装 Ubuntu 和开发工具，助手由你选择。'
                      : '继续上次的本机设置。',
                  chat.has('baseReady')
                      ? '基础环境已就绪，可安装多个助手。'
                      : online
                      ? '本机服务已连接，可选用已有助手。'
                      : '可以先选择助手，稍后检查基础环境。',
                  selected.isEmpty
                      ? '可以先保存账号，稍后再分配给助手。'
                      : '为 $selected 选择账号和可用模型，也可以稍后设置。',
                  selected.isEmpty ? '从工作台打开文件或选择助手。' : '接下来使用 $selected。',
                ][step],
            style: theme.textTheme.bodyMedium?.copyWith(
              fontSize: 15,
              color: colors.onSurfaceVariant,
            ),
          ),
        ],
        SizedBox(height: short ? 12 : 20),
        if (step == 0 || recovery != null) ...[
          if (recovery != null)
            _SetupTile(
              Icons.layers_outlined,
              '运行环境',
              null,
              () => _pushHub(context, _RuntimePage(chat)),
            )
          else
            _SetupTile(
              Icons.phone_android_rounded,
              '使用本机',
              _computerSession(chat)
                  ? '请先断开远程连接'
                  : abi.isNotEmpty && !chat.has('arm64')
                  ? '需要 ARM64 设备'
                  : issue != null
                  ? issue.title
                  : busy
                  ? '查看准备进度'
                  : ready && chat.has('baseReady')
                  ? ['本机已就绪，选择助手', ?modeHint].join(' · ')
                  : ready && online
                  ? '本机服务已连接'
                  : [
                      '初始化环境，再选择助手',
                      [?modeHint, ?room].join(short ? '\n' : ' · '),
                    ].where((line) => line.isNotEmpty).join('\n'),
              _computerSession(chat) || (abi.isNotEmpty && !chat.has('arm64'))
                  ? null
                  : () {
                      leave();
                      if (issue != null) {
                        _pushHub(context, _RuntimePage(chat));
                      } else {
                        chat.action('hubNext');
                      }
                    },
            ),
          const SizedBox(height: 12),
          _SetupTile(Icons.dns_outlined, '连接电脑', '扫码或查找附近电脑', () {
            leave();
            chat.action('hubRemote');
          }),
          if (accounts != null) ...[const SizedBox(height: 16), accounts!],
        ] else if (step == 1) ...[
          if (busy)
            Material(
              color: colors.surface.withValues(alpha: .76),
              borderRadius: BorderRadius.circular(20),
              child: _PreparationStatus(chat),
            )
          else ...[
            _SetupTile(Icons.storage_outlined, '建议预留 4 GB', room, null),
            const SizedBox(height: 12),
            _SetupTile(
              Icons.layers_outlined,
              '启动方式',
              [?modeHint, if (device.isNotEmpty) device].join(' · '),
              () => _pushHub(context, _RuntimePage(chat)),
            ),
            if (chat.text('failure').isNotEmpty) ...[
              const SizedBox(height: 12),
              _SetupTile(
                Icons.warning_amber_rounded,
                chat.text('failure'),
                '查看诊断',
                () => chat.action('maintenance'),
              ),
            ],
          ],
          const SizedBox(height: 12),
          _SetupTile(
            Icons.tune_rounded,
            '精简模式',
            '仅显示常用入口',
            () => chat.action('hubOption', {
              'key': 'simple',
              'enabled': !chat.flag('simple'),
            }),
            trailing: Switch.adaptive(
              value: chat.flag('simple'),
              onChanged: (v) =>
                  chat.action('hubOption', {'key': 'simple', 'enabled': v}),
            ),
          ),
        ] else if (step == 2) ...[
          if (chat.has('online')) ...[
            _SetupTile(
              Icons.forum_outlined,
              'DSH',
              chat.text('currentModel').isEmpty
                  ? '本机已启动'
                  : _modelLabel(chat.text('currentModel')),
              null,
            ),
            const SizedBox(height: 12),
          ],
          _SetupTile(
            Icons.widgets_outlined,
            '安装或选择 Agent',
            installed.isEmpty
                ? 'Codex、Claude Code、Gemini 等'
                : '已安装 ${installed.take(3).join('、')}${installed.length > 3 ? '等' : ''}',
            busy ? null : pick,
          ),
          const SizedBox(height: 12),
          Center(
            child: TextButton(onPressed: skip, child: const Text('暂不安装')),
          ),
        ] else if (step == 3) ...[
          if (accounts != null) accounts!,
        ] else ...[
          _SetupTile(
            Icons.developer_mode_outlined,
            'Ubuntu ARM64',
            'Node.js · Python · Git',
            null,
          ),
          const SizedBox(height: 12),
          _SetupTile(
            Icons.widgets_outlined,
            selected.isEmpty ? '稍后安装 Agent' : selected,
            '重新选择',
            pick,
          ),
        ],
      ],
    );
  }
}

class _SetupTile extends StatelessWidget {
  const _SetupTile(
    this.icon,
    this.title,
    this.detail,
    this.onTap, {
    this.trailing,
  });
  final IconData icon;
  final String title;
  final String? detail;
  final VoidCallback? onTap;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return Pressable(
      enabled: onTap != null,
      child: Material(
        color: colors.surface.withValues(alpha: .73),
        borderRadius: BorderRadius.circular(20),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: Padding(
            padding: const EdgeInsets.fromLTRB(15, 14, 12, 14),
            child: Row(
              children: [
                if (MediaQuery.sizeOf(context).width >= 294 &&
                    MediaQuery.textScalerOf(context).scale(14) * 22 <=
                        MediaQuery.sizeOf(context).width) ...[
                  Container(
                    width: 40,
                    height: 40,
                    decoration: BoxDecoration(
                      color: colors.primary.withValues(alpha: .08),
                      borderRadius: BorderRadius.circular(13),
                    ),
                    child: Icon(icon, color: colors.primary, size: 21),
                  ),
                  const SizedBox(width: 13),
                ],
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(title, style: theme.textTheme.titleMedium),
                      if (detail?.isNotEmpty == true) ...[
                        const SizedBox(height: 3),
                        Text(
                          detail!,
                          style: theme.textTheme.bodySmall?.copyWith(
                            color: colors.onSurfaceVariant,
                          ),
                        ),
                      ],
                    ],
                  ),
                ),
                if (trailing != null)
                  trailing!
                else if (onTap != null)
                  Icon(
                    Icons.chevron_right_rounded,
                    size: 21,
                    color: colors.primary,
                  ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
