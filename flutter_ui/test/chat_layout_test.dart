// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  Future<ChatModel> open(
    WidgetTester tester,
    Wire fields, {
    Size size = const Size(412, 740),
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = size;
    addTearDown(tester.view.reset);
    final chat = ChatModel(dispatch: (_, _) async {});
    chat.apply({'id': 'a', 'title': '项目', ...fields});
    await tester.pumpWidget(DouyaApp(chat: chat));
    return chat;
  }

  List<Wire> rows(int count) =>
      List.generate(count, (i) => {'seq': i, 'user': true, 'text': '消息 $i'});

  testWidgets('缩小可用高度时输入区不反跳，键盘动画不改变输入焦点', (tester) async {
    final chat = await open(tester, {
      'history': rows(2),
      'draft': '第一行\n第二行\n第三行\n第四行\n第五行',
      'todo': '确认交付状态',
    });
    await tester.tap(find.byType(TextField));
    await tester.pump();
    final focus = FocusManager.instance.primaryFocus;
    final top = tester.getTopLeft(find.byType(Conversation)).dy;
    var composerY = tester.getTopLeft(find.byType(Composer)).dy;
    for (final height in [450, 391, 389, 371, 369, 340, 260, 226, 225, 192]) {
      tester.view.physicalSize = Size(412, height.toDouble());
      await tester.pump(const Duration(milliseconds: 16));
      final next = tester.getTopLeft(find.byType(Composer)).dy;
      expect(next, lessThanOrEqualTo(composerY + .01));
      composerY = next;
      expect(tester.getTopLeft(find.byType(Conversation)).dy, top);
      expect(FocusManager.instance.primaryFocus, same(focus));
    }
    chat.apply({'loading': true});
    await tester.pump();
    expect(tester.getTopLeft(find.byType(Conversation)).dy, top);
    expect(tester.takeException(), isNull);
  });

  testWidgets('短对话追加到第十条时首条仍从上方开始', (tester) async {
    final chat = await open(tester, {
      'history': rows(9),
    }, size: const Size(412, 1120));
    final first = tester.getTopLeft(find.text('消息 0'));
    chat.apply({'history': rows(10)});
    await tester.pump();
    expect(tester.getTopLeft(find.text('消息 0')), first);
  });

  testWidgets('新消息插入逆序列表时保留已展开的工具详情', (tester) async {
    final history = [
      {
        'seq': 1,
        'steps': [
          {'name': 'shell', 'status': 'SUCCESS', 'command': 'demo'},
        ],
      },
    ];
    final chat = await open(tester, {'history': history});
    await tester.tap(find.text('1 个步骤'));
    await tester.pump();
    expect(find.text('demo'), findsOneWidget);
    chat.apply({
      'history': [
        ...history,
        {'seq': 2, 'user': true, 'text': '下一条'},
      ],
    });
    await tester.pump();
    expect(find.text('demo'), findsOneWidget);
  });

  testWidgets('长对话仍按需构建，更新草稿时复用历史消息', (tester) async {
    final chat = await open(tester, {'history': rows(2000)});
    final visible = find.byType(SelectableText);
    expect(visible.evaluate().length, lessThan(40));
    final latest = tester.widget(find.text('消息 1999'));
    chat.edit('继续');
    await tester.pump();
    expect(tester.widget(find.text('消息 1999')), same(latest));
    expect(find.text('消息 0'), findsNothing);
  });

  testWidgets('宿主切换为侧边导航时不会短暂出现两套侧栏', (tester) async {
    await open(tester, {'history': rows(1)});
    for (final width in [779, 780, 839, 744, 780, 839, 840, 920]) {
      tester.view.physicalSize = Size(width.toDouble(), 620);
      await tester.pump();
      expect(
        find.byTooltip('对话列表'),
        width < 840 ? findsOneWidget : findsNothing,
      );
    }
  });

  testWidgets('小窗和横屏带键盘仍能发送、停止和插话', (tester) async {
    await open(tester, {'history': rows(3), 'draft': '继续', 'running': true});
    for (final size in const [Size(240, 180), Size(320, 142), Size(920, 150)]) {
      tester.view.physicalSize = size;
      await tester.pump();
      expect(tester.takeException(), isNull);
      for (final label in ['停止回复', '立即插话', '排队发送']) {
        expect(find.byTooltip(label).hitTestable(), findsOneWidget);
      }
    }
  });
}
