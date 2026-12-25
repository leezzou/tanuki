// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gpt_markdown/gpt_markdown.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/chat_details.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  const first = {'seq': 1, 'user': true, 'text': '解释一下'};
  const caption = '## 说明\n\n- **结果**\n\n';
  const body = '${caption}~~~sh\npwd\n~~~\n';
  Future<ChatModel> mount(WidgetTester tester, {bool reduced = false}) async {
    final chat = ChatModel(dispatch: (_, _) async {});
    chat.apply({
      'id': 'a',
      'history': [first],
      'reduceMotion': reduced,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    return chat;
  }

  testWidgets('审批未通过的工具单列，只有执行错误标记失败', (t) async {
    final chat = await mount(t);
    Map<String, dynamic> step(int seq, String status) => {
      'seq': seq,
      'steps': [
        {'name': '操作$seq', 'status': status},
      ],
    };
    final steps = [first, step(2, 'SUCCESS'), step(3, 'DENIED')];
    chat.apply({'cli': true, 'history': steps});
    await t.pumpAndSettle();
    expect(find.textContaining('失败'), findsNothing);
    await t.tap(find.text('2 个步骤 · 1 项未授权'));
    await t.pumpAndSettle();
    expect(find.text('操作3 · 未授权'), findsOneWidget);
    chat.apply({
      'history': [...steps, step(4, 'FAILED'), step(5, 'CANCELLED')],
    });
    await t.pumpAndSettle();
    expect(find.text('4 个步骤 · 已中断 · 1 项未授权 · 1 项失败'), findsOneWidget);
  });

  testWidgets('外部助手的连续调用在同一张卡片里更新，跨文字分开并保留分支序号', (t) async {
    final chat = await mount(t);
    Map<String, dynamic> tool(int i) => {
      'seq': i,
      'call': 'call-$i',
      'steps': [
        {'name': '操作$i', 'status': 'SUCCESS'},
      ],
    };
    chat.apply({
      'cli': true,
      'history': [first, tool(2), tool(3)],
    });
    await t.pumpAndSettle();
    await t.tap(find.text('2 个步骤'));
    await t.pumpAndSettle();
    expect(find.text('操作2 · 完成'), findsOneWidget);
    chat.apply({
      'history': [
        first,
        tool(2),
        tool(3),
        tool(4),
        tool(5),
        {'seq': 6, 'text': '下一项'},
        tool(7),
      ],
    });
    await t.pumpAndSettle();
    expect(find.text('4 个步骤'), findsOneWidget);
    expect(find.text('1 个步骤'), findsOneWidget);
    expect(find.text('操作5 · 完成'), findsOneWidget);
    expect(
      chat.history.map((row) => row['seq']),
      orderedEquals([1, 2, 3, 4, 5, 6, 7]),
    );
    expect((chat.history[1]['steps'] as List).length, 1);
    expect(t.takeException(), isNull);
  });

  testWidgets('代码区可关闭自动换行横向阅读，切换不会改写原文和草稿', (t) async {
    final chat = await mount(t);
    final line = 'echo ' + ('sample text ' * 20).trim();
    chat.apply({
      'history': [
        first,
        {'seq': 3, 'text': '~~~sh\n$line\n~~~'},
      ],
    });
    await t.pumpAndSettle();
    final toggle = find.byTooltip('关闭自动换行');
    await t.tap(toggle);
    await t.pumpAndSettle();
    expect(find.byTooltip('开启自动换行'), findsOneWidget);
    final horizontal = find.byWidgetPredicate(
      (w) => w is SingleChildScrollView && w.scrollDirection == Axis.horizontal,
    );
    expect(horizontal, findsWidgets);
    expect(chat.input.text, isEmpty);
    await t.tap(find.byTooltip('开启自动换行'));
    await t.pumpAndSettle();
    expect(toggle, findsOneWidget);
    await t.tap(find.byTooltip('插入草稿'));
    expect(chat.input.text.trim(), line);
    expect(t.takeException(), isNull);
  });

  testWidgets('首段立即进入富文本，逐步显现，完成后保留同一个正文和操作区', (t) async {
    final chat = await mount(t);
    chat.apply({'running': true, 'stream': caption});
    await t.pump();
    final rich = find.byType(GptMarkdown);
    expect(rich, findsOneWidget);
    final element = t.element(rich);
    final start = t.widget<GptMarkdown>(rich);
    expect(start.animation, GptMarkdownAnimation.fade);
    expect(start.isStreaming, isTrue);
    expect(find.byTooltip('引用回答'), findsNothing);
    chat.apply({'stream': body});
    await t.pump(const Duration(milliseconds: 330));
    expect(t.element(rich), same(element));
    chat.apply({
      'stream': '',
      'running': false,
      'history': [
        first,
        {'seq': 3, 'text': body},
      ],
    });
    await t.pump();
    expect(t.element(rich), same(element));
    expect(t.widget<GptMarkdown>(rich).isStreaming, isFalse);
    await t.pumpAndSettle();
    expect(find.byTooltip('复制代码'), findsOneWidget);
    expect(find.byTooltip('引用回答'), findsOneWidget);
    await t.tap(find.byTooltip('插入草稿'));
    expect(chat.input.text.trim(), 'pwd');
  });

  testWidgets('等待、思考和回答互斥，开始回复后不在输入区插入或删除行', (tester) async {
    final chat = await mount(tester);
    chat.apply({'running': true});
    await tester.pump();
    final baseline = tester.getTopLeft(find.byType(Composer));
    expect(find.text('等待回复'), findsOneWidget);
    chat.apply({'thinking': true});
    await tester.pump();
    expect(find.textContaining('正在思考'), findsWidgets);
    chat.apply({'thinking': false, 'stream': '**回答**'});
    await tester.pump();
    expect(find.textContaining('正在思考'), findsNothing);
    expect(tester.getTopLeft(find.byType(Composer)), baseline);
    expect(
      find.descendant(
        of: find.byType(Composer),
        matching: find.byType(StreamingCursor),
      ),
      findsNothing,
    );
    chat.apply({'running': false, 'stream': ''});
    await tester.pumpAndSettle();
    expect(tester.getTopLeft(find.byType(Composer)), baseline);
  });

  testWidgets('首次启动可以先写，绑定后合并原草稿，不自动发送也不让键盘失焦', (tester) async {
    final calls = <(String, Wire)>[];
    final chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
      },
    );
    chat.apply({
      'id': '',
      'installed': true,
      'serviceStarting': true,
      'host': 'phone',
      'draft': '',
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    final field = find.byKey(chat.composerField);
    expect(field, findsOneWidget);
    await tester.enterText(field, '我的问题');
    await tester.pump();
    expect(calls, isEmpty);
    expect(
      tester
          .widget<IconButton>(
            find.byWidgetPredicate(
              (w) => w is IconButton && w.tooltip == '等待连接',
            ),
          )
          .onPressed,
      isNull,
    );
    chat.apply({'serviceStarting': false, 'online': true, 'loading': true});
    await tester.pump();
    chat.apply({
      'id': 'session',
      'host': 'phone',
      'agent': 'DSH',
      'online': true,
      'draftReady': false,
      'draft': '',
    });
    await tester.pump();
    expect(chat.input.text, '我的问题');
    expect(calls, isEmpty);
    chat.apply({'draftReady': true, 'draft': '已有草稿', 'edit': 6});
    await tester.pump();
    expect(chat.input.text, '已有草稿\n我的问题');
    expect(calls.single.$1, 'edit');
    expect(calls.single.$2, containsPair('id', 'session'));
    expect(calls.single.$2, containsPair('edit', 7));
    expect(tester.testTextInput.isVisible, isTrue);
    chat.apply({'id': 'other', 'draft': '', 'draftReady': true});
    expect(chat.input.text, isEmpty);
  });

  test('准备期间不跨主机、助手带入或自动提交', () {
    for (final delta in [
      {'remote': true, 'host': 'desktop'},
      {'cli': true},
      {'host': 'other'},
    ]) {
      final chat = ChatModel(dispatch: (method, args) async => fail('不得自动提交'));
      chat.apply({'id': '', 'serviceStarting': true, 'host': 'phone'});
      chat.edit('请留在这里');
      chat.apply({
        'serviceStarting': false,
        'serviceFailed': true,
        'draft': '',
      });
      expect(chat.input.text, '请留在这里');
      chat.apply({
        'id': 'session',
        'online': true,
        'draftReady': true,
        'draft': '其它会话',
        ...delta,
      });
      expect(chat.input.text, '其它会话');
      chat.dispose();
    }
  });

  testWidgets('完全权限在有历史的对话中保持可见，运行中不能修改', (tester) async {
    final chat = await mount(tester);
    chat.apply({
      'online': true,
      'currentPermission': 'danger-full-access',
      'running': true,
    });
    await tester.pump();
    expect(find.text('完全权限'), findsOneWidget);
    expect(
      tester
          .widget<TextButton>(
            find.ancestor(
              of: find.text('完全权限'),
              matching: find.byType(TextButton),
            ),
          )
          .onPressed,
      isNull,
    );
    chat.apply({'currentPermission': 'workspace-write', 'running': false});
    await tester.pumpAndSettle();
    expect(find.text('完全权限'), findsNothing);
  });

  testWidgets('引擎自动启动期间隐藏残留错误，失败后在顶部处理并保留草稿', (tester) async {
    final chat = await mount(tester);
    chat.apply({
      'serviceStarting': true,
      'installed': true,
      'busy': true,
      'draft': '保留文本',
      'error': '断开连接',
      'composeError': '上一次服务没启动',
      'modelIssue': '旧的模型提示',
    });
    await tester.pump();
    for (final title in ['断开连接', '上一次服务没启动', '旧的模型提示']) {
      expect(find.text(title), findsNothing);
    }
    expect(find.textContaining('正在启动'), findsWidgets);
    expect(chat.input.text, '保留文本');
    chat.apply({
      'serviceStarting': false,
      'serviceFailed': true,
      'busy': false,
      'modelIssue': '',
      'error': '',
    });
    await tester.pumpAndSettle();
    expect(find.byTooltip('查看启动状态'), findsOneWidget);
    expect(
      tester.getBottomLeft(find.text('上一次服务没启动')).dy,
      lessThan(tester.getTopLeft(find.byType(Composer)).dy),
    );
    expect(chat.input.text, '保留文本');
    chat.message('操作没完成');
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    expect(find.byType(SnackBar), findsNothing);
    expect(
      tester.getBottomLeft(find.text('操作没完成')).dy,
      lessThan(tester.getTopLeft(find.byType(Composer)).dy),
    );
  });
  testWidgets('历史不重播，减少动效不逐字等待，图片不自动发外部请求', (t) async {
    final chat = await mount(t, reduced: true);
    chat.apply({'stream': '![img](https://example.invalid/i.png)\n\n## 标题'});
    await t.pumpAndSettle();
    expect(
      t.widget<GptMarkdown>(find.byType(GptMarkdown)).animation,
      GptMarkdownAnimation.none,
    );
    expect(find.byType(Image), findsNothing);
    chat.apply({
      'id': 'b',
      'stream': '',
      'history': [
        {'seq': 3, 'text': body},
      ],
    });
    await t.pumpAndSettle();
    expect(
      t.widget<GptMarkdown>(find.byType(GptMarkdown)).animation,
      GptMarkdownAnimation.none,
    );
    expect(find.byTooltip('复制代码'), findsOneWidget);
  });

  testWidgets('工具回填新的展示序号，不会收起用户正在阅读的步骤', (t) async {
    final chat = await mount(t);
    Wire row(int seq) => {
      'seq': seq,
      'stepKey': 2,
      'steps': [
        {
          'name': 'bash',
          'command': 'pwd',
          'status': seq == 2 ? 'RUNNING' : 'SUCCESS',
          if (seq > 2) 'output': '/workspaces',
        },
      ],
    };
    chat.apply({
      'running': true,
      'history': [first, row(2)],
    });
    await t.pump();
    await t.pump(const Duration(milliseconds: 430));
    await t.tap(find.textContaining('pwd').first);
    await t.pump();
    await t.pump(const Duration(milliseconds: 340));
    chat.apply({
      'running': false,
      'history': [
        first,
        row(6),
        {'seq': 7, 'text': '已完成'},
      ],
    });
    await t.pumpAndSettle();
    expect(find.textContaining('/workspaces'), findsWidgets);
  });

  testWidgets('实时步骤显示正在执行的动作，结束后归入步骤，保留展开能力', (t) async {
    final chat = await mount(t);
    Wire row(String state) => {
      'seq': 2,
      'steps': [
        {
          'name': 'bash',
          'command': 'pwd',
          'status': state,
          'output': '/workspaces',
        },
      ],
    };
    chat.apply({
      'running': true,
      'history': [first, row('RUNNING')],
    });
    await t.pump();
    await t.pump(const Duration(milliseconds: 400));
    expect(find.textContaining('pwd'), findsWidgets);
    expect(find.text('正在处理'), findsNothing);
    chat.apply({
      'running': false,
      'history': [
        first,
        row('DONE'),
        {'seq': 3, 'text': '已完成'},
      ],
    });
    await t.pumpAndSettle();
    expect(find.text('1 个步骤'), findsOneWidget);
    await t.tap(find.text('1 个步骤'));
    await t.pumpAndSettle();
    expect(find.textContaining('/workspaces'), findsWidgets);
  });
}
