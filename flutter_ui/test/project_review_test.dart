import 'dart:async';
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

const _pending = <String, dynamic>{
  'id': 'rev1',
  'project': 'beans',
  'path': 'lib/sum.js',
  'original': '页面不应从聊天状态展示这段内容',
};
const _data = <String, dynamic>{
  'id': 'one',
  'host': '手机',
  'cli': true,
  'live': true,
  'program': 'CODEX',
  'agent': 'Codex',
  'localExtensions': true,
  'agentToolsAvailable': true,
  'projectEdit': _pending,
};
void main() {
  late ChatModel chat;
  late List<(String, Wire)> sent;
  Completer<dynamic>? waiting;
  String reply = 'applied';
  Completer<dynamic>? submitting;
  String before = 'return a - b;\n';
  String after = 'return a + b;\n';
  Future<void> start(WidgetTester t, {Wire delta = const {}}) async {
    sent = [];
    chat = ChatModel(
      dispatch: (key, args) async {
        if (key.startsWith('hubExtEdit')) sent.add((key, args));
        if (key == 'hubExtEditReview') {
          if (waiting != null) return waiting!.future;
          return {
            'id': args['draftId'],
            'original': before,
            'text': after,
            'preview': 'review-1',
          };
        }
        if (key == 'hubExtEditDismiss') return 'dismissed';
        if (key == 'hubExtEditApply')
          return submitting != null ? submitting!.future : reply;
        return null;
      },
    );
    chat.apply({..._data, ...delta});
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
  }

  Future<void> hit(WidgetTester t, String label) async {
    final target = find.text(label).last;
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  void narrow(WidgetTester t) {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(325, 555);
    t.platformDispatcher.textScaleFactorTestValue = 1.5;
    addTearDown(t.view.resetDevicePixelRatio);
    addTearDown(t.view.resetPhysicalSize);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
  }

  testWidgets('本机编辑只在审阅时取原文，提交只带会话、草稿和审阅编号', (t) async {
    narrow(t);
    await start(t);
    expect(sent, isEmpty);
    expect(chat.projectEdit?.keys.toSet(), {'id', 'project', 'path'});
    expect(find.textContaining('页面不应'), findsNothing);
    expect(find.textContaining('return a'), findsNothing);
    await hit(t, '查看修改');
    expect(sent.single, isA<(String, Wire)>());
    expect(sent.single.$1, 'hubExtEditReview');
    expect(find.textContaining('return a - b;'), findsOneWidget);
    expect(find.textContaining('return a + b;'), findsOneWidget);
    await hit(t, '应用修改');
    expect(sent.map((v) => v.$1), ['hubExtEditReview', 'hubExtEditApply']);
    expect(sent.first.$2, {'id': 'one', 'draftId': 'rev1'});
    expect(sent.last.$2, {
      'id': 'one',
      'draftId': 'rev1',
      'preview': 'review-1',
    });
    expect(find.text('查看修改'), findsNothing);
    expect(t.takeException(), isNull);
  });
  testWidgets('拒绝无需加载原文，旧草稿不会被迟到的快照恢复', (t) async {
    await start(t);
    await hit(t, '拒绝');
    expect(sent.single.$1, 'hubExtEditDismiss');
    chat.apply({'projectEdit': _pending});
    await t.pumpAndSettle();
    expect(find.text('查看修改'), findsNothing);
    chat.apply({
      'projectEdit': {..._pending, 'id': 'rev2'},
    });
    await t.pumpAndSettle();
    expect(find.text('查看修改'), findsOneWidget);
  });
  testWidgets('远程、归档或权限改变后原文不可查看，迟到的内容丢弃', (t) async {
    waiting = Completer<dynamic>();
    await start(t);
    await t.tap(find.text('查看修改'));
    await t.pump();
    chat.apply({'remote': true});
    waiting!.complete({'id': 'rev1', 'original': before, 'text': after});
    await t.pumpAndSettle();
    waiting = null;
    expect(find.textContaining('return a'), findsNothing);
    expect(find.text('应用修改'), findsNothing);
    expect(sent.length, 1);
    for (final patch in <Wire>[
      {'host': '电脑'},
      {'program': 'PI'},
      {'id': 'elsewhere'},
      {'relayOnly': true},
      {'remote': true},
      {'sshOnly': true},
      {'archived': true},
      {'agentToolsAvailable': false},
      {'localExtensions': false},
    ]) {
      final c = ChatModel();
      c.apply(_data);
      c.apply(patch);
      expect(c.projectEdit, isNull, reason: patch.toString());
      c.dispose();
    }
  });
  testWidgets('审阅中的替换会撤掉旧内容，不能把旧批准给新提议', (t) async {
    await start(t);
    await hit(t, '查看修改');
    chat.apply({
      'projectEdit': {..._pending, 'id': 'rev2'},
    });
    await t.pumpAndSettle();
    expect(find.textContaining('return a'), findsNothing);
    expect(find.text('应用修改'), findsNothing);
    expect(sent.length, 1);
  });
  testWidgets('储存不足时单次提议失效，不能拿旧批准重试', (t) async {
    reply = 'insufficient_storage';
    await start(t);
    await hit(t, '查看修改');
    await hit(t, '应用修改');
    expect(find.textContaining('存储空间不足'), findsOneWidget);
    expect(find.text('应用修改'), findsNothing);
    expect(chat.projectEdit, isNull);
    reply = 'applied';
  });
  testWidgets('应用时目标改变立刻遮住旧文本，迟到的成功不会关闭其他页面', (t) async {
    submitting = Completer<dynamic>();
    final notices = <String>[];
    await start(t);
    final listener = chat.confirmations.listen(
      (event) => notices.add(event.$1),
    );
    await hit(t, '查看修改');
    await t.tap(find.text('应用修改'));
    await t.pump();
    chat.apply({'remote': true});
    await t.pump();
    expect(find.textContaining('return a'), findsNothing);
    submitting!.complete('applied');
    submitting = null;
    await t.pumpAndSettle();
    expect(notices, isNot(contains('已应用修改')));
    expect(find.text('应用修改'), findsNothing);
    unawaited(listener.cancel());
    await t.pumpWidget(const SizedBox.shrink());
    await t.pump();
  });
  testWidgets('横屏大字体下区分真实代码和末尾换行标记', (t) async {
    narrow(t);
    before = '文件末尾无换行\n';
    after = '文件末尾无换行';
    await start(t);
    await hit(t, '查看修改');
    t.view.physicalSize = const Size(580, 236);
    t.platformDispatcher.textScaleFactorTestValue = 2;
    await t.pumpAndSettle();
    final meta = find.textContaining('末尾换行：有 → 无');
    expect(meta, findsOneWidget);
    final list = find.ancestor(of: meta, matching: find.byType(ListView));
    await t.drag(list, const Offset(0, -150));
    await t.pumpAndSettle();
    expect(find.text('文件末尾无换行'), findsOneWidget);
    expect(t.takeException(), isNull);
    before = 'return a - b;\n';
    after = 'return a + b;\n';
  });
  testWidgets('冲突不会覆盖，忙碌不给自动重试；长文件支持审阅末尾', (t) async {
    narrow(t);
    reply = 'project_busy';
    before = 'demo\n' * 1750 + 'beforeEnd\n';
    after = 'demo\n' * 1750 + 'afterEnd\n';
    await start(t);
    await hit(t, '查看修改');
    expect(find.textContaining('beforeEnd'), findsOneWidget);
    expect(find.textContaining('afterEnd'), findsOneWidget);
    await hit(t, '应用修改');
    expect(find.textContaining('其他助手'), findsWidgets);
    expect(sent.length, 2);
    reply = 'project_changed';
    await hit(t, '应用修改');
    expect(find.textContaining('文件已变化'), findsWidgets);
    expect(find.text('应用修改'), findsNothing);
    expect(sent.length, 3);
    expect(t.takeException(), isNull);
  });
}
