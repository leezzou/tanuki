part of 'main.dart';

class Composer extends StatelessWidget {
  const Composer({super.key, required this.chat, required this.open});
  final ChatModel chat;
  final ValueChanged<String> open;

  Future<void> _add(BuildContext context) async {
    final source = chat.id;
    final picked = await showModalBottomSheet<String>(
      context: context,
      sheetAnimationStyle: panelMotion(context),
      showDragHandle: true,
      isScrollControlled: true,
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .88,
      ),
      builder: (ctx) => ListView(
        shrinkWrap: true,
        padding: const EdgeInsets.only(bottom: 12),
        children: [
          for (final (value, icon, label) in [
            ('image', Icons.image_outlined, '选择图片'),
            ('file', Icons.attach_file_rounded, '上传文件'),
            ('clipboard', Icons.content_paste_outlined, '粘贴剪贴板图片'),
            ('@', Icons.alternate_email_rounded, '引用文件或对话'),
            ('/', Icons.bolt_outlined, '快捷命令'),
            ('manage', Icons.tune, '模型、插件与会话'),
          ])
            ListTile(
              leading: Icon(icon),
              title: Text(label),
              onTap: () => Navigator.pop(ctx, value),
            ),
        ],
      ),
    );
    if (!context.mounted || picked == null || chat.id != source) return;
    if (picked == '@' || picked == '/') {
      chat.insert(picked);
    } else {
      open(picked);
    }
  }

  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final attachments = chat.rows('attachments');
    final hasText = chat.input.text.trim().isNotEmpty || attachments.isNotEmpty;
    final busy = chat.has('running');
    final locked =
        chat.tooLong ||
        chat.has('sending') ||
        chat.has('uploading') ||
        (chat.has('acp') && !chat.has('live'));
    final sending = chat.has('sending');
    final acp = chat.has('acp');
    final approval = chat.text('approval');
    final error = chat.text('composeError');
    final notice = chat.text('notice');
    final hints = chat.rows('hints');
    final todo = chat.text('todo');
    // 工具与输入框同行，不在开始输入或收起键盘时改变消息视口的高度。
    final actionWidth = (MediaQuery.sizeOf(context).width * .15).clamp(
      36.0,
      48.0,
    );
    final fieldHeight = math.max(
      44.0,
      MediaQuery.sizeOf(context).height * .56 - 24,
    );
    void send([bool steer = false]) {
      if (hasText && !locked && !(acp && busy))
        chat.action('send', {'text': chat.input.text, 'steer': steer});
    }

    return SingleChildScrollView(
      reverse: true,
      padding: const EdgeInsets.fromLTRB(16, 4, 16, 10),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (approval.isNotEmpty)
            _Notice(
              message: approval,
              label: '查看',
              onTap: () => open('approval'),
            ),
          if (todo.isNotEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
              child: Text(
                todo,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(fontSize: 13, color: colors.onSurfaceVariant),
              ),
            ),
          if (error.isNotEmpty)
            _Notice(message: error, label: '知道了', onTap: () => open('dismiss'))
          else if (notice.isNotEmpty && notice != '已发送')
            _Notice(message: notice, label: '关闭', onTap: () => open('dismiss')),
          if (hints.isNotEmpty)
            SizedBox(
              height: math.min(hints.length * 54.0, 132),
              child: ListView(
                children: [
                  for (final hint in hints)
                    ListTile(
                      dense: true,
                      title: Text(
                        hint['name'],
                        overflow: TextOverflow.ellipsis,
                      ),
                      subtitle: hint['detail'] != null
                          ? Text(
                              hint['detail'],
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            )
                          : null,
                      onTap: () =>
                          chat.insert(hint['value'], hint['from'], hint['to']),
                    ),
                ],
              ),
            ),
          Container(
            decoration: BoxDecoration(
              color: colors.surface,
              borderRadius: BorderRadius.circular(26),
              border: Border.all(color: colors.outlineVariant),
              boxShadow: [
                BoxShadow(
                  color: colors.shadow.withValues(alpha: .055),
                  blurRadius: 15,
                  offset: const Offset(0, 3),
                ),
              ],
            ),
            padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 2),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (attachments.isNotEmpty)
                  SizedBox(
                    height: 54,
                    child: ListView(
                      scrollDirection: Axis.horizontal,
                      children: [
                        for (final item in attachments)
                          Padding(
                            padding: const EdgeInsets.only(right: 5, left: 6),
                            child: InputChip(
                              avatar: Icon(
                                item['failed'] == true
                                    ? Icons.refresh
                                    : Icons.attach_file,
                                size: 19,
                              ),
                              label: ConstrainedBox(
                                constraints: const BoxConstraints(
                                  maxWidth: 160,
                                ),
                                child: Text(
                                  item['name'],
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                              onPressed: item['failed'] == true
                                  ? () => chat.action('retryFile', {
                                      'file': item['id'],
                                    })
                                  : null,
                              onDeleted: () =>
                                  chat.action('remove', {'file': item['id']}),
                            ),
                          ),
                      ],
                    ),
                  ),
                if (chat.has('uploading'))
                  const LinearProgressIndicator(minHeight: 2),
                Row(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  children: [
                    if (!acp)
                      SizedBox(
                        width: actionWidth,
                        height: 48,
                        child: IconButton(
                          tooltip: '附件与工具',
                          padding: EdgeInsets.zero,
                          icon: const Icon(Icons.add_rounded),
                          onPressed: () => _add(context),
                        ),
                      ),
                    Expanded(
                      child: CallbackShortcuts(
                        bindings: {
                          const SingleActivator(
                            LogicalKeyboardKey.enter,
                            control: true,
                          ): send,
                          const SingleActivator(
                            LogicalKeyboardKey.enter,
                            meta: true,
                          ): send,
                        },
                        child: TextField(
                          controller: chat.input,
                          minLines: 1,
                          maxLines: 5,
                          onChanged: chat.edit,
                          textCapitalization: TextCapitalization.sentences,
                          textInputAction: TextInputAction.newline,
                          decoration: InputDecoration(
                            constraints: chat.tooLong
                                ? null
                                : BoxConstraints(maxHeight: fieldHeight),
                            border: InputBorder.none,
                            isDense: true,
                            contentPadding: EdgeInsets.fromLTRB(
                              acp ? 12 : 2,
                              12,
                              4,
                              12,
                            ),
                            hintStyle: TextStyle(
                              color: colors.onSurfaceVariant,
                              fontSize: 16,
                            ),
                            errorText: chat.tooLong
                                ? '最多 64000 字，请分段。超长草稿仅在当前页面保留。'
                                : null,
                            hintMaxLines: 1,
                            hintText: busy && !acp ? '补充要求…' : '发送消息…',
                          ),
                        ),
                      ),
                    ),
                    if (busy && !acp && hasText)
                      SizedBox(
                        width: actionWidth,
                        height: 48,
                        child: IconButton(
                          tooltip: '立即插话',
                          onPressed: locked ? null : () => send(true),
                          padding: EdgeInsets.zero,
                          icon: const Icon(
                            Icons.subdirectory_arrow_left_rounded,
                          ),
                        ),
                      ),
                    if (busy)
                      SizedBox(
                        width: actionWidth,
                        height: 48,
                        child: IconButton(
                          tooltip: '停止回复',
                          padding: EdgeInsets.zero,
                          onPressed: chat.has('stopping')
                              ? null
                              : () => open('stop'),
                          icon: const Icon(
                            Icons.stop_circle_outlined,
                            size: 26,
                          ),
                        ),
                      ),
                    if (hasText || sending || !busy)
                      SizedBox(
                        width: actionWidth,
                        height: 48,
                        child: IconButton.filled(
                          tooltip: hasText || sending
                              ? (busy && !acp ? '排队发送' : '发送')
                              : '语音通话',
                          padding: EdgeInsets.zero,
                          onPressed: hasText || sending
                              ? (locked || (acp && busy) ? null : send)
                              : () => open('voice'),
                          icon: sending
                              ? const SizedBox.square(
                                  dimension: 17,
                                  child: CircularProgressIndicator(
                                    strokeWidth: 2,
                                  ),
                                )
                              : AnimatedSwitcher(
                                  duration:
                                      MediaQuery.disableAnimationsOf(context)
                                      ? Duration.zero
                                      : const Duration(milliseconds: 140),
                                  child: Icon(
                                    !hasText
                                        ? Icons.graphic_eq_rounded
                                        : busy && !acp
                                        ? Icons.playlist_add_rounded
                                        : Icons.arrow_upward_rounded,
                                    key: ValueKey((hasText, busy)),
                                  ),
                                ),
                        ),
                      ),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _Notice extends StatelessWidget {
  final String message;
  final String label;
  final VoidCallback onTap;
  const _Notice({
    required this.message,
    required this.label,
    required this.onTap,
  });
  @override
  Widget build(BuildContext context) => Row(
    children: [
      Expanded(
        child: Text(
          message,
          maxLines: 3,
          overflow: TextOverflow.ellipsis,
          style: Theme.of(context).textTheme.bodyMedium,
        ),
      ),
      TextButton(onPressed: onTap, child: Text(label)),
    ],
  );
}
