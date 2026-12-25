part of 'main.dart';

class CallPage extends StatefulWidget {
  const CallPage({super.key, required this.chat});
  final ChatModel chat;
  @override
  State<CallPage> createState() => _CallPageState();
}

class _CallPageState extends State<CallPage> {
  bool _ended = false;
  bool _direct = false;
  bool _loading = false;
  int _generation = 0;
  List<Wire> _channels = const [];
  Wire? _selected;
  String? _error;
  final _model = TextEditingController(text: 'gpt-realtime-2.1');

  bool get _canConnect =>
      _selected != null &&
      RegExp(
        r'^[a-zA-Z0-9][a-zA-Z0-9_./:+@-]{0,127}$',
      ).hasMatch(_model.text.trim());

  Future<void> _mode(bool direct) async {
    final chat = widget.chat;
    final session = chat.id;
    final turn = ++_generation;
    setState(() {
      _direct = direct && !chat.has('remote');
      _selected = null;
      _channels = const [];
      _loading = _direct;
      _error = null;
    });
    if (!_direct) return;
    try {
      final options = records(await chat.query('voiceChannels'));
      if (!mounted ||
          _ended ||
          turn != _generation ||
          session != chat.id ||
          chat.has('remote'))
        return;
      // 麦克风授权可能晚于密钥轮换。保留选择时的版本，缺少票据时不能发起通话。
      final selectable = options.where((row) {
        final revision = row['revision'];
        final edit = row['editRevision'];
        return revision is String &&
            revision.trim().isNotEmpty &&
            edit is String &&
            edit.trim().isNotEmpty;
      }).toList();
      setState(() => _channels = selectable);
    } on PlatformException {
      if (mounted && turn == _generation)
        setState(() => _error = '无法读取本机渠道，请解锁设备后重试');
    } on MissingPluginException {
      if (mounted && turn == _generation)
        setState(() => _error = '当前宿主不支持实时语音');
    } finally {
      if (mounted && turn == _generation) setState(() => _loading = false);
    }
  }

  Future<void> _choose() async {
    final turn = _generation;
    final selected = await showModalBottomSheet<Wire>(
      context: context,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      builder: (ctx) => SafeArea(
        child: ListView(
          shrinkWrap: true,
          children: [
            for (final row in _channels)
              ListTile(
                leading: const Icon(Icons.graphic_eq_rounded),
                title: Text(row['name'] as String),
                subtitle: Text(row['endpoint'] as String),
                trailing: _selected?['id'] == row['id']
                    ? const Icon(Icons.check_rounded)
                    : null,
                onTap: () => Navigator.pop(ctx, row),
              ),
          ],
        ),
      ),
    );
    if (mounted && !_ended && turn == _generation && selected != null)
      setState(() => _selected = selected);
  }

