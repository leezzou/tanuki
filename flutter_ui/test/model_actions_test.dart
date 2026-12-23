// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  const account = '登录 / API Key';
  const picker = '切换模型';
  const name = 'example/specialized-long-provider-name/preview-model';
  const warning = '尚未设置可用的模型，请先添加渠道';
  const sizes = [
    Size(320, 640),
    Size(390, 760),
    Size(240, 180),
    Size(320, 142),
    Size(920, 150),
  ];
  late ChatModel chat;
  final calls = <String>[];
  final writes = <Wire>[];

  Future<void> mount(
    WidgetTester tester,
    Wire values, {
    bool hasProfiles = false,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = sizes.first;
    addTearDown(tester.view.reset);
    calls.clear();
    writes.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
        if (method == 'hubAccountState' || method == 'hubAccountCancel') {
          return {'status': 'ready'};
        }
        if (method == 'hubAccountStart') return {'status': 'pending'};
        if (method == 'hubSavedModels') return ['local/demo', 'local/second'];
        if (method == 'hubProfiles') {
          return {
            'profiles': [
              if (hasProfiles) ...[
                {
                  'id': 'channel-one',
                  'provider': 'openai',
                  'model': 'local/demo',
                  'name': '本地渠道',
                  'hasKey': true,
                },
                {
                  'id': 'channel-two',
                  'provider': 'google',
                  'model': 'google/demo',
                  'name': '另一渠道',
                  'hasKey': true,
                },
              ],
            ],
            'compatible': {
              'openai': ['CODEX'],
              'google': ['GEMINI'],
            },
            'defaults': {},
          };
        }
        if (method == 'hubCatalog') {
          return [
            {
              'provider': 'demo',
              'model': 'demo/fast',
              'name': '快速模型',
              'label': '测试主机',
            },
          ];
        }
        if ([
          'hubSave',
          'hubApplyDsh',
          'hubSelectModel',
          'hubSelectCli',
          'hubBindAgent',
        ].contains(method)) {
          writes.add(args);
        }
        return null;
      },
    );
    chat.apply(values);
    await tester.pumpWidget(DouyaApp(chat: chat));
  }

  Future<void> tap(WidgetTester tester, String text) async {
    final target = find.text(text).first;
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> check(WidgetTester tester, String model) async {
    for (final size in sizes) {
      tester.view.physicalSize = size;
      await tester.pump();
      expect(tester.takeException(), isNull);
      expect(find.text(account).hitTestable(), findsOneWidget);
      expect(find.text(model).hitTestable(), findsOneWidget);
    }
    tester.view.physicalSize = sizes.first;
    await tester.pump();
  }

  testWidgets('未安装环境时，标题下直接进入登录与密钥页和模型选择页', (tester) async {
    await mount(tester, {'installed': false, 'online': false, 'id': ''});
    await check(tester, picker);
    expect(
      tester.getBottomLeft(find.text(account)).dy,
      lessThan(tester.getTopLeft(find.byType(Conversation)).dy),
    );
    await tester.tap(find.text(account));
    await tester.pumpAndSettle();
    expect(find.text('填写 API Key'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    await tester.tap(find.text(picker));
    await tester.pumpAndSettle();
    expect(find.byTooltip('刷新模型'), findsOneWidget);
    expect(calls, ['hubProfiles', 'hubProfiles']);
  });

  testWidgets('本机 DeepSeek 登录仅在用户点击后开始，允许取消等待', (tester) async {
    await mount(tester, {'id': 'demo', 'online': true});
    await tap(tester, account);
    expect(calls, contains('hubAccountState'));
    expect(calls, isNot(contains('hubAccountStart')));
    await tap(tester, '登录 DeepSeek');
    expect(calls.last, 'hubAccountStart');
    expect(find.text('等待浏览器授权，点此取消'), findsOneWidget);
    await tap(tester, '登录 DeepSeek');
    expect(calls.last, 'hubAccountCancel');
    expect(find.text('等待浏览器授权，点此取消'), findsNothing);
  });

  testWidgets('Codex 登录先检测内置命令，明确点击后才进行授权', (tester) async {
    await mount(tester, {'id': 'demo', 'agentReady': true});
    await tap(tester, account);
    await tap(tester, '登录 ChatGPT / Codex');
    expect(calls.last, 'checkAgent');
    expect(calls, isNot(contains('loginCodex')));
    chat.apply({
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    await tester.pumpAndSettle();
    await tap(tester, '用 ChatGPT 登录');
    expect(calls.last, 'loginCodex');
  });

  testWidgets('已有会话的模型入口跟随输入框，长名称、提示和键盘缩放不遮住操作', (tester) async {
    await mount(tester, {
      'id': 'a',
      'online': true,
      'currentModel': name,
      'modelIssue': warning,
      'draft': '草稿\n第二行\n第三行\n第四行\n第五行',
    });
    expect(
      tester.getBottomLeft(find.text(account)).dy,
      lessThan(tester.getTopLeft(find.byType(Composer)).dy),
    );
    expect(
      tester.getTopLeft(find.text(account)).dy,
      greaterThanOrEqualTo(tester.getBottomLeft(find.byType(Conversation)).dy),
    );
    expect(find.text(warning), findsOneWidget);
    await tester.tap(find.byType(TextField));
    await tester.pump();
    final focus = FocusManager.instance.primaryFocus;
    await check(tester, name);
    expect(FocusManager.instance.primaryFocus, same(focus));
    await tester.tap(find.text(name));
    await tester.pumpAndSettle();
    expect(calls, contains('hubCatalog'));
    await tester.pageBack();
    await tester.pumpAndSettle();
    chat.apply({
      'id': 'cli',
      'online': true,
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    });
    await tester.pumpAndSettle();
    await check(tester, picker);
    await tester.tap(find.text(picker));
    await tester.pumpAndSettle();
    expect(find.text('使用 CLI 自带设置'), findsOneWidget);
  });

  testWidgets('首次欢迎和准备就绪都直显两个操作名', (tester) async {
    await mount(tester, {'needsGuide': true, 'currentModel': name});
    expect(find.text('欢迎使用豆芽'), findsOneWidget);
    await check(tester, picker);
    chat.apply({'guideStep': 'ENVIRONMENT', 'online': true});
    await tester.pumpAndSettle();
    expect(find.text('选择你的助手'), findsOneWidget);
    await check(tester, picker);
    await tester.tap(find.text(account));
    await tester.pumpAndSettle();
    expect(find.text('填写 API Key'), findsOneWidget);
  });

  testWidgets('从当前模型切换到主机模型时按会话发送供应商和模型 ID', (tester) async {
    await mount(tester, {
      'id': 's1',
      'online': true,
      'currentModel': 'demo/basic',
    });
    await tap(tester, 'demo/basic');
    await tap(tester, '快速模型');
    expect(calls, ['hubProfiles', 'hubCatalog', 'hubSelectModel']);
    expect(writes.single, {
      'id': 's1',
      'provider': 'demo',
      'model': 'demo/fast',
    });
    expect(find.byType(Composer), findsOneWidget);
  });

  testWidgets('未启动 DSH 可预选已保存的渠道，只有确认后才提交', (tester) async {
    await mount(tester, {'id': '', 'online': false}, hasProfiles: true);
    await tap(tester, picker);
    await tap(tester, 'local/demo');
    expect(writes, isEmpty);
    await tap(tester, '确认切换');
    expect(calls, ['hubProfiles', 'hubApplyDsh']);
    expect(writes.single, {'id': '', 'profileId': 'channel-one'});
  });

  testWidgets('CLI 仅显示适配的渠道，取消后不写入，确认切换传入会话和渠道 ID', (tester) async {
    await mount(tester, {
      'id': 'cli1',
      'online': true,
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    }, hasProfiles: true);
    await tap(tester, picker);
    expect(find.text('google/demo'), findsNothing);
    await tap(tester, 'local/demo');
    await tap(tester, '取消');
    expect(writes, isEmpty);
    await tap(tester, 'local/demo');
    await tap(tester, '确认切换');
    expect(calls, ['hubProfiles', 'hubSelectCli']);
    expect(writes.single, {'id': 'cli1', 'profileId': 'channel-one'});
    expect(find.byType(Composer), findsOneWidget);
  });

  testWidgets('复用已保存凭据只给当前 CLI 选择另一个模型', (tester) async {
    await mount(tester, {
      'id': 'cli1',
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    }, hasProfiles: true);
    await tap(tester, picker);
    await tap(tester, '获取更多模型');
    await tap(tester, 'local/second');
    expect(writes, isEmpty);
    await tap(tester, '确认切换');
    expect(calls, ['hubProfiles', 'hubSavedModels', 'hubSelectCli']);
    expect(writes.single, {
      'id': 'cli1',
      'profileId': 'channel-one',
      'model': 'local/second',
    });
  });

  testWidgets('在账号页按 Agent 配置不需要启动对话，也不重填凭据', (tester) async {
    await mount(tester, {'id': '', 'online': false}, hasProfiles: true);
    await tap(tester, account);
    await tap(tester, '按 Agent');
    await tap(tester, 'Codex');
    await tap(tester, '选模型');
    await tap(tester, 'local/second');
    expect(writes.single, {
      'id': '',
      'program': 'CODEX',
      'profileId': 'channel-one',
      'model': 'local/second',
    });
  });

  for (final enabled in [true, false]) {
    testWidgets('首次填写 API Key 和模型，保存时提交用于本机 DSH 的开关值 $enabled', (tester) async {
      await mount(tester, {'id': '', 'online': false, 'needsGuide': true});
      await tap(tester, account);
      await tap(tester, '填写 API Key');
      for (final (label, value) in [
        ('API Key', 'fake-for-widget-test'),
        ('模型 ID', 'example/model'),
      ]) {
        final input = find.byWidgetPredicate(
          (w) => w is TextField && w.decoration?.labelText == label,
        );
        await tester.ensureVisible(input);
        await tester.enterText(input, value);
        await tester.pumpAndSettle();
      }
      if (!enabled) await tap(tester, '用于本机 DSH');
      await tap(tester, enabled ? '保存并使用' : '保存');
      expect(calls, ['hubProfiles', 'hubSave', 'hubProfiles']);
      final write = writes.single;
      expect(write['useDsh'], enabled);
      expect(write['profile']['model'], 'example/model');
      expect(write['profile']['apiKey'], 'fake-for-widget-test');
    });
  }
}
