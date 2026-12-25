// 测量使用实际 TerminalPage、StandardMethodCodec 和 xterm。输入均为合成内容。
import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/tools/tools.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';
import 'package:xterm/xterm.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const methods = MethodChannel('tanuki/tools');
  const events = MethodChannel('tanuki/tools/events');
  const row = {
    'title': 'shell',
    'id': 'a',
    'state': 'running',
    'cols': 80,
    'rows': 24,
    'cwd': '/workspaces',
  };
  final calls = <MethodCall>[];
  final writes = calls.where((c) => c.method == 'write');
  final sizes = calls.where((c) => c.method == 'resize');
  final receipts = calls.where((c) => c.method == 'displayConsumed');
  const sequenceKey = 'displaySequence';
  late String ticket;
  String? host;
  String? page;
  final view = find.byType(TerminalView);
  const vsync = Duration(milliseconds: 16);
  const codec = StandardMethodCodec();

  Future<void> event(Map<String, Object?> payload) =>
      messenger.handlePlatformMessage(
        events.name,
        codec.encodeSuccessEnvelope({
          'attachment': ticket,
          if (host != null) 'sshScope': host,
          if (host != null) 'page': page,
          ...payload,
        }),
        (_) {},
      );
  Future<void> output(String data) => event({'type': 'output', 'data': data});

  Future<TerminalView> attach(
    WidgetTester tester, {
    ChatModel? chat,
    bool local = true,
    String? sshScope,
  }) async {
    addTearDown(tester.view.reset);
    if (chat == null) {
      await tester.pumpWidget(
        MaterialApp(
          home: TerminalPage(
            sessionId: sshScope == null ? 'p' : 'ssh',
            local: local,
            sshScope: sshScope,
            onSession: (_) {},
          ),
        ),
      );
    } else {
      chat.apply({
        'id': 'synthetic',
        'baseReady': true,
        'simple': false,
        'online': false,
      });
      await tester.pumpWidget(DouyaApp(chat: chat));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('终端'));
    }
    await tester.pumpAndSettle();
    await tester.tap(find.text('shell'));
    await tester.pump();
    await event({
      'type': 'snapshot',
      'info': row,
      'screen': 'ready\r\n',
      'writable': true,
    });
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 160));
    await tester.pump();
    calls.clear();
    return tester.widget<TerminalView>(view);
  }

  setUp(() {
    calls.clear();
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      if (call.method == 'attach') {
        ticket = call.arguments['attachment'] as String;
        host = call.arguments['sshScope'] as String?;
        page = call.arguments['page'] as String?;
      }
      return call.method == 'terminals'
          ? [
              row,
              {...row, 'title': 'logs', 'id': 'b'},
            ]
          : null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(methods, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  testWidgets('1 MiB 连续输出按帧解析，保留末尾和每段查询应答', (tester) async {
    final terminal = (await attach(tester)).terminal;
    const count = 64;
    final pages = List.generate(count, (i) {
      final line = 'output-${i.toString().padLeft(2, '0')}'.padRight(30, '-');
      // 每包 16 KiB，与宿主 TerminalOutput 的满包相同。每包一个设备状态请求。
      final tail = 'end-$i'.padRight(26, '_');
      return '$line\r\n' * 511 + '$tail\x1b[6n\r\n';
    });
    expect(pages.fold<int>(0, (n, p) => n + p.length), 1 << 20);
    int writesToView = 0;
    terminal.addListener(() => writesToView++);
    final timer = Stopwatch()..start();
    int maxCallbackUs = 0, submitted = 0, synchronous = 0;
    int frames = 0, maxBatches = 0;
    final frameCosts = <int>[];
    Future<void> advance() async {
      final start = timer.elapsedMicroseconds;
      final before = writesToView;
      await tester.pump(vsync);
      final elapsed = timer.elapsedMicroseconds - start;
      frameCosts.add(elapsed);
      if (writesToView - before > maxBatches)
        maxBatches = writesToView - before;
      frames++;
    }

    for (int i = 0; i < pages.length; i++) {
      final before = writesToView;
      final start = timer.elapsedMicroseconds;
      await event({
        'type': 'output',
        'data': pages[i],
        if (i.isOdd) sequenceKey: i ~/ 2 + 1,
      });
      final elapsed = timer.elapsedMicroseconds - start;
      submitted += elapsed;
      synchronous += writesToView - before;
      if (elapsed > maxCallbackUs) maxCallbackUs = elapsed;
      if (i.isOdd) {
        expect(receipts.length, i ~/ 2);
        await advance();
        expect(receipts.length, i ~/ 2 + 1);
        final args = receipts.last.arguments;
        expect(args[sequenceKey], i ~/ 2 + 1);
        expect(args['attachment'], ticket);
        expect(args['local'], true);
        expect(writes.length, i + 1);
      }
    }
    timer.stop();
    frameCosts.sort();
    // Stopwatch 记录主机执行时间，pump 的模拟间隔不计入，不能当作设备帧率。
    debugPrint(
      'DOUYA_TERMINAL submitUs=$submitted maxCallbackUs=$maxCallbackUs synchronous=$synchronous frames=$frames p50PumpUs=${frameCosts[15]} p95PumpUs=${frameCosts[30]} maxPumpUs=${frameCosts.last} maxBatches=$maxBatches totalUs=${timer.elapsedMicroseconds} replies=${writes.length}',
    );
    expect(writes, hasLength(count));
    expect(writes.every((c) => c.arguments['typed'] == false), isTrue);
    expect(terminal.buffer.getText(), contains('end-63'));
    expect(calls.where((c) => c.method == 'attach'), isEmpty);
    await tester.pumpWidget(const SizedBox());
    expect(synchronous, 0);
    expect(maxBatches, 1);
  });

  testWidgets('输入提前触发解析只回执一次，切换连接不为未解析的旧数据放行', (tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    final terminal = (await attach(tester)).terminal;
    await event({'type': 'output', 'data': '\x1b[?1h', sequenceKey: 1});
    expect(receipts, isEmpty);
    terminal.keyInput(TerminalKey.arrowUp);
    await tester.pump(vsync);
    expect(writes.single.arguments['data'], '\x1bOA');
    expect(receipts.single.arguments[sequenceKey], 1);
    final old = ticket;
    await event({'type': 'output', 'data': 'stale', sequenceKey: 2});
    await tester.tap(find.text('logs'));
    await tester.pump(vsync);
    expect(ticket, isNot(old));
    await event({
      'type': 'output',
      'data': 'late',
      'attachment': old,
      sequenceKey: 3,
    });
    await tester.pump(vsync);
    expect(receipts, hasLength(1));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('历史达到 3000 行时，上翻后接收新日志应保持同一行与像素偏移', (tester) async {
    final widget = await attach(tester);
    final scroll = widget.scrollController!;
    final lines = widget.terminal.buffer.lines;
    for (int i = 0; i < 30; i++) {
      await output(List.generate(100, (j) => 'log-${i * 100 + j}\r\n').join());
      await tester.pump(vsync);
    }
    expect(lines.length, 3000);
    final height = tester
        .state<TerminalViewState>(view)
        .renderTerminal
        .lineHeight;
    scroll.jumpTo(1100 * height + 3);
    await tester.pump();
    final old = lines[1100];
    await output('more\r\n' * 175);
    await tester.pump(vsync);
    final index = scroll.offset ~/ height;
    debugPrint(
      'DOUYA_TERMINAL history anchor=${old.index} shown=$index offset=${scroll.offset}',
    );
    expect(old.attached, isTrue);
    expect(lines[index], same(old));
    expect(scroll.offset, closeTo(old.index * height + 3, .01));
    await output('expired\r\n' * 990);
    await tester.pump(vsync);
    expect(old.attached, isFalse);
    expect(scroll.offset, 0);
    await tester.tap(find.byTooltip('回到底部'));
    await tester.pump();
    await output('tail\r\n' * 110);
    await tester.pump(vsync);
    expect(scroll.position.extentAfter, 0);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('压力回显期间每个按键保持原顺序，自动查询回复不能冒充输入', (tester) async {
    final terminal = (await attach(tester)).terminal;
    for (int i = 1; i <= 32; i++) {
      await output('z' * 16384);
      await event({
        'type': 'output',
        'data': 'z' * 16380 + '\x1b[6n',
        sequenceKey: i,
      });
      terminal.textInput('键盘$i');
      await tester.pump(vsync);
      expect(receipts.length, i);
      final got = writes.toList();
      expect(got.length, 2 * i);
      expect(got[got.length - 2].arguments['typed'], false);
      expect(got.last.arguments['typed'], true);
      expect(got.last.arguments['data'], '键盘$i');
    }
    expect(
      receipts.map((e) => e.arguments[sequenceKey]),
      List.generate(32, (i) => i + 1),
    );
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('有输出待解析时，括号粘贴 4096 字节完整一次送达，超限拒绝且不裁剪', (tester) async {
    final terminal = (await attach(tester)).terminal;
    await output('x' * 16384);
    await event({
      'type': 'output',
      'data': 'z' * 16376 + '\x1b[?2004h',
      sequenceKey: 1,
    });
    final text = '🌱' * 1021;
    terminal.paste(text);
    await tester.pump(vsync);
    expect(receipts.single.arguments[sequenceKey], 1);
    expect(writes.single.arguments['data'], '\x1b[200~$text\x1b[201~');
    expect(writes.single.arguments['typed'], true);
    terminal.paste('$text界');
    await tester.pumpAndSettle();
    expect(writes, hasLength(1));
    expect(find.textContaining('4096'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('断连保留最后画面，待确认多行输入和未答复的终端查询不得重发', (tester) async {
    final terminal = (await attach(tester)).terminal;
    terminal.paste('first\nsecond');
    await tester.pumpAndSettle();
    expect(find.text('粘贴多行或控制字符？'), findsOneWidget);
    await output('x' * 16384);
    await event({
      'type': 'output',
      'data': '\r\nfinal🌱\x1b[6n',
      sequenceKey: 1,
    });
    await event({'type': 'disconnected'});
    await tester.pump();
    await tester.tap(find.text('粘贴'));
    await tester.pumpAndSettle();
    expect(terminal.buffer.getText(), contains('final🌱'));
    expect(writes, isEmpty);
    expect(receipts, hasLength(1));
    terminal.textInput('late');
    await tester.pump(vsync);
    expect(writes, isEmpty);
    expect(find.textContaining('已断开'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  final resumes = calls.where((c) => c.method == 'resumeDisplay');
  void pause(WidgetTester tester) {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
  }

  Future<void> resume(WidgetTester tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump(vsync);
    await tester.pump(vsync);
  }

  for (final ssh in [false, true]) {
    testWidgets('前台空闲时只提前处理一个尾包，下一批仍等帧，保持查询应答顺序 ssh=$ssh', (tester) async {
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      final chat = ssh ? null : ChatModel(dispatch: (_, _) async => null);
      final term = await attach(
        tester,
        chat: chat,
        local: !ssh,
        sshScope: ssh ? 'computer-a' : null,
      );
      final times = <int>[];
      const packet = 16 * 1024;
      Future<void> batch(int sequence) async {
        final tail = '\r\nlast-$sequence\x1b[6n';
        await output('z' * packet);
        await event({
          'type': 'output',
          'data': 'z' * (packet - tail.length) + tail,
          sequenceKey: sequence,
        });
      }

      final timer = Stopwatch()..start();
      for (var step = 0; step < 16; step++) {
        final first = step * 2 + 1;
        await batch(first);
        expect(receipts.length, first - 1);
        // 事件队列在帧前运行。宿主只有在收到上一批解析回执后才会投递下一批。
        Timer(Duration.zero, () async {
          times.add(receipts.length);
          if (receipts.length != first) return;
          await batch(first + 1);
          Timer(Duration.zero, () => times.add(receipts.length));
        });
        await tester.pump(vsync);
        expect(times, [first, first]);
        times.clear();
        expect(receipts.length, first + 1);
        expect(writes.length, first + 1);
      }
      debugPrint(
        'DOUYA_TERMINAL idleSsh=$ssh simulatedFrames=16 simulatedBytes=1048576 receipts=${receipts.length} totalHostUs=${timer.elapsedMicroseconds}',
      );
      expect(term.terminal.buffer.getText(), contains('last-32'));
      expect(
        receipts.map((m) => m.arguments[sequenceKey]),
        List.generate(32, (i) => i + 1),
      );
      for (final receipt in receipts) {
        expect(receipt.arguments['attachment'], ticket);
        expect(receipt.arguments['sshScope'], ssh ? 'computer-a' : null);
        if (ssh) expect(receipt.arguments['page'], page);
      }
      expect(
        calls
            .where((m) => m.method == 'write' || m.method == 'displayConsumed')
            .map((m) => m.method),
        List.generate(64, (i) => i.isEven ? 'write' : 'displayConsumed'),
      );
      expect(writes.every((m) => m.arguments['typed'] == false), isTrue);
      await tester.pumpWidget(const SizedBox());
      chat?.dispose();
    });
  }

  testWidgets('窗口失焦、遮挡或未收到手机尾包时只走原来的显示帧', (tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    final term = await attach(tester);
    int? early;
    await event({'type': 'output', 'data': 'focus', sequenceKey: 1});
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    Timer(Duration.zero, () => early = receipts.length);
    await tester.pump(vsync);
    expect(early, 0);
    expect(receipts.length, 1);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.tap(find.byTooltip('终端选项'));
    await tester.pumpAndSettle();
    await event({'type': 'output', 'data': 'covered', sequenceKey: 2});
    Timer(Duration.zero, () => early = receipts.length);
    await tester.pump(vsync);
    expect(early, 1);
    expect(receipts.length, 2);
    await tester.tapAt(const Offset(5, 5));
    await tester.pumpAndSettle();
    bool? written;
    await output('unmarked');
    Timer(
      Duration.zero,
      () => written = term.terminal.buffer.getText().contains('unmarked'),
    );
    await tester.pump(vsync);
    expect(written, false);
    expect(term.terminal.buffer.getText(), contains('unmarked'));
    expect(receipts.length, 2);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('回看、滚动和布局尚未稳定时不提前消耗显示额度', (tester) async {
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    final term = await attach(tester);
    final scroll = term.scrollController!;
    Future<void> slow(int sequence) async {
      int? early;
      await event({
        'type': 'output',
        'data': 'more\r\n',
        sequenceKey: sequence,
      });
      Timer(Duration.zero, () => early = receipts.length);
      await tester.pump(vsync);
      expect(early, sequence - 1);
      expect(receipts.length, sequence);
    }

    await output('previous\r\n' * 150);
    await tester.pump(vsync);
    expect(scroll.position.maxScrollExtent, greaterThan(300));
    scroll.jumpTo(160);
    await tester.pump();
    await slow(1);
    expect(scroll.position.pixels, closeTo(160, .01));
    scroll.jumpTo(scroll.position.maxScrollExtent);
    await tester.pump();
    final drag = await tester.startGesture(tester.getCenter(view));
    await drag.moveBy(const Offset(0, 40));
    await drag.moveBy(const Offset(0, 40));
    expect(scroll.position.isScrollingNotifier.value, isTrue);
    await slow(2);
    await drag.up();
    await tester.pumpAndSettle();
    scroll.jumpTo(scroll.position.maxScrollExtent);
    await tester.pump();
    tester.view.viewInsets = const FakeViewPadding(bottom: 300);
    await tester.pump(vsync);
    await slow(3);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('只有本机后台显示超时才用新票据恢复，未确认输入、历史查询和焦点都不重放', (tester) async {
    final original = await attach(tester);
    final old = ticket;
    final previousWrite = Completer<void>();
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      if (call.method == 'write') await previousWrite.future;
      return null;
    });
    original.focusNode!.requestFocus();
    original.terminal.textInput('一次');
    await tester.pump(vsync);
    expect(writes, hasLength(1));
    pause(tester);
    await event({'type': 'output', 'data': 'x' * 16384, sequenceKey: 1});
    await event({'type': 'output', 'data': '\x1b[6n'});
    await event({'type': 'disconnected', 'displayPaused': true});
    expect(resumes, isEmpty);
    await resume(tester);
    final args = resumes.single.arguments;
    expect(args['local'], true);
    expect(args['id'], 'a');
    expect(args['previous'], old);
    expect(args['attachment'], isNot(old));
    ticket = args['attachment'] as String;
    await event({'type': 'output', 'attachment': old, 'data': '过期输出'});
    await event({
      'type': 'snapshot',
      'info': row,
      'screen': '后台末尾🌱\x1b[6n',
      'writable': true,
    });
    await tester.pump(vsync);
    final current = tester.widget<TerminalView>(view);
    expect(current.terminal.buffer.getText(), contains('后台末尾🌱'));
    expect(current.terminal.buffer.getText(), isNot(contains('过期输出')));
    expect(current.focusNode!.hasFocus, false);
    expect(current.readOnly, false);
    original.terminal.textInput('过期输入');
    previousWrite.completeError(PlatformException(code: 'late'));
    await tester.pump(vsync);
    expect(tester.widget<TerminalView>(view).readOnly, false);
    expect(writes, hasLength(1));
    expect(resumes, hasLength(1));
    expect(calls.where((c) => c.method == 'attach'), isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('本机普通断开和远端连接都只允许手动重连', (tester) async {
    for (final local in [true, false]) {
      await attach(tester, local: local);
      pause(tester);
      await event({'type': 'disconnected', if (!local) 'displayPaused': true});
      await resume(tester);
      expect(resumes, isEmpty);
      expect(find.textContaining('已断开'), findsOneWidget);
      expect(writes, isEmpty);
      await tester.pumpWidget(const SizedBox());
    }
  });

  testWidgets('断开通知迟于前台事件，只尝试一次并可接收已退出进程的最后快照', (tester) async {
    await attach(tester);
    pause(tester);
    await resume(tester);
    expect(resumes, isEmpty);
    await event({'type': 'disconnected', 'displayPaused': true});
    await event({'type': 'disconnected', 'displayPaused': true});
    await tester.pump(vsync);
    ticket = resumes.single.arguments['attachment'] as String;
    await event({
      'type': 'snapshot',
      'info': {...row, 'state': 'exited', 'exitCode': 0},
      'screen': '后台任务已结束',
      'writable': false,
    });
    await tester.pump(vsync);
    final current = tester.widget<TerminalView>(view);
    expect(current.readOnly, true);
    expect(current.terminal.buffer.getText(), contains('后台任务已结束'));
    pause(tester);
    await resume(tester);
    expect(resumes, hasLength(1));
    expect(writes, isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('用户已经切到别的标签，迟到的后台断开通知不能接管现有连接', (tester) async {
    await attach(tester);
    final old = ticket;
    pause(tester);
    await resume(tester);
    await tester.tap(find.text('logs'));
    await tester.pump(vsync);
    expect(ticket, isNot(old));
    await event({
      'type': 'snapshot',
      'info': {...row, 'title': 'logs', 'id': 'b'},
      'screen': '第二个终端',
      'writable': true,
    });
    await event({
      'type': 'disconnected',
      'displayPaused': true,
      'attachment': old,
    });
    await tester.pump(vsync);
    final current = tester.widget<TerminalView>(view);
    expect(current.readOnly, false);
    expect(current.terminal.buffer.getText(), contains('第二个终端'));
    expect(resumes, isEmpty);
    expect(calls.where((c) => c.method == 'attach'), hasLength(1));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('终端被其他页面遮挡时不跳转也不自动恢复', (tester) async {
    await attach(tester);
    await tester.tap(find.byTooltip('终端选项'));
    await tester.pumpAndSettle();
    pause(tester);
    await event({'type': 'disconnected', 'displayPaused': true});
    await resume(tester);
    expect(find.text('重命名'), findsOneWidget);
    expect(resumes, isEmpty);
    expect(calls.where((c) => c.method == 'attach'), isEmpty);
    await tester.tapAt(const Offset(10, 200));
    await tester.pumpAndSettle();
    expect(find.text('重连'), findsOneWidget);
    pause(tester);
    await resume(tester);
    expect(resumes, isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('恢复被宿主拒绝时保留原屏，只允许手动处理', (tester) async {
    await attach(tester);
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      if (call.method == 'resumeDisplay')
        throw PlatformException(code: 'stale');
      return null;
    });
    pause(tester);
    await event({'type': 'disconnected', 'displayPaused': true});
    await resume(tester);
    expect(resumes, hasLength(1));
    expect(tester.widget<TerminalView>(view).readOnly, true);
    expect(
      tester.widget<TerminalView>(view).terminal.buffer.getText(),
      contains('ready'),
    );
    pause(tester);
    await resume(tester);
    expect(resumes, hasLength(1));
    expect(calls.where((c) => c.method == 'attach'), isEmpty);
    expect(writes, isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('手机回到前台只恢复同一电脑、同一窗口的显示，不重发输入', (tester) async {
    final original = await attach(tester, local: false, sshScope: 'computer-a');
    final old = ticket;
    original.terminal.textInput('once');
    await tester.pump();
    expect(writes, hasLength(1));
    pause(tester);
    await event({
      'type': 'disconnected',
      'displayPaused': true,
      'sshScope': 'computer-b',
    });
    await event({'type': 'disconnected', 'displayPaused': true});
    expect(resumes, isEmpty);
    await resume(tester);
    final args = resumes.single.arguments;
    expect(args['sshScope'], 'computer-a');
    expect(args['previous'], old);
    expect(args['id'], 'a');
    expect(args['attachment'], isNot(old));
    ticket = args['attachment'] as String;
    await event({
      'type': 'snapshot',
      'info': row,
      'screen': 'current',
      'writable': true,
    });
    await event({'type': 'output', 'attachment': old, 'data': 'stale'});
    await tester.pump(vsync);
    final text = tester.widget<TerminalView>(view).terminal.buffer.getText();
    expect(text, contains('current'));
    expect(text, isNot(contains('stale')));
    expect(
      calls.where((c) => c.method == 'attach' || c.method == 'create'),
      isEmpty,
    );
    expect(writes, hasLength(1));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('电脑终端回执和输入都带原始连接标识，断开不自动重连', (tester) async {
    final term = await attach(tester, local: false, sshScope: 'computer-a');
    await event({
      'type': 'output',
      'page': 'other',
      'data': 'stale1',
      sequenceKey: 82,
    });
    await event({
      'type': 'output',
      'sshScope': 'computer-b',
      'data': 'stale2',
      sequenceKey: 83,
    });
    await event({'type': 'output', 'data': 'ssh-fixture', sequenceKey: 84});
    await tester.pump(vsync);
    await tester.pump(vsync);
    expect(receipts.single.arguments[sequenceKey], 84);
    term.terminal.textInput('q');
    await tester.pump();
    expect(writes.single.arguments['data'], 'q');
    await event({'type': 'disconnected', 'displayPaused': false});
    await tester.pump(vsync);
    await tester.pump(const Duration(seconds: 2));
    expect(
      calls.where((c) => c.method == 'resumeDisplay' || c.method == 'attach'),
      isEmpty,
    );
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump();
    expect(calls.last.method, 'dispose');
    for (final call in calls) {
      expect(call.arguments['sshScope'], 'computer-a');
      expect(call.arguments['local'], isNull);
    }
  });

  testWidgets('远端输出即使含同名字段也不发送本机消费回执', (tester) async {
    final widget = await attach(tester, local: false);
    await event({'type': 'output', 'data': 'remote', sequenceKey: 1});
    await tester.pump(vsync);
    expect(widget.terminal.buffer.getText(), contains('remote'));
    expect(receipts, isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('软键盘折返和日志滚动同时发生，不重建终端、不失焦、不发过渡尺寸', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(700, 500);
    final chat = ChatModel(dispatch: (_, _) async => null);
    final widget = await attach(tester, chat: chat);
    final original = tester.state(view);
    final terminal = widget.terminal;
    final focus = widget.focusNode!;
    focus.requestFocus();
    await tester.pump();
    final initial = terminal.viewHeight;
    final heights = <double>[];
    for (int i = 0; i <= 24; i++) {
      final step = i <= 12 ? i : 24 - i;
      chat.keyboardPixels.value = 27 * step;
      await output('$i\r\n' * 80);
      await tester.pump(vsync);
      heights.add(tester.getSize(view).height);
      expect(tester.state(view), same(original));
      expect(focus.hasFocus, isTrue);
      expect(terminal.viewHeight, initial);
      expect(sizes, isEmpty);
      expect(tester.takeException(), isNull);
    }
    await tester.pump(const Duration(milliseconds: 180));
    debugPrint(
      'DOUYA_TERMINAL keyboardFrames=${heights.length} resize=${sizes.length} focus=${focus.hasFocus} extentAfter=${widget.scrollController!.position.extentAfter}',
    );
    expect(heights.sublist(0, 12), heights.reversed.take(12).toList());
    for (int i = 1; i <= 12; i++)
      expect(heights[i], lessThanOrEqualTo(heights[i - 1] + .01));
    expect(widget.scrollController!.position.extentAfter, lessThan(1));
    expect(calls.where((c) => c.method == 'attach'), isEmpty);
    expect(sizes, isEmpty);
    await tester.pumpWidget(const SizedBox());
    chat.dispose();
  });
}