  Future<void> _connect() async {
    final chat = widget.chat;
    final id = chat.id;
    final selected = _selected;
    final name = _model.text.trim();
    if (!_canConnect || !_direct || selected == null || chat.has('remote'))
      return;
    FocusManager.instance.primaryFocus?.unfocus();
    final approved = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('向此渠道发送麦克风音频？'),
        scrollable: true,
        content: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              selected['name'] as String,
              style: Theme.of(context).textTheme.titleMedium,
            ),
            const SizedBox(height: 6),
            Text(selected['endpoint'] as String),
            const SizedBox(height: 6),
            Text(name),
            const SizedBox(height: 14),
            Text(selected['noAuth'] == true ? '此渠道无需密钥。' : '使用此渠道已保存的密钥。'),
            const Text(
              '接通后会持续上传麦克风音频，静音或挂断后停止。语音由 AI 生成，服务商可能收费。本次通话独立于助手，不发送工作区或对话历史。',
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认并连接'),
          ),
        ],
      ),
    );
    if (!mounted ||
        _ended ||
        approved != true ||
        id != chat.id ||
        chat.has('remote') ||
        !identical(selected, _selected))
      return;
    await chat.action('call', {
      'realtime': {
        'id': selected['id'],
        'revision': selected['revision'],
        'editRevision': selected['editRevision'],
        'name': selected['name'],
        'endpoint': selected['endpoint'],
        'noAuth': selected['noAuth'] == true,
        'model': name,
      },
    });
  }

  Widget _selector(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Container(
      decoration: BoxDecoration(
        color: colors.onSurface.withValues(alpha: .06),
        borderRadius: BorderRadius.circular(18),
      ),
      padding: const EdgeInsets.all(4),
      child: Row(
        children: [
          for (final direct in [false, true])
            Expanded(
              child: TextButton(
                style: TextButton.styleFrom(
                  backgroundColor: _direct == direct
                      ? colors.surface
                      : Colors.transparent,
                  foregroundColor: _direct == direct
                      ? colors.primary
                      : colors.onSurfaceVariant,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(14),
                  ),
                ),
                onPressed: () => _mode(direct),
                child: Text(direct ? '实时语音' : '当前助手'),
              ),
            ),
        ],
      ),
    );
  }

  Widget _configuration(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 20),
        if (_loading)
          const LinearProgressIndicator()
        else if (_channels.isNotEmpty) ...[
          Material(
            color: colors.surface,
            borderRadius: BorderRadius.circular(20),
            child: ListTile(
              title: Text(_selected?['name'] as String? ?? '选择语音渠道'),
              subtitle: Text(
                _selected?['endpoint'] as String? ?? '已保存在这台手机上的渠道',
              ),
              trailing: const Icon(Icons.unfold_more_rounded),
              onTap: _choose,
            ),
          ),
          const SizedBox(height: 16),
          TextField(
            controller: _model,
            onChanged: (_) => setState(() {}),
            decoration: const InputDecoration(labelText: 'Realtime 模型 ID'),
            autocorrect: false,
            enableSuggestions: false,
          ),
        ] else
          Text(_error ?? '先保存支持 Realtime 的 OpenAI 兼容渠道，使用 HTTPS 地址。'),
        const SizedBox(height: 10),
        Text(
          '手机直接向所选渠道发送语音，不调用当前助手。建议佩戴耳机。',
          style: theme.textTheme.bodyMedium?.copyWith(
            color: colors.onSurfaceVariant,
          ),
        ),
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton.icon(
            onPressed: () async {
              await showAccounts(context, widget.chat);
              if (mounted && !_ended) await _mode(true);
            },
            icon: const Icon(Icons.tune_rounded),
            label: const Text('管理模型渠道'),
          ),
        ),
      ],
    );
  }

  // 退场动画期间页面仍然存活，必须在路由弹出时就停止识别。
  void _hangup() {
    if (_ended) return;
    _ended = true;
    unawaited(widget.chat.action('hangup'));
  }

  @override
  void dispose() {
    _hangup();
    _model.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final chat = widget.chat;
    final colors = Theme.of(context).colorScheme;
    final content = Scaffold(
      backgroundColor: Colors.transparent,
      appBar: AppBar(
        title: const Text('语音通话'),
        backgroundColor: Colors.transparent,
        centerTitle: true,
      ),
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
          final direct = _direct && !chat.has('remote');
          final message = switch (phase) {
            'listening' => '正在听',
            'waiting' => '等待回复',
            'speaking' => '正在回答',
            'starting' => '连接语音服务…',
            'muted' => '麦克风已关闭',
            'error' => '语音不可用',
            _ =>
              direct
                  ? '直接和语音模型通话'
                  : '和 ${chat.text('agent').isEmpty ? 'DSH' : chat.text('agent')} 通话',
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
                          if (!active && !chat.has('remote')) ...[
                            _selector(context),
                            const SizedBox(height: 16),
                          ],
                          if (!compact && (!direct || active)) ...[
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
                          if (direct && !active) _configuration(context),
                          if (direct && active && _selected != null)
                            Text(
                              '${_selected!['name']} · ${_model.text.trim()}',
                              textAlign: TextAlign.center,
                            ),
                          const SizedBox(height: 16),
                          if (caption.isNotEmpty || !direct || active)
                            Text(
                              caption.isNotEmpty
                                  ? caption
                                  : active
                                  ? muted
                                        ? '恢复麦克风后继续'
                                        : direct
                                        ? '麦克风音频直达所选渠道，语音由 AI 生成'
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
                          if (!direct &&
                              !chat.has('cli') &&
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
                    child: !active && direct
                        ? FilledButton.icon(
                            onPressed: _canConnect ? _connect : null,
                            icon: const Icon(Icons.graphic_eq_rounded),
                            label: const Text('开始实时语音'),
                          )
                        : !active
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
                              if (!direct || phase != 'starting')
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
      child: StudioBackdrop(child: content),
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
