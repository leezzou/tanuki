import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart' show mapEquals;
// Markdown 和终端依赖 SDK 版 Material 的主题与本地化类型。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter/scheduler.dart' show SchedulerPhase;
import 'package:xterm/xterm.dart';
import '../style.dart';
import 'terminal_budget.dart';

part 'terminal.dart';
part 'terminal_input.dart';
part 'login.dart';
part 'team.dart';

typedef _Row = Map<Object?, Object?>;

class _Tools {
  _Tools(this.session, {this.local = false, this.sshScope, this.desktopScope});
  final String? desktopScope;
  final String? sshScope;

  final bool local;

  final String session;
  final page = '${DateTime.now().microsecondsSinceEpoch}-${_next++}';
  static int _next = 0;
  static const _methods = MethodChannel('tanuki/tools');
  static final events = const EventChannel(
    'tanuki/tools/events',
  ).receiveBroadcastStream();

  Future<T> call<T>(String method, [_Row args = const {}]) async {
    // 电脑终端有独立的绑定，不允许退回手机、SSH 或普通会话工具。
    if (desktopScope != null &&
        (desktopScope!.isEmpty ||
            local ||
            sshScope != null ||
            session != 'desktop' ||
            args.containsKey('local') ||
            args.containsKey('sshScope'))) {
      throw StateError('电脑终端连接已变化');
    }
    final result = await _methods.invokeMethod<T>(method, {
      ...args,
      'page': page,
      'session': session,
      if (desktopScope != null) 'desktopScope': desktopScope,
      if (local) 'local': true,
      if (sshScope != null) 'sshScope': sshScope,
    });
    return result as T;
  }

  void close() {
    unawaited(call<void>('dispose').catchError((_) {}));
  }
}

String _error(Object e) =>
    e is PlatformException && e.message != null ? e.message! : '连接未就绪，请稍后重试。';

class _Notice extends StatelessWidget {
  const _Notice(this.text, {this.retry});
  final String text;
  final VoidCallback? retry;
  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    return Material(
      color: colors.errorContainer,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 6),
        child: Row(
          children: [
            Expanded(
              child: Text(
                text,
                style: TextStyle(color: colors.onErrorContainer),
              ),
            ),
            if (retry != null)
              TextButton(onPressed: retry, child: const Text('重试')),
          ],
        ),
      ),
    );
  }
}

void _toast(BuildContext context, String text) {
  ScaffoldMessenger.of(context)
    ..hideCurrentSnackBar()
    ..showSnackBar(SnackBar(content: Text(text)));
}

Future<bool> _confirm(
  BuildContext context,
  String title,
  String message,
  String action,
) async =>
    await showDialog<bool>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (context) => AlertDialog(
        scrollable: true,
        title: Text(title),
        content: Text(message),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: Text(action),
          ),
        ],
      ),
    ) ??
    false;
