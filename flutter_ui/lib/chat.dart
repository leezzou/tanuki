// Markdown 和终端依赖 SDK 版 Material 的主题与本地化类型。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

typedef Wire = Map<String, dynamic>;
typedef Dispatch = Future<dynamic> Function(String method, Wire arguments);

List<Wire> records(dynamic value) => value is List
    ? value.whereType<Map>().map((row) => Wire.from(row)).toList()
    : const [];

/// 会话与输入框共用的视图状态。仅传增量，原文、历史和命令仍以 Kotlin 宿主为准。
class ChatModel extends ChangeNotifier {
  static const channel = MethodChannel('tanuki/chat');
  final Dispatch _dispatch;
  ChatModel({Dispatch? dispatch})
    : _dispatch = dispatch ?? channel.invokeMethod<dynamic>;

  final input = TextEditingController();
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
  bool flag(String key) => _state[key] as bool? ?? (key == 'simple');

  void openDrawer() {
    FocusManager.instance.primaryFocus?.unfocus();
    navigator.currentState?.popUntil((route) => route.isFirst);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      final root = home.currentState;
      if (!_disposed && root != null && root.hasDrawer) root.openDrawer();
    });
    WidgetsBinding.instance.ensureVisualUpdate();
  }

  int number(String key) => _state[key] as int? ?? 0;
  List<Wire> rows(String key) => records(_state[key]);
  String get id => text('id');
  bool get hasFrame => _state.isNotEmpty;
  static const maxLength = 64000;
  bool get tooLong => input.text.length > maxLength;
  final _longDrafts = <String, String>{};

  Future<void> attach() async {
    channel.setMethodCallHandler((call) async {
      if (call.method == 'state') {
        apply(Wire.from(call.arguments as Map));
      } else if (call.method == 'back') {
        return await navigator.currentState?.maybePop() ?? false;
      }
      return null;
    });
    await action('ready');
  }

  void apply(Wire delta) {
    if (_disposed) return;
    if (delta.containsKey('id') && id != (delta['id'] ?? '')) {
      if (id.isNotEmpty)
        navigator.currentState?.popUntil((route) => route.isFirst);
      _state.clear();
      history = const [];
      _edit = 0;
      input.clear();
    }
    _state.addAll(delta);
    if (delta.containsKey('sessions')) sessions = records(delta['sessions']);
    if (delta.containsKey('history')) {
      history = records(delta['history']);
      revision++;
    }
    if (delta.containsKey('draft') && number('edit') >= _edit) {
      _edit = number('edit');
      final draft = _longDrafts[id] ?? text('draft');
      if (draft != input.text) {
        input.value = TextEditingValue(
          text: draft,
          selection: TextSelection.collapsed(offset: draft.length),
        );
      }
    }
    notifyListeners();
  }

  void edit(String value) {
    if (input.text != value) {
      input.value = TextEditingValue(
        text: value,
        selection: TextSelection.collapsed(offset: value.length),
      );
    }
    if (tooLong) {
      _longDrafts[id] = value;
      _edit++;
      notifyListeners();
      return;
    }
    _longDrafts.remove(id);
    action('edit', {
      'text': value,
      'cursor': input.selection.extentOffset,
      'edit': ++_edit,
    });
    notifyListeners();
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
      if (method == 'send' && tooLong) return false;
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
    scaffold.currentState
      ?..clearSnackBars()
      ..showSnackBar(SnackBar(content: Text(value)));
  }

  @override
  void dispose() {
    _disposed = true;
    input.dispose();
    super.dispose();
  }
}
