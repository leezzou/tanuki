part of 'main.dart';

String _accountLabel(ChatModel chat) => chat.has('relayOnly')
    ? '我的电脑'
    : _computerSession(chat)
    ? '当前电脑'
    : '登录 / API Key';

/// 登录与切换模型是两个独立操作。已选会话显示实际模型，首次配置保留操作名。
class _ModelActions extends StatelessWidget {
  const _ModelActions({
    required this.chat,
    this.height = 44,
    this.guide = false,
    this.onNavigate,
  });
  final ChatModel chat;
  final double height;
  final bool guide;
  final VoidCallback? onNavigate;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final agent = _chooseComputerAgent(chat);
    final origin = _accountHost(chat);
    final model = guide || agent ? '' : chat.text('currentModel').trim();
    final label = agent || (_computerSession(chat) && chat.has('cli'))
        ? '电脑助手'
        : '切换模型';
    final issue = guide ? '' : chat.text('modelIssue').trim();
    final style = theme.textTheme.labelLarge?.copyWith(
      fontSize: 14,
      fontWeight: FontWeight.w600,
    );
    void account() {
      if (!context.mounted || _accountHost(chat) != origin) return;
      onNavigate?.call();
      FocusManager.instance.primaryFocus?.unfocus();
      if (chat.has('relayOnly')) {
        chat.action('hosts');
        return;
      }
      showAccounts(context, chat);
    }

    void choose() {
      if (!context.mounted || _accountHost(chat) != origin) return;
      onNavigate?.call();
      FocusManager.instance.primaryFocus?.unfocus();
      showModelPicker(context, chat);
    }

