// Markdown 和终端依赖 SDK 版 Material 的主题与本地化类型。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  test('流式正文变化不重放历史，换会话不继承上一段内容', () {
    final chat = ChatModel();
    chat.apply({
      'id': 'one',
      'history': [
        {'text': 'old', 'seq': 1},
      ],
    });
    chat.apply({'id': 'one', 'stream': 'new'});
    expect(chat.history.single['text'], 'old');
    chat.apply({'id': 'two'});
    expect(chat.history, isEmpty);
    expect(chat.text('stream'), isEmpty);
  });

  test('连续输入和回声保留输入法组合区，只在操作状态改变时刷新工作台', () async {
    final saved = <int>[];
    final chat = ChatModel(
      dispatch: (name, data) async {
        if (name == 'edit') saved.add(data['edit'] as int);
      },
    );
    chat.apply({'id': 'a', 'draft': '', 'edit': 0});
    var changes = 0;
    chat.addListener(() => changes++);
    for (var i = 1; i <= 80; i++) {
      final value = '字' * i;
      chat.input.value = TextEditingValue(
        text: value,
        selection: TextSelection.collapsed(offset: i),
        composing: TextRange(start: i - 1, end: i),
      );
      chat.edit(value);
      chat.apply({'draft': '字' * (i - 1), 'edit': i - 1});
      chat.apply({'draft': value, 'edit': i});
      expect(chat.input.text, value);
      expect(chat.input.value.composing, TextRange(start: i - 1, end: i));
    }
    expect(changes, 1);
    expect(saved, List.generate(80, (i) => i + 1));
    chat.apply({
      'hints': [
        {'label': '合成候选'},
      ],
    });
    expect(changes, 2);
    chat.apply({'draft': '', 'edit': 80});
    expect(chat.input.text, isEmpty);
    expect(changes, 3);
    chat.dispose();
  });

  test('迟到草稿回声不能覆盖仍在编辑的内容', () {
    final chat = ChatModel();
    chat.apply({'id': 'one', 'draft': '已存'});
    chat.edit('发送后又追加');
    chat.apply({'id': 'one', 'draft': '', 'edit': 0});
    expect(chat.input.text, '发送后又追加');
    chat.apply({'id': 'one', 'draft': '', 'edit': 1});
    expect(chat.input.text, isEmpty);
  });

  test('超长输入不截断、不发送，切回后可继续编辑', () async {
    final sent = <String>[];
    final chat = ChatModel(
      dispatch: (name, args) async {
        sent.add(name);
      },
    );
    chat.apply({'id': 'a', 'draft': ''});
    chat.edit('文' * 64001);
    expect(chat.tooLong, isTrue);
    await chat.action('send');
    expect(sent, isEmpty);
    chat.apply({'id': 'b', 'draft': '其他'});
    expect(chat.input.text, '其他');
    chat.apply({'id': 'a', 'draft': ''});
    expect(chat.input.text.length, 64001);
    chat.edit('已缩短');
    expect(sent, ['edit']);
  });

  testWidgets('纯 SSH 主机无需 DSH 就能选择外部 Agent', (tester) async {
    final sent = <Wire>[];
    final chat = ChatModel(
      dispatch: (name, args) async {
        if (name == 'agent') sent.add(args);
      },
    );
    chat.apply({'id': '', 'sshOnly': true, 'host': '测试机', 'online': false});
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.tap(find.text('选择 Agent'));
    await tester.pumpAndSettle();
    expect(find.text('DSH'), findsNothing);
    await tester.tap(find.text('Codex'));
    await tester.pumpAndSettle();
    expect(sent.single['program'], 'CODEX');
  });

  testWidgets('审批仅转交 DSH，CLI 会话不显示旧审批', (tester) async {
    final sent = <String>[];
    final chat = ChatModel(dispatch: (name, args) async => sent.add(name));
    chat.apply({'id': 'one', 'approval': '待确认'});
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.tap(find.text('查看'));
    await tester.pumpAndSettle();
    expect(sent, ['approval']);
    chat.apply({'id': 'peer', 'cli': true, 'approval': '待确认'});
    await tester.pumpAndSettle();
    expect(find.text('查看'), findsNothing);
    expect(find.text('待确认'), findsNothing);
  });

  testWidgets('CLI 进程可结束保留历史，归档可继续或彻底删除', (tester) async {
    tester.view.physicalSize = const Size(920, 680);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final sent = <(String, Wire)>[];
    final chat = ChatModel(
      dispatch: (name, args) async => sent.add((name, args)),
    );
    const item = {
      'id': 'agent',
      'title': '代码任务',
      'external': true,
      'cwd': 'Codex',
    };
    chat.apply({
      'id': 'dsh',
      'sessions': [item],
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.tap(find.byTooltip('关闭此 Agent'));
    await tester.pumpAndSettle();
    expect(find.text('彻底删除'), findsNothing);
    await tester.tap(find.text('确认关闭'));
    await tester.pumpAndSettle();
    expect(sent.single.$1, 'archiveAgent');
    chat.apply({
      'sessions': [
        {...item, 'archived': true, 'live': false},
      ],
    });
    await tester.pumpAndSettle();
    await tester.tap(find.text('代码任务'));
    expect(sent.last.$1, 'resumeAgent');
    await tester.tap(find.byTooltip('删除归档'));
    await tester.pumpAndSettle();
    expect(find.text('确认关闭'), findsNothing);
    await tester.tap(find.text('彻底删除'));
    await tester.pumpAndSettle();
    expect(sent.last.$1, 'closeAgent');
    expect(sent.length, 3);
    for (final request in sent) {
      expect(request.$2, {
        'id': 'dsh',
        'target': 'agent',
        if (request.$1 != 'resumeAgent') 'connection': '',
        if (request.$1 != 'resumeAgent') 'scope': '',
      });
    }
  });

  testWidgets('侧栏重命名保留当前会话，提交明确指定的其他会话', (tester) async {
    tester.view.physicalSize = const Size(920, 720);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final requests = <Wire>[];
    final chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'rename') requests.add(args);
      },
    );
    chat.apply({
      'id': 'one',
      'sessions': [
        {'id': 'one', 'title': '当前对话'},
        {'id': 'two', 'title': '其他对话'},
      ],
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.longPress(find.text('其他对话'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField), ' 新标题 ');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(requests.single, {'id': 'one', 'target': 'two', 'title': '新标题'});
    expect(chat.id, 'one');
  });

  testWidgets('播报中能同时显示真实收音状态和临时字幕，静音与回退不谎报双工', (tester) async {
    final chat = ChatModel(dispatch: (_, _) async {});
    chat.apply({
      ...sample,
      'running': false,
      'voice': 'speaking',
      'hearing': true,
      'duplex': true,
      'caption': '正在播报的回答',
      'micLevel': 65,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.tap(find.byTooltip('语音通话'));
    await tester.pumpAndSettle();
    expect(find.text('全双工 · 正在收音'), findsOneWidget);
    expect(find.text('可以直接开口打断'), findsOneWidget);
    chat.apply({'id': 'one', 'partial': '先等一下'});
    await tester.pump();
    expect(find.text('正在播报的回答'), findsOneWidget);
    expect(find.text('先等一下'), findsOneWidget);
    chat.apply({'id': 'one', 'muted': true});
    await tester.pumpAndSettle();
    expect(find.text('已静音'), findsOneWidget);
    expect(find.text('全双工 · 正在收音'), findsNothing);
    expect(find.text('先等一下'), findsNothing);
    chat.apply({
      'id': 'one',
      'muted': false,
      'duplex': false,
      'hearing': false,
    });
    await tester.pumpAndSettle();
    expect(find.text('兼容模式 · 交替收音'), findsOneWidget);
    expect(find.byTooltip('打断'), findsOneWidget);
  });

  testWidgets('横屏小窗长字幕也能打断和挂断', (tester) async {
    final calls = <String>[];
    final chat = ChatModel(dispatch: (method, _) async => calls.add(method));
    chat.apply({
      ...sample,
      'running': false,
      'voice': 'speaking',
      'caption': '长字幕' * 100,
      'partial': '我也在说话',
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.tap(find.byTooltip('语音通话'));
    await tester.pumpAndSettle();
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(240, 180);
    addTearDown(tester.view.reset);
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('打断').hitTestable());
    await tester.tap(find.byTooltip('挂断').hitTestable());
    await tester.pumpAndSettle();
    expect(calls, containsAllInOrder(['interrupt', 'hangup']));
    expect(tester.takeException(), isNull);
  });

  testWidgets('代码卡片允许写入草稿，不自动发送或执行', (tester) async {
    final calls = <String>[];
    final chat = ChatModel(dispatch: (method, _) async => calls.add(method));
    const fence = '\x60\x60\x60';
    chat.apply({
      'id': 'cli',
      'cli': true,
      'live': true,
      'agent': 'Codex',
      'history': [
        {'seq': 1, 'text': '示例\n\n${fence}sh\necho hello\n$fence'},
      ],
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    expect(find.byTooltip('复制代码'), findsOneWidget);
    await tester.tap(find.byTooltip('插入草稿'));
    await tester.pumpAndSettle();
    expect(chat.input.text, 'echo hello');
    expect(calls, ['edit']);
  });

  for (final exit in ['挂断按钮', '系统返回', '切换会话']) {
    testWidgets('$exit 在退场动画前立即挂断，页面销毁不会再次挂断', (tester) async {
      final ended = <String>[];
      final chat = ChatModel(
        dispatch: (method, args) async {
          if (method == 'hangup') ended.add(args['id'] as String);
        },
      );
      chat.apply({...sample, 'running': false, 'voice': 'listening'});
      await tester.pumpWidget(DouyaApp(chat: chat));
      await tester.tap(find.byTooltip('语音通话'));
      await tester.pumpAndSettle();
      final page = tester.state(find.byType(CallPage));
      if (exit == '挂断按钮') {
        await tester.tap(find.byTooltip('挂断'));
      } else if (exit == '系统返回') {
        await tester.binding.handlePopRoute();
      } else {
        chat.apply({'id': 'two'});
      }
      expect(page.mounted, isTrue);
      expect(ended, ['one']);
      await tester.pumpAndSettle();
      expect(page.mounted, isFalse);
      expect(ended, ['one']);
    });
  }

  for (final width in [320.0, 412.0, 920.0]) {
    testWidgets('会话、插话与工具明细在 ${width}px 可操作', (tester) async {
      tester.view.physicalSize = Size(width, 720);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final actions = <String>[];
      final chat = ChatModel(
        dispatch: (method, args) async {
          actions.add(method);
        },
      );
      chat.apply(sample);
      await tester.pumpWidget(DouyaApp(chat: chat));
      await tester.pump(const Duration(milliseconds: 320));
      expect(find.text('修复搜索框焦点'), findsWidgets);
      await tester.tap(find.textContaining('2 个步骤').first);
      await tester.pump(const Duration(milliseconds: 320));
      expect(find.textContaining('git status'), findsWidgets);
      await tester.enterText(find.byType(TextField).last, '也检查夜间模式');
      await tester.pump();
      if (width <= 412) {
        expect(
          tester.getCenter(find.byTooltip('排队发送')).dx,
          greaterThan(width - 60),
        );
      }
      await tester.tap(find.byTooltip('排队发送'));
      await tester.pump();
      expect(actions, contains('send'));
      expect(tester.takeException(), isNull);
    });
  }
}

final sample = {
  'id': 'one',
  'title': '修复搜索框焦点',
  'host': '本机',
  'running': true,
  'live': true,
  'cwd': '/workspaces/tanuki',
  'sessions': [
    {'id': 'one', 'title': '修复搜索框焦点'},
  ],
  'history': [
    {'seq': 1, 'user': true, 'text': '打开搜索框时自动聚焦，返回后保留已输入的内容。'},
    {
      'seq': 2,
      'steps': [
        {'name': 'shell', 'status': 'SUCCESS', 'command': 'git status'},
        {'name': 'edit', 'status': 'SUCCESS', 'output': '更新了 SearchField.kt'},
      ],
    },
    {'seq': 3, 'text': '已将焦点请求移到搜索框首次显示时。现在返回列表再打开，搜索词会保留。'},
  ],
};
