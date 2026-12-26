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

  testWidgets('浏览器操作后助手退出仍显示具体问题，继续对话只重连原会话', (tester) async {
    await mount(tester);
    const problem = '浏览器已接收打开指令。随后 DeepSeek（403）模型请求被拒绝，请检查该渠道的调用权限';
    chat.apply({
      'cli': true,
      'live': false,
      'loading': false,
      'error': problem,
    });
    await tester.pumpAndSettle();
    expect(find.text(problem), findsOneWidget);
    expect(find.text('另开会话'), findsNothing);
    calls.clear();
    await tester.tap(find.text('继续对话'));
    await tester.pumpAndSettle();
    expect(calls.map((entry) => entry.$1), ['refresh']);
    expect(chat.input.text, '我自己的问题');
    expect(chat.text('id'), 'one');
    expect(tester.takeException(), isNull);
  });

  for (final empty in [false, true]) {
    testWidgets('归档授权变化时只打开助手选择页，保留草稿和${empty ? '空历史' : '原对话'}', (
      tester,
    ) async {
      await mount(tester);
      chat.apply({
        'cli': true,
        'agentScope': 'phone',
        'agentReady': true,
        'program': 'CODEX',
        'live': false,
        'loading': false,
        'error': '本机登录已变化',
        'cliReselect': true,
        if (empty) 'history': <Wire>[],
      });
      await tester.pumpAndSettle();
      expect(find.text('继续对话'), findsNothing);
      expect(find.text('重试'), findsNothing);
      if (!empty) expect(find.textContaining(answer), findsWidgets);
      calls.clear();
      await tester.tap(find.text('重新选择助手'));
      await tester.pumpAndSettle();
      expect(find.text('选择 Agent'), findsWidgets);
      expect(calls.map((entry) => entry.$1), isNot(contains('refresh')));
      expect(calls.map((entry) => entry.$1), isNot(contains('agent')));
      expect(calls.map((entry) => entry.$1), isNot(contains('send')));
      expect(chat.input.text, '我自己的问题');
      expect(chat.text('id'), 'one');
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('换主机后忽略旧重选按钮，SSH 仍可继续原会话', (tester) async {
    await mount(tester);
    chat.apply({
      'cli': true,
      'agentScope': 'phone',
      'agentReady': true,
      'live': false,
      'error': '登录已变化',
      'cliReselect': true,
    });
    await tester.pumpAndSettle();
    final action = tester
        .widget<TextButton>(find.widgetWithText(TextButton, '重新选择助手'))
        .onPressed!;
    calls.clear();
    chat.apply({'agentScope': 'another'});
    action();
    await tester.pumpAndSettle();
    expect(find.byType(BottomSheet), findsNothing);
    expect(calls, isEmpty);
    chat.apply({'remote': true, 'sshOnly': true});
    await tester.pumpAndSettle();
    expect(find.text('重新选择助手'), findsNothing);
    await tester.tap(find.text('继续对话'));
    await tester.pumpAndSettle();
    expect(calls.map((e) => e.$1), ['refresh']);
  });

  for (final empty in [false, true]) {
    testWidgets('模型拒绝后查看网页和账号，不重发也不改草稿，空历史 $empty', (tester) async {
      await mount(tester);
      const message = '浏览器已接收打开指令。随后 DeepSeek（403）模型请求被拒绝，请检查该渠道的调用权限';
      final opened = <String>[];
      chat.apply({
        'cli': true,
        'live': true,
        'agentScope': 'phone',
        'attempt': 4,
        'error': message,
        'errorBrowser': true,
        'errorAccounts': true,
        if (empty) 'history': <Wire>[],
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: Center(
              child: SizedBox(
                width: 318,
                height: 366,
                child: MediaQuery(
                  data: const MediaQueryData(
                    textScaler: TextScaler.linear(1.65),
                  ),
                  child: Conversation(chat: chat, open: opened.add),
                ),
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text(message), findsOneWidget);
      expect(find.text('重试'), findsNothing);
      final before = chat.input.value;
      calls.clear();
      for (final title in ['查看网页', '账号与模型']) {
        final button = find.widgetWithText(TextButton, title);
        expect(button, findsOneWidget);
        await tester.ensureVisible(button);
        await tester.pumpAndSettle();
        await tester.tap(button);
        await tester.pumpAndSettle();
      }
      expect(opened, ['openBrowser', 'accounts']);
      expect(chat.input.value, before);
      expect(chat.id, 'one');
      expect(calls.where((x) => x.$1 != 'viewport'), isEmpty);
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('只采信本机当前轮入口，切换对话或主机后旧按钮失效', (tester) async {
    await mount(tester);
    chat.apply({
      'cli': true,
      'live': true,
      'agentScope': 'phone',
      'attempt': 1,
      'error': '浏览器已接收打开指令，检查账号与模型',
    });
    await tester.pumpAndSettle();
    expect(find.text('查看网页'), findsNothing);
    expect(find.text('账号与模型'), findsNothing);
    chat.apply({'errorBrowser': true, 'errorAccounts': true});
    await tester.pumpAndSettle();
    final inspect = tester
        .widget<TextButton>(find.widgetWithText(TextButton, '查看网页'))
        .onPressed!;
    final accounts = tester
        .widget<TextButton>(find.widgetWithText(TextButton, '账号与模型'))
        .onPressed!;
    calls.clear();
    for (final change in <Wire>[
      {'attempt': 2},
      {'attempt': 1, 'id': 'two'},
      {'id': 'one', 'agentScope': 'another'},
      {'agentScope': 'phone', 'running': true},
      {'running': false, 'remote': true},
    ]) {
      chat.apply(change);
      inspect();
      accounts();
    }
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    expect(find.text('查看网页'), findsNothing);
    expect(find.text('账号与模型'), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets('浏览器已受理后仍可查看网页，继续对话只重连', (tester) async {
    await mount(tester);
    chat.apply({
      'cli': true,
      'live': false,
      'error': '回复中断',
      'errorBrowser': true,
    });
    await tester.pumpAndSettle();
    expect(find.text('账号与模型'), findsNothing);
    calls.clear();
    await tester.tap(find.text('查看网页'));
    await tester.pumpAndSettle();
    expect(calls.map((x) => x.$1), ['openBrowser']);
    expect(calls.single.$2.containsKey('url'), isFalse);
    await tester.tap(find.text('继续对话'));
    await tester.pumpAndSettle();
    expect(calls.map((x) => x.$1), ['openBrowser', 'refresh']);
    expect(tester.takeException(), isNull);
  });

  testWidgets('账号问题独立显示账号入口，收起只清除当前提示', (tester) async {
    await mount(tester);
    chat.apply({
      'cli': true,
      'live': true,
      'error': '渠道无法使用',
      'errorAccounts': true,
    });
    await tester.pumpAndSettle();
    expect(find.text('查看网页'), findsNothing);
    expect(find.text('账号与模型'), findsOneWidget);
    calls.clear();
    await tester.tap(find.text('关闭'));
    await tester.pumpAndSettle();
    expect(calls.map((x) => x.$1), ['refresh']);
    expect(tester.takeException(), isNull);
  });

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
  testWidgets('中间输出仅可分享，不作为已完成回答创建分支', (tester) async {
    await mount(tester);
    chat.apply({
      'history': [
        {'seq': 3, 'user': true, 'text': '问题'},
        {'seq': 4, 'text': '工具执行前的说明', 'partial': true},
      ],
    });
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('回答操作'));
    await tester.pumpAndSettle();
    expect(find.text('分享文字'), findsOneWidget);
    expect(find.text('从这里继续'), findsNothing);
    expect(find.text('重新回答'), findsNothing);
  });

  testWidgets('恢复后的未完成回复显示已中断，不把工具之前的分段当成中断', (t) async {
    await mount(t);
    chat.apply({
      'history': [
        {'seq': 1, 'user': true, 'text': '示例'},
        {'seq': 2, 'text': '工具之前', 'partial': true},
        {'seq': 3, 'text': '这段没有说完', 'partial': true, 'interrupted': true},
      ],
    });
    await t.pumpAndSettle();
    expect(find.textContaining('已中断'), findsOneWidget);
    expect(find.text('这段没有说完'), findsOneWidget);
  });

  for (final option in ['重新回答', '从这里继续']) {
    testWidgets('同一会话更换模型后不执行旧的$option确认', (tester) async {
      await mount(tester);
      chat.apply({
        'cli': true,
        'live': true,
        'program': 'CODEX',
        'agent': 'Codex',
        'modelTicket': 'old',
      });
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('回答操作'));
      await tester.pumpAndSettle();
      await tester.tap(find.text(option));
      await tester.pumpAndSettle();
      chat.apply({'modelTicket': 'new'});
      await tester.pump();
      await tester.tap(find.text(option == '重新回答' ? '重新发送' : '新建分支'));
      await tester.pumpAndSettle();
      expect(calls, isEmpty);
      expect(chat.input.text, '我自己的问题');
    });
  }

  testWidgets('重答按序号确认，保留草稿且不把回答发回 Android', (tester) async {
    await mount(tester);
    await tester.tap(find.byTooltip('回答操作'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('重新回答'));
    await tester.pumpAndSettle();
    expect(find.textContaining('保留原回答'), findsOneWidget);
    await tester.tap(find.text('重新发送'));
    await tester.pumpAndSettle();
    expect(calls.single.$1, 'retryReply');
    expect(calls.single.$2, {'id': 'one', 'seq': 4});
    expect(chat.input.text, '我自己的问题');
  });

  testWidgets('历史回答只能分支，分享和分支都定位到选中消息', (tester) async {
    await mount(tester);
    chat.apply({
      'history': [
        ...chat.history,
        {'seq': 5, 'user': true, 'text': '第二问'},
        {'seq': 6, 'text': '回答二'},
      ],
    });
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('回答操作').at(1));
    await tester.pumpAndSettle();
    expect(find.text('重新回答'), findsNothing);
    await tester.tap(find.text('从这里继续'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('新建分支'));
    await tester.pumpAndSettle();
    expect(calls.single.$1, 'forkReply');
    expect(calls.single.$2, {'id': 'one', 'seq': 4});
    await tester.tap(find.byTooltip('回答操作').at(0));
    await tester.pumpAndSettle();
    await tester.tap(find.text('分享文字'));
    await tester.pumpAndSettle();
    expect(calls.last.$1, 'shareReply');
    expect(calls.last.$2, {'id': 'one', 'seq': 6});
  });

  testWidgets('回答详情只展示有依据的耗时、工具与用量，附件问题不提供纯文字重发', (tester) async {
    await mount(tester);
    expect(find.textContaining('秒'), findsNothing);
    chat.apply({
      'history': [
        {
          'seq': 1,
          'user': true,
          'textOnly': false,
          'text': '先看看',
          'time': 1740044400000,
        },
        {
          'seq': 2,
          'steps': [
            {'name': '读取', 'status': 'SUCCESS'},
          ],
        },
        {
          'seq': 4,
          'text': answer,
          'time': 1740044402300,
          'usage': {'outputTokens': 15, 'cacheReadTokens': 0},
        },
      ],
    });
    await tester.pumpAndSettle();
    await tester.tap(find.text('2.3 秒 · 1 次工具'));
    await tester.pumpAndSettle();
    expect(find.text('输出 Token'), findsOneWidget);
    expect(find.text('输入 Token'), findsNothing);
    expect(find.text('15'), findsOneWidget);
    expect(find.text('重新回答'), findsNothing);
  });
}
