// SPDX-License-Identifier: GPL-3.0-or-later
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';
import 'package:tanuki_ui/tools/tools.dart';

class _Source extends ChatModel {
  final received = <String>[];
  bool allow = true;
  @override
  Future<bool> tryAction(String method, Wire args) async {
    received.add('$method/${args['op']}');
    return allow;
  }
}

void main() {
  Future<_Source> mount(WidgetTester tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(354, 700);
    addTearDown(tester.view.reset);
    final chat = _Source()
      ..apply({
        'id': 'session-a',
        'online': true,
        'live': true,
        'customTheme': true,
        'team': {'active': false},
      });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    return chat;
  }

  Future<void> enter(WidgetTester tester) async {
    await tester.tap(find.byTooltip('对话列表'));
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('跨设备协作'));
    await tester.pumpAndSettle();
  }

  testWidgets('侧栏协作即开即退仍释放订阅，失败后可以重试', (tester) async {
    final chat = await mount(tester);
    chat.allow = false;
    await enter(tester);
    expect(find.byType(TeamBoard), findsNothing);
    expect(chat.received, ['team/openPanel']);
    chat.allow = true;
    await enter(tester);
    expect(find.byType(TeamBoard), findsOneWidget);
    expect(find.byType(TeamPage), findsNothing);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(chat.received, [
      'team/openPanel',
      'team/openPanel',
      'team/closePanel',
    ]);
    expect(tester.takeException(), isNull);
  });

  testWidgets('原有 DSH 团队入口仍打开当前主会话的成员', (tester) async {
    final chat = await mount(tester);
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const tools = MethodChannel('tanuki/tools');
    final sessions = <String>[];
    messenger.setMockMethodCallHandler(tools, (call) async {
      if (call.method == 'team') {
        sessions.add((call.arguments as Map)['session'] as String);
        return {'members': [], 'tasks': [], 'teamEnabled': true};
      }
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(tools, null));
    await tester.tap(find.byTooltip('更多功能'));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('Agent 团队'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Agent 团队'));
    await tester.pumpAndSettle();
    expect(find.byType(TeamPage), findsOneWidget);
    expect(find.byType(TeamBoard), findsNothing);
    expect(chat.received, isEmpty);
    expect(sessions.first, 'session-a');
    await tester.pumpWidget(const SizedBox());
    expect(tester.takeException(), isNull);
  });
}
