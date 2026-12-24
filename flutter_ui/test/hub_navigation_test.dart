// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final actions = <String>[];
  Future<void> open(WidgetTester t, {bool settings = false}) async {
    t.view.physicalSize = const Size(360, 740);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.reset);
    actions.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        actions.add(method);
        return null;
      },
    );
    chat.apply({'id': 'demo', 'agent': 'DSH', 'online': true, 'dsh': 'demo'});
    await t.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => (settings
                  ? showDouyaSettings
                  : showDouyaWorkspace)(context, chat),
              child: const Text('进入'),
            ),
          ),
        ),
      ),
    );
    await t.tap(find.text('进入'));
    await t.pumpAndSettle();
  }

  Future<void> query(WidgetTester t, String value) async {
    await t.enterText(find.byType(TextField), value);
    await t.pumpAndSettle();
  }

  testWidgets('工作台显示真实运行主机，切到 SSH 不沿用手机引擎状态', (t) async {
    await open(t);
    expect(find.text('本机引擎'), findsOneWidget);
    expect(find.textContaining('DSH demo'), findsOneWidget);
    expect(find.text('账号与模型'), findsNothing);
    expect(find.text('文件管理器').hitTestable(), findsOneWidget);
    chat.apply({
      'remote': true,
      'sshOnly': true,
      'online': false,
      'host': '开发机',
    });
    await t.pumpAndSettle();
    expect(find.textContaining('开发机'), findsOneWidget);
    expect(find.textContaining('DSH demo'), findsNothing);
    await t.tap(find.text('远程主机'));
    expect(actions, ['hosts']);
  });
  testWidgets('设置直达账号，跨页搜索支持常用别名，清空能回到概览', (t) async {
    await open(t, settings: true);
    expect(find.text('账号与模型').hitTestable(), findsOneWidget);
    expect(find.text('交互式终端'), findsNothing);
    for (final (key, label) in [
      ('API Key', '账号与模型'),
      ('Skills', 'MCP 与技能'),
      ('shizuku', '手机控制'),
      ('SSH', '远程主机'),
      ('terminal', '交互式终端'),
    ]) {
      await query(t, key);
      expect(find.text(label), findsOneWidget);
    }
    await query(t, '无结果测试');
    expect(find.text('没有找到匹配项'), findsOneWidget);
    await t.tap(find.byTooltip('清空搜索'));
    await t.pumpAndSettle();
    expect(find.text('账号与模型'), findsOneWidget);
    expect(actions, isEmpty);
  });
}
