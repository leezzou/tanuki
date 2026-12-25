import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  Future<void> open(WidgetTester tester, {bool remote = false}) async {
    calls = [];
    final items = [
      for (final (key, title) in [
        ('CLAUDE', 'Claude Code'),
        ('CODEX', 'Codex'),
      ])
        <String, dynamic>{
          'program': key,
          'title': title,
          'revision': 9,
          'browser': 'control',
          'phone': 'off',
          'files': 'off',
        },
    ];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubExtAccess') {
          final item = items.singleWhere(
            (e) => e['program'] == args['program'],
          );
          expect(args['revision'], item['revision']);
          item[args['kind']] = args['mode'];
          item['revision']++;
        }
        return {'items': items};
      },
    );
    chat.apply({'id': 'same', 'program': 'CODEX', 'remote': remote});
    await tester.pumpWidget(DouyaApp(chat: chat));
    showAgentTools(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
  }

  testWidgets('本机没有 DSH 会话时，按 Agent 独立选择浏览器权限', (tester) async {
    await open(tester);
    expect(find.text('Codex · 本机工具'), findsOneWidget);
    final before = tester.getTopLeft(find.text('共享文件'));
    await tester.tap(find.text('仅查看'));
    await tester.pumpAndSettle();
    expect(calls.last.$1, 'hubExtAccess');
    expect(calls.last.$2, {
      'id': 'same',
      'kind': 'browser',
      'program': 'CODEX',
      'revision': 9,
      'mode': 'view',
    });
    expect(find.textContaining('无法点击'), findsOneWidget);
    expect(tester.getTopLeft(find.text('共享文件')), before);
    await tester.tap(find.text('Claude Code'));
    await tester.pumpAndSettle();
    expect(find.textContaining('接管'), findsOneWidget);
    await tester.tap(find.text('关闭'));
    await tester.pumpAndSettle();
    expect(find.textContaining('不向该助手'), findsOneWidget);
    expect(calls.last.$2['program'], 'CLAUDE');
    await tester.tap(find.text('Codex'));
    await tester.pumpAndSettle();
    expect(find.textContaining('无法点击'), findsOneWidget);
    expect(tester.getTopLeft(find.text('共享文件')), before);
    expect(tester.takeException(), isNull);
  });

  testWidgets('共享文件需确认，关闭无需再次确认，切换主机禁止提交', (tester) async {
    await open(tester);
    await tester.tap(find.text('共享文件'));
    await tester.pumpAndSettle();
    expect(calls, hasLength(1));
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(calls, hasLength(1));
    await tester.tap(find.text('共享文件'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('允许'));
    await tester.pumpAndSettle();
    expect(calls.last.$2['mode'], 'view');
    await tester.tap(find.text('共享文件'));
    await tester.pumpAndSettle();
    expect(calls.last.$2['mode'], 'off');
    expect(calls.last.$2['revision'], 10);
    chat.apply({'id': 'same', 'remote': true});
    await tester.pumpAndSettle();
    expect(find.textContaining('已切换主机'), findsOneWidget);
    expect(find.text('共享文件'), findsNothing);
  });

  testWidgets('远程主机不能查询手机工具', (tester) async {
    await open(tester, remote: true);
    expect(find.textContaining('已切换主机'), findsOneWidget);
    expect(calls, isEmpty);
  });
}
