// Copyright (c) 2026 yetone
// SPDX-License-Identifier: MIT
// 移植自 Magpie 的 plugins/routing/routing.css 和 client.js，适配豆芽的已保存配置。
part of 'main.dart';

class AgentRoutes extends StatefulWidget {
  const AgentRoutes({
    super.key,
    required this.profiles,
    required this.onEdit,
    required this.onAgents,
  });
  final List<Wire> profiles;
  final ValueChanged<Wire> onEdit;
  final VoidCallback onAgents;

  @override
  State<AgentRoutes> createState() => _AgentRoutesState();
}

String _shortChannel(String name) =>
    name == _channelNames['magpie'] ? 'Magpie' : name;

String _sourceName(String id) =>
    _agentPrograms.where((p) => p.$1 == id).firstOrNull?.$2 ?? id;

Color _sourceColor(String id, ColorScheme colors) {
  final color = switch (id) {
    'CODEX' => const Color(0xff6466ed),
    'CLAUDE' => const Color(0xffdb754e),
    'GEMINI' => const Color(0xff3284db),
    'OPENCODE' => const Color(0xffd69a00),
    'QWEN' => const Color(0xff9455df),
    'GOOSE' => const Color(0xffbf558e),
    'PI' => const Color(0xff239ca1),
    'ANTIGRAVITY' => const Color(0xff5076bf),
    _ => colors.primary,
  };
  return colors.brightness == Brightness.dark
      ? Color.lerp(color, Colors.white, .24)!
      : color;
}

class _RouteChannel {
  _RouteChannel(this.data)
    : agents = {
        ...?(data['agents'] as List?)?.whereType<String>().where(
          (a) => a.isNotEmpty,
        ),
        if (data['linked'] == true) 'DSH',
      };
  final Wire data;
  final Set<String> agents;
  String get id => data['id'] as String;
  String get name {
    final label = (data['name'] as String? ?? '').trim();
    return label.isNotEmpty
        ? label
        : _channelNames[data['provider']] ?? '自定义渠道';
  }

  String model(String agent) {
    if (_needsChoice(data, agent)) return '重新选择模型';
    final choice = (data['choices'] as Map?)?[agent] as String?;
    if (choice != null && choice.trim().isNotEmpty) return choice;
    return data['model'] as String? ?? '';
  }
}

class _AgentRoutesState extends State<AgentRoutes> {
  static const _perPage = 5;
  String? _source;
  String? _channel;

