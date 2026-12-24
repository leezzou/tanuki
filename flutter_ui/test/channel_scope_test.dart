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
