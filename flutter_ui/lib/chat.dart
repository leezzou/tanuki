import 'dart:async';
// Markdown 和终端依赖 SDK 版 Material 的主题与本地化类型。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

typedef Wire = Map<String, dynamic>;
typedef Dispatch = Future<dynamic> Function(String method, Wire arguments);

List<Wire> records(dynamic value) => value is List
    ? value.whereType<Map>().map((row) => Wire.from(row)).toList()
    : const [];

const localHubRoute = 'douya/hub';

/// 重新挂载接收全量快照，日常只接收变化的字段。
class ChatModel extends ChangeNotifier {
  static const channel = MethodChannel('tanuki/chat');
  final Dispatch _dispatch;
  ChatModel({Dispatch? dispatch})
    : _dispatch = dispatch ?? channel.invokeMethod<dynamic>;

  // 反馈在顶部短暂显示，不挤占输入区或引发键盘避让。
  final _confirmations = StreamController<(String, bool)>.broadcast();
  Stream<(String, bool)> get confirmations => _confirmations.stream;
  void confirmed(String value) {
    if (!_disposed) _confirmations.add((value, true));
  }

  final input = TextEditingController();
  final composerField = GlobalKey();
  final keyboardPixels = ValueNotifier<int>(0);
  final navigator = GlobalKey<NavigatorState>();
  final home = GlobalKey<ScaffoldState>();
  final scaffold = GlobalKey<ScaffoldMessengerState>();
  final _state = <String, dynamic>{};
  List<Wire> history = const [];
  List<Wire> sessions = const [];
  int _edit = 0;
  int revision = 0;
  bool _disposed = false;
  String text(String key) => _state[key] as String? ?? '';
  bool has(String key) => _state[key] == true;
  bool flag(String key) =>
      _state[key] as bool? ?? (key == 'simple' || key == 'autoStart');

