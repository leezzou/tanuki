// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  Future<ChatModel> open(WidgetTester t, List<Wire> steps) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(356, 760);
    addTearDown(t.view.reset);
    final chat = ChatModel(dispatch: (_, _) async => fail('预览不应请求宿主'));
    chat.apply({
      'id': 'first',
      'online': true,
      'agent': 'DSH',
      'history': [
        {'seq': 1, 'user': true, 'text': '帮我更新一下标题'},
        {'seq': 2, 'steps': steps},
        {'seq': 3, 'text': '请核对这次改动。'},
      ],
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
    return chat;
  }

  Wire tool(List<Wire> diffs, [String status = 'SUCCESS']) => {
    'name': 'edit',
    'status': status,
    'command': 'internal command',
    'diffs': diffs,
  };
  const first = {
    'path': 'lib/main.dart',
    'old': 'foo\nbar\n',
    'new': 'foo\nbaz',
  };
  const second = {
    'path': 'lib/main.dart',
    'old': 'foo\nbaz',
    'new': 'foo\nqux',
  };
  String visible(WidgetTester t) => t
      .widgetList<SelectableText>(find.byType(SelectableText))
      .map((it) => it.data ?? it.textSpan!.toPlainText())
      .join('\n');
  Future<void> tap(WidgetTester t, String name) async {
    final target = find.text(name).first;
    await t.ensureVisible(target);
    await t.tap(target);
    await t.pumpAndSettle();
  }

  testWidgets('折叠步骤时能直接核对文件内容，切走会话收起预览', (t) async {
    final chat = await open(t, [
      tool([first]),
    ]);
    expect(find.text('lib/main.dart'), findsOneWidget);
    expect(visible(t), isNot(contains('bar')));
    await tap(t, 'lib/main.dart');
    final text = visible(t);
    expect(text, contains('− bar'));
    expect(text, contains('+ baz'));
    expect(text, isNot(contains('+ foo')));
    expect(text, contains('末尾换行：有 → 无'));
    expect(find.text('internal command'), findsNothing);
    chat.apply({'id': 'other', 'history': <Wire>[]});
    await t.pumpAndSettle();
    expect(find.text('lib/main.dart'), findsNothing);
    expect(visible(t), isNot(contains('baz')));
  });

  testWidgets('同一路径的多次修改按原顺序保留，非成功步骤不算入差异摘要', (t) async {
    await open(t, [
      tool([first]),
      tool([second], 'DONE'),
      for (final status in ['DENIED', 'CANCELLED', 'RUNNING', 'FAILED'])
        tool([
          {'path': 'skip', 'new': 'skip'},
        ], status),
    ]);
    await tap(t, '1 个文件 · 2 份差异');
    expect(find.text('lib/main.dart'), findsNWidgets(2));
    expect(find.text('skip'), findsNothing);
    await tap(t, 'lib/main.dart');
    expect(visible(t), contains('− bar'));
    expect(visible(t), isNot(contains('qux')));
    await tap(t, '1 个文件 · 2 份差异');
    expect(find.text('lib/main.dart'), findsNothing);
  });

  testWidgets('缺失旧值或过长片段不伪称新增行或完整差异，显示方向控制符', (t) async {
    await open(t, [
      tool([
        {'path': 'a\u202edart', 'new': 'a\u202eb\n${"a" * 7996}…'},
      ]),
    ]);
    await tap(t, r'a\u202edart');
    final text = visible(t);
    expect(text, contains('仅有新内容'));
    expect(text, contains('内容已截断'));
    expect(text, contains(r'a\u202eb'));
    expect(text, isNot(contains('+ a')));
    expect(t.takeException(), isNull);
  });

  testWidgets('缺字段的片段不进摘要，也不会在展开时造成崩溃', (t) async {
    await open(t, [
      tool([
        {'path': 123, 'new': 'x'},
        {'path': 'bad'},
        {'path': 'a', 'old': true, 'new': 'b'},
      ]),
    ]);
    expect(find.textContaining('份差异'), findsNothing);
    await tap(t, '1 个步骤');
    expect(find.text('bad'), findsNothing);
    expect(t.takeException(), isNull);
  });
}
