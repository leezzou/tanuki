part of 'main.dart';

/// 提示在当前页面上方短暂显示，点击、拖动和输入都交给下层页面。
class _ConfirmationLayer extends StatefulWidget {
  const _ConfirmationLayer({super.key, required this.chat});
  final ChatModel chat;

  @override
  State<_ConfirmationLayer> createState() => _ConfirmationLayerState();
}

class _ConfirmationLayerState extends State<_ConfirmationLayer> {
  late final StreamSubscription<(String, bool)> subscription;
  bool success = true;
  Timer? hide;
  String? text;

  @override
  void initState() {
    super.initState();
    subscription = widget.chat.confirmations.listen((value) {
      hide?.cancel();
      setState(() {
        text = value.$1.isEmpty ? null : value.$1;
        success = value.$2;
      });
      if (text == null) return;
      hide = Timer(
        Duration(milliseconds: success ? 2200 : 3600),
        () => setState(() => text = null),
      );
    });
  }

  @override
  void dispose() {
    hide?.cancel();
    unawaited(subscription.cancel());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final tiny = MediaQuery.sizeOf(context).height < 200;
    return IgnorePointer(
      child: Align(
        alignment: Alignment.topCenter,
        child: Padding(
          padding: EdgeInsets.fromLTRB(14, tiny ? 4 : 61, 14, 0),
          child: AnimatedSwitcher(
            duration: MediaQuery.disableAnimationsOf(context)
                ? Duration.zero
                : const Duration(milliseconds: 150),
            child: text == null
                ? null
                : Semantics(
                    key: ValueKey(text),
                    liveRegion: true,
                    child: Material(
                      elevation: 4,
                      shadowColor: colors.shadow.withValues(alpha: .23),
                      color: colors.inverseSurface,
                      borderRadius: BorderRadius.circular(21),
                      child: Padding(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 15,
                          vertical: 9,
                        ),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Icon(
                              success
                                  ? Icons.check_circle_rounded
                                  : Icons.info_outline_rounded,
                              size: 18,
                              color: colors.inversePrimary,
                            ),
                            const SizedBox(width: 8),
                            Flexible(
                              child: Text(
                                text!,
                                maxLines: tiny ? 1 : 2,
                                overflow: TextOverflow.ellipsis,
                                style: theme.textTheme.labelLarge?.copyWith(
                                  color: colors.onInverseSurface,
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
          ),
        ),
      ),
    );
  }
}

/// 对常见网关的冗余前缀使用短名，操作和无障碍朗读仍保留完整 ID。
String _modelLabel(String value) {
  final id = value.toLowerCase();
  if (id.startsWith('deepseek/deepseek-') || id.startsWith('deepseek-')) {
    return 'DeepSeek ${shortModelName(value)}';
  }
  return value;
}

class _QuickTasks extends StatelessWidget {
  const _QuickTasks(
    this.chat,
    this.open, {
    required this.compact,
    required this.height,
  });
  final bool compact;
  final double height;
  final ChatModel chat;
  final ValueChanged<String> open;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final hour = DateTime.now().hour;
    final greeting = hour < 5
        ? '夜深了'
        : hour < 12
        ? '上午好'
        : hour < 18
        ? '下午好'
        : '晚上好';
    final agent = chat.text('agent');
    final actions = [
      (
        Icons.folder_open_rounded,
        '梳理项目',
        '目录和运行方式',
        '阅读当前项目，梳理目录结构、运行方式和主要模块。',
        colors.primary,
      ),
      (
        Icons.difference_outlined,
        '检查改动',
        '查找遗漏与风险',
        '检查尚未提交的改动，列出可能的问题和验证建议。',
        const Color(0xff9063cf),
      ),
      (
        Icons.terminal_rounded,
        '分析报错',
        '定位失败原因',
        '请帮我定位下面的报错，给出验证步骤。\n',
        const Color(0xffbd7b23),
      ),
      (
        Icons.code_rounded,
        '写个脚本',
        '描述想自动化的事',
        '帮我写一个脚本，实现以下功能。\n',
        const Color(0xff3984bc),
      ),
    ];
    return ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: 480),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (!compact) ...[
            const _Sprout(size: 46),
            const SizedBox(height: 14),
            Text(
              greeting,
              style: theme.textTheme.headlineSmall?.copyWith(
                fontWeight: FontWeight.w600,
              ),
            ),
            const SizedBox(height: 6),
            Text(
              '今天想做点什么？',
              style: theme.textTheme.bodyMedium?.copyWith(
                color: colors.onSurfaceVariant,
              ),
            ),
          ],
          if (!compact || height >= 262)
            Wrap(
              alignment: WrapAlignment.center,
              children: [
                if (!chat.has('relayOnly'))
                  TextButton.icon(
                    onPressed: () => open('agents'),
                    icon: const Icon(Icons.memory_rounded, size: 16),
                    label: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text(agent.isEmpty ? 'DSH' : agent),
                        const Icon(Icons.expand_more_rounded, size: 16),
                      ],
                    ),
                  ),
                if (_canChoosePermission(chat)) _PermissionButton(chat),
                TextButton.icon(
                  onPressed: () => open('hosts'),
                  icon: const Icon(Icons.dns_outlined, size: 16),
                  label: Text(
                    _hostLabel(chat) == '远程主机' ? '切换主机' : _hostLabel(chat),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
          if (!compact || height >= 262) SizedBox(height: compact ? 6 : 16),
          if (height < 152)
            SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Row(
                children: [
                  for (final (icon, title, _, prompt, _) in actions)
                    Padding(
                      padding: const EdgeInsetsDirectional.only(end: 8),
                      child: ActionChip(
                        avatar: Icon(icon, size: 17),
                        label: Text(title),
                        onPressed: () => chat.insert(prompt),
                      ),
                    ),
                ],
              ),
            )
          else
            LayoutBuilder(
              builder: (context, bounds) {
                final small =
                    bounds.maxWidth < 260 ||
                    !compact &&
                        (bounds.maxWidth < 280 ||
                            MediaQuery.textScalerOf(context).scale(14) > 19);
                final hideIcon =
                    compact &&
                    bounds.maxWidth <
                        10 * MediaQuery.textScalerOf(context).scale(14) + 136;
                final width = small
                    ? bounds.maxWidth
                    : (bounds.maxWidth - 10) / 2;
                return Wrap(
                  spacing: 10,
                  runSpacing: 10,
                  children: [
                    for (final (icon, title, subtitle, prompt, tint) in actions)
                      SizedBox(
                        width: width,
                        child: Material(
                          color: colors.onSurface.withValues(alpha: .045),
                          borderRadius: BorderRadius.circular(17),
                          clipBehavior: Clip.antiAlias,
                          child: InkWell(
                            onTap: () => chat.insert(prompt),
                            child: Padding(
                              padding: EdgeInsets.symmetric(
                                horizontal: 10,
                                vertical: compact ? 8 : 12,
                              ),
                              child: Row(
                                children: [
                                  if (!hideIcon) ...[
                                    DecoratedBox(
                                      decoration: BoxDecoration(
                                        color: tint.withValues(alpha: .13),
                                        borderRadius: BorderRadius.circular(10),
                                      ),
                                      child: Padding(
                                        padding: const EdgeInsets.all(8),
                                        child: Icon(
                                          icon,
                                          size: 18,
                                          color: tint,
                                        ),
                                      ),
                                    ),
                                    const SizedBox(width: 8),
                                  ],
                                  Expanded(
                                    child: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          title,
                                          maxLines: 1,
                                          overflow: TextOverflow.ellipsis,
                                          style: theme.textTheme.titleSmall
                                              ?.copyWith(
                                                fontWeight: FontWeight.w600,
                                              ),
                                        ),
                                        if (!compact)
                                          Text(
                                            subtitle,
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: theme.textTheme.bodySmall
                                                ?.copyWith(fontSize: 12),
                                          ),
                                      ],
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        ),
                      ),
                  ],
                );
              },
            ),
        ],
      ),
    );
  }
}
