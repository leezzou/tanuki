part of 'main.dart';

Future<void> showDouyaAppearance(BuildContext context, ChatModel chat) =>
    _pushHub(context, _AppearancePage(chat));

/// 系统可对标题和正文采用不同缩放曲线，保留系统曲线再按应用偏好放大。
class _ExpandedText extends TextScaler {
  const _ExpandedText(this.base, this.percent);
  final TextScaler base;
  final int percent;
  @override
  double get textScaleFactor => scale(14) / 14;
  @override
  double scale(double fontSize) => base.scale(fontSize) * percent / 100;
  @override
  bool operator ==(Object other) =>
      other is _ExpandedText && base == other.base && percent == other.percent;
  @override
  int get hashCode => Object.hash(base, percent);
}

TextScaler _scaledText(TextScaler base, int percent) =>
    percent == 110 || percent == 120 ? _ExpandedText(base, percent) : base;

StudioTone? _readTone(Wire? entry, Brightness brightness) {
  final raw = entry?[brightness.name];
  if (raw is! Map || raw['primary'] is! int || raw['tint'] is! int) return null;
  final stops = raw['stops'];
  if (stops is! List || stops.length != 3 || stops.any((s) => s is! int))
    return null;
  return (
    primary: Color(raw['primary'] as int),
    tint: Color(raw['tint'] as int),
    start: Color(stops[0] as int),
    middle: Color(stops[1] as int),
    end: Color(stops[2] as int),
  );
}

Wire? _activeAccent(ChatModel chat) => chat
    .rows('accents')
    .where((v) => v['id'] == chat.text('accent'))
    .firstOrNull;
StudioTone? _activeTone(ChatModel chat, Brightness mode) =>
    _readTone(_activeAccent(chat), mode);

const _appearanceModes = [('light', '浅色'), ('dark', '深色'), ('system', '跟随系统')];
const _appearanceSizes = [(100, '跟随系统'), (110, '大号'), (120, '特大号')];

String _appearanceDescription(ChatModel chat) {
  final title = _activeAccent(chat)?['title'] ?? '豆芽绿';
  final mode =
      _appearanceModes
          .where((m) => m.$1 == chat.text('appearanceMode'))
          .firstOrNull
          ?.$2 ??
      '跟随系统';
  final font = chat.number('textPercent');
  return [mode, title, if (font > 100) '字号 $font%'].join(' · ');
}

