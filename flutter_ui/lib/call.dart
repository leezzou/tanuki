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
          final message = switch (phase) {
            'listening' => '正在听',
            'waiting' => '等待回复',
            'speaking' => '正在朗读',
            'starting' => '连接语音服务…',
            'muted' => '麦克风已关闭',
            'error' => '语音不可用',
            _ =>
              '和 ${chat.text('agent').isEmpty ? 'DSH' : chat.text('agent')} 通话',
          };
          final active = phase.isNotEmpty && phase != 'error';
          final caption = chat.text('caption');
          return Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 560),
              child: SingleChildScrollView(
                padding: const EdgeInsets.all(22),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    AnimatedContainer(
                      duration: const Duration(milliseconds: 180),
                      padding: EdgeInsets.all(speaking ? 44 : 32),
                      decoration: BoxDecoration(
                        shape: BoxShape.circle,
                        color: colors.primary.withValues(
                          alpha: muted ? .04 : .10,
                        ),
                      ),
                      child: const _Sprout(size: 76),
                    ),
                    const SizedBox(height: 32),
                    Text(
                      message,
                      textAlign: TextAlign.center,
                      style: Theme.of(context).textTheme.titleLarge,
                    ),
                    const SizedBox(height: 18),
                    Text(
                      caption.isNotEmpty
                          ? caption
                          : active
                          ? '说完稍作停顿，识别完成后自动发送。'
                          : '使用系统语音识别和朗读服务，可能需要联网。识别后的文字会自动发送到当前对话。离开页面或切到后台即结束通话。',
                      maxLines: 7,
                      overflow: TextOverflow.ellipsis,
                      textAlign: TextAlign.center,
                      style: TextStyle(
                        color: colors.onSurfaceVariant,
                        height: 1.6,
                      ),
                    ),
                    const SizedBox(height: 32),
                    if (chat.text('approval').isNotEmpty)
                      TextButton(
                        onPressed: () => reviewPermission(context, chat),
                        child: Text(chat.text('approval')),
                      ),
                    if (!active)
                      FilledButton.icon(
                        onPressed: chat.has('running')
                            ? null
                            : () => chat.action('call'),
                        icon: const Icon(Icons.call_rounded),
                        label: Text(chat.has('running') ? '请等待当前回复完成' : '开始通话'),
                      )
                    else
                      Wrap(
                        alignment: WrapAlignment.center,
                        spacing: 16,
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
                  ],
                ),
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
