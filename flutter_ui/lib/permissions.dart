part of 'main.dart';

bool _canChoosePermission(ChatModel chat) =>
    chat.id.isNotEmpty &&
    chat.has('online') &&
    !chat.has('cli') &&
    !chat.has('relayOnly');

bool _editingPermissionBlocked(ChatModel chat) =>
    !_canChoosePermission(chat) ||
    chat.has('running') ||
    chat.has('loading') ||
    chat.has('sending') ||
    chat.has('stopping');

const _rights = {
  'read-only': ('只读', '查看文件，不允许写入'),
  'workspace-write': ('工作区内修改', '可在当前工作区修改文件、执行命令'),
  'auto': ('自动审批', '由主机的审批策略判断是否需要确认'),
  'danger-full-access': ('完全权限', '允许访问工作区外的文件，风险较高'),
};

class _PermissionButton extends StatelessWidget {
  const _PermissionButton(this.chat);
  final ChatModel chat;

  @override
  Widget build(BuildContext context) {
    final value = chat.text('currentPermission');
    final full = value == 'danger-full-access';
    return TextButton.icon(
      style: TextButton.styleFrom(
        padding: const EdgeInsets.symmetric(horizontal: 8),
        foregroundColor: full ? Theme.of(context).colorScheme.error : null,
      ),
      onPressed: _editingPermissionBlocked(chat)
          ? null
          : () => _showPermissions(context, chat),
      icon: Icon(
        full ? Icons.warning_amber_rounded : Icons.shield_outlined,
        size: 16,
      ),
      label: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(_rights[value]?.$1 ?? (value.isEmpty ? '会话权限' : '自定义权限')),
          const Icon(Icons.expand_more_rounded, size: 16),
        ],
      ),
    );
  }
}

Future<void> _showPermissions(BuildContext context, ChatModel chat) async {
  if (_editingPermissionBlocked(chat)) return;
  FocusManager.instance.primaryFocus?.unfocus();
  await showModalBottomSheet<void>(
    context: context,
    showDragHandle: true,
    isScrollControlled: true,
    sheetAnimationStyle: panelMotion(context),
    builder: (_) => _PermissionSheet(chat, chat.id),
  );
}

class _PermissionSheet extends StatefulWidget {
  const _PermissionSheet(this.chat, this.session);
  final ChatModel chat;
  final String session;
  @override
  State<_PermissionSheet> createState() => _PermissionSheetState();
}

class _PermissionSheetState extends State<_PermissionSheet> {
  ChatModel get chat => widget.chat;
  late Future<dynamic> data = chat.query('hubPermissions', {
    'id': widget.session,
  });
  bool submitting = false;
  String error = '';
  bool get valid =>
      mounted && chat.id == widget.session && !_editingPermissionBlocked(chat);

  Future<void> choose(String previous, String preset) async {
    if (!valid || submitting || previous == preset) return;
    final full = preset == 'danger-full-access';
    if (full) {
      final confirm = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          icon: Icon(
            Icons.warning_amber_rounded,
            color: Theme.of(ctx).colorScheme.error,
          ),
          title: const Text('开启完全权限'),
          content: Text(
            '当前对话中的工具将可以读写${_hostLabel(chat)}上工作区以外、应用有权访问的文件。误操作或恶意指令可能影响其他项目。',
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              style: FilledButton.styleFrom(
                backgroundColor: Theme.of(ctx).colorScheme.error,
              ),
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('确认开启'),
            ),
          ],
        ),
      );
      if (confirm != true || !valid) return;
    }
    setState(() {
      submitting = true;
      error = '';
    });
    try {
      final reply = await chat.query('hubSelectPermission', {
        'id': widget.session,
        'previous': previous,
        'preset': preset,
        'confirmed': full,
      });
      if (reply != preset) throw StateError('permission');
      if (mounted &&
          widget.session == chat.id &&
          ModalRoute.of(context)?.isCurrent == true) {
        Navigator.pop(context);
      }
    } catch (_) {
      if (!mounted || chat.id != widget.session) return;
      setState(() {
        error = '主机未确认这次修改，请核对权限';
        submitting = false;
        data = chat.query('hubPermissions', {'id': widget.session});
      });
    }
  }

  @override
  Widget build(BuildContext context) => SafeArea(
    top: false,
    child: ConstrainedBox(
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .8,
      ),
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(16, 0, 16, 18),
        child: ListenableBuilder(
          listenable: chat,
          builder: (context, _) => Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('会话权限', style: Theme.of(context).textTheme.titleLarge),
              Text(
                [
                  _hostLabel(chat),
                  chat.text('title'),
                ].where((s) => s.isNotEmpty).join(' · '),
                style: Theme.of(context).textTheme.bodySmall,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
              if (submitting) const LinearProgressIndicator(),
              if (!valid) const Text('会话空闲后可修改权限'),
              if (error.isNotEmpty)
                Text(
                  error,
                  style: TextStyle(color: Theme.of(context).colorScheme.error),
                ),
              const SizedBox(height: 14),
              FutureBuilder<dynamic>(
                future: data,
                builder: (context, snap) {
                  if (snap.connectionState != ConnectionState.done)
                    return const LinearProgressIndicator();
                  if (snap.data is! Map) {
                    return _HubGroup('', [
                      _HubRow(
                        Icons.refresh_rounded,
                        '无法读取权限，点此重试',
                        valid
                            ? () => setState(() {
                                data = chat.query('hubPermissions', {
                                  'id': widget.session,
                                });
                              })
                            : null,
                      ),
                    ]);
                  }
                  final current = snap.data['current'] as String;
                  final choices = (snap.data['choices'] as List)
                      .whereType<String>()
                      .where(_rights.containsKey)
                      .toList();
                  return _HubGroup('', [
                    if (!choices.contains(current))
                      _HubRow(Icons.shield_outlined, '当前为自定义权限', null),
                    for (final id in choices)
                      _HubRow(
                        id == 'danger-full-access'
                            ? Icons.warning_amber_rounded
                            : Icons.shield_outlined,
                        _rights[id]!.$1,
                        (valid && !submitting && id != current)
                            ? () => choose(current, id)
                            : null,
                        detail: _rights[id]!.$2,
                        end: id == current
                            ? const Icon(Icons.check_circle_rounded)
                            : const SizedBox.shrink(),
                      ),
                  ]);
                },
              ),
            ],
          ),
        ),
      ),
    ),
  );
}