    final modelLabel = Row(
      mainAxisAlignment: MainAxisAlignment.center,
      children: [
        if (issue.isNotEmpty) ...[
          Tooltip(
            message: issue,
            child: Icon(
              Icons.info_outline_rounded,
              color: colors.error,
              size: 16,
            ),
          ),
          const SizedBox(width: 4),
        ],
        Flexible(
          child: model.isEmpty
              ? FittedBox(fit: BoxFit.scaleDown, child: Text(label))
              : Text(
                  _modelLabel(model),
                  semanticsLabel: model,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
        ),
        const SizedBox(width: 3),
        const Icon(Icons.expand_more_rounded, size: 18),
      ],
    );
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        SizedBox(
          height: height,
          child: LayoutBuilder(
            builder: (context, bounds) {
              final compact = bounds.maxWidth < 270;
              return Row(
                children: [
                  SizedBox(
                    width: math.min(142.0, bounds.maxWidth * .47),
                    height: height,
                    child: TextButton(
                      onPressed: account,
                      style: TextButton.styleFrom(
                        shape: const StadiumBorder(),
                        backgroundColor: colors.surface.withValues(alpha: .72),
                        padding: const EdgeInsets.symmetric(horizontal: 6),
                        textStyle: style,
                      ),
                      child: FittedBox(
                        fit: BoxFit.scaleDown,
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            if (!compact) ...[
                              Icon(
                                _computerSession(chat)
                                    ? Icons.computer_rounded
                                    : Icons.key_rounded,
                                size: 18,
                              ),
                              const SizedBox(width: 6),
                            ],
                            Text(_accountLabel(chat)),
                          ],
                        ),
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Flexible(
                    child: Tooltip(
                      message: label,
                      child: SizedBox(
                        height: height,
                        width: 310,
                        child: OutlinedButton(
                          onPressed: choose,
                          style: OutlinedButton.styleFrom(
                            padding: const EdgeInsets.symmetric(horizontal: 6),
                            shape: const StadiumBorder(),
                            side: BorderSide.none,
                            backgroundColor: colors.surface.withValues(
                              alpha: .83,
                            ),
                            foregroundColor: colors.onSurface,
                            textStyle: style,
                          ),
                          child: modelLabel,
                        ),
                      ),
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ],
    );
  }
}

/// 已选择模型的对话仍显示账号入口，窄屏与发送中优先留出模型和停止操作的空间。
class _ComposerModels extends StatelessWidget {
  const _ComposerModels(this.chat, this.open);
  final ChatModel chat;
  final ValueChanged<String> open;
  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final model = chat.text('currentModel').trim();
    final blocked = chat.has('cli') && chat.needsModel;
    final entry = _computerSession(chat) && chat.has('cli') ? '电脑助手' : '切换模型';
    final modelLabel = blocked
        ? chat.text('modelStatus')
        : model.isEmpty
        ? entry
        : _modelLabel(model);
    final host = chat.has('relayOnly');
    final origin = _accountHost(chat);
    void navigate(String route) {
      if (context.mounted && origin == _accountHost(chat)) open(route);
    }

    final label = _accountLabel(chat);
    return LayoutBuilder(
      builder: (context, box) {
        final named =
            box.maxWidth >= 180 ||
            (box.maxWidth >= 96 &&
                !blocked &&
                (model.isEmpty || chat.text('modelIssue').isNotEmpty));
        final compact = !named && box.maxWidth >= 110;
        final button = TextButton.styleFrom(
          padding: const EdgeInsets.symmetric(horizontal: 7),
          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
          visualDensity: VisualDensity.compact,
          minimumSize: const Size(32, 38),
          textStyle: const TextStyle(fontSize: 13, fontWeight: FontWeight.w500),
          foregroundColor: colors.onSurfaceVariant,
        );
        return Row(
          children: [
            if (box.maxWidth > 60)
              Tooltip(
                message: label,
                excludeFromSemantics: true,
                child: TextButton(
                  style: button,
                  onPressed: () => navigate(host ? 'hosts' : 'accounts'),
                  child: named
                      ? SizedBox(
                          width: math.min(100.0, box.maxWidth * .43),
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            child: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                if (box.maxWidth >= 220) ...[
                                  Icon(
                                    _computerSession(chat)
                                        ? Icons.computer_rounded
                                        : Icons.key_rounded,
                                    size: 16,
                                  ),
                                  const SizedBox(width: 4),
                                ],
                                Text(label),
                              ],
                            ),
                          ),
                        )
                      : compact
                      ? FittedBox(
                          fit: BoxFit.scaleDown,
                          child: Text(
                            _computerSession(chat) ? '电脑' : '账号',
                            semanticsLabel: label,
                          ),
                        )
                      : Icon(
                          _computerSession(chat)
                              ? Icons.computer_rounded
                              : Icons.key_rounded,
                          size: 19,
                          semanticLabel: label,
                        ),
                ),
              ),
            Flexible(
              child: Tooltip(
                message: entry,
                excludeFromSemantics: true,
                child: TextButton(
                  onPressed: () => navigate('model'),
                  style: button.copyWith(
                    backgroundColor: WidgetStatePropertyAll(
                      colors.surfaceContainerHigh.withValues(alpha: .75),
                    ),
                  ),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Flexible(
                        child: Text(
                          modelLabel,
                          maxLines: 1,
                          semanticsLabel: modelLabel == entry
                              ? entry
                              : '$entry\n${blocked || model.isEmpty ? modelLabel : model}',
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      if (box.maxWidth >= 100)
                        const Icon(Icons.keyboard_arrow_down_rounded, size: 16),
                    ],
                  ),
                ),
              ),
            ),
          ],
        );
      },
    );
  }
}

class _EffortButton extends StatelessWidget {
  const _EffortButton(this.chat);
  final ChatModel chat;
  static const _labels = {
    'default': '默认',
    'none': '关闭',
    'low': '低',
    'high': '高',
    'max': '最高',
  };
  static const _icons = {
    'default': Icons.psychology_outlined,
    'none': Icons.bolt_outlined,
    'low': Icons.signal_cellular_alt_1_bar_rounded,
    'high': Icons.signal_cellular_alt_2_bar_rounded,
    'max': Icons.signal_cellular_alt_rounded,
  };

  Future<void> _show(
    BuildContext context,
    String marker,
    String selected,
  ) async {
    final id = chat.id;
    final choice = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      sheetAnimationStyle: panelMotion(context),
      isScrollControlled: true,
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .86,
      ),
      builder: (ctx) => SafeArea(
        top: false,
        child: ListView(
          shrinkWrap: true,
          padding: const EdgeInsets.only(bottom: 12),
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(22, 0, 22, 10),
              child: Text('本轮思考强度', style: Theme.of(ctx).textTheme.titleMedium),
            ),
            for (final entry in _labels.entries)
              ListTile(
                selected: selected == entry.key,
                leading: Icon(_icons[entry.key]),
                title: Text(entry.value),
                trailing: entry.key == selected
                    ? const Icon(Icons.check_rounded)
                    : null,
                onTap: () => Navigator.of(ctx).pop(entry.key),
              ),
          ],
        ),
      ),
    );
    if (!context.mounted || choice == null || id != chat.id) return;
    chat.chooseEffort(marker, choice);
  }

  @override
  Widget build(BuildContext context) {
    final marker = chat.effortMarker;
    final value = chat.requestedEffort ?? 'default';
    final color = Theme.of(context).colorScheme;
    final wide =
        MediaQuery.sizeOf(context).width >= 364 &&
        MediaQuery.textScalerOf(context).scale(12) < 18;
    return SizedBox(
      width: wide ? 70 : 42,
      height: 42,
      child: Tooltip(
        message: '本轮思考强度',
        child: TextButton(
          style: TextButton.styleFrom(
            padding: EdgeInsets.zero,
            minimumSize: const Size(36, 36),
            foregroundColor: value == 'default'
                ? color.onSurfaceVariant
                : color.primary,
            backgroundColor: value == 'default'
                ? null
                : color.primaryContainer.withValues(alpha: .5),
          ),
          onPressed: marker.isEmpty
              ? null
              : () => _show(context, marker, value),
          child: Semantics(
            label: '本轮思考强度，${_labels[value]}',
            excludeSemantics: true,
            child: Row(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Icon(_icons[value], size: 20),
                if (wide) ...[
                  const SizedBox(width: 4),
                  Flexible(
                    child: Text(
                      value == 'default' ? '思考' : _labels[value]!,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 12),
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}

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
            if (chat.has('relayOnly'))
              ('model', Icons.tune, '切换模型')
            else
              ('manage', Icons.tune, '模型与会话'),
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
    final change = chat.modelSwitch;
    final issue = change?['issue'] as String? ?? '';
    final target = change?['model'] as String? ?? '';
    final channel = change?['channel'] as String? ?? '';
    final destination = [
      if (channel.isNotEmpty) channel,
      target.isEmpty ? 'CLI 自带设置' : _modelLabel(target),
    ].join(' · ');
    final waiting = chat.waitingToSend;
    final locked =
        waiting ||
        chat.tooLong ||
        chat.has('sending') ||
        chat.has('uploading') ||
        (chat.has('cli') && !chat.has('live'));
    final sending = chat.has('sending');
    final chooseModel = hasText && !locked && chat.needsModel;
    final cli = chat.has('cli');
    final approval = chat.text('approval');
    final hints = chat.rows('hints');
    final todo = chat.text('todo');
    // 工具与输入框同行，不在开始输入或收起键盘时改变消息视口的高度。
    final actionWidth = (MediaQuery.sizeOf(context).width * .15).clamp(
      36.0,
      43.0,
    );
    final fieldHeight = math.max(
      44.0,
      MediaQuery.sizeOf(context).height * .56 - 72,
    );
    void send([bool steer = false]) {
      if (hasText && !locked && !(cli && busy)) {
        if (chooseModel) {
          open('model');
          return;
        }
        if (!steer && !busy) FocusManager.instance.primaryFocus?.unfocus();
        chat.action('send', {'text': chat.input.text, 'steer': steer});
      }
    }

    final field = CallbackShortcuts(
      bindings: {
        const SingleActivator(LogicalKeyboardKey.enter, control: true): send,
        const SingleActivator(LogicalKeyboardKey.enter, meta: true): send,
      },
      child: TextField(
        key: chat.composerField,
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
          contentPadding: const EdgeInsets.fromLTRB(12, 12, 12, 4),
          hintStyle: TextStyle(color: colors.onSurfaceVariant, fontSize: 16),
          errorText: chat.tooLong ? '最多 64000 字，请分段。超长草稿仅在当前页面保留。' : null,
          hintMaxLines: 1,
          hintText: waiting
              ? '先写下问题…'
              : busy && !cli
              ? '补充要求…'
              : '发送消息…',
        ),
      ),
    );
    return SingleChildScrollView(
      reverse: true,
      padding: const EdgeInsets.fromLTRB(12, 4, 12, 8),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (change != null)
            _Notice(
              message: issue.isNotEmpty
                  ? issue
                  : '${!busy
                        ? '正在核对'
                        : change['keep'] == true
                        ? '下一轮'
                        : '本轮结束后新建'} · $destination',
              label: issue.isEmpty ? '取消切换' : '保留原模型',
              onTap: () => chat.action('hubCancelCliModel', {
                'scope': chat.text('agentScope'),
                'ticket': change['ticket'],
              }),
            ),
          if (!cli &&
              chat.text('currentPermission') == 'danger-full-access' &&
              (chat.history.isNotEmpty ||
                  busy ||
                  chat.text('stream').isNotEmpty))
            Align(
              alignment: Alignment.centerLeft,
              child: _PermissionButton(chat),
            ),
          if (!cli && approval.isNotEmpty)
            _Notice(
              message: approval,
              label: '查看',
              onTap: () => open('approval'),
            ),
          if (!cli &&
              chat.rows('questions').isNotEmpty &&
              _inlineRequest(chat) == null)
            _QuestionsBar(key: ValueKey(('questions', chat.id)), chat: chat),
          if (todo.isNotEmpty)
            TextButton.icon(
              onPressed: () => open('progress'),
              icon: const Icon(Icons.checklist_rounded, size: 18),
              label: Row(
                children: [
                  Expanded(
                    child: Text(
                      todo,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontSize: 13,
                        color: colors.onSurfaceVariant,
                      ),
                    ),
                  ),
                  const Icon(Icons.chevron_right_rounded, size: 18),
                ],
              ),
            ),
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
              border: Border.all(color: colors.surface),
              boxShadow: [
                BoxShadow(
                  color: colors.shadow.withValues(alpha: .085),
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
                if (_usingPlan(chat)) _PlanUsage(chat),
                field,
                Row(
                  crossAxisAlignment: CrossAxisAlignment.center,
                  children: [
                    if (!cli)
                      SizedBox(
                        width: actionWidth,
                        height: 42,
                        child: IconButton(
                          tooltip: '附件与工具',
                          padding: EdgeInsets.zero,
                          style: IconButton.styleFrom(
                            backgroundColor: colors.surfaceContainerHigh,
                            minimumSize: const Size.square(36),
                          ),
                          icon: const Icon(Icons.add_rounded),
                          onPressed: waiting ? null : () => _add(context),
                        ),
                      ),
                    Expanded(child: _ComposerModels(chat, open)),
                    if (chat.effortAvailable) _EffortButton(chat),
                    if (busy && !cli && hasText && !chooseModel)
                      SizedBox(
                        width: actionWidth,
                        height: 42,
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
                        height: 42,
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
                        height: 42,
                        child: IconButton.filled(
                          style: IconButton.styleFrom(
                            minimumSize: const Size.square(36),
                            backgroundColor: !hasText && !sending
                                ? colors.surfaceContainerHigh
                                : null,
                            foregroundColor: !hasText && !sending
                                ? colors.onSurface
                                : null,
                          ),
                          tooltip: waiting
                              ? '等待连接'
                              : chooseModel
                              ? '选择可用模型'
                              : hasText || sending
                              ? (busy && !cli ? '排队发送' : '发送')
                              : '语音通话',
                          padding: EdgeInsets.zero,
                          onPressed: waiting
                              ? null
                              : hasText || sending
                              ? (locked || (cli && busy) ? null : send)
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
                                    chooseModel
                                        ? Icons.swap_horiz_rounded
                                        : !hasText
                                        ? Icons.mic_none_rounded
                                        : busy && !cli
                                        ? Icons.playlist_add_rounded
                                        : Icons.arrow_upward_rounded,
                                    key: ValueKey((hasText, busy, chooseModel)),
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
