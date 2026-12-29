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
  const title = '用量与健康';
  const at = 1735689600000;
  Wire profile({bool login = false}) => {
    'id': 'saved',
    'revision': 'route-1',
    'editRevision': 'entry-2',
    'name': login ? '个人账号' : '研发渠道',
    'provider': login ? 'deepseek-login' : 'deepseek',
    'account': login,
    'signedIn': login,
    'hasKey': !login,
    'enabled': false,
    'available': false,
    'shared': true,
    'models': ['fast', 'pro'],
    'model': 'fast',
    'agents': <String>[],
    'visible': <String>[],
    'usageAvailable': true,
  };
  Wire stats({
    int success = 0,
    int failed = 0,
    int cancelled = 0,
    int tests = 0,
    int? total,
    int missing = 0,
    String? health,
    int? status,
    bool probe = false,
  }) {
    final count = success + failed + cancelled;
    return {
      'requests': count,
      'success': success,
      'failed': failed,
      'cancelled': cancelled,
      'tests': tests,
      'inputTokens': total == null ? null : total ~/ 2,
      'outputTokens': total == null ? null : total - total ~/ 2,
      'totalTokens': total,
      for (final key in ['inputMissing', 'outputMissing', 'totalMissing'])
        key: total == null ? count : missing,
      'lastAt': count == 0 ? null : at,
      'lastOutcome': cancelled > 0 ? 'CANCELLED' : health,
      'lastStatus': cancelled == 0 ? status : null,
      'lastTest': count > 0 ? probe : null,
      'health': health,
      'healthAt': health == null
          ? null
          : cancelled == 0
          ? at
          : at - 60000,
      'healthStatus': status,
      'healthTest': health == null ? null : probe,
      'overflow': false,
    };
  }

  Wire data(int days) => {
    ...stats(
      success: 2,
      failed: 1,
      cancelled: 1,
      tests: 1,
      total: 12345,
      missing: 2,
      health: 'FORBIDDEN',
      status: 403,
    ),
    'days': days,
    'truncated': false,
    'damaged': false,
    'groups': [
      {
        ...stats(
          success: 1,
          cancelled: 1,
          total: 12000,
          missing: 1,
          health: 'SUCCESS',
          status: 200,
        ),
        'model': 'deepseek-v4-pro',
        'client': 'CODEX',
        'test': false,
      },
      {
        ...stats(failed: 1, health: 'FORBIDDEN', status: 403),
        'model': 'deepseek-v4-pro',
        'client': 'CLAUDE',
        'test': false,
      },
      {
        ...stats(
          success: 1,
          total: 345,
          tests: 1,
          health: 'SUCCESS',
          status: 200,
          probe: true,
        ),
        'model': 'deepseek-flash',
        'client': 'PROBE',
        'test': true,
      },
    ],
  };

  Future<void> click(
    WidgetTester t,
    Finder target, {
    bool pending = false,
  }) async {
    await t.ensureVisible(target.first);
    await t.pump();
    await t.tap(target.first);
    await t.pump();
    if (pending) {
      await t.pump(const Duration(milliseconds: 420));
    } else {
      await t.pumpAndSettle();
    }
  }

  Future<void> reveal(
    WidgetTester t,
    Finder target, {
    bool backwards = false,
  }) async {
    await t.scrollUntilVisible(
      target,
      backwards ? -205 : 205,
      scrollable: find
          .descendant(
            of: find.byType(ListView).last,
            matching: find.byType(Scrollable),
          )
          .first,
    );
    await t.pumpAndSettle();
  }

  Future<void> mount(
    WidgetTester t, {
    bool login = false,
    Wire overrides = const {},
    Wire state = const {},
    double scale = 1,
    Future<dynamic> Function(int)? request,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(320, 640);
    addTearDown(t.view.reset);
    calls = [];
    profiles = [
      {...profile(login: login), ...overrides},
    ];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubProfiles')
          return {
            'profiles': profiles,
            'accessClients': ['CODEX', 'CLAUDE'],
            'compatible': {
              'deepseek': ['CODEX', 'CLAUDE'],
              'deepseek-login': ['CODEX', 'CLAUDE'],
            },
          };
        if (method == 'hubChannelUsage') {
          final days = args['days'] as int;
          if (request != null) return request(days);
          return data(days);
        }
        throw StateError('不应调用 $method');
      },
    );
    chat.apply({
      'id': '',
      'agentScope': 'local',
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
    await click(t, find.text('打开账号'));
    if (login) await click(t, find.text('账号登录'));
  }

  Future<void> menu(WidgetTester t, {bool login = false}) =>
      click(t, find.byTooltip(login ? '管理 DeepSeek 账号' : '渠道操作'));

  Future<void> open(
    WidgetTester t, {
    bool login = false,
    bool pending = false,
  }) async {
    await menu(t, login: login);
    await click(t, find.text(title), pending: pending);
  }

  testWidgets('停用密钥仍可从更多查看，参数只含当前本机渠道与版本，取消不覆盖最近有效结果', (t) async {
    await mount(t);
    await menu(t);
    expect(calls.map((e) => e.$1), ['hubProfiles']);
    await click(t, find.text(title));
    expect(calls.map((e) => e.$1), ['hubProfiles', 'hubChannelUsage']);
    expect(calls.last.$2, {
      'id': '',
      'scope': 'local',
      'profileId': 'saved',
      'revision': 'route-1',
      'editRevision': 'entry-2',
      'days': 7,
    });
    expect(find.textContaining('已暂停'), findsWidgets);
    expect(find.textContaining('HTTP 403'), findsWidgets);
    expect(find.textContaining('已取消'), findsWidgets);
    expect(find.textContaining('UTC'), findsWidgets);
    expect(find.textContaining('12,345'), findsWidgets);
    expect(find.textContaining('2 次未报告'), findsWidgets);
    expect(find.textContaining('推理 3 次'), findsWidgets);
    expect(find.textContaining('测试 1 次'), findsWidgets);
    expect(find.textContaining('失败 1'), findsWidgets);
    expect(find.textContaining('取消 1'), findsWidgets);
    await reveal(t, find.text('按模型'));
    expect(find.text('按模型'), findsOneWidget);
    await reveal(t, find.text('Codex'));
    expect(find.textContaining('已知 12,000 Token'), findsWidgets);
    await click(t, find.text('Codex'));
    await reveal(t, find.textContaining('HTTP 200'));
    expect(find.textContaining('HTTP 200'), findsWidgets);
    await reveal(t, find.text('按助手'), backwards: true);
    await click(t, find.text('按助手'));
    expect(find.text('Codex'), findsWidgets);
    expect(find.text('Claude Code'), findsWidgets);
    await reveal(t, find.text('模型测试'));
    expect(find.text('模型测试'), findsWidgets);
    expect(calls, hasLength(2));
    expect(t.takeException(), isNull);
  });

  testWidgets('HTTP 成功而模型拒答时显示决策和已报告用量', (t) async {
    await mount(
      t,
      login: true,
      request: (days) async => {
        ...data(days),
        ...stats(failed: 1, health: 'REFUSAL', status: 200, total: 31),
        'groups': <Wire>[],
      },
    );
    await open(t, login: true);
    expect(find.textContaining('模型拒绝回答'), findsOneWidget);
    expect(find.textContaining('31 Token'), findsOneWidget);
    expect(find.textContaining('调用成功'), findsNothing);
    expect(find.textContaining('HTTP 200'), findsNothing);
  });

  testWidgets('登录页支持同一入口，320dp 系统大字可以换周期，零和缺失分别展示', (t) async {
    await mount(
      t,
      login: true,
      scale: 1.5,
      request: (days) async => {
        ...data(days),
        ...stats(success: 1, health: 'SUCCESS', total: 0),
        'outputTokens': null,
        'outputMissing': 1,
        'groups': <Wire>[],
      },
    );
    await open(t, login: true);
    await click(t, find.text('近 30 天'));
    expect(calls.last.$2['days'], 30);
    expect(find.textContaining('未报告'), findsWidgets);
    expect(find.textContaining('0 Token'), findsWidgets);
    expect(t.takeException(), isNull);
    expect(calls.map((e) => e.$1), [
      'hubProfiles',
      'hubChannelUsage',
      'hubChannelUsage',
    ]);
  });

  for (final change in [
    {'usageAvailable': false},
    {'editRevision': ''},
    {'revision': ''},
  ]) {
    testWidgets('没有查询授权或缺少版本时不显示入口 $change', (t) async {
      await mount(t, overrides: change);
      await menu(t);
      expect(find.text(title), findsNothing);
      expect(calls.map((e) => e.$1), ['hubProfiles']);
    });
  }

  testWidgets('不同日期乱序返回只显示最后选择的 UTC 窗口，退出不接收迟到回包', (t) async {
    final delayed = <int, Completer<Wire>>{};
    await mount(
      t,
      request: (days) => (delayed[days] = Completer<Wire>()).future,
    );
    await open(t, pending: true);
    await click(t, find.text('今天'), pending: true);
    expect(delayed.keys, [7, 1]);
    delayed[1]!.complete({...data(1), ...stats(), 'groups': <Wire>[]});
    await t.pumpAndSettle();
    expect(find.text('这段时间没有调用记录'), findsOneWidget);
    delayed[7]!.complete(data(7));
    await t.pumpAndSettle();
    expect(find.textContaining('12,345'), findsNothing);
    await click(t, find.text('近 30 天'), pending: true);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    delayed[30]!.complete(data(30));
    await t.pumpAndSettle();
    expect(find.text(title), findsNothing);
    expect(find.textContaining('12,345'), findsNothing);
    expect(t.takeException(), isNull);
  });

  testWidgets('读数过程中切换到电脑并切回，不恢复旧结果或向电脑发送查询', (t) async {
    final delayed = Completer<Wire>();
    await mount(t, request: (_) => delayed.future);
    await open(t, pending: true);
    chat.apply({'agentScope': 'away', 'remote': true, 'host': '同名电脑'});
    chat.apply({'agentScope': 'local', 'remote': false, 'host': ''});
    delayed.complete(data(7));
    await t.pumpAndSettle();
    expect(find.text('设备或渠道已变化，请返回后重新打开'), findsOneWidget);
    expect(find.textContaining('12,345'), findsNothing);
    expect(find.byTooltip('刷新用量'), findsNothing);
    expect(calls.where((e) => e.$1 == 'hubChannelUsage'), hasLength(1));
  });

  testWidgets('渠道撤销后立即隐藏已读记录和旧菜单，不能再请求', (t) async {
    await mount(t);
    await open(t);
    profiles = [];
    chat.apply({'channelRevision': 2});
    await t.pumpAndSettle();
    expect(find.text('设备或渠道已变化，请返回后重新打开'), findsOneWidget);
    expect(find.textContaining('12,345'), findsNothing);
    expect(find.text('研发渠道'), findsNothing);
    expect(calls.where((e) => e.$1 == 'hubChannelUsage'), hasLength(1));
  });

  testWidgets('账本错误不泄露响应或伪装成零，手动刷新不执行推理和测试', (t) async {
    var reads = 0;
    await mount(
      t,
      request: (days) async {
        if (++reads == 1)
          throw PlatformException(code: 'read', message: 'Bearer test-only');
        if (reads == 2) return {...data(days), 'damaged': true};
        return {
          ...data(days),
          'overflow': true,
          'truncated': true,
          'totalTokens': null,
        };
      },
    );
    await open(t);
    expect(find.textContaining('Bearer'), findsNothing);
    expect(find.text('暂时无法读取本机用量'), findsOneWidget);
    await click(t, find.byTooltip('刷新用量'));
    expect(find.textContaining('本机记录不完整'), findsWidgets);
    expect(find.textContaining('12,345'), findsNothing);
    await click(t, find.byTooltip('刷新用量'));
    await reveal(t, find.textContaining('部分分组'));
    expect(find.textContaining('部分分组'), findsWidgets);
    expect(find.textContaining('超出统计范围'), findsWidgets);
    expect(find.text('0 Token'), findsNothing);
    expect(calls.skip(1).map((e) => e.$1), everyElement('hubChannelUsage'));
  });

  testWidgets('账本已截断且未保留当前渠道记录时不能判断没有调用', (t) async {
    await mount(
      t,
      request: (days) async => {
        ...data(days),
        ...stats(),
        'truncated': true,
        'groups': [],
      },
    );
    await open(t);
    expect(find.text('本机记录不完整'), findsOneWidget);
    expect(find.text('这段时间没有调用记录'), findsNothing);
    expect(find.text('0 次调用'), findsNothing);
    expect(find.text('0 Token'), findsNothing);
  });

  testWidgets('菜单打开后更换账号版本，原动作绝不读取替换后的账号', (t) async {
    await mount(t);
    await menu(t);
    final old = t
        .widget<PopupMenuItem<String>>(
          find.ancestor(
            of: find.text(title),
            matching: find.byType(PopupMenuItem<String>),
          ),
        )
        .onTap!;
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    profiles = [
      {...profile(), 'editRevision': 'entry-3'},
    ];
    chat.apply({'channelRevision': 2});
    await t.pumpAndSettle();
    old();
    await t.pumpAndSettle();
    expect(calls.where((e) => e.$1 == 'hubChannelUsage'), isEmpty);
    await open(t);
    expect(calls.last.$2['editRevision'], 'entry-3');
    expect(calls.where((e) => e.$1 == 'hubChannelUsage'), hasLength(1));
  });

  testWidgets('只有取消记录时无有效结果，不能推断失败或补出零 Token', (t) async {
    await mount(
      t,
      request: (days) async => {
        ...data(days),
        ...stats(cancelled: 1),
        'groups': <Wire>[],
      },
    );
    await open(t);
    expect(find.text('尚无完成的调用'), findsOneWidget);
    expect(find.textContaining('已取消'), findsWidgets);
    expect(find.text('失败 0'), findsOneWidget);
    expect(find.text('取消 1'), findsOneWidget);
    expect(find.text('总 Token 未报告'), findsOneWidget);
    expect(find.text('0 Token'), findsNothing);
    expect(find.textContaining('HTTP'), findsNothing);
  });

  testWidgets('没有本机作用域时菜单不提供读数，旧主机也不会接受请求', (t) async {
    await mount(t, state: {'agentScope': ''});
    await menu(t);
    expect(find.text(title), findsNothing);
    expect(calls.map((e) => e.$1), ['hubProfiles']);
  });

  testWidgets('回包周期不符或统计无效时不展示伪造的总数', (t) async {
    var reads = 0;
    await mount(
      t,
      request: (days) async =>
          ++reads == 1 ? data(30) : {...data(days), 'failed': -1},
    );
    await open(t);
    expect(find.text('暂时无法读取本机用量'), findsOneWidget);
    await click(t, find.byTooltip('刷新用量'));
    expect(find.text('暂时无法读取本机用量'), findsOneWidget);
    expect(find.textContaining('12,345'), findsNothing);
  });
}
