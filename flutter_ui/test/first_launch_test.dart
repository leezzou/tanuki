import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<String> calls;
  late List<Wire> writes;
  late List<Wire> profiles;
  late List<Completer<Wire>> delayed;
  late bool unreadable;

  const phone = <String, dynamic>{
    'id': '',
    'host': '这台手机',
    'agentScope': 'phone',
    'localExtensions': true,
    'installed': false,
    'online': false,
    'channelRevision': 0,
    'needsGuide': true,
    'guideStep': 'WELCOME',
    'deviceAbi': 'arm64-v8a',
    'arm64': true,
    'space': 8589934592,
    'prepare': 'INITIALIZE',
  };
  const row = <String, dynamic>{
    'id': 'fixture',
    'name': '不应出现在引导中的渠道',
    'baseUrl': 'https://example.invalid',
    'revision': 'a',
    'provider': 'deepseek-login',
    'account': true,
    'signedIn': true,
    'enabled': true,
    'shared': true,
    'available': true,
    'visible': <String>[],
    'agents': <String>[],
    'model': 'private-model',
    'models': ['private-model'],
  };
  Wire snapshot() => {
    'profiles': profiles,
    'compatible': {
      'openai': ['CODEX', 'CLAUDE'],
      'deepseek-login': ['CODEX', 'CLAUDE'],
    },
    'defaults': {'openai': 'https://example.invalid'},
  };
  Future<void> mount(WidgetTester t, [Wire changes = const {}]) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(390, 790);
    addTearDown(t.view.reset);
    calls = [];
    writes = [];
    profiles = [];
    delayed = [];
    unreadable = false;
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
        if (method == 'hubProfiles') {
          if (unreadable)
            throw PlatformException(code: 'locked', message: 'private-error');
          if (delayed.isNotEmpty) return delayed.removeAt(0).future;
          return snapshot();
        }
        if (method == 'hubLaunchOptions') return snapshot();
        if (method == 'hubSave') {
          writes.add(args);
          profiles = [
            {...row, 'account': false, 'provider': 'openai', 'hasKey': true},
          ];
        }
        return null;
      },
    );
    chat.apply({...phone, ...changes});
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, String label) async {
    final target = find.text(label).last;
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  void private() {
    for (final value in [
      'private-model',
      'private-error',
      '不应出现在引导中的渠道',
      'example.invalid',
    ]) {
      expect(find.textContaining(value), findsNothing);
    }
  }

  testWidgets('首次可直接进账号页登录或进密钥表单，无需先下载环境或选择助手', (t) async {
    await mount(t);
    for (final label in ['登录账号', '添加 API Key', '使用本机', '连接电脑', '切换模型']) {
      expect(find.text(label).hitTestable(), findsOneWidget);
    }
    expect(find.textContaining('初始化环境'), findsOneWidget);
    expect(find.textContaining('选择助手'), findsOneWidget);
    expect(find.textContaining('8.0 GB'), findsOneWidget);
    await tap(t, '登录账号');
    expect(find.text('登录 DeepSeek'), findsOneWidget);
    await t.pageBack();
    await t.pumpAndSettle();
    await tap(t, '添加 API Key');
    for (final (label, value) in [
      ('API Key', 'fixture-only'),
      ('模型 ID', 'private-model'),
    ]) {
      final field = find.byWidgetPredicate(
        (w) => w is TextField && w.decoration?.labelText == label,
      );
      await t.ensureVisible(field);
      await t.enterText(field, value);
      await t.pumpAndSettle();
    }
    expect(find.text('用于本机 DSH'), findsNothing);
    await tap(t, '保存');
    expect(writes.single['useDsh'], false);
    expect(writes.single['profile']['visible'], isEmpty);
    expect(writes.single['profile']['agents'], isEmpty);
    expect(find.textContaining('待分配'), findsOneWidget);
    private();
    expect(calls.toSet(), {'hubProfiles', 'hubSave'});
    await tap(t, '连接电脑');
    expect(calls.last, 'hubRemote');
    await tap(t, '使用本机');
    expect(calls.last, 'hubNext');
  });

  testWidgets('显示本机配置进度，未授权、登录过期、模型未获取和停用不能当成可用', (t) async {
    await mount(t);
    var revision = 0;
    for (final (fields, message) in <(Wire, String)>[
      ({}, '待分配'),
      ({'signedIn': false}, '重新登录'),
      ({'available': false, 'models': <String>[]}, '刷新模型'),
      ({'enabled': false}, '已停用'),
      (
        {
          'visible': ['CODEX'],
          'agents': ['CODEX'],
        },
        '已分配',
      ),
    ]) {
      profiles = [
        {...row, ...fields},
      ];
      chat.apply({'channelRevision': ++revision});
      await t.pumpAndSettle();
      expect(find.textContaining(message), findsOneWidget);
      private();
    }
    unreadable = true;
    chat.apply({'channelRevision': ++revision});
    await t.pumpAndSettle();
    expect(find.textContaining('已分配'), findsNothing);
    expect(find.textContaining('读取失败'), findsOneWidget);
    private();
    expect(calls.toSet(), {'hubProfiles'});
    expect(calls, hasLength(revision + 1));
  });

  testWidgets('引导复用时迟到目录、切换电脑、退出及旧编辑入口都不能越过当前状态', (t) async {
    await mount(t);
    final pending = Completer<Wire>();
    delayed.add(pending);
    chat.apply({'channelRevision': 1});
    await t.pump();
    profiles = [
      {...row, 'enabled': false},
    ];
    chat.apply({'channelRevision': 2});
    await t.pumpAndSettle();
    pending.complete({
      ...snapshot(),
      'profiles': [row],
    });
    await t.pumpAndSettle();
    expect(find.textContaining('已停用'), findsOneWidget);
    expect(find.textContaining('待分配'), findsNothing);
    final key = Completer<Wire>();
    delayed.add(key);
    await t.tap(find.text('添加 API Key'));
    await t.pump();
    chat.apply({'agentScope': 'ssh', 'remote': true, 'localExtensions': false});
    await t.pump();
    expect(find.textContaining('已停用'), findsNothing);
    expect(find.text('添加 API Key'), findsNothing);
    key.complete(snapshot());
    await t.pumpAndSettle();
    expect(find.byType(TextField), findsNothing);
    private();
    expect(calls.toSet(), {'hubProfiles'});
    expect(calls, hasLength(4));
  });

  testWidgets('等待密钥页期间进入下一步不拉起旧编辑器，安装进度更新不重复读账号', (t) async {
    await mount(t);
    final key = Completer<Wire>();
    delayed.add(key);
    await t.tap(find.text('添加 API Key'));
    await t.pump();
    await t.tap(find.text('使用本机'));
    chat.apply({
      'guideStep': 'ENVIRONMENT',
      'busy': true,
      'preparingComponents': true,
      'stage': '下载组件',
      'received': 1,
      'total': 10,
      'cancelBatch': 2,
    });
    await t.pumpAndSettle();
    key.complete(snapshot());
    await t.pumpAndSettle();
    final count = calls.length;
    for (var i = 2; i < 8; i++) {
      chat.apply({'received': i});
      await t.pump();
    }
    expect(calls, hasLength(count));
    expect(find.byType(TextField), findsNothing);
    expect(find.textContaining('70%'), findsOneWidget);
    await tap(t, '取消准备');
    expect(calls.last, 'hubCancel');
    await t.pumpWidget(const SizedBox());
  });

  testWidgets('仅保留本机可执行的下一步，跳过后也能登录、连接和准备环境', (t) async {
    await mount(t, {'needsGuide': false});
    expect(find.text('选择 Agent'), findsNothing);
    expect(find.text('登录 / API Key').hitTestable(), findsOneWidget);
    expect(find.text('准备本机环境').hitTestable(), findsOneWidget);
    expect(find.text('连接电脑').hitTestable(), findsOneWidget);
    expect(find.textContaining('SSH 地址'), findsNothing);
    chat.apply({
      'baseReady': true,
      'agentReady': true,
      'prepare': 'CHOOSE_AGENT',
    });
    await t.pumpAndSettle();
    expect(find.text('选择 Agent'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('就绪页只有一个安装入口，账号步骤不重复，无障碍字号不遮挡操作', (t) async {
    await mount(t, {
      'guideStep': 'ENVIRONMENT',
      'agentReady': true,
      'baseReady': true,
      'prepare': 'CHOOSE_AGENT',
    });
    expect(find.text('安装或选择 Agent'), findsOneWidget);
    expect(find.text('选择 Agent'), findsNothing);
    await tap(t, '暂不安装');
    expect(find.text('登录账号'), findsOneWidget);
    expect(find.text('添加 API Key'), findsOneWidget);
    expect(find.text('登录 / API Key'), findsNothing);
    expect(find.text('下一步'), findsOneWidget);
    t.platformDispatcher.textScaleFactorTestValue = 1.4;
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    chat.apply({'textPercent': 120, 'theme': 'dark', 'reduceMotion': true});
    for (final size in [
      const Size(320, 640),
      const Size(280, 520),
      const Size(240, 150),
    ]) {
      t.view.physicalSize = size;
      await t.pumpAndSettle();
      expect(t.takeException(), isNull);
      final key = find.text('添加 API Key');
      await t.ensureVisible(key);
      await t.pumpAndSettle();
      expect(key.hitTestable(), findsOneWidget);
    }
    expect(calls.toSet(), {'hubProfiles'});
  });
  testWidgets('窄屏和放大字下首屏同时看得到手机、电脑、登录、Key 和模型', (t) async {
    await mount(t, {
      'theme': 'dark',
      'engineRecommended': true,
      'engine': 'DIRECT',
      'engines': [
        {'name': 'DIRECT', 'label': 'Direct'},
      ],
    });
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    for (final (size, scale) in [
      (const Size(320, 640), 1.4),
      (const Size(320, 540), 1.2),
    ]) {
      t.view.physicalSize = size;
      t.platformDispatcher.textScaleFactorTestValue = scale;
      await t.pumpAndSettle();
      for (final action in ['使用本机', '连接电脑', '登录账号', '添加 API Key', '切换模型']) {
        expect(find.text(action).hitTestable(), findsOneWidget, reason: action);
      }
      expect(t.takeException(), isNull);
    }
  });

  testWidgets('账号进度不把别的助手或已撤回的模型当成当前选择', (t) async {
    await mount(t, {
      'guideStep': 'ENVIRONMENT',
      'agentReady': true,
      'baseReady': true,
      'prepare': 'CHOOSE_AGENT',
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    profiles = [
      {
        ...row,
        'visible': ['CLAUDE'],
        'agents': ['CLAUDE'],
      },
    ];
    chat.apply({'channelRevision': 1});
    await t.pumpAndSettle();
    expect(find.textContaining('已安装 Codex'), findsOneWidget);
    await tap(t, '安装或选择 Agent');
    await tap(t, '选用');
    expect(find.text('分配模型'), findsOneWidget);
    expect(find.textContaining('已分配'), findsNothing);
    expect(find.textContaining('待分配'), findsOneWidget);
    profiles = [
      {
        ...row,
        'visible': ['CODEX'],
        'agents': ['CODEX'],
        'choices': {'CODEX': 'old'},
      },
    ];
    chat.apply({'channelRevision': 2});
    await t.pumpAndSettle();
    expect(find.textContaining('已分配'), findsNothing);
    profiles = [
      {
        ...row,
        'visible': ['CODEX'],
        'agents': ['CODEX'],
      },
    ];
    chat.apply({'channelRevision': 3});
    await t.pumpAndSettle();
    expect(find.textContaining('已分配'), findsOneWidget);
    expect(find.text('分配模型'), findsOneWidget);
    expect(calls, isNot(contains('agent')));
    expect(calls, isNot(contains('hubBindAgent')));
    private();
  });

  testWidgets('不支持本机环境的设备仍可登录和连接，跳过后不显示本机安装按钮', (t) async {
    await mount(t, {'arm64': false, 'deviceAbi': 'x86_64'});
    expect(find.text('需要 ARM64 设备'), findsOneWidget);
    await tap(t, '使用本机');
    expect(calls, isNot(contains('hubNext')));
    expect(find.text('登录账号'), findsOneWidget);
    chat.apply({'needsGuide': false});
    await t.pumpAndSettle();
    expect(find.text('准备本机环境'), findsNothing);
    expect(find.text('连接电脑'), findsOneWidget);
    expect(find.text('登录 / API Key'), findsOneWidget);
    expect(calls, isNot(contains('start')));
  });

  testWidgets('密钥目录读取期间继续下一步，返回的旧表单不能盖住确认页', (t) async {
    await mount(t, {
      'guideStep': 'ENVIRONMENT',
      'agentReady': true,
      'baseReady': true,
      'prepare': 'CHOOSE_AGENT',
    });
    await tap(t, '暂不安装');
    final pending = Completer<Wire>();
    delayed.add(pending);
    await t.tap(find.text('添加 API Key'));
    await t.pump();
    await t.tap(find.text('下一步'));
    await t.pump();
    pending.complete(snapshot());
    await t.pumpAndSettle();
    expect(find.text('准备就绪'), findsOneWidget);
    expect(find.byType(TextField), findsNothing);
    expect(calls.toSet(), {'hubProfiles'});
  });

  testWidgets('账号状态随登录页返回而刷新，分配和退出仍要明确操作', (t) async {
    await mount(t);
    await tap(t, '登录账号');
    profiles = [row];
    await t.pageBack();
    await t.pumpAndSettle();
    expect(find.text('账号已登录 · 待分配'), findsOneWidget);
    await tap(t, '账号已登录 · 待分配');
    expect(find.text('按渠道'), findsOneWidget);
    expect(find.text('不应出现在引导中的渠道'), findsOneWidget);
    await t.pageBack();
    await t.pumpAndSettle();
    expect(calls.toSet(), {'hubProfiles'});
    private();
    await tap(t, '稍后设置');
    expect(calls.last, 'hubSkip');
  });
  testWidgets('环境状态改变后，不能把旧的初始化点击提交成启动 DSH', (t) async {
    await mount(t, {'guideStep': 'ENVIRONMENT'});
    final action = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '下载并安装'))
        .onPressed!;
    chat.apply({
      'prepare': 'START',
      'installed': true,
      'baseReady': true,
      'agentReady': true,
    });
    action();
    await t.pumpAndSettle();
    expect(calls, isNot(contains('hubPrepare')));
    expect(calls, isNot(contains('start')));
    chat.apply({
      'installed': false,
      'agentReady': false,
      'baseReady': false,
      'needsGuide': false,
      'prepare': 'INITIALIZE',
    });
    await t.pumpAndSettle();
    final next = t
        .widget<ListTile>(find.widgetWithText(ListTile, '准备本机环境'))
        .onTap!;
    chat.apply({'agentReady': true, 'prepare': 'CHOOSE_AGENT'});
    next();
    await t.pumpAndSettle();
    expect(calls, isNot(contains('start')));
    expect(calls, isNot(contains('hubInstallDsh')));
  });
  testWidgets('已有项目从设置退出后保留草稿和会话，不自动切模型或重发', (t) async {
    await mount(t, {
      'id': 'demo',
      'needsGuide': false,
      'title': '已有项目',
      'program': 'CODEX',
      'agent': 'Codex',
      'cli': true,
      'live': true,
      'baseReady': true,
      'agentReady': true,
      'draft': '尚未发送的草稿',
      'history': [
        {'seq': 1, 'user': true, 'text': '查看项目目录'},
      ],
    });
    expect(find.text('查看项目目录'), findsOneWidget);
    expect(find.text('欢迎使用豆芽'), findsNothing);
    await tap(t, '登录 / API Key');
    await t.pageBack();
    await t.pumpAndSettle();
    expect(chat.id, 'demo');
    expect(chat.input.text, '尚未发送的草稿');
    expect(find.text('查看项目目录'), findsOneWidget);
    expect(calls.toSet(), {'hubProfiles'});
  });
}
