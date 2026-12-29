// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

Wire profile({
  bool key = false,
  bool enabled = true,
  bool assigned = true,
  bool hidden = false,
  String label = '',
}) => {
  'id': key ? 'personal-key' : 'personal-account',
  'name': label.isNotEmpty
      ? label
      : key
      ? 'Model-Lab'
      : '个人 DeepSeek',
  'provider': key ? 'deepseek' : 'deepseek-login',
  'revision': 'route-1',
  'editRevision': 'saved-1',
  'enabled': enabled,
  'available': true,
  'signedIn': !key,
  'hasKey': key,
  'account': !key,
  'shared': true,
  'modelSpecAvailable': true,
  'usageAvailable': true,
  'model': 'ds-fast',
  'models': ['ds-fast', 'ds-reason'],
  'modelNames': {'ds-fast': '轻量模型', 'ds-reason': '推理模型'},
  'visible': hidden ? <String>[] : ['CODEX', 'CLAUDE', 'PI', 'QWEN'],
  'agents': assigned ? ['CODEX'] : <String>[],
  'choices': assigned ? {'CODEX': 'ds-fast'} : <String, String>{},
};

Wire directory(List<Wire> profiles) {
  const targets = ['CODEX', 'CLAUDE', 'PI', 'QWEN'];
  return {
    'profiles': profiles,
    'accessClients': targets,
    'compatible': {
      'openai': targets,
      'magpie': targets,
      'deepseek': targets,
      'deepseek-login': targets,
    },
    'defaults': {
      'openai': 'https://example.invalid/api',
      'deepseek': 'https://example.invalid',
    },
  };
}

