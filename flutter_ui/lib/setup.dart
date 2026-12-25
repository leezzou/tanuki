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

// 用户明确选择 DSH 时直接进入会话，已有会话沿用原来的选择。
Future<void> _startDshConversation(ChatModel chat) async {
  if (!chat.has('online') ||
      chat.has('remote') ||
      chat.has('cli') ||
      chat.has('creating'))
    return;
  if (chat.id.isEmpty && !await _openFirstSession(chat)) return;
  if (chat.has('online') &&
      !chat.has('remote') &&
      !chat.has('cli') &&
      chat.has('needsGuide')) {
    await chat.action('hubDone');
  }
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
  bool opening = false;

  void _back(int step) {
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

  void _pick() => chooseAgent(
    context,
    chat,
    onPrepared: (selected) {
      if (mounted)
        setState(() {
          program = selected;
          continuation = 3;
        });
    },
  );

  Future<void> _finish() async {
    if (opening) return;
    final selected = program;
    if (selected == null) {
      await chat.action('hubDone');
      return;
    }
    if (selected == 'DSH' && chat.has('online')) {
      await _startDshConversation(chat);
      return;
    }
    final scope = chat.text('agentScope');
    final source = chat.id;
    bool current() =>
        mounted &&
        scope == chat.text('agentScope') &&
        chat.id == source &&
        !chat.has('remote') &&
        !chat.has('sshOnly') &&
        _agentReady(chat);
    setState(() => opening = true);
    try {
      final args = <String, dynamic>{'program': selected};
      if (selected != 'DSH' && scope.isNotEmpty) {
        if (selected == 'ANTIGRAVITY') {
          await chat.action('agentInventory');
          if (!current()) return;
        }
        final response = await chat.query('hubLaunchOptions', {'scope': scope});
        if (!current()) return;
        final available = _agentOptions(Wire.from(response as Map), selected);
        if (available.isNotEmpty) {
          if (!mounted) return;
          final pick = await _pickLaunchModel(
            context,
            _sourceName(selected),
            selected,
            available,
          );
          if (pick == null || !current()) return;
          args.addAll({
            'profileId': pick.$1['id'],
            'revision': pick.$1['revision'],
            'model': pick.$2,
            'scope': scope,
          });
        } else if (selected == 'ANTIGRAVITY') {
          args.addAll({'scope': scope, 'useDefault': true});
        }
      }
      if (!current()) return;
      await chat.tryAction('agent', {...args, 'finishGuide': true});
    } on PlatformException catch (error) {
      if (mounted) chat.reportActionError(error);
    } finally {
      if (mounted) setState(() => opening = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final second = chat.text('guideStep') == 'ENVIRONMENT';
    final ready =
        !chat.has('remote') &&
        (chat.has('baseReady') ||
            chat.has('online') ||
            chat.text('prepare') == 'CHOOSE_AGENT');
    final step = !second
        ? 0
        : ready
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
      height: short ? 42 : 48,
    );
    final mainAction = step == 0 ? null : _command(step);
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
              onPressed: () => chat.action('hubSkip'),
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
    if (step == 1 && chat.has('busy'))
      return OutlinedButton(
        onPressed: () => chat.action('hubCancel'),
        child: const Text('取消准备'),
      );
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
    final ready =
        (chat.has('online') || chat.has('baseReady')) && !chat.has('remote');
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
          ['欢迎使用豆芽', '准备本机环境', '选择你的助手', '账号与模型', '准备就绪'][step],
          style: theme.textTheme.headlineSmall?.copyWith(
            fontWeight: FontWeight.w700,
          ),
        ),
        const SizedBox(height: 8),
        Text(
          [
            '想在哪里运行助手？',
            busy ? '准备期间可以先设置账号和模型。' : '安装 Ubuntu、Node.js、Python、Git 和编译工具。',
            '基础环境已就绪。可以安装多个 Agent，或稍后再选。',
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
        if (step == 0) ...[
          _SetupTile(
            Icons.phone_android_rounded,
            '使用本机',
            chat.has('remote')
                ? '请先断开远程连接'
                : abi.isNotEmpty && !chat.has('arm64')
                ? '需要 ARM64 设备'
                : ready && chat.has('engineUnavailable')
                ? '重新检测运行方式'
                : ready
                ? ['本机已就绪', ?modeHint].join(' · ')
                : device.isNotEmpty
                ? [?modeHint, device].join(' · ')
                : '在手机上运行，建议预留 4 GB',
            chat.has('remote') || (abi.isNotEmpty && !chat.has('arm64'))
                ? null
                : ready && chat.has('engineUnavailable')
                ? () => _pushHub(context, _RuntimePage(chat))
                : () => chat.action('hubNext'),
          ),
          const SizedBox(height: 12),
          _SetupTile(
            Icons.dns_outlined,
            '连接远程主机',
            'DSH Remote 扫码、SSH 或自建中继',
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
