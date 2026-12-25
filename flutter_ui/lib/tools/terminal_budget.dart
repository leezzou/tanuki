/// 限制两次绘制机会之间提前处理的工作。第一批保持原有语义；只有普通日志可以续批。
/// 每次解析仍独立确认，已排队的交互和帧回调可以在任意两批之间先执行。
final class TerminalIdleBudget {
  int _batches = 0;
  int _spent = 0;
  int _slowest = 0;
  bool _blocked = false;

  bool get extra => _batches != 0;
  bool get canQueue =>
      !extra || (!_blocked && _batches < 3 && _spent + _slowest <= 4000);

  void reset() {
    _batches = _spent = _slowest = 0;
    _blocked = false;
  }

  void interrupt() => _blocked = true;

  void parsed(int elapsedUs, {required bool plain}) {
    _batches++;
    _spent += elapsedUs;
    if (elapsedUs > _slowest) _slowest = elapsedUs;
    if (!plain) interrupt();
  }

  // 预留本帧此前最慢一批的开销，目标不超过帧间隔的四分之一或 4 ms。
  // 额外批只做无分配的字符范围筛选，过密的换行也留到显示帧处理。
  bool acceptsExtra(String text, double refreshRate) {
    if (!extra || !canQueue || text.length < 16384 || text.length > 32768)
      return false;
    if (refreshRate > 0 && (_spent + _slowest) * refreshRate > 250000)
      return false;
    var lines = 0;
    for (var i = 0; i < text.length; i++) {
      final c = text.codeUnitAt(i);
      if (c >= 0x20 && c <= 0x7e || c == 13) continue;
      if (c != 10 || ++lines > 512) return false;
    }
    return true;
  }
}
