part of 'main.dart';

// 只使用当前对话的不可变编号。旧页面和已失效的检查结果不能替代新提议。
class _ProjectEditCard extends StatefulWidget {
  const _ProjectEditCard({super.key, required this.chat, required this.edit});
  final ChatModel chat;
  final Wire edit;
  @override
  State<_ProjectEditCard> createState() => _ProjectEditCardState();
}

class _ProjectEditCardState extends State<_ProjectEditCard> {
  bool waiting = false;
  Future<void> _choose(bool inspect) async {
    if (waiting) return;
    final edit = widget.edit;
    final chat = widget.chat;
    if (!identical(chat.projectEdit, edit)) return;
    setState(() => waiting = true);
    try {
      if (inspect) {
        FocusManager.instance.primaryFocus?.unfocus();
        await Navigator.of(context).push<void>(
          MaterialPageRoute(
            builder: (_) => _ReviewProjectEdit(chat: chat, edit: edit),
          ),
        );
      } else {
        final status = await chat.query('hubExtEditDismiss', {
          'draftId': edit['id'],
        });
        if (status == 'dismissed' || status == 'draft_expired')
          chat.finishProjectEdit(edit);
        else if (mounted && identical(edit, chat.projectEdit))
          chat.message('提议已更新，请重新查看');
      }
    } catch (_) {
      if (mounted && identical(edit, chat.projectEdit))
        chat.message('无法处理这项修改，请重试');
    } finally {
      if (mounted) setState(() => waiting = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final style = Theme.of(context);
    final colors = style.colorScheme;
    final edit = widget.edit;
    return SafeArea(
      top: false,
      child: SingleChildScrollView(
        child: Container(
          margin: const EdgeInsets.fromLTRB(12, 4, 12, 10),
          padding: const EdgeInsets.fromLTRB(16, 14, 14, 12),
          decoration: BoxDecoration(
            color: colors.surfaceContainerLow,
            border: Border.all(color: colors.outlineVariant),
            borderRadius: BorderRadius.circular(22),
          ),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Icon(
                    Icons.difference_outlined,
                    size: 20,
                    color: colors.primary,
                  ),
                  const SizedBox(width: 9),
                  Expanded(
                    child: Text('待确认的修改', style: style.textTheme.titleSmall),
                  ),
                ],
              ),
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 10),
                child: Text(
                  _reviewLocation(edit),
                  textDirection: TextDirection.ltr,
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: style.textTheme.bodyMedium,
                ),
              ),
              Wrap(
                alignment: WrapAlignment.end,
                spacing: 10,
                children: [
                  TextButton(
                    onPressed: waiting ? null : () => _choose(false),
                    child: const Text('拒绝'),
                  ),
                  FilledButton(
                    onPressed: waiting ? null : () => _choose(true),
                    child: const Text('查看修改'),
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

String _reviewPlain(String value) => value.replaceAllMapped(
  RegExp(r'[\u061c\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff]'),
  (m) => '\\u${m[0]!.codeUnitAt(0).toRadixString(16).padLeft(4, '0')}',
);
String _reviewLocation(Wire item) =>
    _reviewPlain('${item["project"]}/${item["path"]}');

// 只压缩首尾完全相同的行。中间每一行均可检查，长度上限由宿主在读写两端统一控制。
typedef _CodeRow = ({int index, String sign, String text});

class _ReviewCode {
  _ReviewCode(String before, String after)
    : left = _lines(before),
      right = _lines(after),
      newlineBefore = before.endsWith('\n'),
      newlineAfter = after.endsWith('\n') {
    var first = 0;
    while (first < left.length &&
        first < right.length &&
        left[first] == right[first]) {
      first++;
    }
    var tail = 0;
    while (tail < left.length - first &&
        tail < right.length - first &&
        left[left.length - 1 - tail] == right[right.length - 1 - tail]) {
      tail++;
    }
    final from = math.max(0, first - 2);
    if (from > 0) changes.add((index: 0, sign: '', text: '… 前 ${from} 行未变'));
    for (var i = from; i < first; i++) {
      changes.add((index: i + 1, sign: ' ', text: left[i]));
    }
    for (var i = first; i < left.length - tail; i++) {
      changes.add((index: i + 1, sign: '−', text: left[i]));
    }
    for (var i = first; i < right.length - tail; i++) {
      changes.add((index: i + 1, sign: '+', text: right[i]));
    }
    for (
      var i = right.length - tail;
      i < right.length - tail + math.min(tail, 2);
      i++
    ) {
      changes.add((index: i + 1, sign: ' ', text: right[i]));
    }
    if (tail > 2)
      changes.add((index: 0, sign: '', text: '… 后 ${tail - 2} 行未变'));
  }
  final bool newlineBefore, newlineAfter;
  String? ending(int page) {
    String label(bool present) => present ? '有' : '无';
    if (page == 0 && newlineBefore == newlineAfter) return null;
    return page == 0
        ? '末尾换行：${label(newlineBefore)} → ${label(newlineAfter)}'
        : '末尾换行：${label(page == 1 ? newlineBefore : newlineAfter)}';
  }

  final List<String> left, right;
  final changes = <_CodeRow>[];
  static List<String> _lines(String s) {
    if (s.isEmpty) return const [];
    // 先按未转义的真实行比较，再显示控制字符。末尾换行状态独立显示，不混入可编辑行。
    final lines = s.split('\n');
    if (lines.last.isEmpty) lines.removeLast();
    return lines;
  }

  int count(int page) =>
      page == 0 ? changes.length : (page == 1 ? left : right).length;
  _CodeRow row(int page, int n) => page == 0
      ? changes[n]
      : (index: n + 1, sign: ' ', text: (page == 1 ? left : right)[n]);
}

class _ReviewProjectEdit extends StatefulWidget {
  const _ReviewProjectEdit({required this.chat, required this.edit});
  final ChatModel chat;
  final Wire edit;
  @override
  State<_ReviewProjectEdit> createState() => _ReviewProjectEditState();
}

class _ReviewProjectEditState extends State<_ReviewProjectEdit> {
  _ReviewCode? data;
  String problem = '';
  int page = 0;
  bool saving = false, expired = false;
  late final String ownerId, ownerScope, ownerProgram;
  String preview = '';
  bool get sameTarget =>
      ownerId == widget.chat.id &&
      ownerScope == widget.chat.text('agentScope') &&
      ownerProgram == widget.chat.text('program') &&
      widget.chat.has('cli') &&
      !widget.chat.has('remote') &&
      !widget.chat.has('relayOnly') &&
      !widget.chat.has('sshOnly');
  String get key => widget.edit['id'] as String;
  bool get valid => identical(widget.chat.projectEdit, widget.edit);
  @override
  void initState() {
    super.initState();
    ownerId = widget.chat.id;
    ownerScope = widget.chat.text('agentScope');
    ownerProgram = widget.chat.text('program');
    widget.chat.addListener(_check);
    _fetch();
  }

  void _check() {
    if (!mounted || expired || valid) return;
    // 助手暂停时卡片会短暂消失。先隐藏源码，只有提交回执可以确认本次操作的结果。
    setState(() {
      data = null;
      expired = true;
      problem = saving && sameTarget ? '正在应用…' : '提议已失效';
    });
  }

  @override
  void dispose() {
    widget.chat.removeListener(_check);
    super.dispose();
  }

  Future<void> _fetch() async {
    if (!valid) {
      _check();
      return;
    }
    try {
      final response = await widget.chat.query('hubExtEditReview', {
        'draftId': key,
      });
      if (!mounted || !valid || expired) return;
      final original = response is Map ? response['original'] : null;
      final proposed = response is Map ? response['text'] : null;
      final proof = response is Map ? response['preview'] : null;
      if (response is! Map ||
          response['id'] != key ||
          original is! String ||
          proposed is! String ||
          proof is! String ||
          proof.isEmpty ||
          original.length > 16384 ||
          proposed.length > 16384 ||
          proposed == original) {
        setState(() {
          problem = '提议已失效，请重新读取文件';
          expired = true;
        });
        return;
      }
      setState(() {
        preview = proof;
        data = _ReviewCode(original, proposed);
      });
    } catch (_) {
      if (mounted && valid) setState(() => problem = '暂时无法查看，请返回后重试');
    }
  }

  Future<void> _apply() async {
    if (saving ||
        !valid ||
        data == null ||
        expired ||
        ModalRoute.isCurrentOf(context) != true)
      return;
    final chat = widget.chat;
    final edit = widget.edit;
    setState(() {
      saving = true;
      problem = '';
    });
    Object? status;
    try {
      status = await chat.query('hubExtEditApply', {
        'draftId': key,
        'preview': preview,
      });
    } catch (_) {
      status = 'edit_uncertain';
    }
    final finalState = status != 'project_busy';
    if (finalState) chat.finishProjectEdit(edit);
    if (!mounted) return;
    if (!sameTarget || (chat.projectEdit != null && !valid)) {
      setState(() {
        saving = false;
        data = null;
        expired = true;
        problem = '提议已失效';
      });
      return;
    }
    if (status == 'applied') {
      if (ModalRoute.isCurrentOf(context) == true) {
        Navigator.of(context).pop();
        chat.message('已应用修改');
      } else {
        setState(() {
          saving = false;
          data = null;
          expired = true;
          problem = '已应用修改';
        });
      }
      return;
    }
    setState(() {
      saving = false;
      expired = finalState || !valid;
      if (expired) data = null;
      problem = switch (status) {
        'project_busy' =>
          valid ? '请先关闭其他助手、终端或运行中的服务，再手动重试。' : '工作区忙碌，请返回对话后重新审阅。',
        'project_changed' => '文件已变化，未覆盖。请让助手重新读取。',
        'untracked_children' => '设备无法确认后台进程已退出，未写入。请在文件管理器中手动修改。',
        'insufficient_storage' => '存储空间不足，请先释放空间。',
        'draft_expired' => '提议已失效，请重新读取文件。',
        'edit_unavailable' => '暂时不能写入，请确认本机环境可用。',
        _ => '未能确认写入结果，请先到文件管理器查看内容。',
      };
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final code = data;
    return PopScope(
      canPop: !saving,
      child: Scaffold(
        appBar: AppBar(
          title: const Text('查看修改'),
          automaticallyImplyLeading: !saving,
        ),
        body: SafeArea(
          child: code == null
              ? Center(
                  child: problem.isEmpty
                      ? const CircularProgressIndicator()
                      : Padding(
                          padding: const EdgeInsets.all(22),
                          child: Text(problem),
                        ),
                )
              : LayoutBuilder(
                  builder: (context, box) => Column(
                    children: [
                      ConstrainedBox(
                        constraints: BoxConstraints(
                          maxHeight: box.maxHeight * .30,
                        ),
                        child: SingleChildScrollView(
                          child: SingleChildScrollView(
                            scrollDirection: Axis.horizontal,
                            child: Row(
                              children: [
                                for (final (i, name) in [
                                  '差异',
                                  '原文件',
                                  '修改后',
                                ].indexed)
                                  Padding(
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 4,
                                    ),
                                    child: ChoiceChip(
                                      showCheckmark: false,
                                      label: Text(name),
                                      selected: page == i,
                                      onSelected: (_) =>
                                          setState(() => page = i),
                                    ),
                                  ),
                              ],
                            ),
                          ),
                        ),
                      ),
                      Expanded(
                        child: ListView.builder(
                          key: ValueKey(page),
                          itemCount: code.count(page) + 1,
                          padding: const EdgeInsets.only(bottom: 14),
                          itemBuilder: (context, n) {
                            if (n == 0)
                              return Padding(
                                padding: const EdgeInsets.fromLTRB(
                                  16,
                                  8,
                                  16,
                                  10,
                                ),
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Text(
                                      _reviewLocation(widget.edit),
                                      style: theme.textTheme.titleSmall,
                                      textDirection: TextDirection.ltr,
                                    ),
                                    if (code.ending(page)
                                        case final String newline)
                                      Text(
                                        newline,
                                        style: theme.textTheme.labelMedium
                                            ?.copyWith(color: colors.primary),
                                      ),
                                  ],
                                ),
                              );
                            final row = code.row(page, n - 1);
                            final insert = row.sign == '+',
                                removed = row.sign == '−';
                            final ink = insert
                                ? colors.primary
                                : removed
                                ? colors.error
                                : colors.onSurfaceVariant;
                            final style = TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 14,
                              height: 1.5,
                              color: ink,
                            );
                            return ColoredBox(
                              color: insert || removed
                                  ? ink.withValues(alpha: .09)
                                  : colors.surface,
                              child: Padding(
                                padding: const EdgeInsets.fromLTRB(
                                  10,
                                  2,
                                  14,
                                  2,
                                ),
                                child: Row(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  textDirection: TextDirection.ltr,
                                  children: [
                                    SizedBox(
                                      width: 62,
                                      child: Text(
                                        row.index == 0
                                            ? ''
                                            : '${row.index} ${row.sign}',
                                        textScaler: const TextScaler.linear(1),
                                        textDirection: TextDirection.ltr,
                                        style: style,
                                        textAlign: TextAlign.right,
                                      ),
                                    ),
                                    const SizedBox(width: 12),
                                    Expanded(
                                      child: Text(
                                        _reviewPlain(
                                          row.text,
                                        ).replaceAll('\r', '␍'),
                                        style: style,
                                        textDirection: TextDirection.ltr,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            );
                          },
                        ),
                      ),
                      const Divider(height: 1),
                      ConstrainedBox(
                        constraints: BoxConstraints(
                          maxHeight: box.maxHeight * .38,
                        ),
                        child: SingleChildScrollView(
                          child: Padding(
                            padding: const EdgeInsets.fromLTRB(16, 10, 16, 12),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.stretch,
                              children: [
                                Text(
                                  problem.isNotEmpty
                                      ? problem
                                      : '应用时将暂停并重新连接当前助手，保留对话。',
                                  style: theme.textTheme.bodySmall?.copyWith(
                                    color: problem.isEmpty
                                        ? colors.onSurfaceVariant
                                        : colors.error,
                                  ),
                                ),
                                const SizedBox(height: 10),
                                FilledButton(
                                  onPressed: saving || expired ? null : _apply,
                                  child: Text(saving ? '正在应用…' : '应用修改'),
                                ),
                              ],
                            ),
                          ),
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
