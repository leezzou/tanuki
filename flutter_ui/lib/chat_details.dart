// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// 取自 PiPilot 的 MIT 派生组件，移除刷新率服务依赖，使用豆芽的减少动画偏好。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';

/// 流式输出末尾的呼吸竖线光标。
///
/// 作为 `WidgetSpan`(`PlaceholderAlignment.middle`)嵌进正文末尾:跟着换行走,
/// 不破坏 `SelectableText` 的可选中性;固定宽度不随字体度量抖动;
/// 透明度 1.0 ↔ 0.25,周期 1s,比硬闪柔和,不和 token 刷新节奏打架。
class StreamingCursor extends StatefulWidget {
  const StreamingCursor({
    super.key,
    this.color,
    this.width = 2.5,
    this.height = 18,
  });

  /// 默认 `colorScheme.primary`。
  final Color? color;
  final double width;

  /// 建议取正文行高的 ~72%。
  final double height;

  @override
  State<StreamingCursor> createState() => _StreamingCursorState();
}

class _StreamingCursorState extends State<StreamingCursor>
    with SingleTickerProviderStateMixin {
  late final AnimationController _controller = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1000),
  );

  late final Animation<double> _opacity = _controller.drive(
    Tween(begin: 1.0, end: 0.25).chain(CurveTween(curve: Curves.easeInOut)),
  );

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (MediaQuery.disableAnimationsOf(context)) {
      _controller
        ..stop()
        ..value = 0;
    } else if (!_controller.isAnimating) {
      _controller.repeat(reverse: true);
    }
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final color = widget.color ?? Theme.of(context).colorScheme.primary;
    return FadeTransition(
      opacity: _opacity,
      child: Container(
        width: widget.width,
        height: widget.height,
        decoration: BoxDecoration(
          color: color,
          borderRadius: const BorderRadius.all(Radius.circular(1.5)),
        ),
      ),
    );
  }
}

/// 模型名的短写:去掉重复的厂商路径(`deepseek/deepseek-…`)和 "DeepSeek-" 前缀,连字符换空格,
/// 首字母大写。`DeepSeek-V4-Pro` → `V4 Pro`;`deepseek/deepseek-v4.1-flash` → `V4.1 Flash`。
/// 别的厂商路径留着:`a/shared` 和 `b/shared` 还分得开。
String shortModelName(String raw) {
  final slash = raw.indexOf('/');
  final vendor = slash > 0 ? raw.substring(0, slash).toLowerCase() : null;
  final name =
      vendor != null &&
          raw.substring(slash + 1).toLowerCase().startsWith(vendor)
      ? raw.substring(slash + 1)
      : raw;
  final stripped = name.replaceFirst(
    RegExp(r'^deepseek[-_ ]?', caseSensitive: false),
    '',
  );
  final words = stripped
      .split(RegExp(r'[-_ ]+'))
      .where((w) => w.isNotEmpty)
      .map(
        (w) => w.length == 1
            ? w.toUpperCase()
            : w[0].toUpperCase() + w.substring(1),
      )
      .join(' ');
  return words.isEmpty ? raw : words;
}
