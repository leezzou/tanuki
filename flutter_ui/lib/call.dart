part of 'main.dart';

class CallPage extends StatefulWidget {
  const CallPage({super.key, required this.chat});
  final ChatModel chat;
  @override
  State<CallPage> createState() => _CallPageState();
}

class _CallPageState extends State<CallPage> {
  bool _ended = false;

  // 退场动画期间页面仍然存活，必须在路由弹出时就停止识别。
  void _hangup() {
    if (_ended) return;
    _ended = true;
    unawaited(widget.chat.action('hangup'));
  }

  @override
  void dispose() {
    _hangup();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final chat = widget.chat;
    final colors = Theme.of(context).colorScheme;
    final content = Scaffold(
      appBar: AppBar(title: const Text('语音通话')),
      body: ListenableBuilder(
        listenable: chat,
        builder: (context, _) {
          final phase = chat.text('voice');
          final speaking = phase == 'speaking';
          final waiting = phase == 'waiting';
          final muted = chat.has('muted');
          final duplex = chat.has('duplex');
          final hearing = !muted && chat.has('hearing');
          final partial = hearing ? chat.text('partial') : '';
          final message = switch (phase) {
            'listening' => '正在听',
            'waiting' => '等待回复',
            'speaking' => '正在回答',
            'starting' => '连接语音服务…',
            'muted' => '麦克风已关闭',
            'error' => '语音不可用',
            _ =>
              '和 ${chat.text('agent').isEmpty ? 'DSH' : chat.text('agent')} 通话',
          };
          final active = phase.isNotEmpty && phase != 'error';
          final caption = chat.text('caption');
          final compact = MediaQuery.sizeOf(context).height < 400;
          return Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 560),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  // 字幕可滚动，底部通话控件始终可触达。
                  Flexible(
                    child: SingleChildScrollView(
                      padding: EdgeInsets.symmetric(
                        horizontal: 16,
                        vertical: compact ? 6 : 16,
                      ),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          if (!compact) ...[
                            _CallIndicator(
                              speaking: speaking,
                              muted: muted,
                              hearing: hearing,
                              level: chat.number('micLevel'),
                            ),
                            const SizedBox(height: 24),
                          ],
                          if (active && phase != 'starting') ...[
                            Text(
                              muted
                                  ? '已静音'
                                  : duplex
                                  ? hearing
                                        ? '全双工 · 正在收音'
                                        : '正在连接麦克风'
                                  : '兼容模式 · 交替收音',
                              style: Theme.of(context).textTheme.labelLarge
                                  ?.copyWith(
                                    color: hearing
                                        ? colors.primary
                                        : colors.onSurfaceVariant,
                                  ),
                            ),
                            const SizedBox(height: 8),
                          ],
                          Text(
                            message,
                            textAlign: TextAlign.center,
                            style: Theme.of(context).textTheme.titleLarge,
                          ),
                          const SizedBox(height: 16),
                          Text(
                            caption.isNotEmpty
                                ? caption
                                : active
                                ? muted
                                      ? '恢复麦克风后继续'
                                      : '说完后自动发送'
                                : '语音识别可能联网，文字自动发送到当前对话。离开即挂断。',
                            maxLines: 7,
                            overflow: TextOverflow.ellipsis,
                            textAlign: TextAlign.center,
                            style: TextStyle(
                              color: colors.onSurfaceVariant,
                              height: 1.6,
                            ),
                          ),
                          if (partial.isNotEmpty) ...[
                            const SizedBox(height: 14),
                            Text(
                              partial,
                              maxLines: 3,
                              overflow: TextOverflow.ellipsis,
                              textAlign: TextAlign.center,
                              style: Theme.of(context).textTheme.titleMedium
                                  ?.copyWith(color: colors.primary),
                            ),
                          ] else if (hearing &&
                              duplex &&
                              (speaking || waiting)) ...[
                            const SizedBox(height: 12),
                            Text(
                              '可以直接开口打断',
                              style: TextStyle(color: colors.primary),
                            ),
                          ],
                          if (!compact) const SizedBox(height: 12),
                          if (!chat.has('cli') &&
                              chat.text('approval').isNotEmpty)
                            TextButton(
                              onPressed: () => reviewPermission(context, chat),
                              child: Text(chat.text('approval')),
                            ),
                        ],
                      ),
                    ),
                  ),
                  Padding(
                    padding: EdgeInsets.only(bottom: compact ? 4 : 16),
                    child: !active
                        ? FilledButton.icon(
                            onPressed: chat.has('running')
                                ? null
                                : () => chat.action('call'),
                            icon: const Icon(Icons.call_rounded),
                            label: Text(
                              chat.has('running') ? '请等待当前回复完成' : '开始通话',
                            ),
                          )
                        : Wrap(
                            alignment: WrapAlignment.center,
                            spacing: compact ? 8 : 16,
                            children: [
                              IconButton.filledTonal(
                                tooltip: muted ? '恢复麦克风' : '静音',
                                onPressed: () => chat.action('mute'),
                                icon: Icon(muted ? Icons.mic_off : Icons.mic),
                              ),
                              if (speaking || waiting)
                                IconButton.filledTonal(
                                  tooltip: '打断',
                                  onPressed: () => chat.action('interrupt'),
                                  icon: const Icon(Icons.skip_next_rounded),
                                ),
                              IconButton.filled(
                                style: IconButton.styleFrom(
                                  backgroundColor: colors.error,
                                  foregroundColor: colors.onError,
                                ),
                                tooltip: '挂断',
                                onPressed: () => Navigator.pop(context),
                                icon: const Icon(Icons.call_end),
                              ),
                            ],
                          ),
                  ),
                ],
              ),
            ),
          );
        },
      ),
    );
    return PopScope<void>(
      onPopInvokedWithResult: (didPop, _) {
        if (didPop) _hangup();
      },
      child: content,
    );
  }
}

/// 内圈表示助手播报，外圈大小只随设备返回的麦克风音量变化。
class _CallIndicator extends StatelessWidget {
  const _CallIndicator({
    required this.speaking,
    required this.hearing,
    required this.muted,
    required this.level,
  });
  final bool speaking;
  final bool hearing;
  final bool muted;
  final int level;

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final amplitude = hearing ? level.clamp(0, 100) / 100 : 0.0;
    final duration = MediaQuery.disableAnimationsOf(context)
        ? Duration.zero
        : const Duration(milliseconds: 110);
    return SizedBox.square(
      dimension: 184,
      child: Stack(
        alignment: Alignment.center,
        children: [
          AnimatedContainer(
            duration: duration,
            width: 148 + 36 * amplitude,
            height: 148 + 36 * amplitude,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: colors.primary.withValues(
                alpha: hearing ? .05 + .11 * amplitude : 0,
              ),
            ),
          ),
          AnimatedContainer(
            duration: duration,
            width: speaking ? 136 : 120,
            height: speaking ? 136 : 120,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: colors.primary.withValues(alpha: muted ? .04 : .10),
              border: speaking
                  ? Border.all(
                      color: colors.primary.withValues(alpha: .45),
                      width: 2,
                    )
                  : null,
            ),
            child: const Center(child: _Sprout(size: 76)),
          ),
        ],
      ),
    );
  }
}
