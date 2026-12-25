part of 'main.dart';

class _LocalToolCard extends StatefulWidget {
  const _LocalToolCard({super.key, required this.chat, required this.request});
  final ChatModel chat;
  final Wire request;
  @override
  State<_LocalToolCard> createState() => _LocalToolCardState();
}

class _LocalToolCardState extends State<_LocalToolCard> {
  Wire? sending;
  bool reviewing = false;

  bool _current(Wire request) =>
      mounted &&
      identical(widget.request, request) &&
      identical(widget.chat.localToolRequest, request);

  @override
  void initState() {
    super.initState();
    final request = widget.request;
    // 只收起聊天输入法，不能打断正在填写的其他页面。
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (_current(request) && ModalRoute.isCurrentOf(context) == true) {
        FocusManager.instance.primaryFocus?.unfocus();
      }
    });
  }

  Future<void> _decide(Wire request, bool allow) async {
    if (!_current(request) || identical(sending, request)) return;
    final chat = widget.chat;
    setState(() => sending = request);
    try {
      final ok = await chat.query('hubExtDecision', {
        'request': request['request'],
        'allow': allow,
      });
      if (!_current(request)) return;
      if (ok != true) chat.message('此请求已结束');
      chat.finishLocalRequest(request);
    } catch (_) {
      if (!_current(request)) return;
      setState(() => sending = null);
      chat.message('提交失败，请重试');
    }
  }

  // 将方向控制符写成转义序列，避免文件名或参数的显示顺序被改变。
  String _plain(String value) => value.replaceAllMapped(
    RegExp(r'[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]'),
    (m) => '\\u${m[0]!.codeUnitAt(0).toRadixString(16).padLeft(4, '0')}',
  );

  Future<void> _review(Wire request) async {
    if (!_current(request) || identical(sending, request) || reviewing) return;
    final chat = widget.chat;
    final agent = chat.text('agent');
    reviewing = true;
    final result = await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => ListenableBuilder(
        listenable: chat,
        builder: (context, child) {
          final live = _current(request);
          void close(bool value) {
            if (ModalRoute.isCurrentOf(ctx) != true) return;
            if (value && _current(request)) {
              _confirmAccess(ctx);
            } else {
              Navigator.pop(ctx, _current(request) ? false : null);
            }
          }

          return AlertDialog(
            insetPadding: const EdgeInsets.symmetric(
              horizontal: 16,
              vertical: 14,
            ),
            scrollable: true,
            title: Text(live ? request['title'] : '请求已结束'),
            content: live
                ? Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        agent,
                        style: Theme.of(context).textTheme.labelLarge,
                      ),
                      const SizedBox(height: 8),
                      SelectableText(
                        _plain(request['target']),
                        textDirection: TextDirection.ltr,
                      ),
                      const Divider(height: 24),
                      SelectableText(
                        _plain(request['detail']),
                        textDirection: TextDirection.ltr,
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 14,
                          height: 1.45,
                        ),
                      ),
                    ],
                  )
                : null,
            actions: [
              TextButton(
                onPressed: () => close(false),
                child: Text(live ? '拒绝' : '关闭'),
              ),
              if (live)
                FilledButton(
                  onPressed: () => close(true),
                  child: const Text('仅允许这一次'),
                ),
            ],
          );
        },
      ),
    );
    reviewing = false;
    if (result != null) await _decide(request, result);
  }

  @override
  Widget build(BuildContext context) {
    final req = widget.request;
    final chat = widget.chat;
    final submitting = identical(sending, req);
    final colors = Theme.of(context).colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(12, 4, 12, 10),
      child: Material(
        color: colors.surface,
        borderRadius: BorderRadius.circular(22),
        clipBehavior: Clip.antiAlias,
        child: SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(16, 14, 12, 10),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(
                      chat.text('agent'),
                      style: Theme.of(context).textTheme.labelLarge,
                    ),
                  ),
                  if (chat.has('agentToolsAvailable'))
                    TextButton(
                      onPressed: submitting
                          ? null
                          : () {
                              if (_current(req)) showAgentTools(context, chat);
                            },
                      child: const Text('工具权限'),
                    ),
                ],
              ),
              Row(
                children: [
                  Icon(Icons.shield_outlined, size: 20, color: colors.primary),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      req['title'],
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 6),
              Text(
                _plain(req['target']),
                textDirection: TextDirection.ltr,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(color: colors.onSurfaceVariant),
              ),
              const SizedBox(height: 8),
              Wrap(
                alignment: WrapAlignment.end,
                spacing: 8,
                children: [
                  TextButton(
                    onPressed: submitting ? null : () => _decide(req, false),
                    child: const Text('拒绝'),
                  ),
                  FilledButton(
                    onPressed: submitting ? null : () => _review(req),
                    child: const Text('查看并确认'),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}