  void _select(_RouteChannel channel, String source) {
    setState(() {
      _channel = channel.id;
      _source = source;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final all = widget.profiles
        .map(_RouteChannel.new)
        .where((c) => c.agents.isNotEmpty)
        .toList();
    return Material(
      color: colors.surface,
      shape: RoundedRectangleBorder(
        side: BorderSide(color: colors.outlineVariant),
        borderRadius: BorderRadius.circular(14),
      ),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
        child: all.isEmpty
            ? Column(
                children: [
                  const SizedBox(height: 8),
                  Icon(
                    Icons.alt_route_rounded,
                    color: colors.primary,
                    size: 28,
                  ),
                  const SizedBox(height: 8),
                  Text('还没有关联渠道', style: theme.textTheme.titleMedium),
                  const SizedBox(height: 4),
                  Text(
                    '在渠道里选择要共享的 Agent',
                    style: theme.textTheme.bodySmall,
                    textAlign: TextAlign.center,
                  ),
                  TextButton(
                    onPressed: widget.onAgents,
                    child: const Text('切换 Agent'),
                  ),
                ],
              )
            : _diagram(context, all),
      ),
    );
  }

  Widget _diagram(BuildContext context, List<_RouteChannel> all) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    // 用渠道 ID 保持选择，返回编辑页后不沿用旧下标或旧模型。
    final selected =
        all.where((c) => c.id == _channel).firstOrNull ??
        all.where((c) => c.agents.contains(_source)).firstOrNull ??
        all.first;
    final source = selected.agents.contains(_source)
        ? _source!
        : selected.agents.first;
    final page = all.indexOf(selected) ~/ _perPage;
    final pages = (all.length / _perPage).ceil();
    final channels = all.skip(page * _perPage).take(_perPage).toList();
    final agents = channels.expand((c) => c.agents).toSet().toList();
    final color = _sourceColor(source, colors);
    final duration = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 160);
    void switchPage(int target) {
      final first = all[target * _perPage];
      _select(first, first.agents.first);
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          children: [
            Expanded(
              child: Text(
                '已关联 · ${all.length} 个渠道',
                style: theme.textTheme.bodySmall,
              ),
            ),
            if (pages > 1) ...[
              IconButton(
                tooltip: '上一页',
                onPressed: page == 0 ? null : () => switchPage(page - 1),
                icon: const Icon(Icons.chevron_left_rounded),
              ),
              Text('${page + 1}/$pages', style: theme.textTheme.bodySmall),
              IconButton(
                tooltip: '下一页',
                onPressed: page + 1 == pages
                    ? null
                    : () => switchPage(page + 1),
                icon: const Icon(Icons.chevron_right_rounded),
              ),
            ],
          ],
        ),
        if (agents.contains('DSH'))
          Text('DSH 仅列出可用渠道', style: theme.textTheme.bodySmall),
        const SizedBox(height: 14),
        LayoutBuilder(
          builder: (context, limits) {
            final width = limits.maxWidth;
            final small = width < 250;
            final hub = math.min(width * .16, 66.0);
            final gap = math.min(width * .084, 56.0);
            final left = math.min(width * .32, 124.0);
            final right = left + 2 * gap + hub;
            final scale = (MediaQuery.textScalerOf(context).scale(13) / 13)
                .clamp(1.0, 1.6);
            final agentStep = (small ? 56.0 : 64.0) * scale;
            final channelStep = 58.0 * scale;
            final height = math.max(
              agents.length * agentStep,
              channels.length * channelStep,
            );
            double agentY(int i) =>
                (height - (agents.length - 1) * agentStep) / 2 + i * agentStep;
            double channelY(int i) =>
                (height - (channels.length - 1) * channelStep) / 2 +
                i * channelStep;
            final wires = <(Offset, Offset, bool)>[
              for (final (i, id) in agents.indexed)
                (
                  Offset(left, agentY(i)),
                  Offset(left + gap, height / 2),
                  id == source,
                ),
              for (final (i, c) in channels.indexed)
                (
                  Offset(right - gap, height / 2),
                  Offset(right, channelY(i)),
                  c == selected,
                ),
            ];
            return SizedBox(
              height: height,
              child: Stack(
                children: [
                  Positioned.fill(
                    child: RepaintBoundary(
                      child: CustomPaint(
                        painter: _RouteWires(
                          wires,
                          colors.outlineVariant,
                          color,
                        ),
                      ),
                    ),
                  ),
                  for (final (i, id) in agents.indexed)
                    Positioned(
                      left: 0,
                      width: left,
                      top: agentY(i) - agentStep / 2 + 4,
                      height: agentStep - 8,
                      child: _RoutingNode(
                        title: _sourceName(id),
                        program: id,
                        active: id == source,
                        duration: duration,
                        color: _sourceColor(id, colors),
                        onTap: () => _select(
                          selected.agents.contains(id)
                              ? selected
                              : channels.firstWhere(
                                  (c) => c.agents.contains(id),
                                ),
                          id,
                        ),
                      ),
                    ),
                  Positioned(
                    left: left + gap,
                    width: hub,
                    top: height / 2 - hub * .58,
                    height: hub * 1.16,
                    child: DecoratedBox(
                      decoration: BoxDecoration(
                        color: colors.surface,
                        borderRadius: BorderRadius.circular(11),
                        border: Border.all(color: colors.onSurface),
                        boxShadow: [
                          BoxShadow(
                            color: colors.onSurface.withValues(alpha: .045),
                            spreadRadius: 3,
                          ),
                        ],
                      ),
                      child: Center(
                        child: Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            _Sprout(size: math.min(26, hub * .50)),
                            if (hub >= 46)
                              Text(
                                '豆芽',
                                textScaler: TextScaler.noScaling,
                                style: theme.textTheme.labelSmall?.copyWith(
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                          ],
                        ),
                      ),
                    ),
                  ),
                  for (final (i, c) in channels.indexed)
                    Positioned(
                      left: right,
                      right: 0,
                      top: channelY(i) - channelStep / 2 + 4,
                      height: channelStep - 8,
                      child: _RoutingNode(
                        title: c.name,
                        active: c == selected,
                        duration: duration,
                        detail: c.model(
                          c.agents.contains(source) ? source : c.agents.first,
                        ),
                        color: color,
                        onTap: () => _select(
                          c,
                          c.agents.contains(source) ? source : c.agents.first,
                        ),
                      ),
                    ),
                ],
              ),
            );
          },
        ),
        const SizedBox(height: 14),
        const Divider(),
        const SizedBox(height: 8),
        Row(
          children: [
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    '${_sourceName(source)}  →  ${selected.name}',
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: theme.textTheme.labelLarge,
                  ),
                  const SizedBox(height: 2),
                  Text(
                    selected.model(source),
                    maxLines: 3,
                    overflow: TextOverflow.ellipsis,
                    style: theme.textTheme.bodySmall?.copyWith(
                      fontFamily: 'monospace',
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 6),
            TextButton(
              onPressed: () => widget.onEdit(selected.data),
              child: const Text('修改'),
            ),
          ],
        ),
      ],
    );
  }
}

