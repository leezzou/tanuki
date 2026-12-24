import 'package:flutter/gestures.dart';
// ignore: deprecated_member_use
import 'package:flutter/material.dart';

/// 给现有按钮加按压效果。点击、长按、无障碍语义和轻触反馈仍由按钮处理。
class Pressable extends StatefulWidget {
  const Pressable({super.key, required this.child, this.enabled = true});

  final Widget child;
  final bool enabled;

  @override
  State<Pressable> createState() => _PressableState();
}

class _PressableState extends State<Pressable> {
  PointerDownEvent? _contact;

  void _release(PointerEvent event) {
    if (_contact?.pointer == event.pointer) setState(() => _contact = null);
  }

  void _track(PointerMoveEvent event) {
    final start = _contact;
    if (start == null || start.pointer != event.pointer) return;
    // 手指滑动或列表接管时，原来的条目应立即释放。
    if ((event.position - start.position).distanceSquared > 100)
      _release(event);
  }

  @override
  Widget build(BuildContext context) {
    final active = widget.enabled && !MediaQuery.disableAnimationsOf(context);
    if (!active) _contact = null;
    final held = _contact != null;
    return Listener(
      onPointerDown: active
          ? (event) {
              if (_contact == null && event.buttons == kPrimaryButton) {
                setState(() => _contact = event);
              }
            }
          : null,
      onPointerMove: _track,
      onPointerCancel: _release,
      onPointerUp: _release,
      child: AnimatedScale(
        scale: held ? .978 : 1,
        duration: active
            ? Duration(milliseconds: held ? 75 : 140)
            : Duration.zero,
        curve: Curves.easeOutCubic,
        child: widget.child,
      ),
    );
  }
}
