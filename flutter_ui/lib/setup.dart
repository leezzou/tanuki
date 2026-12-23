part of 'main.dart';

String _prepareLabel(ChatModel chat) => switch (chat.text('prepare')) {
  'RECOVERY' => '恢复上次更新',
  'TOOLS' => '补齐运行工具',
  'START' => '启动 DSH',
  'HEALTH' => '检查服务',
  'OPEN_CHAT' => '进入对话',
  'BUSY' => '准备中',
  _ => '下载并安装',
};

class _PreparationStatus extends StatefulWidget {
  const _PreparationStatus(this.chat);
  final ChatModel chat;
  @override
  State<_PreparationStatus> createState() => _PreparationStatusState();
}

class _PreparationStatusState extends State<_PreparationStatus> {
  late final Timer timer;
  final watch = Stopwatch()..start();
  @override
  void initState() {
    super.initState();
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
    final fraction = total > 0 && current >= 0
        ? (current / total).clamp(0.0, 1.0)
        : null;
    final seconds = math.max(watch.elapsed.inSeconds, chat.number('elapsed'));
    return Padding(
      padding: const EdgeInsets.all(18),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            chat.text('stage'),
            maxLines: 3,
            overflow: TextOverflow.ellipsis,
          ),
          const SizedBox(height: 12),
          LinearProgressIndicator(value: fraction),
          const SizedBox(height: 6),
          Text(
            [
              if (fraction != null) '${(fraction * 100).floor()}%',
              '已用 $seconds 秒',
            ].join(' · '),
            style: Theme.of(context).textTheme.bodySmall,
          ),
        ],
      ),
    );
  }
}

class DouyaSetup extends StatelessWidget {
  const DouyaSetup({super.key, required this.chat});
  final ChatModel chat;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final height = MediaQuery.sizeOf(context).height;
    final compact = height < 460;
    final actions = _ModelActions(chat: chat, guide: true);
    final ready = chat.has('online') && !chat.has('remote');
    final second = chat.text('guideStep') == 'ENVIRONMENT';
    final step = !second
        ? 0
        : ready
        ? 2
        : 1;
    final busy = chat.has('busy');
    final space = chat.number('space') / 1073741824;
    final title = ['欢迎使用豆芽', '准备本机环境', '选择你的助手'][step];
    return PopScope(
      canPop: !second,
      onPopInvokedWithResult: (popped, _) {
        if (!popped && second) chat.action('hubBack');
      },
      child: Scaffold(
        appBar: AppBar(
          backgroundColor: Colors.transparent,
          automaticallyImplyLeading: false,
          leading: second
              ? BackButton(onPressed: () => chat.action('hubBack'))
              : null,
          actions: [
            TextButton(
              onPressed: () => chat.action('hubSkip'),
              child: const Text('稍后设置'),
            ),
            const SizedBox(width: 8),
          ],
        ),
        body: Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 520),
            child: ListView(
              padding: EdgeInsets.fromLTRB(16, compact ? 8 : 22, 16, 32),
              children: [
                if (height < 300) ...[actions, const SizedBox(height: 16)],
                Row(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    for (var i = 0; i < 3; i++)
                      AnimatedContainer(
                        duration: chat.flag('reduceMotion')
                            ? Duration.zero
                            : const Duration(milliseconds: 200),
                        margin: const EdgeInsets.symmetric(horizontal: 3),
                        width: i == step ? 22 : 7,
                        height: 7,
                        decoration: BoxDecoration(
                          color: i == step
                              ? theme.colorScheme.primary
                              : theme.colorScheme.outlineVariant,
                          borderRadius: BorderRadius.circular(8),
                        ),
                      ),
                  ],
                ),
                if (!compact) ...[
                  const SizedBox(height: 28),
                  const Center(child: _Sprout(size: 76)),
                ],
                SizedBox(height: compact ? 8 : 18),
                AnimatedSwitcher(
                  duration: chat.flag('reduceMotion')
                      ? Duration.zero
                      : const Duration(milliseconds: 200),
                  child: Text(
                    title,
                    key: ValueKey(step),
                    style: theme.textTheme.headlineSmall?.copyWith(
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                ),
                const SizedBox(height: 10),
                Text(
                  [
                    '在手机上运行，或连接自己的电脑。',
                    '安装 Ubuntu ARM64、Node.js 和最新版 DSH。',
                    '本机已就绪。登录或填写 API Key 后，选择要使用的模型。',
                  ][step],
                  textAlign: TextAlign.center,
                  style: theme.textTheme.bodyMedium?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  ),
                ),
                if (height >= 300) ...[
                  SizedBox(height: compact ? 12 : 20),
                  actions,
                ],
                const SizedBox(height: 16),
                if (step == 0) ...[
                  _HubGroup('', [
                    _HubRow(
                      Icons.phone_android_rounded,
                      '使用本机',
                      chat.has('remote') ? null : () => chat.action('hubNext'),
                      detail: chat.has('remote')
                          ? '请先断开远程连接'
                          : ready
                          ? '本机已就绪'
                          : '在手机上准备运行环境',
                    ),
                    _HubRow(
                      Icons.dns_outlined,
                      '连接远程主机',
                      () => chat.action('hubRemote'),
                      detail: 'SSH 直连或中继',
                    ),
                  ]),
                ] else if (step == 1) ...[
                  _HubGroup('', [
                    _HubRow(
                      Icons.storage_outlined,
                      '建议预留 4 GB',
                      null,
                      detail: space > 0
                          ? '可用空间 ${space.toStringAsFixed(1)} GB'
                          : null,
                    ),
                    _HubRow(
                      Icons.layers_outlined,
                      '启动方式',
                      () => _pushHub(context, _RuntimePage(chat)),
                      detail:
                          chat
                                  .rows('engines')
                                  .where(
                                    (r) => r['name'] == chat.text('engine'),
                                  )
                                  .firstOrNull?['label']
                              as String?,
                    ),
                    if (busy) _PreparationStatus(chat),
                    if (!busy && chat.text('failure').isNotEmpty)
                      _HubRow(
                        Icons.warning_amber_rounded,
                        chat.text('failure'),
                        () => chat.action('maintenance'),
                        detail: '查看诊断',
                      ),
                  ]),
                  if (busy)
                    OutlinedButton(
                      onPressed: () => chat.action('hubCancel'),
                      child: const Text('取消准备'),
                    )
                  else
                    FilledButton(
                      onPressed: chat.text('prepare') == 'BUSY'
                          ? null
                          : () => chat.action('hubPrepare'),
                      child: Text(_prepareLabel(chat)),
                    ),
                ] else ...[
                  _HubGroup('', [
                    _HubRow(Icons.download_outlined, '安装其他 Agent', () async {
                      final navigator = chat.navigator;
                      await chat.action('hubDone');
                      if (navigator.currentContext != null)
                        await chooseAgent(
                          navigator.currentState!.overlay!.context,
                          chat,
                        );
                    }),
                  ]),
                  FilledButton(
                    onPressed: () => chat.action('hubDone'),
                    child: const Text('开始对话'),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}
