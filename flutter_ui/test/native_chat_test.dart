// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

import 'frame_pixels.dart';

void main() {
  final calls = <String>[];
  final screen = GlobalKey();

  Future<ChatModel> open(WidgetTester tester, [Wire state = const {}]) async {
    calls.clear();
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(390, 720);
    addTearDown(tester.view.reset);
    final chat = ChatModel(dispatch: (method, _) async => calls.add(method));
    chat.apply({
      'id': 'a',
      'online': true,
      'live': true,
      'customTheme': true,
      ...state,
    });
    await tester.pumpWidget(
      RepaintBoundary(
        key: screen,
        child: DouyaApp(chat: chat),
      ),
    );
    await tester.pumpAndSettle();
    return chat;
  }

  testWidgets('键盘连续变化只缩减可见区一次，保留草稿、焦点和聊天表面', (tester) async {
    final chat = await open(tester, {'draft': '保留草稿'});
    final field = find.byType(TextField).first;
    await tester.tap(field);
    await tester.pump();
    final oldBottom = tester.getBottomLeft(field).dy;
    final original = tester.state(find.byType(Workbench));
    for (final inset in [44, 126, 220, 260, 215, 36, 0]) {
      chat.keyboardPixels.value = inset;
      await tester.pump();
      expect(tester.getBottomLeft(field).dy, closeTo(oldBottom - inset, 1));
      expect(chat.input.text, '保留草稿');
      expect(tester.state(find.byType(Workbench)), same(original));
      expect(
        Focus.of(tester.element(find.byType(EditableText))).hasFocus,
        isTrue,
      );
      expect(tester.takeException(), isNull);
    }
  });

  testWidgets('大字模式打开输入法时四个常用任务均可点击，关闭键盘恢复问候', (tester) async {
    final chat = await open(tester, {'textPercent': 120, 'agent': 'DSH'});
    expect(find.text('今天想做点什么？'), findsOneWidget);
    chat.keyboardPixels.value = 302;
    await tester.pumpAndSettle();
    for (final label in ['梳理项目', '检查改动', '分析报错', '写个脚本']) {
      expect(find.text(label).hitTestable(), findsOneWidget);
    }
    expect(find.text('今天想做点什么？'), findsNothing);
    await tester.tap(find.text('写个脚本'));
    await tester.pump();
    expect(chat.input.text, contains('帮我写一个脚本'));
    chat.keyboardPixels.value = 0;
    await tester.pumpAndSettle();
    expect(find.text('今天想做点什么？'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('Gemini 只确认本机当前连接这一轮，取消和过期确认不触发重试', (tester) async {
    final chat = await open(tester, {
      'agent': 'Gemini CLI',
      'program': 'GEMINI',
      'cli': true,
      'error': '需要确认工作区',
      'trustMarker': 'a:1',
      'history': [
        {'seq': 1, 'user': true, 'text': '请求'},
      ],
      'draft': '未发送的新消息',
    });
    Future<void> show() async {
      await tester.tap(find.text('查看权限'));
      await tester.pumpAndSettle();
      expect(find.textContaining('/workspaces'), findsOneWidget);
    }

    final input = find.byWidgetPredicate(
      (w) => w is EditableText && w.controller == chat.input,
    );
    await tester.showKeyboard(input);
    expect(tester.widget<EditableText>(input).focusNode.hasFocus, isTrue);
    await show();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(tester.widget<EditableText>(input).focusNode.hasFocus, isFalse);
    expect(calls, isEmpty);
    await show();
    chat.apply({'trustMarker': 'a:2'});
    await tester.tap(find.text('信任并重试'));
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    await show();
    await tester.tap(find.text('信任并重试'));
    await tester.pumpAndSettle();
    expect(calls, ['trustGemini']);
    expect(chat.input.text, '未发送的新消息');
    chat.apply({'remote': true});
    await tester.pumpAndSettle();
    expect(find.text('查看权限'), findsNothing);
  });

  testWidgets('Codex 命令单独显示终态，多步保留非零退出，不披露命令或误报沙箱', (tester) async {
    Wire row(int seq, String status) => {
      'seq': seq,
      'steps': [
        {
          'name': 'Codex 命令',
          'status': status,
          'output': 'private-output bwrap:',
          'command': 'private-command',
          'args': 'private-path',
          'error': 'private-error',
        },
      ],
    };
    final chat = await open(tester, {
      'cli': true,
      'history': [row(1, 'NONZERO')],
    });
    await tester.pumpAndSettle();
    expect(find.text('Codex 命令 · 非零退出'), findsOneWidget);
    await tester.tap(find.text('Codex 命令 · 非零退出'));
    await tester.pumpAndSettle();
    expect(find.textContaining('无法区分'), findsOneWidget);
    expect(find.text('Codex 命令 · 非零退出'), findsOneWidget);
    expect(find.textContaining('private-'), findsNothing);
    expect(find.textContaining('bwrap'), findsNothing);
    await tester.tap(find.text('Codex 命令 · 非零退出').first);
    await tester.pumpAndSettle();
    chat.apply({
      'history': [row(1, 'NONZERO'), row(2, 'SUCCESS')],
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('非零退出'), findsOneWidget);
    for (final (state, label) in [
      ('SUCCESS', '已完成'),
      ('DENIED', '已拒绝，未执行'),
      ('CANCELLED', '已中断'),
      ('UNCONFIRMED', '结果未确认'),
      ('FAILED', '执行失败'),
    ]) {
      chat.apply({
        'history': [row(1, state)],
      });
      await tester.pumpAndSettle();
      expect(find.text('Codex 命令 · $label'), findsOneWidget);
    }
    expect(calls, isEmpty);
  });

  testWidgets('工具失败显示本机沙箱原因，保留原始错误与用户拒绝结果', (tester) async {
    await open(tester, {
      'history': [
        {
          'seq': 1,
          'steps': [
            {
              'name': 'bash',
              'status': 'FAILED',
              'command': 'pwd',
              'error': '工具返回错误（SANDBOX_UNAVAILABLE）',
            },
            {
              'name': 'bash',
              'status': 'FAILED',
              'command': 'pwd',
              'error': '工具返回错误（SANDBOX_ESCALATION_REJECTED）',
            },
          ],
        },
      ],
    });
    await tester.tap(find.text('已拒绝提升权限，命令未执行'));
    await tester.pumpAndSettle();
    expect(find.text('当前环境无法启动沙箱，命令未执行'), findsOneWidget);
    expect(find.textContaining('SANDBOX_ESCALATION_REJECTED'), findsOneWidget);
  });

  testWidgets('已保存的回答可以直接打开系统分享入口', (tester) async {
    await open(tester, {
      'history': [
        {'seq': 1, 'user': true, 'text': '合成提问'},
        {'seq': 2, 'user': false, 'text': '测试回答'},
      ],
    });
    await tester.tap(find.byTooltip('分享回答'));
    await tester.pumpAndSettle();
    expect(calls.where((name) => name == 'shareReply'), hasLength(1));
  });

  for (final previous in [false, true]) {
    testWidgets(previous ? '再次发送时首帧可读，前一条不反跳' : '第一条消息在清空输入的同一帧可读，键盘收起后仍然保持', (
      tester,
    ) async {
      final text = previous
          ? '这一行应当现在就显示'
          : '第一行已经发出\\n第二行随第一行出现\\n最后一行同样不能被裁掉';
      final chat = await open(tester, {
        'draft': text,
        if (previous)
          'history': [
            {'seq': 1, 'user': true, 'text': '刚才那条'},
          ],
      });
      await tester.tap(find.byKey(chat.composerField));
      chat.keyboardPixels.value = 256;
      await tester.pumpAndSettle();
      final old = previous ? tester.getTopLeft(find.text('刚才那条')) : null;
      await tester.tap(find.byTooltip('发送'));
      await tester.pump();
      expect(chat.input.text, isEmpty);
      final label = find.byWidgetPredicate(
        (w) => w is SelectableText && w.data == text,
      );
      expect(label, findsOneWidget);
      final element = tester.element(label);
      final first = tester.getRect(label);
      final topInk = await textInk(
        tester,
        screen,
        Rect.fromLTWH(first.left, first.top, first.width, 20),
      );
      final bottomInk = await textInk(
        tester,
        screen,
        Rect.fromLTWH(first.left, first.bottom - 20, first.width, 20),
      );
      expect(topInk, greaterThan(40), reason: '首帧第一行必须真的绘制');
      expect(bottomInk, greaterThan(40), reason: '首帧最后一行必须真的绘制');
      chat.apply({'sending': true, 'draft': text, 'attempt': 1});
      var before = first.top;
      for (final inset in [245, 195, 122, 63, 0]) {
        chat.keyboardPixels.value = inset;
        await tester.pump(const Duration(milliseconds: 37));
        final r = tester.getRect(label);
        expect(r.top, lessThanOrEqualTo(before + .5));
        before = r.top;
        if (previous) expect(tester.getTopLeft(find.text('刚才那条')), old);
      }
      chat.apply({
        'running': true,
        'sending': false,
        'draft': '',
        'history': [
          if (previous) {'seq': 1, 'user': true, 'text': '刚才那条'},
          {'seq': 2, 'user': true, 'text': text},
        ],
      });
      await tester.pump();
      expect(tester.element(label), same(element));
      expect(calls.where((m) => m == 'send'), hasLength(1));
      await tester.pump(const Duration(milliseconds: 340));
      final landed = tester.getRect(label);
      expect(first.top - landed.top, inInclusiveRange(1, 12));
      expect((first.right - landed.right).abs(), lessThan(2));
      expect(
        topInk,
        greaterThan(
          await textInk(
                tester,
                screen,
                Rect.fromLTWH(landed.left, landed.top, landed.width, 20),
              ) *
              .55,
        ),
      );
      await tester.pumpWidget(const SizedBox.shrink());
    });
  }

  testWidgets('减少动效下发送首帧和确认帧绘制一致', (tester) async {
    const text = '立即显示文字';
    final chat = await open(tester, {'draft': text, 'reduceMotion': true});
    await tester.tap(find.byTooltip('发送'));
    await tester.pump();
    final bubble = find.byType(SelectableText);
    final original = tester.getRect(bubble);
    final first = await textInk(tester, screen, original);
    expect(first, greaterThan(40));
    chat.apply({
      'draft': '',
      'history': [
        {'seq': 1, 'user': true, 'text': text},
      ],
    });
    await tester.pump(const Duration(milliseconds: 100));
    expect(tester.getRect(bubble), original);
    expect(await textInk(tester, screen, original), first);
  });

  testWidgets('点发送立即显示用户消息，宿主确认后原位保留且不复制', (tester) async {
    final chat = await open(tester, {'draft': '还没到宿主的消息'});
    await chat.action('send', {'text': chat.input.text});
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 130));
    final bubble = find.byWidgetPredicate(
      (w) => w is SelectableText && w.data == '还没到宿主的消息',
    );
    expect(bubble, findsOneWidget);
    final original = tester.element(bubble);
    expect(chat.input.text, isEmpty);
    expect(chat.history, isEmpty);
    chat.apply({'sending': true, 'draft': '还没到宿主的消息', 'attempt': 1});
    await tester.pump();
    expect(chat.input.text, isEmpty);
    chat.edit('后续草稿');
    chat.apply({
      'running': true,
      'sending': false,
      'draft': '',
      'history': [
        {'user': true, 'seq': 8, 'text': '还没到宿主的消息'},
      ],
    });
    await tester.pump();
    expect(bubble, findsOneWidget);
    expect(tester.element(bubble), same(original));
    expect(chat.history, hasLength(1));
    expect(chat.input.text, '后续草稿');
    expect(calls.where((a) => a == 'send'), hasLength(1));
    await tester.pumpWidget(const SizedBox.shrink());
  });

  test('转入空闲且没有历史回执时结束临时状态，下一条仍可发送', () async {
    final outgoing = <Wire>[];
    final chat = ChatModel(
      dispatch: (name, args) async {
        if (name == 'send') outgoing.add(args);
      },
    );
    chat.apply({'id': 's', 'draft': '在路上', 'edit': 9, 'online': true});
    await chat.action('send', {'text': chat.input.text});
    expect(outgoing.single['edit'], 9);
    chat.apply({'sending': true, 'attempt': 1});
    chat.apply({'running': true, 'sending': false});
    chat.edit('下一条');
    chat.apply({'running': false});
    expect(await chat.tryAction('send', {'text': chat.input.text}), isTrue);
    expect(outgoing.last['text'], '下一条');
    expect(outgoing.last['edit'], 10);
    expect(outgoing, hasLength(2));
    chat.dispose();
  });

  testWidgets('发送失败时撤回临时气泡，切换会话不串字，不把排队当作已发送', (tester) async {
    final chat = await open(tester, {'draft': '暂时不可用'});
    await chat.action('send', {'text': chat.input.text});
    chat.apply({'sending': true, 'attempt': 1});
    chat.apply({'sending': false, 'composeError': '通道不可用'});
    await tester.pumpAndSettle();
    expect(chat.input.text, '暂时不可用');
    expect(find.byType(SelectableText), findsNothing);
    chat.apply({'running': true, 'composeError': ''});
    await chat.action('send', {'text': '进入队列'});
    await tester.pump();
    expect(find.text('进入队列'), findsNothing);
    chat.apply({'running': false});
    await chat.action('send', {'text': chat.input.text});
    chat.apply({'id': '新对话', 'draft': '新的草稿'});
    await tester.pumpAndSettle();
    expect(find.text('暂时不可用'), findsNothing);
    expect(chat.input.text, '新的草稿');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('首条问题未保存时可取回原文，保留新编辑且不会自动重发', (tester) async {
    final chat = await open(tester, {'draft': '第一条提问'});
    await chat.action('send', {'text': chat.input.text});
    chat.apply({'draft': '', 'sending': false, 'error': '无法保存会话'});
    await tester.pump();
    expect(find.text('取回提问'), findsOneWidget);
    chat.edit('下一条草稿');
    await tester.pump();
    await tester.tap(find.text('取回提问'));
    await tester.pump();
    expect(chat.input.text, '下一条草稿\n第一条提问');
    expect(calls.where((name) => name == 'send'), hasLength(1));
    expect(find.text('取回提问'), findsNothing);
  });

  testWidgets('已有记录时可取回，历史确认、切换会话和主机后不保留副本', (tester) async {
    final first = {'user': true, 'seq': 2, 'text': '前文'};
    final chat = await open(tester, {
      'history': [first],
      'host': '本机',
    });
    await chat.action('send', {'text': '新的提问'});
    chat.apply({'error': '请求未完成'});
    await tester.pumpAndSettle();
    expect(find.text('取回提问'), findsOneWidget);
    chat.apply({
      'history': [
        first,
        {'user': true, 'seq': 3, 'text': '新的提问'},
      ],
    });
    expect(chat.canRecover, isFalse);
    await chat.action('send', {'text': '其他提问'});
    chat.apply({'host': '远程'});
    expect(chat.canRecover, isFalse);
    await chat.action('send', {'text': '不同会话'});
    chat.apply({'id': 'b', 'error': '连接中断'});
    expect(chat.canRecover, isFalse);
    await tester.pump();
  });

  test('不为运行中的队列、附件、命令或 CLI 准备恢复操作', () async {
    for (final state in <Wire>[
      {'cli': true},
      {'running': true},
      {
        'attachments': [
          {'id': 'a'},
        ],
      },
      {'command': true},
    ]) {
      final chat = ChatModel(dispatch: (_, _) async {});
      chat.apply({'id': 'a', ...state});
      await chat.action('send', {
        'text': state['command'] == true ? '/help' : '问题',
      });
      chat.apply({'running': false, 'error': '失败'});
      expect(chat.canRecover, isFalse);
      chat.dispose();
    }
  });

  testWidgets('等待宿主首帧期间不会闪现本机初始化', (tester) async {
    final chat = ChatModel(dispatch: (_, _) async {});
    await tester.pumpWidget(DouyaApp(chat: chat));
    expect(find.text('在哪里运行？'), findsNothing);
    chat.apply({'id': '', 'sshOnly': true, 'host': '开发机'});
    await tester.pump();
    expect(find.text('远程主机 开发机'), findsOneWidget);
    expect(find.text('准备本机环境'), findsNothing);
  });

  testWidgets('首次连接失败保留原生重试、切换主机和切换助手', (tester) async {
    await open(tester, {'id': '', 'error': '服务未响应'});
    expect(find.textContaining('网页'), findsNothing);
    expect(find.text('选择 Agent'), findsOneWidget);
    await tester.tap(find.text('重试'));
    await tester.pump();
    await tester.tap(find.text('连接电脑'));
    expect(calls, ['refresh', 'hosts']);
  });

  testWidgets('首次准备可选手机或远程主机，安装中直接进入本机引擎看进度', (tester) async {
    final chat = await open(tester, {'id': '', 'online': false});
    expect(find.text('在哪里运行？'), findsOneWidget);
    await tester.tap(find.text('准备本机环境'));
    await tester.tap(find.text('连接电脑'));
    chat.apply({'busy': true});
    await tester.pump();
    await tester.tap(find.text('查看准备进度'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(find.text('运行环境'), findsOneWidget);
    expect(calls, ['start', 'hosts']);
  });

  testWidgets('首页直接显示真实阶段与下载量，阶段切换时不沿用旧百分比', (tester) async {
    final chat = await open(tester, {'id': '', 'online': false});
    chat.apply({
      'preparingComponents': true,
      'busy': true,
      'elapsed': 17,
      'stage': '下载运行工具',
      'received': 1024 * 1024,
      'total': 4 * 1024 * 1024,
    });
    await tester.pump();
    expect(find.text('下载运行工具'), findsOneWidget);
    expect(find.text('当前阶段 25%'), findsOneWidget);
    expect(find.text('已用 17 秒'), findsOneWidget);
    expect(find.textContaining('1.0 MiB / 4.0 MiB'), findsOneWidget);
    expect(find.text('准备本机环境'), findsNothing);
    expect(find.text('连接电脑'), findsOneWidget);
    chat.apply({'stage': '校验系统组件', 'received': 0, 'total': 0});
    await tester.pump();
    expect(find.text('校验系统组件'), findsOneWidget);
    expect(find.textContaining('当前阶段'), findsNothing);
    expect(
      tester
          .widget<LinearProgressIndicator>(find.byType(LinearProgressIndicator))
          .value,
      isNull,
    );
    tester.view.physicalSize = const Size(255, 331);
    await tester.pump();
    expect(tester.takeException(), isNull);
    chat.apply({
      'busy': false,
      'agentReady': true,
      'preparingComponents': false,
      'baseReady': false,
    });
    await tester.pump();
    expect(find.text('基础环境已就绪'), findsNothing);
    expect(find.text('选择 Agent'), findsOneWidget);
    chat.apply({'baseReady': true});
    await tester.pump();
    expect(find.text('基础环境已就绪'), findsOneWidget);
    expect(find.text('选择 Agent'), findsOneWidget);
    expect(find.text('校验系统组件'), findsNothing);
    expect(calls, isEmpty);
  });
  testWidgets('小窗无会话也可直接打开抽屉四个入口，选择后自动收起', (tester) async {
    await open(tester, {'id': '', 'online': false});
    tester.view.physicalSize = const Size(240, 180);
    await tester.pumpAndSettle();
    expect(find.byType(NavigationBar), findsNothing);
    expect(find.byType(BottomNavigationBar), findsNothing);
    for (final label in ['工作台', '文件', '浏览器', '设置']) {
      await tester.tap(find.byTooltip('对话列表'));
      await tester.pumpAndSettle();
      await tester.tap(find.text(label).hitTestable());
      await tester.pumpAndSettle();
      if (label == '设置' || label == '工作台') {
        expect(find.text(label).hitTestable(), findsOneWidget);
        await tester.binding.handlePopRoute();
        await tester.pumpAndSettle();
      }
      expect(find.byType(Drawer), findsNothing);
      expect(tester.takeException(), isNull);
    }
    expect(calls, ['files', 'openBrowser']);
  });

  testWidgets('已连接的电脑可直接打开终端或管理原连接', (tester) async {
    await open(tester, {
      'id': '',
      'sshOnly': true,
      'remote': true,
      'online': false,
      'host': '开发机',
      'agentScope': 'connection-A',
    });
    expect(find.text('已连接 开发机'), findsOneWidget);
    expect(find.text('电脑终端').hitTestable(), findsOneWidget);
    expect(find.text('连接电脑'), findsNothing);
    await tester.tap(find.text('管理连接').hitTestable());
    await tester.pump();
    expect(calls, ['hosts']);
  });

  testWidgets('仅 SSH 首次新建先收起抽屉，取消和选择 Agent 均回到聊天', (tester) async {
    final chat = await open(tester, {
      'id': '',
      'online': false,
      'sshOnly': true,
      'remote': true,
      'host': '开发机',
    });
    Future<void> create() async {
      await tester.tap(find.byTooltip('对话列表'));
      await tester.pumpAndSettle();
      await tester.tap(
        find.descendant(
          of: find.byType(Drawer),
          matching: find.byTooltip('新对话'),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.byType(Drawer), findsNothing);
      expect(find.text('Codex').hitTestable(), findsOneWidget);
    }

    await create();
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(calls, ['agentInventory']);
    expect(find.byTooltip('对话列表').hitTestable(), findsOneWidget);
    await create();
    await tester.tap(find.text('Codex'));
    await tester.pumpAndSettle();
    expect(calls, ['agentInventory', 'agentInventory', 'agent']);
    chat.apply({
      'id': 'first',
      'title': '首个远程对话',
      'cli': true,
      'sshOnly': true,
      'remote': true,
    });
    await tester.pumpAndSettle();
    expect(find.text('首个远程对话').hitTestable(), findsOneWidget);
    expect(find.byType(Drawer), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets('横屏侧栏保留导航，长会话列表按需构建', (tester) async {
    await open(tester, {
      'cli': true,
      'sshOnly': true,
      'sessions': List.generate(500, (i) => {'id': 's$i', 'title': '对话$i'}),
    });
    tester.view.physicalSize = const Size(920, 150);
    await tester.pumpAndSettle();
    for (final label in ['工作台', '文件', '浏览器', '设置']) {
      await tester.tap(find.text(label).hitTestable());
      await tester.pumpAndSettle();
      if (label == '设置' || label == '工作台') {
        expect(find.byType(AppBar), findsOneWidget);
        await tester.binding.handlePopRoute();
        await tester.pumpAndSettle();
      }
    }
    expect(calls, ['files', 'openBrowser']);
    expect(find.text('对话499'), findsNothing);
    await tester.drag(
      find.byType(CustomScrollView).first,
      const Offset(0, -170),
    );
    await tester.pumpAndSettle();
    expect(find.text('对话0').hitTestable(), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('长列表滚动不掩盖抽屉导航，键盘变高保留筛选与焦点', (tester) async {
    await open(tester, {
      'sessions': List.generate(500, (i) => {'id': 's$i', 'title': '对话$i'}),
    });
    await tester.dragFrom(const Offset(6, 300), const Offset(320, 0));
    await tester.pumpAndSettle();
    final drawer = find.byType(Drawer);
    final sessions = find.descendant(
      of: drawer,
      matching: find.byType(CustomScrollView),
    );
    final field = find.descendant(of: drawer, matching: find.byType(TextField));
    await tester.drag(sessions, const Offset(0, -250));
    await tester.pumpAndSettle();
    expect(find.text('工作台').hitTestable(), findsOneWidget);
    await tester.enterText(field, '对话461');
    await tester.pump();
    final focus = FocusManager.instance.primaryFocus;
    for (final height in [348.0, 330.0, 200.0, 390.0]) {
      tester.view.physicalSize = Size(390, height);
      await tester.pumpAndSettle();
      expect(FocusManager.instance.primaryFocus, same(focus));
      expect(
        find.text('对话461', skipOffstage: false),
        findsNWidgets(2),
        reason: '高度 $height',
      );
      expect(tester.takeException(), isNull);
    }
    await tester.tap(find.byTooltip('清空搜索'));
    await tester.pumpAndSettle();
    expect(find.text('对话0'), findsOneWidget);
  });

  testWidgets('切换会话不保留旧内容，减少动态效果时直接显示工具', (tester) async {
    final chat = await open(tester, {
      'history': [
        {'user': true, 'text': '旧主机消息', 'seq': 1},
      ],
    });
    expect(find.text('旧主机消息'), findsOneWidget);
    chat.apply({
      'id': 'b',
      'history': [
        {'user': true, 'text': '新会话消息', 'seq': 1},
      ],
    });
    await tester.pump();
    expect(find.text('旧主机消息'), findsNothing);
    expect(find.text('新会话消息'), findsOneWidget);
    await tester.pumpAndSettle();
    tester.binding.platformDispatcher.accessibilityFeaturesTestValue =
        const FakeAccessibilityFeatures(disableAnimations: true);
    addTearDown(
      tester.binding.platformDispatcher.clearAccessibilityFeaturesTestValue,
    );
    await tester.pump();
    await tester.tap(find.byTooltip('更多功能'));
    await tester.pumpAndSettle();
    expect(
      ModalRoute.of(tester.element(find.text('对话工具')))?.transitionDuration,
      Duration.zero,
    );
  });

  testWidgets('外部助手对话菜单把常用工具、当前对话和工作台分开，授权入口在首屏', (tester) async {
    await open(tester, {
      'cli': true,
      'program': 'CLAUDE',
      'agent': 'Claude Code',
      'agentToolsAvailable': true,
    });
    await tester.tap(find.byTooltip('更多功能'));
    await tester.pumpAndSettle();
    final sheet = find.byType(BottomSheet);
    Finder action(String label) =>
        find.descendant(of: sheet, matching: find.text(label));
    for (final label in ['浏览器', '文件', '语音通话', '账号与模型', '工具权限', '更新 Agent']) {
      expect(action(label).hitTestable(), findsOneWidget, reason: label);
    }
    double top(String label) => tester.getTopLeft(action(label)).dy;
    expect(top('浏览器'), lessThan(top('当前对话')));
    expect(top('当前对话'), lessThan(top('工具权限')));
    expect(top('工具权限'), lessThan(top('工作台')));
    expect(top('工作台'), lessThan(top('MCP 与技能')));
    tester.view.physicalSize = const Size(280, 480);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    await tester.ensureVisible(action('浏览器小窗'));
    await tester.pumpAndSettle();
    await tester.tap(action('浏览器小窗'));
    await tester.pumpAndSettle();
    expect(calls, ['browser']);
  });

  testWidgets('聊天工具保留浏览器、协作与原生设置入口', (tester) async {
    await open(tester);
    await tester.tap(find.byTooltip('更多功能'));
    await tester.pumpAndSettle();
    expect(find.textContaining('网页'), findsNothing);
    for (final name in [
      '终端',
      '并行协作',
      'Agent 团队',
      '语音通话',
      '手机协助',
      '连接电脑',
      '文件',
      '浏览器',
      '浏览器小窗',
    ]) {
      expect(find.text(name), findsOneWidget);
    }
    await tester.tap(find.text('模型与会话'));
    await tester.pumpAndSettle();
    expect(calls, ['manage']);
    for (final label in ['文件', '浏览器', '浏览器小窗']) {
      await tester.tap(find.byTooltip('更多功能'));
      await tester.pumpAndSettle();
      await tester.tap(find.text(label));
      await tester.pumpAndSettle();
    }
    expect(calls, ['manage', 'files', 'openBrowser', 'browser']);
  });

  testWidgets('外部 Agent 仅展示可用工具，同时保留主机和设备入口', (tester) async {
    await open(tester, {'cli': true, 'agent': 'Codex', 'sshOnly': true});
    await tester.tap(find.byTooltip('更多功能'));
    await tester.pumpAndSettle();
    expect(find.text('终端'), findsNothing);
    expect(find.text('Agent 团队'), findsNothing);
    expect(find.text('模型与会话'), findsNothing);
    expect(find.text('远程主机'), findsOneWidget);
    await tester.tap(find.text('手机协助'));
    await tester.pumpAndSettle();
    expect(calls.single, 'phone');
  });

  testWidgets('宿主切换主题时保留当前会话，并使用一致的表面色和标题', (tester) async {
    final chat = await open(tester, {'draft': '保留草稿'});
    ThemeData theme() => Theme.of(tester.element(find.byType(Workbench)));
    SystemUiOverlayStyle overlay() => tester
        .widget<AnnotatedRegion<SystemUiOverlayStyle>>(
          find
              .ancestor(
                of: find.byType(Workbench),
                matching: find.byType(AnnotatedRegion<SystemUiOverlayStyle>),
              )
              .first,
        )
        .value;
    expect(overlay().statusBarIconBrightness, Brightness.dark);
    expect(theme().scaffoldBackgroundColor, const Color(0xfff4f4f6));
    expect(theme().colorScheme.surface, Colors.white);
    expect(theme().colorScheme.onSurface, const Color(0xff1c1c21));
    expect(theme().colorScheme.onSurfaceVariant, const Color(0xff4b4b53));
    expect(theme().textTheme.bodySmall?.color, const Color(0xff68686f));
    expect(theme().colorScheme.outlineVariant, const Color(0xffe3e3e8));
    expect(theme().dividerTheme.color, const Color(0xffececf0));
    expect(theme().colorScheme.primary, const Color(0xff09654e));
    expect(theme().textTheme.titleLarge?.fontSize, 20);
    expect(theme().textTheme.titleLarge?.fontWeight, FontWeight.w600);
    chat.apply({'dark': true});
    await tester.pumpAndSettle();
    expect(overlay().statusBarIconBrightness, Brightness.light);
    expect(theme().scaffoldBackgroundColor, const Color(0xff1a1a1e));
    expect(theme().colorScheme.surface, const Color(0xff232327));
    expect(theme().colorScheme.onSurface, const Color(0xffededf1));
    expect(theme().colorScheme.onSurfaceVariant, const Color(0xffb9b9c1));
    expect(theme().textTheme.bodySmall?.color, const Color(0xff9c9ca6));
    expect(theme().colorScheme.outlineVariant, const Color(0xff333339));
    expect(theme().dividerTheme.color, const Color(0xff2c2c32));
    expect(theme().colorScheme.primary, const Color(0xff79ddbb));
    expect(chat.input.text, '保留草稿');
  });
  testWidgets('透明标题栏下的状态栏图标始终与页面背景对比', (tester) async {
    final chat = await open(tester);
    showDouyaSettings(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
    SystemUiOverlayStyle overlay() => tester
        .widget<AnnotatedRegion<SystemUiOverlayStyle>>(
          find
              .descendant(
                of: find.byType(AppBar),
                matching: find.byType(AnnotatedRegion<SystemUiOverlayStyle>),
              )
              .first,
        )
        .value;
    expect(overlay().statusBarIconBrightness, Brightness.dark);
    chat.apply({'dark': true});
    await tester.pumpAndSettle();
    expect(overlay().statusBarIconBrightness, Brightness.light);
  });

  testWidgets('会话抽屉叠加状态与文本过滤，状态变化不会隐藏取消筛选入口', (tester) async {
    final sessions = [
      {'id': 'approval', 'title': '核对修改', 'pending': true, 'running': true},
      {'id': 'doing', 'title': '准备测试', 'running': true},
      {
        'id': 'closed',
        'title': '早期计划',
        'archived': true,
        'cwd': 'Codex',
        'model': 'o-demo',
      },
    ];
    final chat = await open(tester, {'sessions': sessions});
    chat.openDrawer();
    await tester.pumpAndSettle();
    await tester.tap(find.text('待确认'));
    await tester.pumpAndSettle();
    expect(find.text('核对修改'), findsOneWidget);
    expect(find.text('准备测试'), findsNothing);
    chat.apply({
      'sessions': [sessions[1], sessions[2]],
    });
    await tester.pumpAndSettle();
    expect(find.text('没有待确认的对话'), findsOneWidget);
    await tester.tap(find.text('已归档'));
    await tester.pumpAndSettle();
    expect(find.text('早期计划'), findsOneWidget);
    final input = find.descendant(
      of: find.byType(Drawer),
      matching: find.byType(TextField),
    );
    await tester.enterText(input, 'O-demo');
    await tester.pump();
    expect(find.text('早期计划'), findsOneWidget);
    await tester.enterText(input, '准备');
    await tester.pump();
    expect(find.text('没有匹配的对话'), findsOneWidget);
    await tester.tap(find.text('全部'));
    await tester.pumpAndSettle();
    expect(find.text('准备测试'), findsOneWidget);
  });
}