  void openDrawer() {
    FocusManager.instance.primaryFocus?.unfocus();
    navigator.currentState?.popUntil((route) => route.isFirst);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      final root = home.currentState;
      if (!_disposed && root != null && root.hasDrawer) root.openDrawer();
    });
    WidgetsBinding.instance.ensureVisualUpdate();
  }

  int? optionalNumber(String key) => _state[key] as int?;
  int number(String key) => optionalNumber(key) ?? 0;
  List<Wire> rows(String key) => records(_state[key]);
  String get id => text('id');
  bool get hasFrame => _state.isNotEmpty;
  static const maxLength = 64000;
  bool get tooLong => input.text.length > maxLength;
  // 只在当前本机启动周期内缓存用户先写的内容，等宿主明确绑定后再合并。
  String? _startupDraft;
  bool get preparingDraft =>
      !has('remote') &&
      !has('cli') &&
      (_startupDraft != null ||
          id.isEmpty &&
              (has('serviceStarting') ||
                  (has('installed') && has('online') && has('loading'))));
  final _longDrafts = <String, String>{};
  // 只保存本页最后一条尚未写入历史的普通提问。队列、插话、附件与命令由宿主管理。
  ({String prompt, int after})? _unconfirmed;
  int get _latestMessage => history.fold<int>(-1, (latest, row) {
    final seq = row['seq'];
    return row['user'] is bool && seq is int && seq > latest ? seq : latest;
  });

  bool get canRecover =>
      _unconfirmed != null &&
      text('error').isNotEmpty &&
      !has('sending') &&
      !has('running') &&
      input.text != _unconfirmed!.prompt;

  void recoverPrompt() {
    if (!canRecover) return;
    final value = _unconfirmed!.prompt;
    final draft = input.text.isEmpty ? value : '${input.text}\n$value';
    if (draft.length > maxLength) {
      message('请先缩短当前草稿，再取回提问');
      return;
    }
    _unconfirmed = null;
    edit(draft);
  }

  Future<void> attach() async {
    channel.setMethodCallHandler((call) async {
      if (call.method == 'state' || call.method == 'snapshot') {
        apply(
          Wire.from(call.arguments as Map),
          replace: call.method == 'snapshot',
        );
      } else if (call.method == 'rebind') {
        return !_disposed;
      } else if (call.method == 'covered' && !_disposed) {
        FocusManager.instance.primaryFocus?.unfocus();
        keyboardPixels.value = 0;
      } else if (call.method == 'keyboardPixels' && !_disposed) {
        keyboardPixels.value = call.arguments as int;
      } else if (call.method == 'back') {
        return await navigator.currentState?.maybePop() ?? false;
      }
      return null;
    });
    await action('ready');
  }

  void apply(Wire delta, {bool replace = false}) {
    if (_disposed) return;
    final changedHost =
        delta.containsKey('host') &&
            text('host').isNotEmpty &&
            text('host') != delta['host'] ||
        delta.containsKey('remote') && has('remote') != delta['remote'];
    if (changedHost ||
        delta['cli'] == true ||
        delta['remote'] == true ||
        (_startupDraft != null &&
            id.isNotEmpty &&
            delta.containsKey('id') &&
            id != delta['id'])) {
      if (_startupDraft != null) input.clear();
      _startupDraft = null;
      _unconfirmed = null;
    }
    if (delta.containsKey('id') && id != (delta['id'] ?? '')) {
      if (id.isNotEmpty || changedHost) {
        // 本机服务停止时只保留不依赖具体会话的工作台页面。跨主机不得保留。
        final keepHub =
            !changedHost &&
            !has('remote') &&
            delta['id'] == '' &&
            delta['online'] == false;
        navigator.currentState?.popUntil(
          (route) =>
              route.isFirst ||
              (keepHub && route.settings.name == localHubRoute),
        );
      }
      _unconfirmed = null;
      _state.clear();
      history = const [];
      _edit = 0;
      if (_startupDraft == null) input.clear();
    }
    if (replace) {
      _state.clear();
      sessions = const [];
      history = const [];
    }
    _state.addAll(delta);
    if (delta.containsKey('sessions')) sessions = records(delta['sessions']);
    if (delta.containsKey('history')) {
      history = records(delta['history']);
      if (_unconfirmed != null && _latestMessage > _unconfirmed!.after) {
        _unconfirmed = null;
      }
      revision++;
    }
    if (_startupDraft != null) {
      if (id.isNotEmpty && has('online') && has('draftReady')) {
        final pending = _startupDraft!;
        _startupDraft = null;
        final existing = _longDrafts[id] ?? text('draft');
        _edit = number('edit');
        final merged = [
          if (existing.isNotEmpty) existing,
          if (pending.isNotEmpty && pending != existing) pending,
        ].join('\n');
        if (merged == existing) {
          input.value = TextEditingValue(
            text: existing,
            selection: TextSelection.collapsed(offset: existing.length),
          );
        } else {
          edit(merged);
        }
      }
    } else if (delta.containsKey('draft') && number('edit') >= _edit) {
      _edit = number('edit');
      final draft = _longDrafts[id] ?? text('draft');
      if (draft != input.text) {
        input.value = TextEditingValue(
          text: draft,
          selection: TextSelection.collapsed(offset: draft.length),
        );
      }
    }
    _publish(
      editOnly:
          !replace &&
          delta.keys.every((key) => key == 'draft' || key == 'edit'),
    );
  }

  // TextEditingController 已经更新文字和组合区。逐字输入和回执只在操作状态变化时刷新整页。
  (bool, bool, bool) _controls = (false, false, false);
  void _publish({required bool editOnly}) {
    final next = (input.text.trim().isNotEmpty, tooLong, canRecover);
    if (editOnly && next == _controls) return;
    _controls = next;
    notifyListeners();
  }

  void edit(String value) {
    if (input.text != value) {
      input.value = TextEditingValue(
        text: value,
        selection: TextSelection.collapsed(offset: value.length),
      );
    }
    if (preparingDraft) {
      _startupDraft = value;
      _publish(editOnly: true);
      return;
    }
    if (tooLong) {
      _longDrafts[id] = value;
      _edit++;
      _publish(editOnly: true);
      return;
    }
    _longDrafts.remove(id);
    action('edit', {
      'text': value,
      'cursor': input.selection.extentOffset,
      'edit': ++_edit,
    });
    _publish(editOnly: true);
  }

  void insert(String value, [int? begin, int? end]) {
    final range = input.selection;
    final start = (begin ?? range.start).clamp(0, input.text.length);
    final stop = (end ?? range.end).clamp(start, input.text.length);
    final updated = input.text.replaceRange(start, stop, value);
    input.value = TextEditingValue(
      text: updated,
      selection: TextSelection.collapsed(offset: start + value.length),
    );
    edit(updated);
  }

  Future<dynamic> query(String method, [Wire args = const {}]) =>
      _dispatch(method, {'id': id, ...args});

  Future<void> action(String method, [Wire args = const {}]) async {
    await tryAction(method, args);
  }

  Future<bool> tryAction(String method, Wire args) async {
    try {
      if (method == 'send') {
        if (tooLong || preparingDraft) return false;
        final prompt = args['text'];
        _unconfirmed =
            !has('cli') &&
                id.isNotEmpty &&
                prompt is String &&
                prompt.trim().isNotEmpty &&
                !prompt.trimLeft().startsWith('/') &&
                args['steer'] != true &&
                !has('sending') &&
                !has('running') &&
                rows('attachments').isEmpty
            ? (prompt: prompt, after: _latestMessage)
            : null;
      }
      await query(method, args);
      if (method == 'closeAgent') _longDrafts.remove(args['target']);
      return true;
    } on PlatformException catch (e) {
      if (!_disposed) message(e.message ?? '操作失败，请重试');
    } on MissingPluginException {
      if (!_disposed) message('没有连接 Android 宿主');
    }
    return false;
  }

  void message(String value) {
    if (!_disposed) _confirmations.add((value, false));
  }

  @override
  void dispose() {
    _disposed = true;
    _unconfirmed = null;
    unawaited(_confirmations.close());
    input.dispose();
    keyboardPixels.dispose();
    super.dispose();
  }
}
