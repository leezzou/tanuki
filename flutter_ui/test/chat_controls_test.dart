// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  const model = 'deepseek-v4-pro';
  const cli = <String, dynamic>{
    'id': 'current',
    'agentScope': 'phone-1',
    'cli': true,
    'live': true,
    'agent': 'Codex',
    'program': 'CODEX',
    'cwd': '/workspaces/tulip',
    'currentChannelId': 'chosen',
    'currentModel': model,
    'effortAvailable': true,
    'effortMarker': 'current/1',
  };
  Wire profile(String id, String name, {String program = 'CODEX'}) => {
    'id': id,
    'name': name,
    'provider': 'openai',
    'baseUrl': 'https://invalid.example',
    'enabled': true,
    'shared': true,
    'hasKey': true,
    'visible': [program],
    'models': [model, 'deepseek-flash'],
    'model': 'deepseek-flash',
    'choices': {program: 'deepseek-flash'},
    'modelAccess': {
      program: [model],
    },
  };
  final calls = <(String, Wire)>[];
  final opened = <String>[];
  final settings = find.byTooltip('设备与助手');
  late ChatModel chat;

  Future<void> mount(
    WidgetTester t, {
    Wire? data,
    List<Wire>? profiles,
    double width = 390,
    double scale = 1,
    bool full = false,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = Size(width, 700);
    addTearDown(t.view.reset);
    calls.clear();
    opened.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubProfiles') {
          return {
            'profiles':
                profiles ??
                [profile('different', '同名模型的其他渠道'), profile('chosen', '研发账号')],
            'hasProfiles': true,
            'compatible': {
              'openai': ['CODEX', 'DSH'],
            },
          };
        }
        if (method == 'hubCatalog') return {'models': [], 'failures': []};
        return null;
      },
    );
    chat.apply(data ?? cli);
    await t.pumpWidget(
      full
          ? DouyaApp(chat: chat)
          : MaterialApp(
              home: Scaffold(
                body: MediaQuery(
                  data: MediaQueryData(
                    size: Size(width, 700),
                    textScaler: TextScaler.linear(scale),
                  ),
                  child: Align(
                    alignment: Alignment.bottomCenter,
                    child: ListenableBuilder(
                      listenable: chat,
                      builder: (context, _) =>
                          Composer(chat: chat, open: opened.add),
                    ),
                  ),
                ),
              ),
            ),
    );
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, Finder target) async {
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  testWidgets('只在查看时读取当前获准的渠道，不按同名模型或新会话默认值猜测', (t) async {
    await mount(t);
    expect(calls, isEmpty);
    await tap(t, settings);
    expect(find.text('这台手机'), findsOneWidget);
    expect(find.text('Codex'), findsWidgets);
    expect(find.textContaining('研发账号'), findsOneWidget);
    expect(find.textContaining(model), findsOneWidget);
    expect(find.textContaining('其他渠道'), findsNothing);
    expect(find.textContaining('invalid.example'), findsNothing);
    expect(find.textContaining('deepseek-flash'), findsNothing);
    expect(find.text('/workspaces/tulip'), findsOneWidget);
    expect(calls.map((e) => e.$1), ['hubProfiles']);
    chat.apply({'stream': '正在检查'});
    await t.pumpAndSettle();
    expect(calls, hasLength(1));
    expect(find.textContaining('研发账号'), findsOneWidget);
    await tap(t, find.text('渠道与模型'));
    expect(opened, ['model']);
    expect(calls, hasLength(1));
  });

  testWidgets('手机 DSH 只按实际供应商绑定的渠道核对，不读 CLI 上次的选择', (t) async {
    await mount(
      t,
      data: {
        'id': 'thread-2',
        'online': true,
        'agent': 'DSH',
        'currentModel': model,
        'currentChannelId': 'cli-old',
        'currentProvider': 'douya-chosen',
      },
      profiles: [
        profile('chosen', '当前 DSH 渠道', program: 'DSH'),
        profile('cli-old', '上次的渠道', program: 'DSH'),
      ],
    );
    await tap(t, settings);
    expect(find.textContaining('当前 DSH 渠道'), findsOneWidget);
    expect(find.textContaining('上次的渠道'), findsNothing);
    expect(calls.single.$1, 'hubProfiles');
    await tap(t, find.text('渠道与模型'));
    expect(opened, ['model']);
  });

  testWidgets('模型快捷键直达当前渠道和模型列表，还能打开管理渠道', (t) async {
    await mount(t, full: true, data: {...cli, 'draft': '继续检查'});
    await tap(t, find.byTooltip('切换模型'));
    expect(find.text('当前渠道  研发账号'), findsOneWidget);
    expect(find.text('当前渠道  同名模型的其他渠道'), findsNothing);
    expect(find.text('管理渠道'), findsOneWidget);
    expect(find.byIcon(Icons.check_circle_rounded), findsOneWidget);
    await tap(t, find.text('管理渠道'));
    expect(find.text('按渠道'), findsOneWidget);
    expect(chat.input.text, '继续检查');
    expect(calls.map((e) => e.$1), everyElement('hubProfiles'));
  });

  testWidgets('切换可见范围、撤销授权或停用后不显示旧来源，不暴露地址', (t) async {
    final rows = <Wire>[];
    await mount(t, profiles: rows);
    for (final row in <Wire>[
      profile('chosen', '其他助手专用', program: 'CLAUDE'),
      {...profile('chosen', '已暂停'), 'enabled': false},
      {...profile('chosen', '不兼容'), 'provider': 'unsupported'},
      {...profile('chosen', '未登录'), 'account': true, 'signedIn': false},
      {
        ...profile('chosen', '模型被移除'),
        'modelAccess': {
          'CODEX': ['deepseek-flash'],
        },
      },
      profile('chosen', 'https://private.invalid'),
      profile('chosen', '合成标记 · Bearer test-only'),
    ]) {
      rows
        ..clear()
        ..add(row);
      await tap(t, settings);
      expect(find.textContaining(row['name'] as String), findsNothing);
      await t.binding.handlePopRoute();
      await t.pumpAndSettle();
    }
    rows
      ..clear()
      ..add(profile('chosen', '研发账号'));
    await tap(t, settings);
    expect(find.textContaining('研发账号'), findsOneWidget);
    chat.apply({'channelRevision': 2});
    await t.pumpAndSettle();
    expect(find.text('会话已变化，请重新打开'), findsOneWidget);
    expect(find.textContaining('研发账号'), findsNothing);
    expect(opened, isEmpty);
    expect(calls.map((e) => e.$1), everyElement('hubProfiles'));
  });

  testWidgets('同名电脑更换连接时旧面板不得跨设备执行', (t) async {
    await mount(
      t,
      data: {
        ...cli,
        'remote': true,
        'sshOnly': true,
        'host': '工作站',
        'agentScope': 'ssh-1',
      },
    );
    await tap(t, settings);
    expect(find.textContaining('工作站'), findsWidgets);
    expect(find.text('登录 / API Key'), findsNothing);
    expect(find.byTooltip('本轮思考强度'), findsNothing);
    expect(calls, isEmpty);
    chat.apply({'agentScope': 'ssh-2'});
    await t.pumpAndSettle();
    expect(find.text('会话已变化，请重新打开'), findsOneWidget);
    expect(find.text('项目访问权限'), findsNothing);
    expect(opened, isEmpty);
    expect(calls, isEmpty);
  });

  testWidgets('执行设备只在明确点击另一台在线设备后按对应票据切换', (t) async {
    await mount(
      t,
      data: {
        ...cli,
        'currentChannelId': '',
        'hosts': [
          {
            'id': 'local',
            'token': 't1',
            'kind': 'phone',
            'online': true,
            'name': '这台手机',
            'current': true,
          },
          {
            'id': 'remote',
            'token': 't2',
            'kind': 'ssh',
            'online': true,
            'name': '书房电脑',
          },
          {
            'id': 'off',
            'token': 't3',
            'kind': 'desktop',
            'online': false,
            'name': '离线电脑',
          },
        ],
      },
    );
    await tap(t, settings);
    await tap(t, find.text('执行设备'));
    expect(find.text('离线电脑'), findsNothing);
    expect(calls, isEmpty);
    await tap(t, find.text('书房电脑'));
    expect(calls.single.$1, 'hostPick');
    expect(calls.single.$2, {'id': 'current', 'token': 't2'});
  });

  testWidgets('远端重新连接或项目会话已被取代，旧点击无法选中新目标', (t) async {
    const phone = {
      'id': 'here',
      'current': true,
      'kind': 'phone',
      'token': 'p',
      'online': true,
    };
    const remote = {
      'id': 'other',
      'kind': 'ssh',
      'token': 'old',
      'online': true,
      'name': '书房电脑',
    };
    const project = {
      'id': 'next',
      'external': true,
      'live': true,
      'program': 'CODEX',
      'connection': 'initial',
      'cwd': '/workspaces/iris',
      'title': '花园计划',
    };
    await mount(
      t,
      data: {
        ...cli,
        'currentChannelId': '',
        'hosts': [phone, remote],
        'sessions': [project],
      },
    );
    VoidCallback target(String label) => t
        .widget<ListTile>(
          find
              .ancestor(of: find.text(label), matching: find.byType(ListTile))
              .first,
        )
        .onTap!;
    await tap(t, settings);
    await tap(t, find.text('执行设备'));
    final oldHost = target('书房电脑');
    chat.apply({
      'hosts': [
        phone,
        {...remote, 'token': 'replacement'},
      ],
    });
    oldHost();
    await t.pumpAndSettle();
    expect(calls, isEmpty);
    await tap(t, settings);
    await tap(t, find.text('工作目录'));
    final oldProject = target('/workspaces/iris');
    chat.apply({
      'sessions': [
        {...project, 'connection': 'replacement'},
      ],
    });
    oldProject();
    await t.pumpAndSettle();
    expect(calls, isEmpty);
    expect(opened, isEmpty);
  });

  testWidgets('工作目录只切到同主机同助手已有的会话，不用项目授权代替切换', (t) async {
    const other = {
      'id': 'next',
      'external': true,
      'live': true,
      'program': 'CODEX',
      'connection': 'new',
      'cwd': '/workspaces/iris',
      'title': '花园计划',
    };
    await mount(
      t,
      data: {
        ...cli,
        'currentChannelId': '',
        'localExtensions': true,
        'agentToolsAvailable': true,
        'sessions': [
          other,
          {...other, 'id': 'other', 'program': 'CLAUDE', 'cwd': '/other'},
          {...other, 'id': 'closed', 'archived': true, 'cwd': '/removed'},
          {...other, 'id': 'fake', 'cwd': 'Codex'},
        ],
      },
    );
    await tap(t, settings);
    expect(find.text('项目访问权限'), findsOneWidget);
    await tap(t, find.text('工作目录'));
    expect(find.text('/other'), findsNothing);
    expect(find.text('/removed'), findsNothing);
    expect(calls, isEmpty);
    await tap(t, find.text('/workspaces/iris'));
    expect(calls.single.$1, 'select');
    expect(calls.single.$2, {'id': 'current', 'target': 'next'});
  });

  testWidgets('手机没有可用模型也可进入账号页或助手安装，保留草稿', (t) async {
    await mount(
      t,
      data: {
        ...cli,
        'agentChannelBlocked': true,
        'modelStatus': '渠道不可用',
        'draft': '未发送',
      },
    );
    await tap(t, settings);
    expect(find.textContaining('研发账号'), findsNothing);
    expect(find.textContaining(model), findsNothing);
    await tap(t, find.text('账号与模型'));
    expect(opened, ['accounts']);
    await tap(t, settings);
    await tap(t, find.text('助手'));
    expect(opened, ['accounts', 'agents']);
    expect(calls, isEmpty);
    expect(chat.input.text, '未发送');
  });

  testWidgets('思考只影响当前轮，快捷入口不发消息和变更计费', (t) async {
    await mount(t, width: 320, scale: 1.5);
    await tap(t, settings);
    await tap(t, find.text('本轮思考强度'));
    await tap(t, find.text('高'));
    expect(chat.requestedEffort, 'high');
    expect(calls.map((e) => e.$1), ['hubProfiles']);
    expect(opened, isEmpty);
    expect(t.takeException(), isNull);
  });

  testWidgets('小屏带键盘运行中能看到停止与插话，不自动发送也不改草稿', (t) async {
    await mount(
      t,
      width: 320,
      full: true,
      data: {
        'id': 'first',
        'agent': 'DSH',
        'running': true,
        'online': true,
        'textPercent': 120,
        'draft': '先别发送',
        'history': [
          {'seq': 1, 'user': true, 'text': '检查目录'},
        ],
        'currentModel': model,
      },
    );
    chat.keyboardPixels.value = 335;
    await t.pumpAndSettle();
    for (final tip in ['停止回复', '排队发送', '立即插话', '设备与助手']) {
      expect(find.byTooltip(tip).hitTestable(), findsOneWidget);
    }
    await tap(t, settings);
    expect(find.text('渠道与模型'), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(chat.input.text, '先别发送');
    expect(calls, isEmpty);
    expect(t.takeException(), isNull);
    await t.tap(find.byTooltip('停止回复'));
    await t.pump();
    expect(calls.single.$1, 'stop');
  });
}