class _AppearancePage extends StatelessWidget {
  const _AppearancePage(this.chat);
  final ChatModel chat;
  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: chat,
    builder: (context, _) {
      final theme = Theme.of(context);
      final colors = theme.colorScheme;
      final rawMode = chat.text('appearanceMode');
      final mode = rawMode.isEmpty ? 'system' : rawMode;
      final accent = _activeAccent(chat);
      final swatches = chat.rows('accents');
      final error = chat.text('appearanceError');
      final busy = chat.has('appearanceBusy');
      final writable = !busy && error != 'LOAD';
      final percent = chat.optionalNumber('textPercent') ?? 100;
      final reduced = MediaQuery.disableAnimationsOf(context);
      final duration = reduced
          ? Duration.zero
          : const Duration(milliseconds: 160);
      void set(String key, [String? value]) => chat.action('hubAppearance', {
        'key': key,
        if (value != null) 'value': value,
      });

      Widget choice(
        String name,
        bool selected,
        Widget child,
        VoidCallback onTap,
      ) => Semantics(
        button: true,
        label: name,
        selected: selected,
        enabled: writable,
        child: Pressable(
          enabled: writable,
          child: InkWell(
            onTap: writable ? onTap : null,
            borderRadius: BorderRadius.circular(15),
            child: ExcludeSemantics(
              child: Padding(
                padding: const EdgeInsets.symmetric(vertical: 6, horizontal: 2),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    child,
                    const SizedBox(height: 8),
                    Text(
                      name,
                      textAlign: TextAlign.center,
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: selected
                            ? colors.primary
                            : colors.onSurfaceVariant,
                        fontWeight: selected
                            ? FontWeight.w700
                            : FontWeight.w500,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      );

      Widget group(
        String title,
        int count,
        int maxColumns,
        Widget Function(int) item,
      ) => _HubGroup(title, [
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
          child: LayoutBuilder(
            builder: (context, bounds) {
              final size = MediaQuery.textScalerOf(context).scale(13);
              final minWidth = math.max(
                48.0,
                size * (maxColumns == 6 ? 3.6 : 4.6),
              );
              final columns = maxColumns == 6 && bounds.maxWidth >= minWidth * 6
                  ? 6
                  : bounds.maxWidth >= minWidth * 3
                  ? 3
                  : bounds.maxWidth >= minWidth * 2
                  ? 2
                  : 1;
              return Wrap(
                alignment: WrapAlignment.center,
                runSpacing: 8,
                children: [
                  for (var i = 0; i < count; i++)
                    SizedBox(width: bounds.maxWidth / columns, child: item(i)),
                ],
              );
            },
          ),
        ),
      ]);
      return StudioBackdrop(
        child: Scaffold(
          backgroundColor: Colors.transparent,
          appBar: AppBar(
            backgroundColor: Colors.transparent,
            centerTitle: true,
            title: const Text('外观与字号'),
            actions: [
              IconButton(
                tooltip: '恢复默认外观',
                onPressed:
                    writable &&
                        (mode != 'system' ||
                            (accent?['id'] ?? 'sprout') != 'sprout' ||
                            percent != 100)
                    ? () => set('reset')
                    : null,
                icon: const Icon(Icons.restart_alt_rounded),
              ),
            ],
          ),
          body: Align(
            alignment: Alignment.topCenter,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 620),
              child: SingleChildScrollView(
                padding: const EdgeInsets.fromLTRB(16, 10, 16, 24),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    if (error.isNotEmpty)
                      Padding(
                        padding: const EdgeInsets.only(bottom: 12),
                        child: Material(
                          color: colors.errorContainer,
                          borderRadius: BorderRadius.circular(18),
                          child: Padding(
                            padding: const EdgeInsets.all(12),
                            child: Wrap(
                              crossAxisAlignment: WrapCrossAlignment.center,
                              children: [
                                Text(
                                  error == 'LOAD' ? '未能读取外观' : '未能保存，请重试',
                                  style: TextStyle(
                                    color: colors.onErrorContainer,
                                  ),
                                ),
                                if (error == 'LOAD')
                                  TextButton(
                                    onPressed: busy
                                        ? null
                                        : () => set('reload'),
                                    child: const Text('重新读取'),
                                  ),
                              ],
                            ),
                          ),
                        ),
                      ),
                    group('显示模式', _appearanceModes.length, 3, (i) {
                      final (key, name) = _appearanceModes[i];
                      final selected = mode == key;
                      return choice(
                        name,
                        selected,
                        AnimatedContainer(
                          duration: duration,
                          constraints: const BoxConstraints(maxWidth: 122),
                          padding: const EdgeInsets.all(3),
                          decoration: BoxDecoration(
                            borderRadius: BorderRadius.circular(17),
                            border: Border.all(
                              color: selected
                                  ? colors.primary
                                  : Colors.transparent,
                              width: 2,
                            ),
                          ),
                          child: AspectRatio(
                            aspectRatio: .82,
                            child: ClipRRect(
                              borderRadius: BorderRadius.circular(12),
                              child: CustomPaint(
                                painter: _ModePreview(
                                  key,
                                  _readTone(accent, Brightness.light),
                                  _readTone(accent, Brightness.dark),
                                ),
                              ),
                            ),
                          ),
                        ),
                        () => set('mode', key),
                      );
                    }),
                    if (swatches.isNotEmpty)
                      group('主题色', swatches.length, 6, (i) {
                        final row = swatches[i];
                        final selected =
                            row['id'] == (accent?['id'] ?? 'sprout');
                        final primary =
                            _readTone(row, theme.brightness)?.primary ??
                            colors.primary;
                        return choice(
                          row['title'] as String,
                          selected,
                          AnimatedContainer(
                            width: 42,
                            height: 42,
                            duration: duration,
                            padding: const EdgeInsets.all(3),
                            decoration: BoxDecoration(
                              shape: BoxShape.circle,
                              border: Border.all(
                                width: 2,
                                color: selected ? primary : Colors.transparent,
                              ),
                            ),
                            child: DecoratedBox(
                              decoration: BoxDecoration(
                                color: primary,
                                shape: BoxShape.circle,
                              ),
                              child: selected
                                  ? Icon(
                                      Icons.check_rounded,
                                      color: colors.onPrimary,
                                      size: 20,
                                    )
                                  : null,
                            ),
                          ),
                          () => set('accent', row['id'] as String),
                        );
                      }),
                    group('界面字号', _appearanceSizes.length, 3, (i) {
                      final (value, name) = _appearanceSizes[i];
                      final selected = percent == value;
                      return choice(
                        name,
                        selected,
                        AnimatedContainer(
                          duration: duration,
                          constraints: const BoxConstraints(minHeight: 52),
                          alignment: Alignment.center,
                          decoration: BoxDecoration(
                            borderRadius: BorderRadius.circular(13),
                            border: Border.all(
                              color: selected
                                  ? colors.primary
                                  : Colors.transparent,
                              width: 1.5,
                            ),
                            color: selected
                                ? colors.primaryContainer
                                : colors.surfaceContainerLowest,
                          ),
                          child: Text(
                            '芽',
                            style: TextStyle(
                              fontSize: 20.0 * value / 100,
                              fontWeight: FontWeight.w600,
                              color: selected
                                  ? colors.onPrimaryContainer
                                  : colors.onSurface,
                            ),
                          ),
                        ),
                        () => set('text', value.toString()),
                      );
                    }),
                  ],
                ),
              ),
            ),
          ),
        ),
      );
    },
  );
}

