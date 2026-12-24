// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';
import 'package:tanuki_ui/chat_details.dart';

void main() {
  const answer = '第一行\n第二行';
  final calls = <(String, Wire)>[];
  late ChatModel chat;

  Future<void> mount(WidgetTester tester) async {
    calls.clear();
    chat = ChatModel(
      dispatch: (method, args) async => calls.add((method, args)),
    );
    chat.apply({
      'id': 'one',
      'draft': '我自己的问题',
      'history': [
        {'seq': 1, 'user': true, 'text': '你好'},
        {'seq': 4, 'text': answer},
      ],
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
  }

  testWidgets('引用保留原有文字和选区，撤销恢复草稿，不会发送', (tester) async {
    await mount(tester);
    chat.input.selection = const TextSelection(baseOffset: 1, extentOffset: 3);
    final before = chat.input.value;
    await tester.tap(find.byTooltip('引用回答'));
    await tester.pumpAndSettle();
    expect(chat.input.text, '> 第一行\n> 第二行\n\n我自己的问题');
    await tester.tap(find.text('撤销引用'));
    await tester.pumpAndSettle();
    expect(chat.input.value, before);
    expect(calls.map((e) => e.$1), ['edit', 'edit']);
  });

  for (final change in ['编辑', '切换会话']) {
    testWidgets('引用后$change，撤销不会覆盖草稿', (tester) async {
      await mount(tester);
      await tester.tap(find.byTooltip('引用回答'));
      await tester.pumpAndSettle();
      if (change == '编辑') {
        chat.edit('新内容');
      } else {
        chat.apply({'id': 'two', 'draft': '新内容'});
      }
      await tester.pumpAndSettle();
      final action = find.text('撤销引用');
      if (action.evaluate().isNotEmpty) await tester.tap(action);
      await tester.pumpAndSettle();
      expect(chat.input.text, '新内容');
    });
  }

  testWidgets('朗读和停止由真实会话序号控制，流式回答不会生成操作条', (tester) async {
    await mount(tester);
    chat.apply({'stream': '正在生成'});
    await tester.pump();
    await tester.tap(find.byTooltip('朗读回答'));
    expect(calls.last.$1, 'readAloud');
    expect(calls.last.$2, {'id': 'one', 'seq': 4});
    chat.apply({'readingSeq': 4});
    // 流式光标持续闪动，朗读按钮不能等待动画完全停止才切换。
    await tester.pump(const Duration(milliseconds: 250));
    expect(find.byType(StreamingCursor), findsOneWidget);
    await tester.tap(find.byTooltip('停止朗读'));
    expect(calls.last.$1, 'stopReading');
    expect(calls.last.$2, {'id': 'one'});
    chat.apply({'readingSeq': null, 'stream': ''});
    await tester.pumpAndSettle();
    expect(find.byType(StreamingCursor), findsNothing);
    expect(find.byTooltip('朗读回答'), findsOneWidget);
  });

  testWidgets('超长引用不会覆盖原有草稿或向宿主发送指令', (tester) async {
    await mount(tester);
    final longDraft = '文' * ChatModel.maxLength;
    chat.apply({'draft': longDraft});
    await tester.pump();
    await tester.tap(find.byTooltip('引用回答'));
    await tester.pumpAndSettle();
    expect(chat.input.text, longDraft);
    expect(calls, isEmpty);
    expect(find.textContaining('引用过长'), findsOneWidget);
  });

  testWidgets('小屏可展开原文并选择局部引用', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(240, 500);
    addTearDown(tester.view.reset);
    await mount(tester);
    await tester.tap(find.byTooltip('选择文字'));
    await tester.pumpAndSettle();
    expect(find.text('回答原文'), findsOneWidget);
    expect(find.text('引用全文'), findsOneWidget);
    final selectable = find.byWidgetPredicate(
      (w) => w is SelectableText && w.data == answer,
    );
    final field = tester.widget<SelectableText>(selectable);
    field.onSelectionChanged!(
      const TextSelection(baseOffset: 4, extentOffset: 7),
      SelectionChangedCause.longPress,
    );
    await tester.pump();
    await tester.tap(find.text('引用选段'));
    await tester.pumpAndSettle();
    expect(chat.input.text, '> 第二行\n\n我自己的问题');
    expect(tester.takeException(), isNull);
  });
}
