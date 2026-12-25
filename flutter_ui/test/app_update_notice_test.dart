// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<String> calls;
  Future<void> mount(
    WidgetTester t, {
    double width = 375,
    double scale = 1,
    bool available = true,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = Size(width, 792);
    t.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(t.view.reset);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    calls = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
      },
    );
    chat.apply({
      'id': 'test',
      'agent': 'DSH',
      'online': true,
      'appVersion': '0.1.39',
      'appUpdateVersion': available ? '0.1.40' : '',
      'updateAvailable': true,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
  }

  final dot = find.byKey(const ValueKey('app-update-dot'));
  final update = find.text('豆芽 0.1.40 可更新');
  testWidgets('聊天页只标记菜单，抽屉能直接打开更新，查看不会消除红点', (t) async {
    await mount(t);
    expect(dot, findsOneWidget);
    expect(find.bySemanticsLabel(RegExp('豆芽有新版本')), findsWidgets);
    await t.tap(find.byTooltip('对话列表'));
    await t.pumpAndSettle();
    expect(update.hitTestable(), findsOneWidget);
    expect(
      find.descendant(of: find.byTooltip('对话列表'), matching: dot),
      findsOneWidget,
    );
    await t.tap(update);
    await t.pumpAndSettle();
    expect(calls.where((m) => m == 'appUpdate'), hasLength(1));
    expect(dot, findsOneWidget);
    chat.apply({'appUpdateVersion': '', 'appVersion': '0.1.40'});
    await t.pumpAndSettle();
    expect(dot, findsNothing);
    expect(update, findsNothing);
  });
  testWidgets('只有引擎更新时不亮应用红点，更多菜单和设置支持动态到达的版本', (t) async {
    await mount(t, available: false);
    expect(dot, findsNothing);
    await t.tap(find.byTooltip('更多功能'));
    await t.pumpAndSettle();
    expect(update, findsNothing);
    chat.apply({'appUpdateVersion': '0.1.40'});
    await t.pumpAndSettle();
    expect(update, findsOneWidget);
    await t.ensureVisible(find.text('设置'));
    await t.tap(find.text('设置'));
    await t.pumpAndSettle();
    expect(find.text('应用更新').hitTestable(), findsOneWidget);
    expect(find.text('发现新版本 0.1.40'), findsOneWidget);
    expect(dot, findsOneWidget);
    await t.enterText(find.byType(TextField), '升级豆芽');
    await t.pumpAndSettle();
    expect(find.text('应用更新'), findsOneWidget);
    await t.tap(find.text('应用更新'));
    await t.pumpAndSettle();
    expect(calls, contains('appUpdate'));
    chat.apply({'appUpdateVersion': '', 'appVersion': '0.1.40'});
    await t.pumpAndSettle();
    expect(dot, findsNothing);
    expect(find.text('当前版本 0.1.40'), findsOneWidget);
  });
  testWidgets('从更多功能直接跳转，320 宽大字不溢出', (t) async {
    await mount(t, width: 320, scale: 1.55);
    await t.tap(find.byTooltip('更多功能'));
    await t.pumpAndSettle();
    await t.ensureVisible(update);
    await t.tap(update);
    await t.pumpAndSettle();
    expect(calls, contains('appUpdate'));
    expect(t.takeException(), isNull);
  });
  testWidgets('横屏从常驻侧栏进入更新，切到只中继模式不显示本机更新', (t) async {
    await mount(t, width: 932);
    expect(find.byTooltip('对话列表'), findsNothing);
    expect(update, findsOneWidget);
    expect(dot, findsOneWidget);
    await t.tap(update);
    await t.pumpAndSettle();
    expect(calls, contains('appUpdate'));
    chat.apply({'relayOnly': true});
    await t.pumpAndSettle();
    expect(dot, findsNothing);
    expect(update, findsNothing);
  });
}
