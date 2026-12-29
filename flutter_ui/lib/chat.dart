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

// 只为同一台电脑上主动发起的 CLI → DSH 切换保留一次终端引导。
// 不保留其他会话的页面，也不在此处发起任何终端请求。
class ComputerTerminalSwitch {
  ComputerTerminalSwitch(this.session, this.scope);
  final String session;
  final String scope;
  bool requested = false;

  bool accepts(ChatModel previous, Wire frame) {
    if (!requested ||
        scope.isEmpty ||
        scope != previous.text('agentScope') ||
        scope != frame['agentScope'] ||
        session != previous.id ||
        previous.text('host') != frame['host'] ||
        !previous.has('cli') ||
        !previous.has('remote') ||
        !previous.has('online') ||
        previous.has('sshOnly') ||
        previous.has('relayOnly') ||
        frame['cli'] != false ||
        frame['agent'] != 'DSH' ||
        frame['remote'] != true ||
        frame['online'] != true ||
        frame['sshOnly'] != false ||
        frame['relayOnly'] != false)
      return false;
    requested = false;
    return true;
  }
}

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
  // 只为下一条手动发送的消息保留强度。换模型、连接或回合时清除，语音和协作任务不继承。
  String? _effort;
  bool get effortAvailable =>
      has('cli') &&
      !has('remote') &&
      !has('sshOnly') &&
      !has('relayOnly') &&
      !has('agentChannelBlocked') &&
      has('live') &&
      has('effortAvailable') &&
      text('program') == 'CODEX' &&
      text('currentChannelId').isNotEmpty &&
      const {
        'deepseek-flash',
        'deepseek-v4-pro',
      }.contains(text('currentModel'));
  String get effortMarker =>
      effortAvailable && !has('running') ? text('effortMarker') : '';
  String? get requestedEffort => effortMarker.isEmpty ? null : _effort;
  void chooseEffort(String marker, String value) {
    if (_disposed ||
        marker.isEmpty ||
        marker != effortMarker ||
        !const {'default', 'none', 'low', 'high', 'max'}.contains(value))
      return;
    _effort = value == 'default' ? null : value;
    _publish(editOnly: false);
  }

  Wire? _projectEdit;
  (String, String)? _finishedEdit;

  Wire? get projectEdit => _projectEdit;

  // 只同步待确认的名称与编号。完整文本只有用户主动点开且当前项目权限仍有效时才取。
  void _updateProjectEdit(Wire delta) {
    final raw = _state.remove('projectEdit');
    if (!has('cli') ||
        has('remote') ||
        has('relayOnly') ||
        has('sshOnly') ||
        has('archived') ||
        _state['localExtensions'] != true ||
        _state['agentToolsAvailable'] != true ||
        id.isEmpty) {
      _projectEdit = null;
      return;
    }
    if (!delta.containsKey('projectEdit')) return;
    const fields = ['id', 'project', 'path'];
    if (raw is! Map ||
        fields.any(
          (key) => raw[key] is! String || (raw[key] as String).trim().isEmpty,
        ) ||
        _finishedEdit == (id, raw['id'])) {
      _projectEdit = null;
    } else if (!fields.every((key) => _projectEdit?[key] == raw[key])) {
      _projectEdit = Map<String, dynamic>.unmodifiable({
        for (final name in fields) name: raw[name],
      });
    }
  }

  void finishProjectEdit(Wire edit) {
    if (_disposed || !identical(_projectEdit, edit)) return;
    _finishedEdit = (id, edit['id'] as String);
    _projectEdit = null;
    notifyListeners();
  }

  Wire? _localToolRequest;
  (String, String)? _answeredRequest;
  Wire? get localToolRequest => _localToolRequest;

  // 审批窗口只持有当前会话的不可变快照。撤销后，即使编号相同也要重新查看。
  void _updateLocalToolRequest(Wire delta) {
    final updated = delta.containsKey('localToolRequest');
    if (!updated && _localToolRequest == null) return;
    final request = _state.remove('localToolRequest');
    if (!has('cli') ||
        has('remote') ||
        has('relayOnly') ||
        has('sshOnly') ||
        has('archived') ||
        _state['localExtensions'] == false ||
        _state['agentToolsAvailable'] == false ||
        id.isEmpty) {
      _localToolRequest = null;
      return;
    }
    if (!updated) return;
    const fields = ['request', 'title', 'target', 'detail'];
    if (request is! Map ||
        !fields.every((key) => request[key] is String) ||
        fields.take(3).any((key) => (request[key] as String).trim().isEmpty)) {
      _localToolRequest = null;
      return;
    }
    if (_answeredRequest == (id, request['request']) ||
        fields.every((key) => _localToolRequest?[key] == request[key]))
      return;
    _localToolRequest = Map<String, dynamic>.unmodifiable({
      for (final key in fields) key: request[key],
    });
  }

  void finishLocalRequest(Wire request) {
    if (_disposed || !identical(_localToolRequest, request)) return;
    // 宿主可能先返回提交结果，后发来移除卡片的帧。忽略这期间的重复通知。
    _answeredRequest = (id, request['request'] as String);
    _localToolRequest = null;
    notifyListeners();
  }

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

  Wire get teamBoard {
    final raw = _state['team'];
    return raw is Map ? Wire.from(raw) : const {};
  }

  Wire get taskBoard {
    final raw = _state['tasks'];
    return raw is Map ? Wire.from(raw) : const {};
  }

  Wire get desktop {
    final raw = _state['desktop'];
    if (raw is! Map ||
        raw['id'] is! String ||
        raw['ticket'] is! String ||
        has('relayOnly'))
      return const {};
    return Wire.from(raw);
  }

  Future<bool> desktopAction(
    Wire shown,
    String operation, [
    Wire extra = const {},
  ]) {
    final active = desktop;
    if (shown.isEmpty ||
        active.isEmpty ||
        shown['id'] != active['id'] ||
        shown['session'] != active['session'] ||
        shown['ticket'] != active['ticket'])
      return Future.value(false);
    return tryAction('desktop', {
      ...extra,
      'op': operation,
      for (final key in ['id', 'ticket', 'agent', 'session', 'task', 'seq'])
        key: shown[key],
    });
  }

  int? optionalNumber(String key) => _state[key] as int?;
  int number(String key) => optionalNumber(key) ?? 0;
  List<Wire> rows(String key) => records(_state[key]);
  String get id => text('id');
  String get modelTicket =>
      has('cli') && !has('remote') ? text('modelTicket') : '';
  Wire? get modelSwitch {
    final value = _state['modelSwitch'];
    return has('cli') && !has('remote') && value is Map
        ? Map<String, dynamic>.from(value)
        : null;
  }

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
  bool get checkingModel =>
      has('checkingModel') &&
      !has('remote') &&
      !has('cli') &&
      !has('relayOnly');
  // 已有会话也可能仍在恢复草稿或确认渠道。此时保留编辑，暂缓提交。
  bool get waitingToSend =>
      modelSwitch != null ||
      preparingDraft ||
      (id.isNotEmpty &&
          !has('remote') &&
          !has('cli') &&
          !has('relayOnly') &&
          (has('serviceStarting') ||
              (has('online') &&
                  (has('loading') ||
                      checkingModel ||
                      _state['draftReady'] == false))));
  bool get needsModel =>
      id.isNotEmpty &&
      !has('remote') &&
      !has('relayOnly') &&
      !waitingToSend &&
      (has('cli')
          ? has('live') && has('agentChannelBlocked')
          : has('online') && has('modelBlocked'));
  final _longDrafts = <String, String>{};
  // 只保存本页最后一条尚未写入历史的普通提问。队列、插话、附件与命令由宿主管理。
  ({String prompt, int after})? _unconfirmed;
  // 临时消息只用于本页绘制。工具、会话统计和保存流程始终读宿主返回的 history。
  Wire? _preview;
  Wire? get preview => _preview;
  void _clearPreview({bool restore = false}) {
    final old = _preview;
    if (old == null) return;
    _preview = null;
    revision++;
    if (restore &&
        old['edit'] == _edit &&
        input.text.isEmpty &&
        old['cleared'] == true) {
      final prompt = old['original'] as String;
      input.value = TextEditingValue(
        text: prompt,
        selection: TextSelection.collapsed(offset: prompt.length),
      );
    }
  }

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
    _clearPreview();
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
        final before = desktop;
        if (await navigator.currentState?.maybePop() ?? false) return true;
        if (before.isEmpty ||
            _disposed ||
            desktop['ticket'] != before['ticket'])
          return false;
        await desktopAction(before, 'back');
        return true;
      }
      return null;
    });
    await action('ready');
  }

  void apply(Wire delta, {bool replace = false}) {
    if (_disposed) return;
    final previousEffortMarker = effortMarker;
    final wasActive = has('running') || has('sending');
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
      _clearPreview();
    }
    if (replace ||
        const ['id', 'host', 'program', 'agent'].any(
          (key) => delta.containsKey(key) && text(key) != (delta[key] ?? ''),
        )) {
      _localToolRequest = null;
      _projectEdit = null;
    }
    if (delta.containsKey('id') && id != (delta['id'] ?? '')) {
      if (id.isNotEmpty || changedHost) {
        // 本机服务停止时只保留不依赖具体会话的工作台页面。跨主机不得保留。
        final keepHub =
            !changedHost &&
            !has('remote') &&
            ((delta['id'] == '' && delta['online'] == false) ||
                (has('cli') &&
                    delta['cli'] != true &&
                    delta.containsKey('sessions') &&
                    !records(delta['sessions']).any(
                      (row) => row['id'] == id && row['archived'] != true,
                    )));
        navigator.currentState?.popUntil((route) {
          final transfer = route.settings.arguments;
          return route.isFirst ||
              (keepHub && route.settings.name == localHubRoute) ||
              (!changedHost &&
                  route.isCurrent &&
                  transfer is ComputerTerminalSwitch &&
                  transfer.accepts(this, delta));
        });
      }
      _unconfirmed = null;
      _clearPreview();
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
    if (replace ||
        changedHost ||
        previousEffortMarker != effortMarker ||
        effortMarker.isEmpty)
      _effort = null;
    _updateLocalToolRequest(delta);
    _updateProjectEdit(delta);
    if (delta.containsKey('sessions')) sessions = records(delta['sessions']);
    if (delta.containsKey('history')) {
      history = records(delta['history']);
      if (_unconfirmed != null && _latestMessage > _unconfirmed!.after) {
        _unconfirmed = null;
        _clearPreview();
      }
      revision++;
    }
    if (_preview != null && !has('sending')) {
      if (delta.containsKey('composeError') &&
          text('composeError').isNotEmpty) {
        _clearPreview(restore: true);
      } else if (delta.containsKey('error') && text('error').isNotEmpty ||
          delta['online'] == false ||
          delta['sendFailed'] == true) {
        _clearPreview();
      } else if (!has('running') &&
          (wasActive || number('attempt') > (_preview!['attempt'] as int))) {
        // 取消或早于历史确认的空闲帧也要解锁发送。迟来的历史只绘制宿主那一份。
        _clearPreview();
      }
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
      final submitted = _preview;
      final echoed =
          submitted != null &&
          submitted['edit'] == _edit &&
          submitted['original'] == draft &&
          submitted['cleared'] == true;
      if (!echoed && draft != input.text) {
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
      _dispatch(method, {
        'id': id,
        ...args,
        if (modelTicket.isNotEmpty &&
            const {'send', 'retryReply', 'forkReply'}.contains(method))
          'modelTicket': modelTicket,
      });

  Future<void> action(String method, [Wire args = const {}]) async {
    await tryAction(method, args);
  }

  void reportActionError(PlatformException error) {
    // 渠道在提交途中失效时，宿主已通过 modelIssue 提供可操作的切换入口。
    if (_disposed || (error.code == 'channel_unavailable' && id.isNotEmpty))
      return;
    message(error.message ?? '操作失败，请重试');
  }

  Future<bool> tryAction(String method, Wire args) async {
    Wire? sent;
    final requested = method == 'send' ? requestedEffort : null;
    final marker = effortMarker;
    try {
      if (method == 'send') {
        if (tooLong ||
            waitingToSend ||
            needsModel ||
            (_preview != null && !has('running')))
          return false;
        if (!has('cli')) {
          args = {
            ...args,
            'edit': _edit,
            'attachmentIds': [
              for (final item in rows('attachments')) item['id'],
            ],
          };
        }
        if (requested != null) {
          args = {
            ...args,
            'effortMarker': marker,
            'reasoningEffort': requested,
          };
        }
        final prompt = args['text'];
        if (!has('cli') &&
            !has('remote') &&
            id.isNotEmpty &&
            prompt is String &&
            prompt.trim().isNotEmpty &&
            !prompt.trimLeft().startsWith('/') &&
            args['steer'] != true &&
            !has('sending') &&
            !has('running') &&
            rows('attachments').isEmpty) {
          final after = _latestMessage;
          _unconfirmed = (prompt: prompt, after: after);
          final cleared = input.text == prompt;
          _preview = sent = {
            'text': prompt.trim(),
            'user': true,
            'after': after,
            'attempt': number('attempt'),
            'edit': _edit,
            'original': prompt,
            'cleared': cleared,
            'key': UniqueKey(),
          };
          if (cleared) input.clear();
          revision++;
          _publish(editOnly: false);
        }
      }
      await query(method, args);
      if (!_disposed &&
          requested != null &&
          marker == effortMarker &&
          requested == _effort) {
        _effort = null;
        _publish(editOnly: false);
      }
      if (method == 'closeAgent') _longDrafts.remove(args['target']);
      return true;
    } on PlatformException catch (e) {
      reportActionError(e);
    } on MissingPluginException {
      if (!_disposed) message('没有连接 Android 宿主');
    }
    if (!_disposed && sent != null && identical(_preview, sent)) {
      _unconfirmed = null;
      _clearPreview(restore: true);
      _publish(editOnly: false);
    }
    return false;
  }

  void message(String value) {
    if (!_disposed) _confirmations.add((value, false));
  }

  @override
  void dispose() {
    _disposed = true;
    _preview = null;
    _unconfirmed = null;
    unawaited(_confirmations.close());
    input.dispose();
    keyboardPixels.dispose();
    super.dispose();
  }
}
