// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  late List<Wire> servers, skills;
  const instruction = '先列出计划，再等我确认。';
  late int revision;
  late bool deny;
  Future<void> open(
    WidgetTester tester, {
    bool ready = true,
    bool? httpReady,
    bool selectionRequired = false,
    bool invalidSelection = false,
    bool projectRequired = false,
    bool maintenance = false,
    bool empty = false,
    bool dsh = false,
    bool ssh = false,
    bool remote = false,
    String program = 'CLAUDE',
    String id = 'one',
  }) async {
    deny = false;
    revision = 13;
    calls = [];
    servers = empty
        ? []
        : [
            {
              'name': 'docs',
              'enabled': true,
              'http': true,
              'agents': ['CLAUDE'],
            },
            {
              'name': 'shell-tools',
              'enabled': false,
              'http': false,
              'agents': <String>[],
            },
          ];
    skills = empty
        ? []
        : [
            {
              'name': 'Plan_v2',
              'enabled': true,
              'description': '先列计划',
              'agents': ['CLAUDE'],
            },
          ];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubExtList') return {'servers': [], 'skills': []};
        if (method == 'hubExtLocalList')
          return {
            'revision': revision,
            'ready': ready,
            if (invalidSelection) 'probeIssue': 'selection',
            if (httpReady != null) 'httpReady': httpReady,
            'agents': [
              {'program': 'CLAUDE', 'title': 'Claude Code'},
              {'program': 'CODEX', 'title': 'Codex'},
              {'program': 'PI', 'title': 'Pi'},
            ],
            'servers': servers.map(Wire.of).toList(),
            'skills': skills.map(Wire.of).toList(),
          };
        if (method == 'edit') return true;
        if (method != 'hubExtLocalServer' && method != 'hubExtLocalSkill')
          throw StateError('不允许的调用');
        if (deny || args['revision'] != revision)
          throw const FormatException('synthetic-detail');
        final rows = method == 'hubExtLocalServer' ? servers : skills;
        final name = args['name'];
        final a = args['agents'] as List?;
        if (args['op'] == 'create') {
          rows.add({
            'name': name,
            'enabled': a!.isNotEmpty,
            'agents': a,
            if (method == 'hubExtLocalServer')
              'http': args['http']
            else
              'description': args['description'],
          });
        } else {
          final row = rows.firstWhere((r) => r['name'] == name);
          switch (args['op']) {
            case 'read':
              return {'body': instruction};
            case 'probe':
              if (maintenance) return {'ok': false, 'issue': 'maintenance'};
              if (projectRequired) return {'ok': false, 'issue': 'project'};
              if (selectionRequired) return {'ok': false, 'issue': 'selection'};
              return {'ok': true, 'count': 4, 'ms': 21};
            case 'access':
              row['agents'] = a!;
              if (a.isEmpty) row['enabled'] = false;
            case 'enabled':
              if ((row['agents'] as List).isEmpty) throw StateError('请分配助手');
              row['enabled'] = args['enabled'];
            case 'remove':
              rows.remove(row);
            default:
              throw StateError('未支持的操作');
          }
        }
        revision++;
        return true;
      },
    );
    chat.apply({
      'id': id,
      'host': '手机',
      'online': id.isNotEmpty,
      'cli': program.isNotEmpty,
      'program': program,
      'localExtensions': true,
      'localDshExtensions': dsh,
      'remote': remote,
      'sshOnly': ssh,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    showExtensions(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
  }

  Future<void> tap(WidgetTester tester, Finder finder) async {
    expect(finder, findsOneWidget);
    await tester.ensureVisible(finder);
    await tester.pumpAndSettle();
    await tester.tap(finder);
    await tester.pumpAndSettle();
  }

  Future<void> text(WidgetTester tester, String title) {
    final chip = find.widgetWithText(FilterChip, title);
    return tap(tester, chip.evaluate().isEmpty ? find.text(title) : chip);
  }

  Future<void> menu(WidgetTester tester, String title) =>
      tap(tester, find.byTooltip('管理 $title'));
  final fields = find.byType(TextFormField);

  testWidgets('没安装环境或助手也能保存，HTTP 地址拒绝内嵌账号及参数', (tester) async {
    await open(tester, ready: false, empty: true, program: '', id: '');
    expect(calls.single.$1, 'hubExtLocalList');
    expect(find.text('MCP'), findsOneWidget);
    expect(find.text('技能'), findsOneWidget);
    expect(find.byTooltip('更多扩展'), findsNothing);
    await text(tester, '添加 MCP 服务器');
    await tester.enterText(fields.first, 'demo');
    for (final url in [
      'http://example.invalid/mcp',
      'https://a:b@example.invalid',
      'https://example.invalid?query',
      'https://example.invalid#fragment',
      'https://@example.invalid',
      'https://example.invalid:99999',
    ]) {
      await tester.enterText(fields.at(1), url);
      await text(tester, '添加');
      expect(calls, hasLength(1));
    }
    await tester.enterText(fields.at(1), 'http://127.0.0.1:2210/mcp');
    await text(tester, '添加');
    expect(calls[1].$1, 'hubExtLocalServer');
    expect(calls[1].$2, {
      'id': '',
      'revision': 13,
      'op': 'create',
      'name': 'demo',
      'http': true,
      'url': 'http://127.0.0.1:2210/mcp',
      'agents': [],
    });
    expect(find.text('demo'), findsOneWidget);
    expect(find.textContaining('2210'), findsNothing);
    await menu(tester, 'demo');
    expect(find.textContaining('运行环境就绪后'), findsWidgets);
    expect(calls.where((e) => e.$2['op'] == 'probe'), isEmpty);
  });

  testWidgets('命令按行分参，创建仅启用手选助手，失败保留表单', (tester) async {
    await open(tester, empty: true);
    await text(tester, '添加 MCP 服务器');
    await text(tester, '命令');
    await tester.enterText(fields.first, 'test_tools');
    await tester.enterText(fields.at(1), 'node');
    for (final invalid in ['../tool', 'node index.js']) {
      await tester.enterText(fields.at(1), invalid);
      await text(tester, '添加');
      expect(calls, hasLength(1));
    }
    await tester.enterText(fields.at(1), 'node');
    await tester.enterText(fields.last, 'a\n' * 65);
    await text(tester, '添加');
    expect(calls, hasLength(1));
    await tester.enterText(fields.last, 'my script.mjs\n--stdio');
    await text(tester, 'Codex');
    await text(tester, 'Pi');
    deny = true;
    await text(tester, '添加');
    expect(find.text('test_tools'), findsOneWidget);
    expect(find.textContaining('synthetic-detail'), findsNothing);
    deny = false;
    await text(tester, '添加');
    final call = calls.lastWhere((e) => e.$2['op'] == 'create');
    expect(call.$1, 'hubExtLocalServer');
    expect(call.$2, {
      'id': 'one',
      'revision': 13,
      'op': 'create',
      'name': 'test_tools',
      'http': false,
      'command': 'node',
      'args': ['my script.mjs', '--stdio'],
      'agents': ['CODEX', 'PI'],
    });
    expect(servers.single['enabled'], true);
    expect(find.textContaining('my script.mjs'), findsNothing);
  });

  testWidgets('分配可清空，开关从未分配状态启用时复核新版本与可见范围', (tester) async {
    await open(tester);
    await text(tester, 'docs');
    await text(tester, 'Claude Code');
    await text(tester, '保存');
    expect(calls[1].$2, {
      'id': 'one',
      'op': 'access',
      'name': 'docs',
      'revision': 13,
      'agents': [],
    });
    expect(servers.first['enabled'], false);
    await tap(tester, find.byTooltip('启用 docs'));
    await text(tester, 'Pi');
    await text(tester, '授权并启用');
    final writes = calls
        .where((e) => e.$1 == 'hubExtLocalServer')
        .map((e) => e.$2)
        .toList();
    expect(writes[1], {
      'id': 'one',
      'op': 'access',
      'name': 'docs',
      'revision': 14,
      'agents': ['PI'],
    });
    expect(writes[2], {
      'id': 'one',
      'op': 'enabled',
      'name': 'docs',
      'revision': 15,
      'enabled': true,
    });
    await tap(tester, find.byTooltip('停用 docs'));
    expect(servers.first['enabled'], false);
    expect(servers.first['agents'], ['PI']);
  });

  testWidgets('仅缺 npm 时 HTTP 经确认读取工具列表，不启用本机命令', (tester) async {
    await open(tester, ready: false, httpReady: true, program: '', id: '');
    expect(calls.single.$1, 'hubExtLocalList');
    await menu(tester, 'docs');
    await text(tester, '检测连接');
    expect(find.text('将连接已保存的地址，读取工具列表。'), findsOneWidget);
    await text(tester, '取消');
    expect(calls, hasLength(1));
    await menu(tester, 'docs');
    await text(tester, '检测连接');
    await text(tester, '确认检测');
    expect(calls.last.$2['op'], 'probe');
    expect(calls.last.$2['name'], 'docs');
    expect(find.textContaining('4 个工具'), findsWidgets);
    await menu(tester, 'shell-tools');
    expect(find.text('检测连接'), findsNothing);
    expect(find.text('修复 npm 后可检测'), findsOneWidget);
    expect(calls.where((c) => c.$2['op'] == 'probe'), hasLength(1));
  });

  testWidgets('运行方式待确认时不允许检测，但保留本机扩展管理入口', (tester) async {
    await open(tester, ready: false, httpReady: false, invalidSelection: true);
    await menu(tester, 'docs');
    expect(find.text('检测连接'), findsNothing);
    expect(find.text('确认运行方式后可检测'), findsOneWidget);
    expect(find.text('分配助手'), findsOneWidget);
    expect(calls.single.$1, 'hubExtLocalList');
  });

  testWidgets('环境已停止时 HTTP 也不能检测，保留设置入口', (tester) async {
    await open(tester, ready: false, httpReady: false);
    await menu(tester, 'docs');
    expect(find.text('检测连接'), findsNothing);
    expect(find.text('运行环境就绪后可检测'), findsOneWidget);
    expect(find.text('分配助手'), findsOneWidget);
    expect(calls.single.$1, 'hubExtLocalList');
  });

  testWidgets('本机维护时提示等待，不误报 MCP 配置错误或自动重试', (tester) async {
    await open(tester, maintenance: true);
    await menu(tester, 'docs');
    await text(tester, '检测连接');
    await text(tester, '确认检测');
    expect(find.textContaining('请等本机安装、更新或登录结束后重试。'), findsOneWidget);
    expect(find.textContaining('检查服务配置'), findsNothing);
    expect(calls.where((entry) => entry.$2['op'] == 'probe'), hasLength(1));
  });

  testWidgets('项目映射失效不能误报 MCP 服务错误或自动重试', (tester) async {
    await open(tester, projectRequired: true);
    await menu(tester, 'docs');
    await text(tester, '检测连接');
    await text(tester, '确认检测');
    expect(find.textContaining('重新选择或取消项目映射'), findsOneWidget);
    expect(find.textContaining('检查服务配置'), findsNothing);
    expect(calls.where((entry) => entry.$2['op'] == 'probe'), hasLength(1));
  });

  testWidgets('手动选择失效时提示检查运行方式，不误报 MCP 配置错误', (tester) async {
    await open(tester, selectionRequired: true);
    await menu(tester, 'docs');
    await text(tester, '检测连接');
    await text(tester, '确认检测');
    expect(find.textContaining('请在「运行环境」中确认运行方式'), findsOneWidget);
    expect(find.textContaining('检查服务配置'), findsNothing);
    expect(calls.where((entry) => entry.$2['op'] == 'probe'), hasLength(1));
    await menu(tester, 'shell-tools');
    expect(find.text('确认运行方式后可检测'), findsOneWidget);
    expect(find.text('检测连接'), findsNothing);
  });

  testWidgets('探测与删除各自确认，切换后即使回到原主机也不可提交', (tester) async {
    await open(tester);
    await menu(tester, 'docs');
    await text(tester, '检测连接');
    expect(calls, hasLength(1));
    await text(tester, '确认检测');
    expect(calls.last.$2, {
      'id': 'one',
      'op': 'probe',
      'name': 'docs',
      'revision': 13,
    });
    expect(find.textContaining('4 个工具'), findsWidgets);
    await menu(tester, 'docs');
    await text(tester, '删除');
    chat.apply({'remote': true});
    chat.apply({'remote': false});
    await tester.pumpAndSettle();
    await text(tester, '确认删除');
    expect(calls.where((c) => c.$2['op'] == 'remove'), isEmpty);
    expect(find.textContaining('主机或会话已切换'), findsOneWidget);
  });
  testWidgets('本机技能按 UTF-8 限制正文，沿用扩展名称格式与权限', (tester) async {
    await open(tester, empty: true);
    await text(tester, '技能');
    await text(tester, '新建技能');
    await tester.enterText(fields.first, '2.Test_name');
    await tester.enterText(fields.at(1), '说明示例');
    await tester.enterText(fields.last, '中' * 5500);
    await text(tester, '创建');
    expect(calls, hasLength(1));
    await tester.enterText(fields.last, '先阅读任务。');
    await text(tester, 'Claude Code');
    await text(tester, '创建');
    expect(calls[1].$1, 'hubExtLocalSkill');
    expect(calls[1].$2, {
      'id': 'one',
      'op': 'create',
      'name': '2.Test_name',
      'revision': 13,
      'description': '说明示例',
      'body': '先阅读任务。',
      'agents': ['CLAUDE'],
    });
    expect(find.textContaining('先阅读任务。'), findsNothing);
    await menu(tester, '2.Test_name');
    await text(tester, '删除');
    await text(tester, '确认删除');
    expect(skills, isEmpty);
  });

  testWidgets('技能点击后预览，确认后追加到已有草稿，不发送', (tester) async {
    await open(tester);
    chat.input.text = '请帮我';
    await text(tester, '技能');
    expect(calls, hasLength(1));
    await text(tester, 'Plan_v2');
    expect(calls.last.$2, {
      'id': 'one',
      'op': 'read',
      'name': 'Plan_v2',
      'revision': 13,
    });
    expect(chat.input.text, '请帮我');
    expect(find.text(instruction), findsOneWidget);
    await text(tester, '插入草稿');
    expect(chat.input.text, '请帮我\n$instruction');
    expect(calls.last.$1, 'edit');
    expect(calls.where((c) => c.$1 == 'send'), isEmpty);
  });

  testWidgets('未授权助手只能由用户预览，不出现插入按钮', (tester) async {
    await open(tester, program: 'PI');
    await text(tester, '技能');
    await text(tester, 'Plan_v2');
    expect(find.text(instruction), findsOneWidget);
    expect(find.text('插入草稿'), findsNothing);
    expect(chat.input.text, isEmpty);
    await text(tester, '关闭');
    await menu(tester, 'Plan_v2');
    await text(tester, '分配助手');
    await text(tester, 'Pi');
    await text(tester, '保存');
    expect(calls[calls.length - 2].$1, 'hubExtLocalSkill');
    expect(calls[calls.length - 2].$2['agents'], ['CLAUDE', 'PI']);
  });

  testWidgets('查看技能期间授权变化，不插入旧内容', (tester) async {
    await open(tester);
    await text(tester, '技能');
    await text(tester, 'Plan_v2');
    revision++;
    await text(tester, '插入草稿');
    expect(chat.input.text, isEmpty);
    expect(calls.where((c) => c.$1 == 'edit'), isEmpty);
  });

  testWidgets('DSH 专属配置为独立入口，返回仍在本机列表', (tester) async {
    await open(tester, dsh: true);
    expect(calls.single.$1, 'hubExtLocalList');
    await tap(tester, find.byTooltip('更多扩展'));
    await text(tester, 'DSH 专属扩展');
    expect(calls.last.$1, 'hubExtList');
    expect(find.text('DSH 专属扩展'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('docs'), findsOneWidget);
  });

  testWidgets('从新增页切换助手再切回，旧表单不能越过目标校验', (tester) async {
    await open(tester);
    await text(tester, '添加 MCP 服务器');
    await tester.enterText(fields.first, 'demo');
    await tester.enterText(fields.at(1), 'https://example.invalid/');
    chat.apply({'program': 'CODEX'});
    chat.apply({'program': 'CLAUDE'});
    await tester.pumpAndSettle();
    await text(tester, '添加');
    expect(calls, hasLength(1));
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.textContaining('主机或会话已切换'), findsOneWidget);
  });

  testWidgets('窄屏大字可操作扩展、分配助手和返回，切换标签不复位', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 624);
    tester.platformDispatcher.textScaleFactorTestValue = 1.45;
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await open(tester, dsh: true);
    await tap(tester, find.byTooltip('更多扩展'));
    await text(tester, '刷新扩展');
    await text(tester, '技能');
    await menu(tester, 'Plan_v2');
    await text(tester, '分配助手');
    await text(tester, 'Pi');
    await text(tester, '保存');
    expect(find.text('新建技能'), findsOneWidget);
    expect(skills.single['agents'], ['CLAUDE', 'PI']);
    await text(tester, '新建技能');
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('Plan_v2'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  for (final ssh in [true, false]) {
    testWidgets('远程标记优先于本机，SSH 模式 $ssh', (tester) async {
      await open(tester, remote: !ssh, ssh: ssh, dsh: true);
      expect(calls.single.$1, 'hubExtList');
      expect(find.byTooltip('更多扩展'), findsNothing);
    });
  }
}
