import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<Wire> profiles;
  late List<(String, Wire)> calls;
  late List<(String, bool)> notices;
  TestWidgetsFlutterBinding.ensureInitialized();
  const compatible = ['CODEX', 'CLAUDE', 'ANTIGRAVITY', 'CUSTOM', 'DSH'];
  Wire owner({bool key = false, Wire overrides = const {}}) => {
    'id': key ? 'saved-key' : 'saved-login',
    'revision': 'route-1',
    'editRevision': 'entry-2',
    'name': key ? '研发用量' : '个人账号',
    'provider': key ? 'deepseek' : 'deepseek-login',
    'account': !key,
    'hasKey': key,
    'signedIn': !key,
    'enabled': true,
    'available': true,
    'shared': true,
    'models': ['model-fast', 'model-pro'],
    'model': 'model-fast',
    'modelNames': {'model-fast': '轻量模型', 'model-pro': '推理模型'},
    'agents': <String>[],
    'visible': <String>[],
    ...overrides,
  };

  Future<void> tap(WidgetTester t, String label) async {
    final node = find.text(label).last;
    expect(find.text(label), findsWidgets);
    await t.ensureVisible(node);
    await t.pumpAndSettle();
    await t.tap(node);
    await t.pumpAndSettle();
  }

  Future<void> mount(
    WidgetTester t,
    List<Wire> rows, {
    Future<void> Function(Wire)? submit,
    bool login = false,
    Wire state = const {},
    double scale = 1,
  }) async {
    t.view.physicalSize = const Size(320, 576);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.reset);
    calls = [];
    profiles = rows;
    notices = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubProfiles') {
          return {
            'profiles': profiles,
            'accessClients': [...compatible, 'PI'],
            'compatible': {
              'deepseek-login': compatible,
              'deepseek': compatible,
            },
          };
        }
        if (method == 'hubGrantModel') {
          await submit?.call(args);
          return null;
        }
        throw StateError('不应调用 $method');
      },
    );
    final subscription = chat.confirmations.listen(notices.add);
    addTearDown(subscription.cancel);
    chat.apply({
      'id': '',
      'agentScope': 'local',
      'online': false,
      'channelRevision': 1,
      ...state,
    });
    await t.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        builder: (ctx, child) => MediaQuery.withClampedTextScaling(
          minScaleFactor: scale,
          maxScaleFactor: scale,
          child: child!,
        ),
        home: Scaffold(
          body: Builder(
            builder: (ctx) => TextButton(
              onPressed: () => showAccounts(ctx, chat),
              child: const Text('打开账号'),
            ),
          ),
        ),
      ),
    );
    await tap(t, '打开账号');
    if (login) await tap(t, '账号登录');
  }

  testWidgets('不装环境和助手，登录页确认后只分配所选模型，再用同一渠道给另一助手', (t) async {
    await mount(
      t,
      [owner()],
      login: true,
      submit: (args) async {
        final previous = profiles.first;
        final granted = [...(previous['agents'] as List), args['program']];
        profiles = [
          {
            ...previous,
            'agents': granted,
            'visible': granted,
            'editRevision': 'after-first',
          },
        ];
      },
    );
    expect(find.text('测试'), findsOneWidget);
    await tap(t, '分配给助手');
    expect(find.text('Claude Code'), findsOneWidget);
    for (final blocked in ['Antigravity', '自定义 CLI', 'DSH', 'Pi']) {
      expect(find.text(blocked), findsNothing);
    }
    await tap(t, 'Codex');
    await tap(t, '推理模型');
    expect(find.textContaining('仅开放所选模型'), findsOneWidget);
    expect(find.textContaining('额度'), findsWidgets);
    expect(find.textContaining('新对话'), findsWidgets);
    expect(find.textContaining('model-pro'), findsOneWidget);
    expect(calls.map((c) => c.$1), ['hubProfiles']);
    await tap(t, '确认分配');
    expect(calls.map((c) => c.$1), [
      'hubProfiles',
      'hubGrantModel',
      'hubProfiles',
    ]);
    expect(calls[1].$2, {
      'id': '',
      'scope': 'local',
      'profileId': 'saved-login',
      'revision': 'route-1',
      'editRevision': 'entry-2',
      'previousId': '',
      'previousEditRevision': '',
      'confirmed': true,
      'program': 'CODEX',
      'model': 'model-pro',
    });
    expect(notices.last.$1, contains('Codex'));
    expect(notices.last.$2, isTrue);
    await tap(t, '按渠道');
    await tap(t, '分配给助手');
    await tap(t, 'Claude Code');
    await tap(t, '轻量模型');
    await tap(t, '确认分配');
    expect(calls[3].$2, {
      ...calls[1].$2,
      'program': 'CLAUDE',
      'model': 'model-fast',
      'editRevision': 'after-first',
    });
    expect(calls.map((c) => c.$1), [
      'hubProfiles',
      'hubGrantModel',
      'hubProfiles',
      'hubGrantModel',
      'hubProfiles',
    ]);
    expect(notices.last.$1, contains('Claude Code'));
  });

  testWidgets('可见密钥只列已开放模型，替换旧渠道需确认且不暴露隐藏旧渠道，取消不提交', (t) async {
    await mount(
      t,
      [
        owner(
          key: true,
          overrides: {
            'visible': ['CODEX'],
            'modelAccess': {
              'CODEX': ['model-pro'],
            },
          },
        ),
        owner(
          overrides: {
            'name': '已隐藏的账号',
            'agents': ['CODEX'],
            'enabled': false,
            'editRevision': 'old-default',
          },
        ),
      ],
      state: {'id': 'existing-conversation', 'cli': true, 'program': 'CODEX'},
      scale: 1.35,
    );
    await tap(t, '分配给助手');
    await tap(t, 'Codex');
    expect(find.text('轻量模型'), findsNothing);
    await tap(t, '推理模型');
    expect(find.textContaining('替换'), findsWidgets);
    // 本人渠道列表保留旧账号。确认弹窗只说明替换行为，不复述受限身份。
    expect(
      find.descendant(
        of: find.byType(AlertDialog),
        matching: find.textContaining('已隐藏的账号'),
      ),
      findsNothing,
    );
    expect(find.textContaining('仅开放所选模型'), findsNothing);
    await tap(t, '取消');
    expect(calls.map((e) => e.$1), ['hubProfiles']);
    await tap(t, '分配给助手');
    await tap(t, 'Codex');
    await tap(t, '推理模型');
    await tap(t, '确认分配');
    expect(calls[1].$2, {
      'id': 'existing-conversation',
      'scope': 'local',
      'profileId': 'saved-key',
      'revision': 'route-1',
      'editRevision': 'entry-2',
      'model': 'model-pro',
      'program': 'CODEX',
      'previousId': 'saved-login',
      'previousEditRevision': 'old-default',
      'confirmed': true,
    });
    expect(t.takeException(), isNull);
  });

  testWidgets('已有同一渠道也传原版本，保存期间不能重复分配，失败不宣称成功', (t) async {
    final gate = Completer<void>();
    await mount(t, [
      owner(
        overrides: {
          'agents': ['CLAUDE'],
          'visible': ['CLAUDE'],
        },
      ),
    ], submit: (_) => gate.future);
    await tap(t, '分配给助手');
    await tap(t, 'Claude Code');
    await tap(t, '推理模型');
    final confirm = find.text('确认分配');
    await t.ensureVisible(confirm);
    await t.pumpAndSettle();
    await t.tap(confirm);
    await t.tap(confirm, warnIfMissed: false);
    await t.pump(const Duration(milliseconds: 500));
    expect(calls.where((e) => e.$1 == 'hubGrantModel'), hasLength(1));
    expect(calls[1].$2['previousId'], 'saved-login');
    expect(calls[1].$2['previousEditRevision'], 'entry-2');
    gate.completeError(PlatformException(code: 'stale', message: '设置已更改'));
    await t.pumpAndSettle();
    expect(notices.any((n) => n.$2), isFalse);
    expect(notices.any((n) => n.$1 == '设置已更改'), isTrue);
  });

  testWidgets('按助手无可选模型时直达本人账号，列表不显示隐藏渠道或模型', (t) async {
    await mount(t, [owner()]);
    await tap(t, '按 Agent');
    await tap(t, 'Codex');
    expect(find.text('个人账号'), findsNothing);
    expect(find.text('轻量模型'), findsNothing);
    await tap(t, '从账号分配');
    expect(find.text('分配给助手'), findsOneWidget);
    expect(find.byTooltip('管理 DeepSeek 账号'), findsOneWidget);
    expect(calls.map((e) => e.$1), ['hubProfiles']);
  });

  for (final change in ['agentScope', 'id', 'channelRevision']) {
    testWidgets('确认前 $change 变化不会提交或改用其他渠道', (t) async {
      await mount(t, [owner()]);
      await tap(t, '分配给助手');
      await tap(t, 'Codex');
      await tap(t, '推理模型');
      final old = t
          .widget<FilledButton>(find.widgetWithText(FilledButton, '确认分配'))
          .onPressed!;
      chat.apply({change: change == 'channelRevision' ? 2 : 'other'});
      await t.pumpAndSettle();
      old();
      await t.pumpAndSettle();
      expect(calls.where((c) => c.$1 != 'hubProfiles'), isEmpty);
      expect(notices.any((n) => n.$2), isFalse);
    });
  }

  testWidgets('选择模型时主机变为电脑即收起本机目录，不显示原模型或提交', (t) async {
    await mount(t, [owner()]);
    await tap(t, '分配给助手');
    await tap(t, 'Codex');
    expect(find.text('推理模型'), findsOneWidget);
    chat.apply({
      'desktop': {'id': 'desktop', 'ticket': 'desktop-ticket'},
    });
    await t.pumpAndSettle();
    expect(find.text('推理模型'), findsNothing);
    expect(find.text('账号或会话已变化，请重新选择'), findsOneWidget);
    await tap(t, '账号或会话已变化，请重新选择');
    expect(calls.map((c) => c.$1), ['hubProfiles']);
    expect(find.text('分配给助手'), findsNothing);
  });

  testWidgets('同渠道改默认模型需明确说明，受限助手没有可授权模型时不展示', (t) async {
    await mount(t, [
      owner(
        overrides: {
          'visible': ['CLAUDE', 'CODEX'],
          'modelAccess': {'CODEX': <String>[]},
          'agents': ['CLAUDE'],
          'choices': {'CLAUDE': 'model-fast'},
        },
      ),
    ]);
    await tap(t, '分配给助手');
    expect(find.text('Codex'), findsNothing);
    await tap(t, 'Claude Code');
    await tap(t, '推理模型');
    expect(find.textContaining('替换当前默认模型'), findsOneWidget);
    expect(find.textContaining('计费'), findsOneWidget);
    await tap(t, '取消');
    expect(calls.map((c) => c.$1), ['hubProfiles']);
  });

  testWidgets('不可用、非独立账号、无密钥或未验证的渠道不展示快捷授权', (t) async {
    await mount(t, [
      owner(overrides: {'id': 'inactive', 'signedIn': false}),
      owner(overrides: {'id': 'disabled', 'enabled': false}),
      owner(overrides: {'id': 'empty', 'models': []}),
      owner(overrides: {'id': 'unavailable', 'available': false}),
      owner(overrides: {'id': 'old', 'provider': 'deepseek-account'}),
      owner(
        key: true,
        overrides: {'id': 'free', 'hasKey': false, 'noAuth': true},
      ),
      owner(key: true, overrides: {'id': 'mixed', 'noAuth': true}),
      owner(key: true, overrides: {'id': 'unmanaged', 'shared': false}),
      owner(key: true, overrides: {'id': 'stale', 'editRevision': ''}),
    ]);
    expect(find.text('分配给助手'), findsNothing);
    await tap(t, '账号登录');
    expect(find.text('分配给助手'), findsNothing);
    expect(calls.map((e) => e.$1), ['hubProfiles']);
  });
}