class _RoutingNode extends StatelessWidget {
  const _RoutingNode({
    required this.title,
    required this.active,
    required this.duration,
    required this.color,
    required this.onTap,
    this.detail,
    this.program,
  }) : assert((program == null) != (detail == null));
  final String? program;
  final String title;
  final String? detail;
  final bool active;
  final Duration duration;
  final Color color;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final agent = detail == null;
    final radius = BorderRadius.circular(agent ? 12 : 10);
    final titleText = Text(
      _shortChannel(title),
      semanticsLabel: title,
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: theme.textTheme.labelMedium?.copyWith(
        fontSize: 13,
        fontWeight: FontWeight.w600,
      ),
    );
    final dot = Container(
      width: 7,
      height: 7,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        color: agent
            ? color
            : active
            ? colors.onSurface
            : null,
        border: agent || active
            ? null
            : Border.all(color: colors.onSurfaceVariant),
      ),
    );
    return Semantics(
      button: true,
      selected: active,
      child: AnimatedContainer(
        duration: duration,
        curve: Curves.easeOut,
        decoration: BoxDecoration(
          border: Border.all(
            color: active ? colors.onSurface : colors.outlineVariant,
          ),
          borderRadius: radius,
        ),
        child: InkWell(
          borderRadius: radius,
          onTap: onTap,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 5),
            child: agent
                ? Column(
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      Icon(_agentGlyph(program!), color: color, size: 18),
                      const SizedBox(height: 2),
                      Row(
                        mainAxisAlignment: MainAxisAlignment.center,
                        children: [
                          dot,
                          const SizedBox(width: 4),
                          Flexible(child: titleText),
                        ],
                      ),
                    ],
                  )
                : Row(
                    children: [
                      dot,
                      const SizedBox(width: 5),
                      Expanded(
                        child: Column(
                          mainAxisAlignment: MainAxisAlignment.center,
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            titleText,
                            Text(
                              _modelLabel(detail!),
                              semanticsLabel: detail,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: theme.textTheme.bodySmall?.copyWith(
                                fontSize: 11,
                                fontFamily: 'monospace',
                              ),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
          ),
        ),
      ),
    );
  }
}

// 对应 Magpie 的 S 形曲线。仅给选中关系着色，静态配置不播放请求动画。
class _RouteWires extends CustomPainter {
  _RouteWires(this.wires, this.line, this.color);
  final List<(Offset, Offset, bool)> wires;
  final Color line;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 1.5;
    for (final highlight in [false, true]) {
      paint.color = highlight ? color : line;
      for (final (from, to, lit) in wires) {
        if (lit != highlight) continue;
        final x = (from.dx + to.dx) / 2;
        canvas.drawPath(
          Path()
            ..moveTo(from.dx, from.dy)
            ..cubicTo(x, from.dy, x, to.dy, to.dx, to.dy),
          paint,
        );
      }
    }
  }

  @override
  bool shouldRepaint(_RouteWires old) =>
      old.line != line ||
      old.color != color ||
      old.wires.length != wires.length ||
      wires.indexed.any((item) => old.wires[item.$1] != item.$2);
}
