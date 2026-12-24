part of 'main.dart';

/// 把引导、对话和账户页面放在同一背景上。背景只画一次，不随消息逐字重绘。
class _StudioBackdrop extends StatelessWidget {
  const _StudioBackdrop({required this.child});
  final Widget child;
  @override
  Widget build(BuildContext context) {
    final dark = Theme.of(context).brightness == Brightness.dark;
    return DecoratedBox(
      decoration: BoxDecoration(
        gradient: LinearGradient(
          begin: const Alignment(.7, -1),
          end: const Alignment(-.55, 1),
          stops: const [0, .56, 1],
          colors: dark
              ? const [Color(0xff112f29), Color(0xff151e20), Color(0xff19252b)]
              : const [Color(0xffd3ede4), Color(0xfff0f7f5), Color(0xffe1eff4)],
        ),
      ),
      child: child,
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
  const _QuickTasks(this.chat, this.open);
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
          const SizedBox(height: 16),
          LayoutBuilder(
            builder: (context, bounds) {
              final small =
                  bounds.maxWidth < 280 ||
                  MediaQuery.textScalerOf(context).scale(14) > 19;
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
                            padding: const EdgeInsets.symmetric(
                              horizontal: 10,
                              vertical: 12,
                            ),
                            child: Row(
                              children: [
                                DecoratedBox(
                                  decoration: BoxDecoration(
                                    color: tint.withValues(alpha: .13),
                                    borderRadius: BorderRadius.circular(10),
                                  ),
                                  child: Padding(
                                    padding: const EdgeInsets.all(8),
                                    child: Icon(icon, size: 18, color: tint),
                                  ),
                                ),
                                const SizedBox(width: 8),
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