/// 用简化的气泡与输入框预览主题，不读取会话内容。
class _ModePreview extends CustomPainter {
  const _ModePreview(this.mode, this.light, this.dark);
  final String mode;
  final StudioTone? light;
  final StudioTone? dark;
  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint();
    canvas.scale(size.width / 100, size.height / 122);
    void pill(double x, double y, double width, double height, Color color) {
      paint.color = color;
      canvas.drawRRect(
        RRect.fromRectAndRadius(
          Rect.fromLTWH(x, y, width, height),
          Radius.circular(height / 2),
        ),
        paint,
      );
    }

    void draw(bool night) {
      final tone = night ? dark : light;
      final accent =
          tone?.primary ??
          (night ? const Color(0xff79ddbb) : const Color(0xff09654e));
      final panel = night ? const Color(0xff2d3033) : Colors.white;
      final ink = night ? Colors.white : Colors.black;
      final rect = const Rect.fromLTWH(0, 0, 100, 122);
      paint.color =
          tone?.start ??
          (night ? const Color(0xff112f29) : const Color(0xffd3ede4));
      canvas.drawRect(rect, paint);
      pill(7, 9, 13, 13, panel);
      pill(25, 9, 33, 13, panel);
      pill(80, 9, 13, 13, panel);
      pill(44, 35, 47, 17, accent);
      pill(54, 42, 27, 3, night ? Colors.black38 : Colors.white70);
      pill(10, 62, 9, 9, accent);
      pill(24, 64, 54, 4, ink.withValues(alpha: .38));
      pill(24, 73, 44, 4, ink.withValues(alpha: .24));
      pill(24, 82, 30, 4, ink.withValues(alpha: .24));
      pill(7, 97, 86, 18, panel);
      pill(78, 100, 12, 12, accent);
    }

    draw(mode == 'dark');
    if (mode == 'system') {
      canvas.save();
      canvas.clipRect(const Rect.fromLTWH(50, 0, 50, 122));
      draw(true);
      canvas.restore();
    }
  }

  @override
  bool shouldRepaint(_ModePreview old) =>
      old.mode != mode || old.light != light || old.dark != dark;
}
