import 'dart:ui' as ui;
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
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
  final screen = GlobalKey();

  // 读实际首帧。保留了元素但整块变成透明或没有绘制也必须失败。
  Future<int> ink(WidgetTester tester, Rect rect) async {
    final boundary =
        screen.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    return (await tester.runAsync(() async {
      final image = await boundary.toImage(pixelRatio: 1);
      try {
        final bytes = await image.toByteData(
          format: ui.ImageByteFormat.rawRgba,
        );
        var count = 0;
        for (var y = rect.top.ceil(); y < rect.bottom.floor(); y++) {
          for (var x = rect.left.ceil(); x < rect.right.floor(); x++) {
            final i = (y * image.width + x) * 4;
            if (bytes!.getUint8(i + 3) > 200 && bytes.getUint8(i + 1) < 130)
              count++;
          }
        }
        return count;
      } finally {
        image.dispose();
      }
    }))!;
  }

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
    await t.pumpWidget(
      RepaintBoundary(
        key: screen,
        child: DouyaApp(chat: chat),
      ),
    );
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, String label) async {
    final item = find.text(label).last;
    await t.ensureVisible(item);
    await t.pumpAndSettle();
    await t.tap(item);
    await t.pumpAndSettle();
  }

  List<Wire> fullHistory() => [
    for (var i = 0; i < 18; i++) {'seq': i, 'text': '之前的消息 $i', 'user': true},
    {'seq': 18, 'text': '请帮我选主题', 'user': true},
    {
      'seq': 19,
      'stepKey': 19,
      'steps': [
        {'name': 'ask_user_question', 'status': 'SUCCESS'},
      ],
    },
  ];

  testWidgets('贴底时选项卡平滑收成回执，上一条消息不突然跳到底部', (t) async {
    await mount(t, [
      {
        ...request([single]),
        'step': 19,
      },
    ]);
    chat.apply({'history': fullHistory()});
    await t.pumpAndSettle();
    await t.tap(find.text('深色'));
    await t.pumpAndSettle();
    final prompt = find.text('请帮我选主题');
    final start = t.getTopLeft(prompt).dy;
    await t.tap(find.text('提交'));
    await t.pump();
    final first = t.getTopLeft(prompt).dy;
    await t.pump(const Duration(milliseconds: 76));
    final middle = t.getTopLeft(prompt).dy;
    await t.pumpAndSettle();
    final end = t.getTopLeft(prompt).dy;
    expect(find.text('已回答'), findsOneWidget);
    expect(end, greaterThan(start + 60));
    expect(first, closeTo(start, 1));
    expect(middle, greaterThan(first));
    expect(middle, lessThan(end));
  });

  testWidgets('第一帧保留已提交的卡片画面，退出时立刻停止接收点击', (t) async {
    await mount(t, [
      {
        ...request([single]),
        'step': 19,
      },
    ]);
    chat.apply({'history': fullHistory()});
    await t.pumpAndSettle();
    await t.tap(find.text('深色'));
    await t.pumpAndSettle();
    final old = find.text('浅色');
    expect(old.hitTestable(), findsOneWidget);
    final before = t.getTopLeft(old);
    final bounds = t.getRect(old);
    final pixels = await ink(t, bounds);
    expect(pixels, greaterThan(10));
    await t.tap(find.text('提交'));
    await t.pump();
    expect(writes, hasLength(1));
    expect(old, findsOneWidget);
    expect(t.getTopLeft(old).dy, closeTo(before.dy, 1));
    expect(await ink(t, bounds), greaterThan(pixels * .8));
    expect(old.hitTestable(), findsNothing);
    await t.pump(const Duration(milliseconds: 65));
    expect(old, findsOneWidget);
    expect(find.text('已回答'), findsOneWidget);
    await t.pumpAndSettle();
    expect(old, findsNothing);
    expect(find.text('深色'), findsOneWidget);
    expect(writes, hasLength(1));
  });

  testWidgets('下一张提问紧接着到达时，不叠加已选的上一张卡', (t) async {
    await mount(t, [
      request([single]),
    ]);
    await tap(t, '深色');
    final before = t.getTopLeft(find.text('深色'));
    chat.apply({
      'questions': [
        request([
          {...single, 'title': '下一道题'},
        ], key: 'next'),
      ],
    });
    await t.pump();
    expect(find.text('深色').hitTestable(), findsOneWidget);
    expect(t.getTopLeft(find.text('深色')).dy, closeTo(before.dy, 1));
    await t.pump(const Duration(milliseconds: 50));
    expect(find.text('请选择主题'), findsNothing);
    expect(find.text('下一道题'), findsOneWidget);
    expect(find.text('深色'), findsOneWidget);
    await t.pumpAndSettle();
    expect(writes, isEmpty);
  });

  testWidgets('减少动效时立即用答案替换选项，不留可操作的旧按钮', (t) async {
    await mount(t, [
      request([single]),
    ]);
    chat.apply({'reduceMotion': true});
    await t.pumpAndSettle();
    await tap(t, '深色');
    await t.tap(find.text('提交'));
    await t.pump();
    expect(find.text('浅色'), findsNothing);
    expect(find.text('已回答'), findsOneWidget);
    expect(writes, hasLength(1));
  });

  testWidgets('提问先到、工具行稍后补齐，选中项不会被重置', (t) async {
    await mount(t, [
      {
        ...request([single]),
        'step': 19,
      },
    ]);
    await tap(t, '深色');
    chat.apply({'history': fullHistory()});
    await t.pumpAndSettle();
    await tap(t, '提交');
    expect(writes, hasLength(1));
    expect((writes.single['answers'] as List).single['checked'], [1]);
    expect(find.text('已回答'), findsOneWidget);
  });

  testWidgets('首个回答和占用的高度同时出现，已有对话不会先弹出整段空白', (t) async {
    await mount(t, []);
    chat.apply({'history': fullHistory()});
    await t.pumpAndSettle();
    final prompt = find.text('请帮我选主题');
    final start = t.getTopLeft(prompt).dy;
    chat.apply({'stream': '第一行\n\n第二行\n\n第三行', 'running': true});
    await t.pump();
    final first = t.getTopLeft(prompt).dy;
    await t.pump(const Duration(milliseconds: 60));
    final middle = t.getTopLeft(prompt).dy;
    await t.pump(const Duration(milliseconds: 500));
    final end = t.getTopLeft(prompt).dy;
    expect(end, lessThan(start - 40));
    expect((first - start).abs(), lessThan((end - start).abs() * .45));
    expect(middle, lessThan(first));
    expect(middle, greaterThan(end));
  });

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
