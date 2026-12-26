// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gpt_markdown/gpt_markdown.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  const count = 800;
  final history = <Wire>[
    for (var i = 0; i < count; i++) {'seq': i, 'user': true, 'text': '消息 $i'},
  ];
  final list = find.descendant(
    of: find.byType(Conversation),
    matching: find.byWidgetPredicate((w) => w is ListView),
  );

  ScrollController scroll(WidgetTester tester) =>
      tester.widget<ListView>(list).controller!;

  Future<ChatModel> mount(
    WidgetTester tester, {
    String stream = '',
    bool reduced = false,
    int first = 0,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(390, 710);
    addTearDown(tester.view.reset);
    final chat = ChatModel(dispatch: (_, _) async {});
    chat.apply({
      'id': 'a',
      'history': history.sublist(first),
      'older': first != 0,
      'running': true,
      'stream': stream,
      'reduceMotion': reduced,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pump(const Duration(milliseconds: 300));
    return chat;
  }

  testWidgets('等待提示切换为流式回复时，上一条消息不先掉下去再弹回', (tester) async {
    final chat = await mount(tester);
    final last = find.text('消息 799');
    expect(find.text('等待回复'), findsOneWidget);
    var y = tester.getTopLeft(last).dy;
    chat.apply({'stream': '第一段\n\n第二段\n\n第三段'});
    await tester.pump();
    expect(find.text('等待回复'), findsNothing);
    for (var i = 0; i < 16; i++) {
      final next = tester.getTopLeft(last).dy;
      expect(next, lessThanOrEqualTo(y + 1), reason: '第 $i 帧');
      y = next;
      await tester.pump(const Duration(milliseconds: 16));
    }
  });

  testWidgets('首批即完成的短回复不会让提示区突然消失', (tester) async {
    final chat = await mount(tester);
    final last = find.text('消息 799');
    final before = tester.getTopLeft(last).dy;
    chat.apply({'stream': '好的'});
    await tester.pump();
    chat.apply({
      'stream': '',
      'running': false,
      'history': [
        ...history,
        {'seq': count, 'text': '好的'},
      ],
    });
    await tester.pump(const Duration(milliseconds: 16));
    expect(tester.getTopLeft(last).dy, lessThanOrEqualTo(before + 2));
    await tester.pumpAndSettle();
    expect(find.byTooltip('引用回答').hitTestable(), findsOneWidget);
  });

  for (final distance in [180.0, 50.0, 10.0]) {
    testWidgets('长对话上翻 $distance 后收到增量，眼前的文字仍停在原处', (tester) async {
      final chat = await mount(tester, stream: '第一段', reduced: true);
      scroll(tester).jumpTo(distance);
      await tester.pump();
      final reading = find.text('消息 794');
      final before = tester.getTopLeft(reading).dy;
      expect(tester.getRect(list).contains(tester.getCenter(reading)), isTrue);
      chat.apply({'stream': '第一段\n\n第二段\n\n第三段'});
      await tester.pump();
      expect(reading, findsOneWidget);
      expect(tester.getTopLeft(reading).dy, closeTo(before, 1));
      await tester.pump();
      expect(tester.getTopLeft(reading).dy, closeTo(before, 1));
    });
  }

  testWidgets('手指仍在拖动时，增量不抢走手势，松手后可恢复跟随', (tester) async {
    final chat = await mount(tester, stream: '第一段', reduced: true);
    final gesture = await tester.startGesture(tester.getCenter(list));
    await gesture.moveBy(const Offset(0, 50));
    await tester.pump(const Duration(milliseconds: 90));
    await gesture.moveBy(const Offset(0, 60));
    await tester.pump(const Duration(milliseconds: 90));
    final reading = find.text('消息 794');
    final before = tester.getTopLeft(reading).dy;
    expect(scroll(tester).offset, greaterThan(50));
    chat.apply({'stream': '第一段\n\n第二段'});
    await tester.pump();
    expect(tester.getTopLeft(reading).dy, closeTo(before, 1));
    await gesture.moveBy(const Offset(0, 32));
    await tester.pump(const Duration(milliseconds: 150));
    expect(tester.getTopLeft(reading).dy, closeTo(before + 32, 1));
    await gesture.up();
    await tester.pump();
    await tester.tap(find.byTooltip('回到最新消息'));
    await tester.pump();
    expect(scroll(tester).offset, 0);
    expect(find.byTooltip('回到最新消息'), findsNothing);
    chat.apply({'stream': '段落\n\n' * 48});
    await tester.pump();
    expect(scroll(tester).offset, 0);
  });

  testWidgets('翻到远处时不估算屏幕外回复，返回底部恢复跟随', (tester) async {
    final chat = await mount(tester, stream: '开始');
    final controller = scroll(tester);
    controller.jumpTo(1700);
    await tester.pump();
    final visible = find
        .byType(SelectableText)
        .evaluate()
        .map((e) => (e.widget as SelectableText).data)
        .whereType<String>()
        .toList();
    final reading = find.text(visible[visible.length ~/ 2]);
    final before = tester.getTopLeft(reading).dy;
    expect(find.byType(GptMarkdown), findsNothing);
    chat.apply({'stream': '段落\n\n' * 70});
    await tester.pump();
    expect(tester.getTopLeft(reading).dy, closeTo(before, 1));
    await tester.tap(find.byTooltip('回到最新消息'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 60));
    chat.apply({'stream': '段落\n\n' * 75});
    await tester.pump(const Duration(milliseconds: 60));
    await tester.pump(const Duration(milliseconds: 250));
    await tester.pump();
    expect(controller.offset, closeTo(0, 1));
    expect(find.byTooltip('回到最新消息'), findsNothing);
  });

  testWidgets('超长单条回复占满屏幕后，连续增量及落盘保留阅读位置', (tester) async {
    var text = '段落\n\n' * 30;
    final chat = await mount(tester, stream: text, reduced: true);
    scroll(tester).jumpTo(120);
    await tester.pump();
    final body = find.byType(GptMarkdown);
    final before = tester.getTopLeft(body).dy;
    for (var i = 0; i < 6; i++) {
      text += '追加一段\n\n';
      chat.apply({'stream': text});
      await tester.pump();
      expect(tester.getTopLeft(body).dy, closeTo(before, 1));
    }
    chat.apply({
      'running': false,
      'stream': '',
      'history': [
        ...history,
        {'seq': count, 'text': text},
      ],
    });
    await tester.pump();
    expect(tester.getTopLeft(body).dy, closeTo(before, 1));
    expect(find.byTooltip('回到最新消息'), findsOneWidget);
  });

  testWidgets('回复撤销后内容只够一屏时自动恢复跟随，返回按钮不会残留', (tester) async {
    final chat = await mount(
      tester,
      stream: '段落\n\n' * 48,
      reduced: true,
      first: 799,
    );
    scroll(tester).jumpTo(180);
    await tester.pump();
    expect(find.byTooltip('回到最新消息'), findsOneWidget);
    chat.apply({'stream': '', 'running': false});
    await tester.pumpAndSettle();
    expect(scroll(tester).offset, 0);
    expect(find.byTooltip('回到最新消息'), findsNothing);
    chat.apply({'stream': '段落\n\n' * 48, 'running': true});
    await tester.pump();
    expect(scroll(tester).offset, 0);
  });

  testWidgets('从顶部载入更早记录不会把当前阅读位置推到新列表顶部', (tester) async {
    final chat = await mount(tester, first: 788, reduced: true);
    final controller = scroll(tester);
    controller.jumpTo(controller.position.maxScrollExtent);
    await tester.pump();
    final reading = find.text('消息 789');
    final before = tester.getTopLeft(reading).dy;
    chat.apply({'history': history, 'older': false});
    await tester.pump();
    expect(tester.getTopLeft(reading).dy, closeTo(before, 1));
  });

  testWidgets('翻看历史时首批回复超过一屏，仍能继续阅读原消息', (tester) async {
    final chat = await mount(tester, reduced: true);
    scroll(tester).jumpTo(100);
    await tester.pump();
    final reading = find.text('消息 794');
    final before = tester.getTopLeft(reading).dy;
    chat.apply({'stream': '段落\n\n' * 60});
    await tester.pump();
    expect(reading, findsOneWidget);
    expect(tester.getTopLeft(reading).dy, closeTo(before, 1));
  });

  for (final reduced in [false, true]) {
    testWidgets('展开步骤保留标题，收起后继续跟随，减少动画为 $reduced', (tester) async {
      final chat = await mount(tester, reduced: reduced);
      chat.apply({
        'running': false,
        'history': [
          ...history,
          {
            'seq': count,
            'steps': [
              for (var i = 0; i < 5; i++)
                {'name': '操作', 'status': 'SUCCESS', 'command': 'demo $i'},
            ],
          },
        ],
      });
      await tester.pumpAndSettle();
      final title = find.text('5 个步骤');
      final before = tester.getTopLeft(title).dy;
      await tester.tap(title);
      await tester.pumpAndSettle();
      expect(tester.getTopLeft(title).dy, closeTo(before, 1));
      expect(find.byTooltip('回到最新消息'), findsNothing);
      await tester.tap(title);
      await tester.pumpAndSettle();
      expect(find.text('demo 0'), findsNothing);
      expect(tester.getTopLeft(title).dy, closeTo(before, 1));
      expect(scroll(tester).offset, closeTo(0, 1));
    });

    testWidgets('流式回复收尾时操作区平稳进入，减少动画为 $reduced', (tester) async {
      const text = '第一段\n\n第二段';
      final chat = await mount(tester, stream: text, reduced: reduced);
      final last = find.text('消息 799');
      final before = tester.getTopLeft(last).dy;
      chat.apply({
        'running': false,
        'stream': '',
        'history': [
          ...history,
          {'seq': count, 'text': text},
        ],
      });
      await tester.pump();
      final first = tester.getTopLeft(last).dy;
      await tester.pumpAndSettle();
      final after = tester.getTopLeft(last).dy;
      expect(after, lessThan(before - 20));
      expect(first, closeTo(reduced ? after : before, 1));
      expect(find.byTooltip('引用回答').hitTestable(), findsOneWidget);
      expect(scroll(tester).offset, 0);
    });
  }
}
