// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> writes;
  late List<Wire> rows;
  Future<void> tap(WidgetTester tester, String label) async {
    final target = find.text(label);
    await tester.ensureVisible(target.first);
    await tester.pumpAndSettle();
    await tester.tap(target.first);
    await tester.pumpAndSettle();
  }

  Future<void> mount(WidgetTester tester, {bool cli = false}) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(352, 780);
    addTearDown(tester.view.reset);
    rows = [
      {
        'id': 'account-deepseek-account',
        'provider': 'deepseek-account',
        'account': true,
        'shared': true,
        'name': 'DeepSeek 账号',
        'model': 'local/fast',
        'models': ['local/fast', 'local/pro', 'local/extra'],
        'visible': ['DSH', 'CODEX'],
        'modelAccess': {
          'CODEX': ['local/pro'],
          'DSH': ['local/fast', 'local/extra'],
        },
      },
      {
        'id': 'x',
        'provider': 'openai',
        'hasKey': true,
        'shared': true,
        'name': '已隐藏的测试渠道',
        'model': 'x/hide',
        'models': ['x/hide'],
        'visible': ['CLAUDE'],
      },
      {
        'id': 'off',
        'provider': 'openai',
        'hasKey': true,
        'shared': true,
        'enabled': false,
        'name': '已停用的测试渠道',
        'model': 'x/pause',
        'models': ['x/pause'],
      },
    ];
    writes = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubProfiles')
          return {
            'profiles': rows,
            'accessClients': ['DSH', 'CODEX', 'CLAUDE'],
            'compatible': {
              'deepseek-account': ['CODEX', 'CLAUDE'],
              'openai': ['CLAUDE', 'CODEX'],
            },
          };
        if (method == 'hubCatalog')
          return {
            'models': [
              {
                'provider': 'deepseek-account',
                'name': '来自目录的副本',
                'label': 'DeepSeek',
                'model': 'local/fast',
              },
            ],
            'failures': [
              {'provider': 'other', 'label': '备用', 'issue': '额度不足或请求过于频繁'},
            ],
          };
        if (method == 'hubAccountState')
          return {'status': 'signedIn', 'modelCount': 3, 'modelIssue': ''};
        if (method == 'hubAccess') {
          final row = rows.firstWhere((r) => r['id'] == args['profileId']);
          row.addAll(Wire.from(args['access']));
        }
        writes.add((method, args));
        return null;
      },
    );
    chat.apply({
      'id': 's',
      'cli': cli,
      'online': true,
      if (cli) ...{'program': 'CODEX', 'agent': 'Codex'},
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
  }

  testWidgets('暂停渠道后选模页不再显示当前模型，恢复时显示渠道和同名模型', (tester) async {
    await mount(tester);
    chat.apply({
      'modelStatus': '渠道已暂停',
      'currentModel': '',
      'currentProvider': '',
    });
    await tester.pumpAndSettle();
    await tap(tester, '切换模型');
    expect(find.text('渠道已暂停'), findsOneWidget);
    expect(find.textContaining('当前模型'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    await tester.pageBack();
    await tester.pumpAndSettle();
    chat.apply({
      'modelStatus': '',
      'currentProvider': 'deepseek-account',
      'currentModel': 'local/fast',
    });
    await tester.pumpAndSettle();
    await tap(tester, 'local/fast');
    expect(find.text('当前模型  local/fast'), findsOneWidget);
    expect(find.text('当前渠道  DeepSeek 账号'), findsOneWidget);
    expect(find.text('渠道已暂停'), findsNothing);
  });

  testWidgets('两个渠道使用同一模型时只标明当前渠道，不猜测来源', (tester) async {
    await mount(tester);
    rows.insert(0, {
      'id': 'another',
      'provider': 'openai',
      'hasKey': true,
      'shared': true,
      'name': '另一个渠道',
      'model': 'local/fast',
      'models': ['local/fast'],
      'visible': ['DSH'],
    });
    chat.apply({
      'currentProvider': 'douya-another',
      'currentModel': 'local/fast',
    });
    await tester.pumpAndSettle();
    await tap(tester, 'local/fast');
    expect(find.text('当前渠道  另一个渠道'), findsOneWidget);
    expect(find.text('当前渠道  DeepSeek 账号'), findsNothing);
  });

  testWidgets('助手会话仍按实际渠道打勾，修改新会话默认项不会挪动已有会话的勾选', (tester) async {
    await mount(tester, cli: true);
    rows.add({
      'id': 'next',
      'name': '下次使用',
      'provider': 'openai',
      'hasKey': true,
      'model': 'local/pro',
      'models': ['local/pro'],
      'shared': true,
      'agents': ['CODEX'],
      'visible': ['CODEX'],
    });
    chat.apply({
      'currentModel': 'local/pro',
      'currentChannelId': 'account-deepseek-account',
    });
    await tester.pumpAndSettle();
    await tap(tester, 'local/pro');
    expect(find.text('当前渠道  DeepSeek 账号'), findsOneWidget);
    expect(find.text('当前渠道  下次使用'), findsNothing);
    expect(find.byIcon(Icons.check_circle_rounded), findsOneWidget);
  });
  testWidgets('无来源时同名模型不冒充已选择', (tester) async {
    await mount(tester);
    chat.apply({'currentModel': 'local/fast', 'currentProvider': ''});
    await tester.pumpAndSettle();
    await tap(tester, 'local/fast');
    expect(find.byIcon(Icons.check_circle_rounded), findsNothing);
    expect(find.textContaining('当前渠道'), findsNothing);
  });
  testWidgets('账号登录后主会话只展示授权的模型，同名主机副本只保留一份并展示取模错误', (tester) async {
    await mount(tester);
    await tap(tester, '切换模型');
    expect(find.text('来自目录的副本'), findsNothing);
    expect(find.text('local/fast'), findsOneWidget);
    expect(find.text('local/extra'), findsOneWidget);
    expect(find.text('local/pro'), findsNothing);
    expect(find.text('x/hide'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    expect(find.text('额度不足或请求过于频繁'), findsOneWidget);
    await tap(tester, 'local/extra');
    expect(writes.single.$1, 'hubApplyDsh');
    expect(writes.single.$2['model'], 'local/extra');
    expect(writes.single.$2['profileId'], 'account-deepseek-account');
  });
  testWidgets('Codex 只显示已开放的账号模型，不会回退到默认或其他助手的选择', (tester) async {
    await mount(tester, cli: true);
    await tap(tester, '切换模型');
    expect(find.text('local/pro'), findsOneWidget);
    expect(find.text('local/extra'), findsNothing);
    expect(find.text('local/fast'), findsNothing);
    expect(find.text('x/hide'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    await tap(tester, 'local/pro');
    await tap(tester, '确认切换');
    expect(writes.single.$1, 'hubSelectCli');
    expect(writes.single.$2['model'], 'local/pro');
  });
  testWidgets('离线暂停已关联的渠道时显示待同步，仍不出现在可选列表', (tester) async {
    await mount(tester);
    rows[2]['linked'] = true;
    rows[2]['awaitingDsh'] = true;
    chat.apply({'online': false});
    await tester.pumpAndSettle();
    await tap(tester, '登录 / API Key');
    expect(find.text('待同步 DSH · 已暂停'), findsOneWidget);
    await tap(tester, '切换模型');
    expect(find.text('x/pause'), findsNothing);
  });
  testWidgets('停留在账号页重连时等待真实的同步回执，原位清除待同步提示', (tester) async {
    await mount(tester);
    rows[2]['linked'] = true;
    rows[2]['awaitingDsh'] = true;
    chat.apply({'online': false, 'channelRevision': 0});
    await tester.pumpAndSettle();
    await tap(tester, '登录 / API Key');
    expect(find.text('待同步 DSH · 已暂停'), findsOneWidget);
    chat.apply({'online': true});
    await tester.pumpAndSettle();
    expect(find.text('待同步 DSH · 已暂停'), findsOneWidget);
    rows = [
      rows[0],
      rows[1],
      {...rows[2], 'awaitingDsh': false},
    ];
    chat.apply({'channelRevision': 1});
    await tester.pumpAndSettle();
    expect(find.text('待同步 DSH · 已暂停'), findsNothing);
    expect(find.text('已暂停'), findsOneWidget);
    expect(find.text('账号与模型'), findsOneWidget);
    expect(writes, isEmpty);
  });

  testWidgets('总开关不改变模型范围，按助手设置可见范围后持久化', (tester) async {
    await mount(tester);
    await tap(tester, '登录 / API Key');
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(writes.single.$1, 'hubAccess');
    expect(writes.single.$2['access'], {'enabled': false});
    await tap(tester, 'DeepSeek 账号');
    await tap(tester, 'Codex');
    await tap(tester, 'local/extra');
    await tap(tester, '确定（2）');
    await tap(tester, '保存');
    expect(writes.last.$2['access'], {
      'visible': ['DSH', 'CODEX'],
      'modelAccess': {
        'DSH': ['local/fast', 'local/extra'],
        'CODEX': ['local/pro', 'local/extra'],
      },
    });
    expect(rows.first['enabled'], false);
    expect(tester.takeException(), isNull);
  });
}
