// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final writes = <Wire>[];
  final requests = <String>[];

  Future<void> setup(WidgetTester tester, [Wire extra = const {}]) async {
    await tester.binding.setSurfaceSize(const Size(360, 780));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    writes.clear();
    requests.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        requests.add(method);
        if (method == 'hubPermissions') {
          return {
            'current': 'workspace-write',
            'choices': ['read-only', 'workspace-write', 'danger-full-access'],
          };
        }
        if (method == 'hubSelectPermission') {
          writes.add(args);
          return args['preset'];
        }
        return null;
      },
    );
    chat.apply({
      'id': 'test',
      'title': '修复输入',
      'host': '手机',
      'online': true,
      'live': true,
      'agent': 'DSH',
      'currentModel': 'deepseek/deepseek-flash',
      'currentPermission': 'workspace-write',
      'draft': '留在原对话',
      'history': [
        {'seq': 1, 'user': true, 'text': '测试任务', 'time': 180000},
        {
          'seq': 2,
          'steps': [
            {
              'name': 'edit',
              'status': 'SUCCESS',
              'diffs': [
                {'path': 'lib/a.dart', 'old': 'before', 'new': 'after'},
                {'path': 'lib/a.dart', 'old': 'after', 'new': 'ready'},
              ],
            },
          ],
        },
        {
          'seq': 3,
          'text': '处理完毕',
          'time': 181000,
          'usage': {'inputTokens': 301, 'outputTokens': 40},
        },
      ],
      ...extra,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
  }

  Future<void> hit(WidgetTester tester, Finder finder) async {
    await tester.ensureVisible(finder);
    await tester.tap(finder);
    await tester.pumpAndSettle();
  }

  Future<void> details(WidgetTester tester) async {
    await hit(tester, find.byTooltip('更多功能'));
    await hit(tester, find.text('会话详情'));
  }

  testWidgets('轨迹按消息排列，文件按路径计数，支持查看连续改动和增量历史', (tester) async {
    await setup(tester, {'older': true});
    await details(tester);
    expect(find.text('1 个文件'), findsOneWidget);
    expect(find.textContaining('301'), findsOneWidget);
    expect(find.textContaining('仅统计已加载'), findsOneWidget);
    await hit(tester, find.text('改动'));
    expect(find.text('lib/a.dart'), findsNWidgets(2));
    await hit(tester, find.text('lib/a.dart').last);
    expect(find.byType(SelectableText), findsWidgets);
    await hit(tester, find.text('加载更早记录'));
    expect(requests, contains('older'));
    chat.apply({'older': false, 'history': <Wire>[]});
    await tester.pumpAndSettle();
    expect(find.text('lib/a.dart'), findsNothing);
    expect(find.text('暂无文件改动'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(chat.input.text, '留在原对话');
  });

  testWidgets('待办条直达进度，完成数来自清单，切换会话后关闭', (tester) async {
    await setup(tester, {
      'goal': '交付',
      'goalStatus': '受阻',
      'goalDetail': '等待确认',
      'todo': '进度 1/2',
      'tasks': [
        {'text': '写测试', 'status': 'COMPLETED'},
        {'text': '跑测试', 'status': 'IN_PROGRESS'},
      ],
    });
    await hit(tester, find.text('进度 1/2'));
    expect(find.text('等待确认'), findsOneWidget);
    expect(find.text('跑测试'), findsOneWidget);
    expect(find.text('已完成 1 / 2'), findsOneWidget);
    chat.apply({'id': 'new', 'history': <Wire>[]});
    await tester.pumpAndSettle();
    expect(find.text('会话详情'), findsNothing);
    expect(find.text('跑测试'), findsNothing);
  });

  testWidgets('空会话权限来自主机，完全权限明确确认前无写入', (tester) async {
    await setup(tester, {'history': <Wire>[], 'draft': ''});
    await hit(tester, find.text('工作区内修改'));
    await hit(tester, find.text('完全权限'));
    expect(writes, isEmpty);
    await hit(tester, find.text('取消'));
    expect(writes, isEmpty);
    await hit(tester, find.text('只读'));
    expect(writes.single, {
      'id': 'test',
      'previous': 'workspace-write',
      'preset': 'read-only',
      'confirmed': false,
    });
  });

  testWidgets('确认框打开时切换会话，不能提交到新会话', (tester) async {
    await setup(tester, {'history': <Wire>[], 'draft': ''});
    await hit(tester, find.text('工作区内修改'));
    await hit(tester, find.text('完全权限'));
    chat.apply({'id': 'another', 'history': <Wire>[]});
    await tester.pumpAndSettle();
    expect(find.text('开启完全权限'), findsNothing);
    expect(writes, isEmpty);
  });

  for (final mode in ['cli', 'relayOnly']) {
    testWidgets('$mode 不会显示本机 DSH 权限或调起设置', (tester) async {
      await setup(tester, {mode: true, 'remote': mode == 'relayOnly'});
      await details(tester);
      expect(find.text('工作区内修改'), findsNothing);
      expect(requests, isNot(contains('hubPermissions')));
      if (mode == 'cli') expect(find.text('进度'), findsNothing);
    });
  }
}
