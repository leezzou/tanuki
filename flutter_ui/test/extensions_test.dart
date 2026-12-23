// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  Future<void> open(WidgetTester tester, {bool remote = false}) async {
    calls = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubExtList')
          return {
            'writable': true,
            'revision': 13,
            'servers': [
              {
                'name': 'tool',
                'http': true,
                'enabled': false,
                'own': true,
                'editable': true,
              },
            ],
            'managed': ['local-demo'],
            'skills': [
              {'name': 'test', 'description': '可用示例'},
            ],
          };
        return true;
      },
    );
    chat.apply({'id': 'one', 'online': true, 'remote': remote, 'host': '主机'});
    await tester.pumpWidget(DouyaApp(chat: chat));
    showExtensions(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
  }

  testWidgets('新增 MCP 提交当前主机及版本，启用前必须确认', (tester) async {
    await open(tester);
    await tester.tap(find.text('添加 MCP 服务器'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField).first, 'demo');
    await tester.enterText(
      find.byType(TextFormField).last,
      'https://example.invalid/mcp',
    );
    await tester.tap(find.text('添加'));
    await tester.pumpAndSettle();
    expect(calls[1].$1, 'hubExtServer');
    expect(calls[1].$2, {
      'id': 'one',
      'op': 'create',
      'name': 'demo',
      'revision': 13,
      'http': true,
      'url': 'https://example.invalid/mcp',
    });
    await tester.tap(find.byTooltip('管理 tool'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('启用'));
    await tester.pumpAndSettle();
    expect(calls.where((e) => e.$1 == 'hubExtServer'), hasLength(1));
    await tester.tap(find.text('确认启用'));
    await tester.pumpAndSettle();
    expect(calls[calls.length - 2].$2, {
      'id': 'one',
      'op': 'enabled',
      'name': 'tool',
      'revision': 13,
      'enabled': true,
    });
  });

  testWidgets('远程只能浏览技能，点击写入草稿不自动发送', (tester) async {
    await open(tester, remote: true);
    await tester.tap(find.text('技能'));
    await tester.pumpAndSettle();
    expect(find.text('新建本机技能'), findsNothing);
    expect(find.text('local-demo'), findsNothing);
    await tester.tap(find.text('/test'));
    await tester.pumpAndSettle();
    expect(chat.input.text, '/test ');
    expect(calls.map((e) => e.$1), ['hubExtList', 'edit']);
  });

  testWidgets('主机切换后即使切回也不允许提交旧删除请求', (tester) async {
    await open(tester);
    await tester.tap(find.text('技能'));
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('删除技能 local-demo'));
    await tester.pumpAndSettle();
    chat.apply({'host': '另一台主机', 'remote': true});
    chat.apply({'host': '主机', 'remote': false});
    await tester.pumpAndSettle();
    await tester.tap(find.text('确认删除'));
    await tester.pumpAndSettle();
    expect(calls.single.$1, 'hubExtList');
    expect(find.textContaining('主机或会话已切换'), findsOneWidget);
  });
}
