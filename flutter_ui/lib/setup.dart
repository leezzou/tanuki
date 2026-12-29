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

  // 用户另开账号页或选择器后，原查询即便在返回后才完成，也不能接着启动旧助手。
  void _leaveStep() => _navigation++;

  void _back(int step) {
    _leaveStep();
    if (step > 2) {
      setState(() => continuation = step - 1);
    } else {
      setState(() {
        continuation = 2;
        program = null;
      });
      chat.action('hubBack');
    }
  }

  void _pick() {
    _leaveStep();
    chooseAgent(
      context,
      chat,
      onPrepared: (selected, revision) {
        if (mounted)
          setState(() {
            program = selected;
            customRevision = revision;
            continuation = 3;
          });
      },
    );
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
    final actions = _ModelActions(
      chat: chat,
      guide: true,
      onNavigate: _leaveStep,
      height: short ? 42 : 48,
    );
    final mainAction = step == 0 || issue != null ? null : _command(step);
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
                          if (short) actions,
                          SizedBox(
                            height: short
                                ? 16
                                : ((height - 520) * .24).clamp(14, 98),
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
                              skip: () => setState(() {
                                program = null;
                                continuation = 3;
                              }),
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
                  if (!short)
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
                          actions,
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

  Widget _header(BuildContext context, int step, bool short, Duration motion) {
    final colors = Theme.of(context).colorScheme;
    final side = math.min(76.0, MediaQuery.sizeOf(context).width / 2);
    final second = step > 0;
    return SizedBox(
      height: short ? 46 : 58,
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
                      onPressed: () => showDouyaAppearance(context, chat),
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
    final online = chat.has('online');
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
                  chat.action('hubPrepare');
                case 2:
                  if (online) {
                    _startDshConversation(chat);
                  } else {
                    _pick();
                  }
                case 3:
                  setState(() => continuation = 4);
                case 4:
                  _finish();
              }
            },
      child: Text(switch (step) {
        2 => online ? '开始对话' : '选择 Agent',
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
    required this.skip,
  });
  final ChatModel chat;
  final int step;
  final String? program;
  final VoidCallback pick;
  final VoidCallback skip;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final available = chat.number('space') / 1073741824;
    final online = chat.has('online');
    final ready = _localBasePrepared(chat);
    final issue = _localRuntimeIssue(chat);
    final recovery = step == 0 ? null : issue;
    final abi = chat.text('deviceAbi');
    final memory = chat.number('deviceMemory') / 1073741824;
    final device = [
      if (abi.isNotEmpty) abi,
      if (memory > 0) '${memory.toStringAsFixed(1)} GB 内存',
      if (available > 0) '可用 ${available.toStringAsFixed(1)} GB',
    ].join(' · ');
    final selected = program == null
        ? ''
        : program == 'DSH'
        ? 'DSH'
        : _sourceName(program!);
    final busy = chat.has('busy');
    final short = MediaQuery.sizeOf(context).height < 560;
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
            const _Sprout(size: 64)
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
          const SizedBox(height: 19),
        ],
        Text(
          recovery?.title ??
              ['欢迎使用豆芽', '准备本机环境', '选择你的助手', '账号与模型', '准备就绪'][step],
          style: theme.textTheme.headlineSmall?.copyWith(
            fontWeight: FontWeight.w700,
          ),
        ),
        const SizedBox(height: 8),
        Text(
          recovery?.detail ??
              [
                '想在哪里运行助手？',
                busy
                    ? '准备期间可以先设置账号和模型。'
                    : '安装 Ubuntu、Node.js、Python、Git 和编译工具。',
                chat.has('baseReady')
                    ? '基础环境已就绪。可以安装多个 Agent，或稍后再选。'
                    : online
                    ? '本机服务已连接。可以选用已有助手，稍后检查基础环境。'
                    : '可以先选择助手，稍后检查基础环境。',
                selected.isEmpty
                    ? '先添加账号或 API Key，稍后再分配给助手。'
                    : '为 $selected 选择账号和可用模型，也可以稍后设置。',
                selected.isEmpty ? '从工作台打开文件或选择助手。' : '接下来使用 $selected。',
              ][step],
          style: theme.textTheme.bodyMedium?.copyWith(
            fontSize: 15,
            color: colors.onSurfaceVariant,
          ),
        ),
        SizedBox(height: short ? 16 : 30),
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
              chat.has('remote')
                  ? '请先断开远程连接'
                  : abi.isNotEmpty && !chat.has('arm64')
                  ? '需要 ARM64 设备'
                  : issue != null
                  ? issue.title
                  : ready && chat.has('baseReady')
                  ? ['本机已就绪', ?modeHint].join(' · ')
                  : ready && online
                  ? '本机服务已连接'
                  : device.isNotEmpty
                  ? [?modeHint, device].join(' · ')
                  : '在手机上运行，建议预留 4 GB',
              chat.has('remote') || (abi.isNotEmpty && !chat.has('arm64'))
                  ? null
                  : issue != null
                  ? () => _pushHub(context, _RuntimePage(chat))
                  : () => chat.action('hubNext'),
            ),
          const SizedBox(height: 12),
          _SetupTile(
            Icons.dns_outlined,
            '连接电脑',
            '查找附近电脑、扫码或输入地址',
            () => chat.action('hubRemote'),
          ),
        ] else if (step == 1) ...[
          if (busy)
            Material(
              color: colors.surface.withValues(alpha: .76),
              borderRadius: BorderRadius.circular(20),
              child: _PreparationStatus(chat),
            )
          else ...[
            _SetupTile(
              Icons.storage_outlined,
              '建议预留 4 GB',
              available > 0 ? '可用空间 ${available.toStringAsFixed(1)} GB' : null,
              null,
            ),
            const SizedBox(height: 12),
            _SetupTile(
              Icons.layers_outlined,
              '启动方式',
              modeHint,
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
              () => _startDshConversation(chat),
            ),
            const SizedBox(height: 12),
          ],
          _SetupTile(
            Icons.widgets_outlined,
            '安装或选择 Agent',
            'Codex、Claude Code、DSH、Gemini 等',
            busy ? null : pick,
          ),
          const SizedBox(height: 12),
          _SetupTile(Icons.skip_next_outlined, '暂不安装', null, skip),
        ] else if (step == 3) ...[
          _SetupTile(
            Icons.person_outline_rounded,
            '登录账号',
            'DeepSeek、ChatGPT',
            () => _pushHub(
              context,
              _Accounts(chat, initial: _AccountView.signIn),
            ),
          ),
          const SizedBox(height: 12),
          _SetupTile(
            Icons.key_outlined,
            '添加 API Key',
            '管理渠道与多个模型',
            () => _pushHub(
              context,
              _Accounts(chat, initial: _AccountView.channels),
            ),
          ),
          if (selected.isNotEmpty) ...[
            const SizedBox(height: 12),
            _SetupTile(
              Icons.tune_rounded,
              '分配模型',
              selected,
              () => _pushHub(
                context,
                _Accounts(chat, initial: _AccountView.agents),
              ),
            ),
          ],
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
                if (MediaQuery.sizeOf(context).width >= 294) ...[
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
                          maxLines: 3,
                          overflow: TextOverflow.ellipsis,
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
