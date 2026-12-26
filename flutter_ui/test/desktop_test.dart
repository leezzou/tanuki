// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  const channel = MethodChannel('douya/desktop');
  late List<MethodCall> requests;
  late Wire session;
  late Wire meta;
  late int version;
  late String? rejected;
  late ChatModel chat;
  late TestDefaultBinaryMessenger messenger;
  Wire frame([Wire delta = const {}]) => {
    'host': '测试电脑',
    'scope': 'window',
    'serial': ++version,
    'appearance': {'dark': false, 'customTheme': true},
    'programs': [],
    ...meta,
    ...delta,
  };
  setUp(() {
    chat = ChatModel();
    version = 0;
    rejected = null;
    requests = [];
    meta = {};
    session = {
      'agent': 'codex',
      'busy': false,
      'canCancel': false,
      'cwd': '/tmp/workspace',
      'mode': 'read-only',
      'model': 'fixture',
      'messages': [],
    };
    messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      requests.add(call);
      if (call.method == 'attach') return frame();
      if (call.method == rejected)
        throw PlatformException(code: 'desktop', message: '请先核对电脑状态');
      return null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    chat.dispose();
  });

  Future<void> mount(
    WidgetTester t, {
    bool opened = false,
    Size size = const Size(390, 800),
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    addTearDown(() {
      t.view.resetPhysicalSize();
      t.view.resetDevicePixelRatio();
    });
    if (opened) meta['chat'] = session;
    await t.pumpWidget(
      DouyaApp(
        chat: chat,
        startPage: DesktopPage(chat: chat),
      ),
    );
    // 等一轮握手和布局；正在运行的会话会持续显示进度。
    await t.pump();
    await t.pump(const Duration(milliseconds: 250));
  }

  Future<void> emit(WidgetTester t, Wire state) async {
    await messenger.handlePlatformMessage(
      channel.name,
      channel.codec.encodeMethodCall(MethodCall('state', state)),
      (_) {},
    );
    await t.pump();
    await t.pump(const Duration(milliseconds: 210));
  }

  testWidgets('同名电脑的短指纹在选择、对话和断线时均可核对', (t) async {
    meta['hostMark'] = '4bec7219';
    await mount(t, size: const Size(320, 480));
    expect(find.text('已连接电脑 · 4bec7219'), findsOneWidget);
    await emit(t, frame({'chat': session}));
    expect(find.text('4bec7219 · 测试电脑 · fixture · 只读'), findsOneWidget);
    await emit(t, frame({'chat': session, 'offline': true}));
    expect(find.text('连接已断开 · 4bec7219'), findsOneWidget);
    expect(requests.length, 1);
  });

  for (final offline in [false, true]) {
    testWidgets('离开前提示草稿丢失，取消可保留原文，断线 $offline', (t) async {
      await mount(t, opened: true, size: const Size(320, 520));
      await t.enterText(find.byType(TextField), '未确认草稿');
      if (offline) await emit(t, frame({'chat': session, 'offline': true}));
      await t.tap(find.byTooltip('断开连接'));
      await t.pumpAndSettle();
      expect(find.textContaining('离开后草稿会丢失'), findsOneWidget);
      if (offline) expect(find.text('结束并返回'), findsNothing);
      await t.tap(find.text('取消'));
      await t.pumpAndSettle();
      expect(find.text('未确认草稿'), findsOneWidget);
      expect(requests.length, 1);
      await t.tap(find.byTooltip('断开连接'));
      await t.pumpAndSettle();
      await t.tap(find.text(offline ? '放弃草稿' : '断开'));
      await t.pumpAndSettle();
      expect(requests.length, 2);
      expect(requests.last.method, 'disconnect');
      expect(requests.last.arguments, {'scope': 'window'});
    });
  }

  testWidgets('空草稿断线直接返回，关闭有草稿的会话仍需确认', (t) async {
    await mount(t, opened: true);
    await t.enterText(find.byType(TextField), '保留原文');
    await t.tap(find.byTooltip('结束会话'));
    await t.pumpAndSettle();
    expect(find.textContaining('离开后草稿会丢失'), findsOneWidget);
    await t.tap(find.text('取消'));
    await t.pumpAndSettle();
    expect(find.text('保留原文'), findsOneWidget);
    await t.enterText(find.byType(TextField), '');
    await emit(t, frame({'chat': session, 'offline': true}));
    await t.tap(find.byTooltip('断开连接'));
    await t.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(requests.length, 2);
    expect(requests.last.method, 'disconnect');
  });

  testWidgets('连接不启动程序，明确选择目录后才创建一次', (t) async {
    await mount(t);
    expect(requests.map((e) => e.method), ['attach']);
    expect(find.text('选择电脑助手'), findsOneWidget);
    expect(find.text('开始对话'), findsNothing);
    await t.tap(find.text('Codex'));
    await t.pumpAndSettle();
    await t.enterText(find.byType(TextField), '/tmp/workspace');
    await t.tap(find.text('开始对话'));
    await t.pumpAndSettle();
    expect(requests.length, 2);
    expect(requests.last.method, 'open');
    expect(requests.last.arguments, {
      'agent': 'codex',
      'cwd': '/tmp/workspace',
      'scope': 'window',
    });
    await emit(t, frame({'chat': session}));
    expect(find.text('给 Codex 发消息'), findsOneWidget);
    expect(find.text('DSH'), findsNothing);
  });
  testWidgets('完整检测需点击，远端程序或认证缺失不会自动换助手', (t) async {
    await mount(t);
    await t.tap(find.text('检测程序'));
    await t.pump();
    expect(requests.last.method, 'probe');
    await emit(
      t,
      frame({
        'programs': [
          {
            'id': 'codex',
            'state': 'READY',
            'auth': 'MISSING',
            'version': '0.32.0',
          },
          {'id': 'claude', 'state': 'NEEDS_COMPONENT', 'auth': 'UNKNOWN'},
        ],
      }),
    );
    expect(find.textContaining('在电脑上登录'), findsOneWidget);
    expect(find.textContaining('补齐组件'), findsOneWidget);
    expect(requests.length, 2);
    await t.tap(find.text('DSH'));
    await t.pumpAndSettle();
    expect(find.byType(TextField), findsNothing);
    await t.tap(find.text('打开 DSH'));
    await t.pumpAndSettle();
    expect(requests.last.arguments, {
      'agent': 'dsh',
      'cwd': '',
      'scope': 'window',
    });
  });
  testWidgets('配对桌面只列电脑能力，优先已授权程序，旧选择在检测后失效', (t) async {
    await mount(t);
    expect(find.text('使用电脑上的账号和额度'), findsOneWidget);
    expect(find.text('打开电脑终端'), findsNothing);
    expect(find.text('填写 API Key'), findsNothing);
    await t.tap(find.text('Codex'));
    await t.pumpAndSettle();
    final old = t
        .widget<FilledButton>(
          find.ancestor(
            of: find.text('开始对话'),
            matching: find.byType(FilledButton),
          ),
        )
        .onPressed!;
    await emit(
      t,
      frame({
        'programs': [
          {'id': 'codex', 'state': 'READY', 'auth': 'MISSING'},
          {'id': 'claude', 'state': 'READY', 'auth': 'DETECTED'},
        ],
      }),
    );
    expect(
      t.getTopLeft(find.text('Claude Code')).dy,
      lessThan(t.getTopLeft(find.text('Codex')).dy),
    );
    await t.tap(find.text('Codex'));
    old();
    await t.pumpAndSettle();
    expect(find.text('开始对话'), findsNothing);
    expect(requests.map((e) => e.method), ['attach']);
    await t.tap(find.text('Claude Code'));
    await t.pumpAndSettle();
    await t.tap(find.text('开始对话'));
    await t.pumpAndSettle();
    expect(requests.last.arguments, {
      'scope': 'window',
      'agent': 'claude',
      'cwd': '~',
    });
  });

  testWidgets('桌面检测缺组件和授权未知时仅提示，更新检测结果后可主动选择', (t) async {
    await mount(t);
    await emit(
      t,
      frame({
        'programs': [
          {'id': 'claude', 'state': 'NEEDS_COMPONENT', 'auth': 'UNKNOWN'},
          {'id': 'codex', 'state': 'READY', 'auth': 'UNKNOWN'},
        ],
      }),
    );
    for (final name in ['Codex', 'Claude Code']) {
      await t.tap(find.text(name));
      await t.pumpAndSettle();
      expect(find.text('开始对话'), findsNothing);
    }
    await t.tap(find.text('检测程序'));
    await t.pumpAndSettle();
    await emit(
      t,
      frame({
        'programs': [
          {'id': 'claude', 'state': 'READY', 'auth': 'DETECTED'},
          {'id': 'codex', 'state': 'NOT_INSTALLED', 'auth': 'UNKNOWN'},
        ],
      }),
    );
    expect(find.text('开始对话'), findsNothing);
    await t.tap(find.text('Claude Code'));
    await t.pumpAndSettle();
    expect(find.text('开始对话'), findsOneWidget);
    expect(requests.map((e) => e.method), ['attach', 'probe']);
  });

  testWidgets('配对电脑断线后旧按钮不能再创建会话', (t) async {
    await mount(t);
    await t.tap(find.text('Codex'));
    await t.pumpAndSettle();
    final start = t
        .widget<FilledButton>(
          find.ancestor(
            of: find.text('开始对话'),
            matching: find.byType(FilledButton),
          ),
        )
        .onPressed!;
    await emit(t, frame({'offline': true}));
    start();
    await t.pumpAndSettle();
    expect(requests.map((e) => e.method), ['attach']);
    expect(find.text('开始对话'), findsNothing);
  });

  testWidgets('按原文发送，未确认不清草稿，不自动重试', (t) async {
    rejected = 'send';
    await mount(t, opened: true);
    await t.enterText(find.byType(TextField), '  只读检查  ');
    await t.pump();
    await t.tap(find.byTooltip('发送'));
    await t.pumpAndSettle();
    expect(requests.last.arguments, {'scope': 'window', 'text': '  只读检查  '});
    expect(find.text('请先核对电脑状态'), findsOneWidget);
    expect(find.text('  只读检查  '), findsOneWidget);
    expect(requests.length, 2);
    rejected = null;
    await t.tap(find.byTooltip('发送'));
    await t.pumpAndSettle();
    expect(find.text('  只读检查  '), findsNothing);
  });
  testWidgets('过期帧无法替换授权对象，允许只回传当前票据', (t) async {
    final request = {
      'tool': 'Read',
      'detail': '/tmp/workspace/demo.kt',
      'canAllow': true,
      'ticket': 'right-now',
    };
    session.addAll({
      'agent': 'claude',
      'mode': 'default',
      'busy': true,
      'canCancel': true,
      'cancelTicket': 'stop',
      'messages': [
        {'user': true, 'text': '帮我检查'},
      ],
      'pending': request,
    });
    await mount(t, opened: true);
    expect(find.text('允许一次'), findsOneWidget);
    expect(find.text('/tmp/workspace/demo.kt'), findsOneWidget);
    await emit(t, frame({'scope': 'old', 'offline': true}));
    await emit(t, frame({'serial': 0, 'offline': true}));
    await t.tap(find.text('允许一次'));
    await t.pump();
    expect(requests.last.method, 'answer');
    expect(requests.last.arguments, {
      'scope': 'window',
      'ticket': 'right-now',
      'allowOnce': true,
    });
    await emit(
      t,
      frame({
        'chat': {...session, 'pending': null},
      }),
    );
    await t.tap(find.byTooltip('停止生成'));
    await t.pump();
    expect(requests.last.method, 'cancel');
    expect(requests.last.arguments, {'scope': 'window', 'ticket': 'stop'});
  });
  testWidgets('没有权限时只显示拒绝，不能确认未知操作', (t) async {
    session.addAll({
      'agent': 'claude',
      'mode': 'plan',
      'busy': true,
      'canCancel': true,
      'cancelTicket': 'cancel',
      'messages': [
        {'user': true, 'text': '问题'},
      ],
      'pending': {'ticket': 'blocked', 'tool': '未知', 'canAllow': false},
    });
    await mount(t, opened: true, size: const Size(320, 480));
    expect(find.text('允许一次'), findsNothing);
    await t.tap(find.text('拒绝'));
    await t.pump();
    expect(requests.last.arguments, {
      'scope': 'window',
      'ticket': 'blocked',
      'allowOnce': false,
    });
  });
  testWidgets('断开保留已显示的回复，重连不重发输入', (t) async {
    session['messages'] = [
      {'user': true, 'text': '问题'},
      {'user': false, 'text': '操作结果'},
    ];
    await mount(t, opened: true);
    await emit(
      t,
      frame({
        'offline': true,
        'notice': '连接已断开',
        'chat': {...session, 'closed': true},
      }),
    );
    expect(find.byType(TextField), findsNothing);
    expect(find.text('问题'), findsOneWidget);
    await t.tap(find.text('重新连接'));
    await t.pumpAndSettle();
    expect(requests.last.method, 'retry');
    expect(requests.length, 2);
  });
  testWidgets('断网显示可复制的草稿，重连只把原文留给宿主核对', (t) async {
    await mount(t, opened: true);
    await t.enterText(find.byType(TextField), '  临时内容  ');
    await emit(
      t,
      frame({
        'offline': true,
        'chat': {...session, 'closed': true},
      }),
    );
    expect(find.text('  临时内容  '), findsOneWidget);
    expect(find.byTooltip('发送'), findsNothing);
    await t.tap(find.text('重新连接'));
    await t.pumpAndSettle();
    expect(requests.last.method, 'retry');
    expect(requests.last.arguments, {'scope': 'window', 'draft': '  临时内容  '});
    expect(requests.length, 2);
  });
  for (final retyped in [false, true]) {
    testWidgets('重连只核对未修改的上次发送，重新编辑同样文字 $retyped', (t) async {
      await mount(t, opened: true);
      rejected = 'send';
      await t.enterText(find.byType(TextField), '同一条');
      await t.pump();
      await t.tap(find.byTooltip('发送'));
      await t.pumpAndSettle();
      if (retyped) {
        await t.enterText(find.byType(TextField), '编辑');
        await t.enterText(find.byType(TextField), '同一条');
      }
      await emit(
        t,
        frame({
          'offline': true,
          'chat': {...session, 'closed': true},
        }),
      );
      await t.tap(find.text('重新连接'));
      await t.pumpAndSettle();
      expect(requests.last.method, 'retry');
      expect(requests.last.arguments, {
        'scope': 'window',
        'draft': '同一条',
        if (!retyped) 'unconfirmed': true,
      });
      expect(requests.length, 3);
    });
  }
  testWidgets('只在已恢复的会话填入一次草稿，更新不覆盖输入也不重发', (t) async {
    await mount(t);
    await emit(t, frame({'restoredDraft': '没有会话时不填'}));
    await emit(
      t,
      frame({'scope': 'expired', 'chat': session, 'restoredDraft': '其他配对'}),
    );
    await emit(t, frame({'chat': session, 'restoredDraft': '仅恢复一次'}));
    expect(find.text('仅恢复一次'), findsOneWidget);
    await t.enterText(find.byType(TextField), '继续编辑');
    await emit(t, frame({'chat': session, 'restoredDraft': '旧稿'}));
    expect(find.text('继续编辑'), findsOneWidget);
    expect(requests.length, 1);
  });
  testWidgets('电脑返回已创建的会话后关闭过期的新建表单', (t) async {
    await mount(t);
    await t.tap(find.text('Codex'));
    await t.pumpAndSettle();
    expect(find.text('开始对话'), findsOneWidget);
    await emit(
      t,
      frame({
        'previous': {'agent': 'codex', 'cwd': '/tmp/workspace'},
      }),
    );
    await t.pumpAndSettle();
    expect(find.text('继续上次会话'), findsOneWidget);
    expect(find.text('开始对话'), findsNothing);
    expect(find.byType(TextField), findsNothing);
    expect(requests.length, 1);
  });
  testWidgets('只显示已核对的会话摘要，点击继续不新建程序且不重发', (t) async {
    meta['previous'] = {'agent': 'claude', 'cwd': '/tmp/workspace'};
    await mount(t);
    expect(find.text('上次的 Claude Code 会话'), findsOneWidget);
    expect(find.text('Codex'), findsNothing);
    expect(find.text('开始对话'), findsNothing);
    expect(requests.length, 1);
    await t.tap(find.text('继续上次会话'));
    await t.pumpAndSettle();
    expect(requests.last.method, 'resume');
    expect(requests.last.arguments, {'scope': 'window'});
    await emit(
      t,
      frame({
        'chat': {...session, 'agent': 'claude'},
        'previous': null,
      }),
    );
    expect(find.text('给 Claude Code 发消息'), findsOneWidget);
    expect(requests.length, 2);
  });
  testWidgets('移除会话引用需二次确认，与解除配对和关闭任务相互独立', (t) async {
    meta['previous'] = {'agent': 'codex', 'cwd': '/tmp/workspace'};
    await mount(t);
    await t.tap(find.byTooltip('移除本机记录'));
    await t.pumpAndSettle();
    await t.tap(find.text('取消'));
    await t.pumpAndSettle();
    expect(requests.length, 1);
    await t.tap(find.byTooltip('移除本机记录'));
    await t.pumpAndSettle();
    await t.tap(find.text('移除'));
    await t.pumpAndSettle();
    expect(requests.last.method, 'forget');
    await emit(t, frame({'previous': null}));
    expect(find.text('Codex'), findsOneWidget);
    expect(requests.length, 2);
  });
  testWidgets('取消结果未确认不能再发，仍可主动结束空闲的会话', (t) async {
    await mount(t, opened: true);
    await t.enterText(find.byType(TextField), '仍未发送的草稿');
    await emit(
      t,
      frame({
        'chat': {...session, 'sendBlocked': true, 'notice': '电脑未确认停止'},
      }),
    );
    expect(find.text('电脑未确认停止'), findsOneWidget);
    expect(
      t
          .widget<IconButton>(
            find.ancestor(
              of: find.byTooltip('发送'),
              matching: find.byType(IconButton),
            ),
          )
          .onPressed,
      isNull,
    );
    expect(
      t
          .widget<IconButton>(
            find.ancestor(
              of: find.byTooltip('结束会话'),
              matching: find.byType(IconButton),
            ),
          )
          .onPressed,
      isNotNull,
    );
    expect(requests.length, 1);
  });
  testWidgets('在下一轮仍区分电脑返回的中断正文和完整回复', (t) async {
    await mount(t, opened: true);
    await emit(
      t,
      frame({
        'chat': {
          ...session,
          'messages': [
            {'user': false, 'text': '只答半句', 'interrupted': true},
            {'user': true, 'text': '第二个问题'},
            {'user': false, 'text': '已完成'},
          ],
        },
      }),
    );
    await t.pumpAndSettle();
    expect(find.text('回复未完成'), findsOneWidget);
    expect(find.text('只答半句', findRichText: true), findsWidgets);
    expect(
      t.getTopLeft(find.text('回复未完成')).dy,
      lessThan(t.getTopLeft(find.text('第二个问题')).dy),
    );
  });

  testWidgets('空闲时可明确结束并返回，忙碌时只能断开', (t) async {
    await mount(t, opened: true);
    await t.tap(find.byTooltip('断开连接'));
    await t.pumpAndSettle();
    expect(find.text('结束并返回'), findsOneWidget);
    await t.tap(find.text('取消'));
    await t.pumpAndSettle();
    await emit(
      t,
      frame({
        'chat': {
          ...session,
          'busy': true,
          'messages': [
            {'user': true, 'text': '问题'},
            {'user': false, 'text': '...'},
          ],
        },
      }),
    );
    await t.tap(find.byTooltip('断开连接'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 420));
    expect(find.text('结束并返回'), findsNothing);
    expect(find.text('断开'), findsOneWidget);
    expect(requests.length, 1);
  });

  for (final end in [true, false]) {
    testWidgets(end ? '结束会话需要单独确认' : '断开连接不会等同于结束会话', (t) async {
      await mount(t, opened: true);
      final title = end ? '结束会话' : '断开连接';
      await t.tap(find.byTooltip(title));
      await t.pumpAndSettle();
      await t.tap(find.text('取消'));
      await t.pumpAndSettle();
      expect(requests.length, 1);
      await t.tap(find.byTooltip(title));
      await t.pumpAndSettle();
      await t.tap(find.text(end ? '结束会话' : '断开'));
      await t.pumpAndSettle();
      expect(requests.length, 2);
      expect(requests.last.method, end ? 'finish' : 'disconnect');
      expect(requests.last.arguments, {'scope': 'window'});
    });
  }
}
