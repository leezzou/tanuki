// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  const single = {
    'title': '请选择主题',
    'type': 'single',
    'choices': [
      {'label': '浅色', 'description': '用于白天'},
      {'label': '深色'},
    ],
  };
  const multi = {
    'title': '需要哪些版本',
    'type': 'multi',
    'choices': [
      {'label': '手机'},
      {'label': '电脑'},
    ],
  };
  const free = {'title': '补充内容', 'type': 'text'};
  const consent = {
    'title': '本次申请',
    'type': 'single',
    'intent': 'approval',
    'detail': '仅本次查阅合成文件',
    'choices': [
      {'label': '同意本次', 'action': 'approve'},
      {'label': '拒绝本次', 'action': 'reject'},
      {'label': '总是同意', 'action': 'rememberApprove'},
      {'label': '始终拒绝', 'action': 'rememberReject'},
    ],
  };
  final writes = <Wire>[];
  late ChatModel chat;
  Wire request(List<Wire> items, {String key = 'first', bool late = false}) => {
    'key': key,
    'items': items,
    'continued': late,
  };
  Future<void> mount(
    WidgetTester t,
    List<Wire> rows, {
    bool cli = false,
  }) async {
    writes.clear();
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(380, 800);
    addTearDown(t.view.reset);
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'questionReply') {
          writes.add(args);
          chat.apply({'questions': <Wire>[]});
          return true;
        }
        return null;
      },
    );
    chat.apply({
      'id': 's',
      'agent': cli ? 'Qwen' : 'DSH',
      'cli': cli,
      'live': true,
      'online': true,
      'title': '合成会话',
      'history': [
        {'seq': 1, 'text': '准备好了'},
      ],
      'questions': rows,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, String label) async {
    final item = find.text(label).last;
    await t.ensureVisible(item);
    await t.pumpAndSettle();
    await t.tap(item);
    await t.pumpAndSettle();
  }

  testWidgets('待确认筛选区分助手问题和授权请求，运行中也能定位到待回答会话', (t) async {
    await mount(t, []);
    chat.apply({
      'sessions': [
        {'id': 'approval', 'title': '核对更改', 'pending': true},
        {
          'id': 'asking',
          'title': '选择外观',
          'pending': true,
          'needsAnswer': true,
          'running': true,
        },
        {'id': 'idle', 'title': '其他会话'},
      ],
    });
    chat.openDrawer();
    await t.pumpAndSettle();
    await tap(t, '待确认');
    expect(find.text('待回答'), findsOneWidget);
    expect(find.text('待授权'), findsOneWidget);
    expect(find.text('其他会话'), findsNothing);
    expect(writes, isEmpty);
  });

  testWidgets('普通单选直接嵌在消息里，只有提交成功才显示答案，原草稿不变', (t) async {
    await mount(t, [
      request([single]),
    ]);
    expect(find.text('深色'), findsOneWidget);
    final before = chat.input.text;
    await tap(t, '深色');
    expect(writes, isEmpty);
    await tap(t, '提交');
    expect(writes.single['key'], 'first');
    expect((writes.single['answers'] as List).single['checked'], [1]);
    expect(chat.input.text, before);
    expect(find.text('已回答'), findsOneWidget);
    chat.apply({
      'id': 'new',
      'questions': [],
      'history': [
        {'seq': 1, 'text': '新对话'},
      ],
    });
    await t.pumpAndSettle();
    expect(find.text('已回答'), findsNothing);
  });

  testWidgets('重新进入对话时从已完成的提问恢复答案，交接期间不会显示两次', (t) async {
    await mount(t, [
      {
        ...request([single]),
        'step': 2,
      },
    ]);
    await tap(t, '深色');
    await tap(t, '提交');
    expect(find.text('已回答'), findsOneWidget);
    const saved = [
      {'seq': 1, 'text': '准备好了'},
      {
        'seq': 3,
        'stepKey': 2,
        'steps': [
          {'name': 'ask_user_question', 'status': 'SUCCESS'},
        ],
        'receipts': [
          {'title': '请选择主题', 'answer': '深色', 'step': 2},
        ],
      },
      {'seq': 4, 'text': '选好了'},
    ];
    chat.apply({'history': saved});
    await t.pumpAndSettle();
    expect(find.text('已回答'), findsOneWidget);
    expect(find.text('深色'), findsOneWidget);
    chat.apply({'id': 'away', 'questions': <Wire>[], 'history': <Wire>[]});
    await t.pumpAndSettle();
    expect(find.text('已回答'), findsNothing);
    chat.apply({'id': 's', 'history': saved});
    await t.pumpAndSettle();
    expect(find.text('已回答'), findsOneWidget);
    expect(find.text('深色'), findsOneWidget);
    expect(find.text('请选择主题'), findsOneWidget);
    expect(writes, hasLength(1));
  });

  testWidgets('多题逐项确认，单选、自定义、多选和自由文本只发往本次请求', (t) async {
    await mount(t, [
      request([single, multi, free]),
    ]);
    await tap(t, '去回答');
    expect(find.text('用于白天'), findsOneWidget);
    await tap(t, '深色');
    await tap(t, '下一题');
    await tap(t, '手机');
    await tap(t, '电脑');
    await t.enterText(find.byType(TextField).last, ' 平板');
    await t.pumpAndSettle();
    await tap(t, '下一题');
    await t.enterText(find.byType(TextField).last, ' 详细说明');
    await t.pumpAndSettle();
    await tap(t, '上一题');
    expect(find.text(' 平板'), findsOneWidget);
    await tap(t, '下一题');
    await tap(t, '提交回答');
    expect(writes.single, {
      'id': 's',
      'key': 'first',
      'decline': false,
      'confirmed': false,
      'answers': [
        {
          'checked': [1],
          'custom': '',
        },
        {
          'checked': [0, 1],
          'custom': ' 平板',
        },
        {'checked': <int>[], 'custom': ' 详细说明'},
      ],
    });
    expect(find.text('去回答'), findsNothing);
    expect(t.takeException(), isNull);
  });

  testWidgets('收起后保留当前题的自填内容，使用自填答案会清除单选', (t) async {
    await mount(t, [
      request([single], late: true),
    ]);
    await tap(t, '补充回答');
    await tap(t, '浅色');
    await t.enterText(find.byType(TextField).last, '跟随系统');
    await t.pumpAndSettle();
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(writes, isEmpty);
    await tap(t, '补充回答');
    expect(find.text('跟随系统'), findsOneWidget);
    await tap(t, '提交回答');
    expect(writes.single['answers'], [
      {'checked': <int>[], 'custom': '跟随系统'},
    ]);
  });

  testWidgets('单独审批显示完整范围和记忆含义，确认被撤销时不会提交', (t) async {
    await mount(t, [
      request([consent]),
    ]);
    await tap(t, '查看请求');
    expect(find.text('仅本次查阅合成文件'), findsOneWidget);
    await tap(t, '总是同意');
    await tap(t, '确认选择');
    expect(find.text('确认长期授权？'), findsOneWidget);
    expect(writes, isEmpty);
    chat.apply({'id': 'other', 'questions': <Wire>[]}, replace: true);
    await t.pumpAndSettle();
    expect(find.text('总是同意'), findsNothing);
    expect(find.text('确认长期授权？'), findsNothing);
    expect(writes, isEmpty);
    expect(t.takeException(), isNull);
  });

  testWidgets('可单独跳过普通问题，不把跳过当成授权或整组取消', (t) async {
    await mount(t, [
      request([single, free, multi]),
    ]);
    await tap(t, '去回答');
    await tap(t, '跳过本题');
    expect(writes, isEmpty);
    expect(find.text('补充内容'), findsOneWidget);
    await tap(t, '上一题');
    expect(find.text('已跳过'), findsOneWidget);
    await tap(t, '深色');
    expect(find.text('已跳过'), findsNothing);
    await tap(t, '下一题');
    await tap(t, '跳过本题');
    await tap(t, '手机');
    await tap(t, '提交回答');
    expect(writes.single['decline'], false);
    expect(writes.single['answers'], [
      {
        'checked': [1],
        'custom': '',
      },
      {'checked': <int>[], 'custom': '', 'skipped': true},
      {
        'checked': [0],
        'custom': '',
      },
    ]);
    await mount(t, [
      request([consent]),
    ]);
    await tap(t, '查看请求');
    expect(find.text('跳过本题'), findsNothing);
  });

  testWidgets('跳过需明确确认，取消不会丢失选项', (t) async {
    await mount(t, [
      request([multi]),
    ]);
    await tap(t, '去回答');
    await tap(t, '手机');
    await tap(t, '跳过');
    await tap(t, '继续回答');
    expect(writes, isEmpty);
    await tap(t, '跳过');
    await tap(t, '确认跳过');
    expect(writes.single['decline'], true);
    expect(writes.single['confirmed'], true);
    expect(writes.single['answers'], isEmpty);
  });

  testWidgets('有时限的等待不猜秒数，转为补答时收起旧题并要求重新确认', (t) async {
    await mount(t, [
      {
        ...request([single]),
        'timed': true,
      },
    ]);
    await tap(t, '限时回答');
    expect(find.text('限时提问'), findsOneWidget);
    await tap(t, '浅色');
    chat.apply({
      'questions': [
        request([single], key: 'late', late: true),
      ],
    });
    await t.pumpAndSettle();
    expect(writes, isEmpty);
    await tap(t, '补充回答');
    final send = find.widgetWithText(FilledButton, '提交回答');
    expect(t.widget<FilledButton>(send).onPressed, isNull);
    await tap(t, '深色');
    await tap(t, '提交回答');
    expect(writes.single['key'], 'late');
  });

  testWidgets('补答不显示跳过，横屏或键盘下长问题仍可完成', (t) async {
    await mount(t, [
      request([
        {'title': '详情' * 60, 'type': 'text', 'detail': '正文' * 100},
      ], late: true),
    ]);
    await tap(t, '补充回答');
    expect(find.text('跳过'), findsNothing);
    chat.keyboardPixels.value = 576;
    await t.pumpAndSettle();
    await t.ensureVisible(find.byType(TextFormField));
    await t.pumpAndSettle();
    await t.enterText(find.byType(TextFormField), '补答');
    await t.pumpAndSettle();
    await tap(t, '提交回答');
    expect(writes.single['answers'], [
      {'checked': <int>[], 'custom': '补答'},
    ]);
    expect(t.takeException(), isNull);
  });

  testWidgets('多组提问选择后严格绑定卡片，不在独立 Agent 显示 DSH 提问', (t) async {
    await mount(t, [
      request([single]),
      request([multi], key: 'two'),
    ]);
    await tap(t, '去回答');
    await tap(t, '需要哪些版本');
    await tap(t, '手机');
    await tap(t, '提交回答');
    expect(writes.single['key'], 'two');
    chat.apply({
      'id': 'other',
      'cli': true,
      'questions': [
        request([single]),
      ],
    });
    await t.pumpAndSettle();
    expect(find.text('去回答'), findsNothing);
  });
}
