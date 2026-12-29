// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:gpt_markdown/gpt_markdown.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

import 'frame_pixels.dart';

void main() {
  final history = <Wire>[
    for (var i = 0; i < 80; i++) {'seq': i, 'user': true, 'text': '历史 $i'},
  ];
  final conversation = find.byType(Conversation);
  final list = find.descendant(
    of: conversation,
    matching: find.byWidgetPredicate((w) => w is ListView),
  );
  final rich = find.descendant(
    of: conversation,
    matching: find.byType(GptMarkdown),
  );

  Future<ChatModel> open(
    WidgetTester t, {
    String stream = '',
    bool reduced = false,
    double width = 390,
    GlobalKey? screen,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = Size(width, 710);
    addTearDown(t.view.reset);
    final chat = ChatModel(dispatch: (_, _) async {});
    chat.apply({
      'id': 'first',
      'history': history,
      'running': true,
      'stream': stream,
      'reduceMotion': reduced,
    });
    final app = DouyaApp(chat: chat);
    await t.pumpWidget(
      screen == null ? app : RepaintBoundary(key: screen, child: app),
    );
    await t.pump(const Duration(milliseconds: 350));
    return chat;
  }

  testWidgets('高频正文按时间窗口合并，无关状态与重复正文不重建 Markdown', (t) async {
    var text =
        List.generate(18, (i) => '第 $i 段 **检查** 代码格式和链接。\n\n').join() +
        '~~~sh\npwd\n~~~\n\n正在输出';
    final chat = await open(t, stream: text);
    final card = t.element(find.byTooltip('复制代码'));
    final mounted = t.element(rich);
    var builds = 0;
    var totalInput = 0;
    final previous = debugOnRebuildDirtyWidget;
    debugOnRebuildDirtyWidget = (element, wasBuilt) {
      previous?.call(element, wasBuilt);
      if (element.widget case final GptMarkdown markdown) {
        builds++;
        totalInput += markdown.data.length;
      }
    };
    addTearDown(() => debugOnRebuildDirtyWidget = previous);
    var maxLag = 0;
    for (var i = 0; i < 72; i++) {
      text += '文';
      chat.apply({'stream': text});
      await t.pump(const Duration(milliseconds: 8));
      final lag = text.length - t.widget<GptMarkdown>(rich).data.length;
      if (lag > maxLag) maxLag = lag;
    }
    await t.pump(const Duration(milliseconds: 48));
    final contentBuilds = builds;
    for (var i = 0; i < 24; i++) {
      chat.apply({'stream': text, 'thinking': i.isEven});
      await t.pump(const Duration(milliseconds: 32));
    }
    final heartbeatBuilds = builds - contentBuilds;
    debugPrint(
      '正文构建 $contentBuilds，重复构建 $heartbeatBuilds，输入 $totalInput，最大待绘字符 $maxLag',
    );
    expect(t.widget<GptMarkdown>(rich).data, text);
    expect(t.element(rich), same(mounted));
    expect(t.element(find.byTooltip('复制代码')), same(card));
    expect(contentBuilds, inInclusiveRange(1, 24));
    expect(heartbeatBuilds, 0);
    expect(maxLag, lessThanOrEqualTo(5));
  });

  testWidgets('正文替换、收尾或换会话不等待旧增量，过期更新不能盖回', (t) async {
    final chat = await open(t, stream: '初始');
    chat.apply({'stream': '初始内容'});
    await t.pump();
    chat.apply({'stream': '初始内容增长'});
    await t.pump(const Duration(milliseconds: 8));
    chat.apply({'stream': '全新文本'});
    await t.pump();
    expect(t.widget<GptMarkdown>(rich).data, '全新文本');
    chat.apply({'stream': '全新文本继续'});
    await t.pump(const Duration(milliseconds: 8));
    chat.apply({
      'history': [
        ...history,
        {'seq': 80, 'text': '全新文本继续。'},
      ],
      'running': false,
      'stream': '',
    });
    await t.pump();
    expect(t.widget<GptMarkdown>(rich).data, '全新文本继续。');
    expect(t.widget<GptMarkdown>(rich).isStreaming, isFalse);
    chat.apply({'running': true, 'stream': '上一会话'});
    await t.pump();
    chat.apply({'stream': '上一会话增量'});
    await t.pump(const Duration(milliseconds: 8));
    chat.apply({
      'id': 'other',
      'history': history,
      'stream': '独立内容',
      'running': true,
    });
    await t.pump();
    await t.pump(const Duration(milliseconds: 100));
    expect(t.widget<GptMarkdown>(rich).data, '独立内容');
  });

  testWidgets('手指按下到开始上滑之间，增量不从指下滑走', (t) async {
    final chat = await open(t, stream: '开头', reduced: true);
    final mark = find.text('历史 76');
    final before = t.getTopLeft(mark).dy;
    final gesture = await t.startGesture(t.getCenter(list));
    chat.apply({'stream': '开头\n\n第二段\n\n第三段\n\n第四段\n\n第五段'});
    await t.pump(const Duration(milliseconds: 32));
    final delta = (t.getTopLeft(mark).dy - before).abs();
    await gesture.up();
    await t.pump();
    debugPrint('手指按下期间阅读锚点偏移 $delta');
    expect(delta, lessThan(1));
    expect(find.byTooltip('回到最新消息'), findsOneWidget);
    await t.tap(find.byTooltip('回到最新消息'));
    await t.pump();
    expect(t.widget<ListView>(list).controller!.offset, 0);
  });

  testWidgets('新消息滚出惰性列表再回来，首帧恢复完整高度', (t) async {
    final chat = await open(t);
    final controller = t.widget<ListView>(list).controller!;
    chat.apply({
      'attempt': 1,
      'running': false,
      'history': [
        ...history,
        {'seq': 80, 'text': '第一段\n\n第二段'},
      ],
    });
    await t.pumpAndSettle();
    final mark = find.text('历史 79');
    final before = t.getTopLeft(mark).dy;
    controller.jumpTo(1750);
    await t.pump();
    expect(rich, findsNothing);
    controller.jumpTo(0);
    await t.pump();
    final delta = (t.getTopLeft(mark).dy - before).abs();
    debugPrint('懒列表重挂载首帧偏移 $delta');
    expect(delta, lessThan(1));
  });

  testWidgets('低动态取消后不补播已经可见的新消息', (t) async {
    final chat = await open(t, reduced: true);
    chat.apply({
      'attempt': 1,
      'running': false,
      'history': [
        ...history,
        {'seq': 80, 'text': '已读回答'},
      ],
    });
    await t.pumpAndSettle();
    final mark = find.text('历史 79');
    final before = t.getTopLeft(mark).dy;
    chat.apply({'reduceMotion': false});
    await t.pump();
    final delta = (t.getTopLeft(mark).dy - before).abs();
    debugPrint('低动态取消后首帧偏移 $delta');
    expect(delta, lessThan(1));
  });

  testWidgets('同一组并行工具只保留一个展开提示，窄屏可展开原始结果', (t) async {
    final chat = await open(t, width: 320);
    chat.apply({
      'history': [
        ...history,
        {
          'seq': 80,
          'steps': [
            {'name': 'read', 'status': 'RUNNING'},
            {'name': 'browser', 'status': 'RUNNING'},
            {
              'name': 'bash',
              'status': 'RUNNING',
              'command': 'git diff -- extra.txt',
            },
          ],
        },
      ],
    });
    await t.pump();
    await t.pump(const Duration(milliseconds: 340));
    final summary = find.text('运行 · git');
    final target = find
        .ancestor(of: summary, matching: find.byType(InkWell))
        .first;
    expect(t.getSize(target).height, greaterThanOrEqualTo(48));
    expect(find.textContaining('extra.txt'), findsNothing);
    final arrows = find.descendant(
      of: target,
      matching: find.byIcon(Icons.expand_more_rounded),
    );
    final spinners = find.descendant(
      of: target,
      matching: find.byType(CircularProgressIndicator),
    );
    debugPrint(
      '并行工具提示箭头 ${arrows.evaluate().length}，进度圈 ${spinners.evaluate().length}',
    );
    expect(arrows, findsOneWidget);
    expect(spinners.evaluate().length, lessThanOrEqualTo(1));
    await t.tap(summary);
    await t.pump();
    await t.pump(const Duration(milliseconds: 300));
    expect(find.textContaining('extra.txt'), findsOneWidget);
    expect(t.takeException(), isNull);
  });

  for (final lines in [1, 6]) {
    testWidgets('短对话展开 $lines 条工具，空白处先容纳详情，顶部不回弹', (t) async {
      final chat = await open(t);
      chat.apply({
        'running': false,
        'history': [
          ...history.take(3),
          {
            'seq': 3,
            'steps': [
              for (var i = 0; i < lines; i++)
                {'name': '检查 $i', 'status': 'SUCCESS', 'command': 'echo $i'},
            ],
          },
        ],
      });
      await t.pumpAndSettle();
      final mark = find.text('历史 0');
      final top = t.getTopLeft(mark).dy;
      final title = find.text('$lines 个步骤');
      final controller = t.widget<ListView>(list).controller!;
      expect(controller.position.maxScrollExtent, 0);
      await t.tap(title);
      await t.pump();
      var peak = 0.0;
      for (var i = 0; i < 10; i++) {
        await t.pump(const Duration(milliseconds: 20));
        final delta = (t.getTopLeft(mark).dy - top).abs();
        if (delta > peak) peak = delta;
      }
      debugPrint('短对话展开 $lines 条工具时顶部最大偏移 $peak');
      expect(peak, lessThan(1));
      expect(controller.position.outOfRange, isFalse);
      if (lines == 1) expect(find.text('echo 0').hitTestable(), findsOneWidget);
      await t.tap(title);
      await t.pumpAndSettle();
      expect(t.getTopLeft(mark).dy, closeTo(top, 1));
      expect(controller.offset, closeTo(0, 1));
    });
  }

  testWidgets('上翻后收到宿主轮次同步，不回到底部', (t) async {
    final chat = await open(t, reduced: true, stream: '开头');
    final scroll = t.widget<ListView>(list).controller!;
    scroll.jumpTo(148);
    await t.pump();
    final mark = find.text('历史 76');
    final top = t.getTopLeft(mark).dy;
    chat.apply({'attempt': 1, 'stream': '开头\n\n新段落'});
    await t.pump();
    await t.pump(const Duration(milliseconds: 240));
    final delta = (t.getTopLeft(mark).dy - top).abs();
    debugPrint('收到宿主轮次同步偏移 $delta');
    expect(delta, lessThan(1));
    expect(find.byTooltip('回到最新消息'), findsOneWidget);
  });

  for (final stream in [true, false]) {
    testWidgets('等待区接手首行时第一帧已有可读正文，流式为 $stream', (t) async {
      final screen = GlobalKey();
      final chat = await open(t, screen: screen);
      const text = '这里是首行\n\n下一段继续';
      final mark = find.text('历史 79');
      final top = t.getTopLeft(mark).dy;
      expect(find.text('等待回复'), findsOneWidget);
      chat.apply(
        stream
            ? {'stream': text}
            : {
                'attempt': 1,
                'running': false,
                'history': [
                  ...history,
                  {'seq': 80, 'text': text},
                ],
              },
      );
      await t.pump();
      final rect = t.getRect(rich);
      final ink = await textInk(
        t,
        screen,
        Rect.fromLTWH(rect.left, rect.top, rect.width, 23),
      );
      debugPrint('交接首帧正文深色像素 $ink，流式为 $stream');
      expect(ink, greaterThan(40));
      expect(find.text('等待回复'), findsNothing);
      expect(t.getTopLeft(mark).dy, closeTo(top, 2));
      await t.pump(const Duration(milliseconds: 310));
      expect(t.getTopLeft(mark).dy, lessThan(top - 10));
    });
  }

  testWidgets('未闭合代码在接收期间不可用，结束时立即交给已完成的代码卡', (t) async {
    const code = '~~~sh\npwd\n';
    final chat = await open(t, stream: code);
    final insert = find.byWidgetPredicate(
      (w) => w is IconButton && w.tooltip == '插入草稿',
    );
    expect(t.widget<IconButton>(insert).onPressed, isNull);
    chat.apply({
      'history': [
        ...history,
        {'seq': 80, 'text': code},
      ],
      'running': false,
      'stream': '',
    });
    await t.pumpAndSettle();
    expect(t.widget<IconButton>(insert).onPressed, isNotNull);
    await t.tap(insert);
    expect(chat.input.text.trim(), 'pwd');
  });

  testWidgets('受限工具与执行中的动作并存，低动态模式保留状态并可查看每一步', (t) async {
    final chat = await open(t, reduced: true, width: 320);
    chat.apply({
      'textPercent': 120,
      'history': [
        ...history,
        {
          'seq': 80,
          'steps': [
            {'name': 'read', 'status': 'RUNNING'},
            {'name': 'write', 'status': 'DENIED'},
            {'name': 'shell', 'status': 'FAILED'},
          ],
        },
      ],
    });
    await t.pump();
    expect(find.text('读取文件'), findsOneWidget);
    expect(find.textContaining('1 项未授权 · 1 项失败'), findsOneWidget);
    expect(
      find.descendant(
        of: conversation,
        matching: find.byType(CircularProgressIndicator),
      ),
      findsNothing,
    );
    await t.tap(find.text('读取文件'));
    await t.pump();
    expect(find.text('write · 未授权'), findsOneWidget);
    expect(find.text('shell · 失败'), findsOneWidget);
  });
}