Wire phone() => {
  'id': '',
  'agent': 'DSH',
  'agentScope': 'phone',
  'online': false,
  'installed': false,
  'channelRevision': 1,
  'host': '这台手机',
  'textPercent': 100,
};
void main() {
  late ChatModel chat;
  final calls = <(String, Wire)>[];
  Future<void> tap(WidgetTester t, String title) async {
    final f = find.text(title);
    expect(f, findsOneWidget);
    await t.ensureVisible(f);
    await t.pumpAndSettle();
    await t.tap(f);
    await t.pumpAndSettle();
  }

  Future<void> show(WidgetTester t, List<Wire> rows, {double scale = 1}) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(320, 640);
    addTearDown(t.view.reset);
    calls.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubProfiles') return directory(rows);
        if (method == 'hubAccess') {
          final index = rows.indexWhere((r) => r['id'] == args['profileId']);
          rows[index] = {...rows[index], 'enabled': args['access']['enabled']};
          return null;
        }
        if (method == 'hubGrantModel') return null;
        if (method == 'hubChannelUsage')
          return {
            'days': 7,
            'requests': 0,
            'success': 0,
            'failed': 0,
            'cancelled': 0,
            'tests': 0,
            'inputMissing': 0,
            'outputMissing': 0,
            'totalMissing': 0,
            'truncated': false,
            'overflow': false,
            'damaged': false,
            'groups': [],
          };
        throw StateError('意外操作 $method');
      },
    );
    chat.apply(phone());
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
  }

  Iterable<String> actions() => calls.map((e) => e.$1);

  testWidgets('尚未初始化时登录、填写密钥和选模直接可见，展示不发送请求', (t) async {
    await show(t, []);
    for (final title in ['登录 DeepSeek', '账号登录', '填写 API Key', '切换模型']) {
      expect(find.text(title).hitTestable(), findsOneWidget);
    }
    expect(
      t.getCenter(find.text('账号登录')).dy,
      closeTo(t.getCenter(find.text('填写 API Key')).dy, 1),
    );
    expect(actions(), ['hubProfiles']);
  });

  testWidgets('空手机直接打开密钥输入和获取模型，不保存、不测试、不要求安装', (t) async {
    await show(t, []);
    await tap(t, '填写 API Key');
    expect(find.text('API Key'), findsOneWidget);
    expect(find.byTooltip('显示密钥'), findsOneWidget);
    expect(find.text('获取模型'), findsOneWidget);
    expect(actions(), ['hubProfiles']);
  });

  for (final key in [false, true]) {
    testWidgets('${key ? '密钥' : '独立账号'}行直接切换已分配助手的模型，仍需明确确认', (t) async {
      await show(t, [profile(key: key)]);
      if (!key) await tap(t, '账号登录');
      await tap(t, 'Codex · 轻量模型');
      expect(find.textContaining(' · 选择助手'), findsNothing);
      await tap(t, '推理模型');
      expect(find.textContaining('替换当前默认模型'), findsOneWidget);
      expect(find.textContaining('计费'), findsOneWidget);
      expect(actions(), ['hubProfiles']);
      await tap(t, '取消');
      expect(actions(), ['hubProfiles']);
      await tap(t, 'Codex · 轻量模型');
      await tap(t, '推理模型');
      await tap(t, '确认分配');
      expect(actions(), ['hubProfiles', 'hubGrantModel', 'hubProfiles']);
      final id = key ? 'personal-key' : 'personal-account';
      expect(calls[1].$2, {
        'id': '',
        'scope': 'phone',
        'program': 'CODEX',
        'profileId': id,
        'revision': 'route-1',
        'editRevision': 'saved-1',
        'model': 'ds-reason',
        'previousId': id,
        'previousEditRevision': 'saved-1',
        'confirmed': true,
      });
    });
  }

  testWidgets('独立账号在登录页直接暂停，暂停后还能查看用量与模型，不擅自测试和重分配', (t) async {
    await show(t, [profile()], scale: 1.5);
    await tap(t, '账号登录');
    final toggle = find.byType(Switch);
    expect(toggle, findsOneWidget);
    await t.ensureVisible(toggle);
    await t.tap(toggle);
    await t.pumpAndSettle();
    expect(actions(), ['hubProfiles', 'hubAccess', 'hubProfiles']);
    expect(calls[1].$2['access'], {'enabled': false});
    expect(calls[1].$2['profileId'], 'personal-account');
    expect(find.text('已暂停'), findsOneWidget);
    expect(find.text('测试'), findsNothing);
    expect(find.text('分配给助手'), findsNothing);
    expect(find.text('Codex · 轻量模型'), findsNothing);
    await tap(t, '模型');
    expect(find.text('轻量模型'), findsOneWidget);
    expect(find.text('推理模型'), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await tap(t, '用量');
    expect(actions(), [
      'hubProfiles',
      'hubAccess',
      'hubProfiles',
      'hubChannelUsage',
    ]);
    expect(calls.last.$2['profileId'], 'personal-account');
    expect(calls.last.$2['days'], 7);
    expect(t.takeException(), isNull);
  });

  testWidgets('可见不等于已分配，未分配的渠道直接查看模型与测试，不自动发起推理', (t) async {
    await show(t, [profile(key: true, assigned: false)]);
    expect(find.text('Codex · 轻量模型'), findsNothing);
    expect(find.text('分配给助手'), findsOneWidget);
    await tap(t, '模型');
    expect(find.text('推理模型'), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await tap(t, '测试');
    expect(find.textContaining('可能消耗额度'), findsOneWidget);
    expect(actions(), ['hubProfiles']);
  });

  testWidgets('无密钥网关可直接选助手，取消不会开通额度或改变默认值', (t) async {
    await show(t, [
      {
        ...profile(key: true, assigned: false, hidden: true),
        'provider': 'magpie',
        'hasKey': false,
        'noAuth': true,
        'baseUrl': 'http://127.0.0.1:3425/v1',
      },
    ]);
    expect(find.text('分配给助手'), findsNothing);
    await tap(t, '选择助手');
    expect(find.text('可见范围'), findsOneWidget);
    expect(find.text('Codex'), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(actions(), ['hubProfiles']);
    expect(find.text('选择助手'), findsOneWidget);
    expect(t.takeException(), isNull);
  });

  for (final roundTrip in [true, false]) {
    testWidgets('无密钥网关保存前发生${roundTrip ? '切换主机并返回' : '目录刷新'}，丢弃旧的可见范围', (
      t,
    ) async {
      await show(t, [
        {
          ...profile(key: true, assigned: false, hidden: true),
          'provider': 'magpie',
          'hasKey': false,
          'noAuth': true,
        },
      ]);
      await tap(t, '选择助手');
      await tap(t, 'Codex');
      await tap(t, '轻量模型');
      await tap(t, '确定（1）');
      if (roundTrip) {
        chat.apply({'agentScope': 'other'});
        chat.apply({'agentScope': 'phone'});
      } else {
        chat.apply({'channelRevision': 2});
      }
      await t.pumpAndSettle();
      await tap(t, '保存');
      expect(actions(), isNot(contains('hubAccess')));
      expect(actions(), isNot(contains('hubGrantModel')));
      expect(t.takeException(), isNull);
    });
  }

  testWidgets('暂停无密钥渠道后不提供分配或选择入口', (t) async {
    await show(t, [
      {
        ...profile(key: true, assigned: false, enabled: false),
        'provider': 'magpie',
        'hasKey': false,
        'noAuth': true,
      },
    ]);
    expect(find.text('选择助手'), findsNothing);
    expect(find.text('分配给助手'), findsNothing);
    expect(actions(), ['hubProfiles']);
  });

  testWidgets('已分配但不可见时不展示模型或新建授权旁路', (t) async {
    await show(t, [profile(hidden: true)]);
    expect(find.text('Codex · 轻量模型'), findsNothing);
    await tap(t, '按 Agent');
    expect(find.text('个人 DeepSeek'), findsNothing);
    expect(find.textContaining('轻量模型'), findsNothing);
    expect(actions(), ['hubProfiles']);
  });

  testWidgets('改默认模型时收到新目录，旧选择不能写给另一台主机或同名渠道', (t) async {
    await show(t, [profile(key: true)]);
    await tap(t, 'Codex · 轻量模型');
    await tap(t, '推理模型');
    final saved = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '确认分配'))
        .onPressed!;
    chat.apply({'agentScope': 'other-phone'});
    saved();
    await t.pumpAndSettle();
    expect(actions(), ['hubProfiles']);
  });
  testWidgets('只暂停第二条密钥，其他账号的开关、分配和模型不变', (t) async {
    await show(t, [profile(), profile(key: true, assigned: false)]);
    final toggle = find.byType(Switch).last;
    await t.ensureVisible(toggle);
    await t.pumpAndSettle();
    await t.tap(toggle);
    await t.pumpAndSettle();
    expect(actions(), ['hubProfiles', 'hubAccess', 'hubProfiles']);
    expect(calls[1].$2['profileId'], 'personal-key');
    expect(calls[1].$2['access'], {'enabled': false});
    expect(t.widget<Switch>(find.byType(Switch).first).value, isTrue);
    expect(t.widget<Switch>(find.byType(Switch).last).value, isFalse);
    expect(find.text('Codex · 轻量模型'), findsOneWidget);
  });

  testWidgets('主机切走又切回，原开关和旧改模确认不能恢复授权', (t) async {
    await show(t, [profile()]);
    final toggle = t.widget<Switch>(find.byType(Switch)).onChanged!;
    await tap(t, 'Codex · 轻量模型');
    await tap(t, '推理模型');
    final confirm = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '确认分配'))
        .onPressed!;
    chat.apply({'agentScope': 'other'});
    chat.apply({'agentScope': 'phone'});
    confirm();
    await t.pumpAndSettle();
    expect(find.text('账号或会话已变化'), findsOneWidget);
    await tap(t, '返回');
    toggle(false);
    await t.pumpAndSettle();
    expect(actions(), ['hubProfiles']);
  });

  testWidgets('模型下架时明确待选，快捷改模只显示本助手仍有权限的模型', (t) async {
    await show(t, [
      {
        ...profile(),
        'modelAccess': {
          'CODEX': ['ds-reason'],
        },
        'needsChoice': ['CODEX'],
        'choices': <String, String>{},
      },
    ]);
    expect(find.text('Codex · 轻量模型'), findsNothing);
    expect(find.text('Codex · 推理模型'), findsNothing);
    await tap(t, 'Codex · 待选模型');
    expect(find.text('轻量模型'), findsNothing);
    expect(find.text('推理模型'), findsOneWidget);
    expect(actions(), ['hubProfiles']);
  });

  testWidgets('没有用量和模型详情能力时不展示无效入口，不显示不安全的模型别名', (t) async {
    await show(t, [
      {
        ...profile(),
        'modelNames': {'ds-fast': 'https://example.invalid/'},
        'modelSpecAvailable': false,
        'usageAvailable': false,
      },
    ]);
    expect(find.text('模型'), findsNothing);
    expect(find.text('用量'), findsNothing);
    expect(find.textContaining('https://'), findsNothing);
    expect(find.text('Codex · ds-fast'), findsOneWidget);
    expect(actions(), ['hubProfiles']);
  });
}
