// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  testWidgets('协作列表合并重复标题，按选择发送当前任务并保留未选会话', (tester) async {
    final calls = <Wire>[];
    final chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'parallel') calls.add(args);
      },
    );
    chat.apply({
      'id': 'c',
      'sessions': [
        {
          'id': 'old',
          'title': '归档测试',
          'external': true,
          'archived': true,
          'live': false,
        },
        for (final id in ['Codex', 'OpenCode', 'Gemini CLI'])
          {
            'id': id,
            'cwd': id,
            'title': id,
            'live': true,
            'external': true,
            if (id == 'Codex') 'preview': '**检查完成**\n\n请看结果',
          },
      ],
    });
    await tester.pumpWidget(MaterialApp(home: PeerPage(chat: chat)));
    expect(find.text('Codex'), findsOneWidget);
    expect(find.text('归档测试'), findsNothing);
    await tester.tap(find.text('全选空闲'));
    await tester.pump();
    expect(find.text('发送给 3 个 Agent'), findsOneWidget);
    await tester.tap(find.text('取消全选'));
    await tester.pump();
    expect(find.text('检查完成 请看结果'), findsOneWidget);
    await tester.tap(find.byType(Checkbox).at(0));
    await tester.tap(find.byType(Checkbox).at(1));
    await tester.enterText(find.byType(TextField), '整理结果');
    await tester.pump();
    await tester.ensureVisible(find.text('发送给 2 个 Agent'));
    await tester.tap(find.text('发送给 2 个 Agent'));
    await tester.pump();
    expect(calls.single['targets'], ['Codex', 'OpenCode']);
    expect(calls.single['text'], '整理结果');
    expect(find.text('发送给 0 个 Agent'), findsOneWidget);
  });
}
