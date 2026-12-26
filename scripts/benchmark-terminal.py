#!/usr/bin/env python3
"""在同一个 Dart AOT 进程交错运行两份终端写入器。只接受本机可信源码，不下载依赖。"""
import argparse
import hashlib
import shutil
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

UI = Path(__file__).resolve().parents[1] / "flutter_ui"
WRITER = Path("lib/tools/terminal_input.dart")


def writer(path):
    text = path.read_text(encoding="utf-8")
    start = "late final _stream = EscapeParser(this);"
    end = "  // 未满批的连续数据按帧合并。"
    if text.count(start) != 1 or text.count(end) != 1 or text.index(end) <= text.index(start):
        raise ValueError("无法定位终端写入器，请核对两个版本的实现")
    return text[text.index(start):text.index(end)]


def source(old, new):
    lines = ["import 'package:xterm/core.dart';", "import 'dart:convert';", "import 'dart:io';"]
    for name, path in (("Baseline", old), ("Candidate", new)):
        code = writer(path)
        print(name, hashlib.sha256(code.encode()).hexdigest(), file=sys.stderr)
        lines.extend([
            "class " + name + " extends Terminal {",
            name + "() : super(maxLines:3000) {resize(80,24);}",
            "Object? history=Object(); bool _printedLast=false, _largePlain=false;",
            "bool get large => _largePlain; bool get printed => _printedLast;",
            code,
            "}",
        ])
    return "\n".join(lines) + "\n" + HARNESS


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, required=True, help="本机基准版本的 terminal_input.dart")
    parser.add_argument("--candidate", type=Path, default=UI / WRITER)
    parser.add_argument("--dart", default="dart")
    parser.add_argument("--packages", type=Path, default=UI / ".dart_tool/package_config.json")
    args = parser.parse_args()
    dart = shutil.which(args.dart)
    if not dart or not args.packages.is_file():
        parser.error("需要 Dart SDK 和已解析 xterm 依赖的 package_config.json")
    with TemporaryDirectory(prefix="douya-write-") as temp:
        program = Path(temp) / "writers.dart"
        binary = Path(temp) / "measure"
        program.write_text(source(args.baseline, args.candidate), encoding="utf-8")
        subprocess.run([dart, "compile", "exe", "--packages=" + str(args.packages.resolve()),
                        str(program), "-o", str(binary)], stdout=sys.stderr, check=True, timeout=180)
        subprocess.run([str(binary)], check=True, timeout=240)


# 每个样本先预热，同一轮交换先后顺序。核对文本、光标和写入状态后才输出读数。
HARNESS = r"""void main() {
  print('Dart ${Platform.version}, ${Platform.operatingSystem}');
  const len = 32768;
  final text = '0123456789abcde/def/Mon-build.log\r\n';
  String fill(String prefix, String pattern, {String suffix=''}) {
    final n=len-prefix.length-suffix.length;
    return prefix+(pattern * (n~/pattern.length+1)).substring(0,n)+suffix;
  }
  final samples = <String,String>{
    'plain': 'z' * len,
    'marker': fill('\x1d','z'),
    'log': fill('',text),
    'query': fill('',text,suffix:'\x1b[6n'),
    'color': fill('\x1b[1;32m',text,suffix:'\x1b[0m'),
    'unicode': fill('中🚀\t',text),
    'mixed': fill('','\x1b[31m中\x1b[0m'+text*30),
    'dense': fill('','\x1b[32mlog\x1b[0m-中\r\n',suffix:'\r\n'),
    'dense-utf16': fill('','记录路径日志\t编译完成\r\n'),
    'alt': fill('\x1b[?1049h', text,suffix:'\x1b[?1049l'),
  };
  final old=Baseline();
  final now=Candidate();
  const iterations=32;
  int exercise(Terminal t, String payload) {
    final clock=Stopwatch()..start();
    for(var i=0;i<iterations;++i) t.write(payload);
    clock.stop();
    return clock.elapsedMicroseconds;
  }
  for(final item in samples.entries) {
    final data=item.value;
    final a=<int>[];
    final b=<int>[];
    if(data.length!=len)throw StateError('sample');
    for(var round=-1;round<7;++round){
      var oldTime = 0;
      var newTime = 0;
      for(final first in [round.isEven,!round.isEven]) {
        if(first) {
          oldTime+=exercise(old,data);newTime+=exercise(now,data);
        } else {
          newTime+=exercise(now,data);oldTime+=exercise(old,data);
        }
      }
      a.add(oldTime~/2);b.add(newTime~/2);
      if(old.large!=now.large || old.printed!=now.printed ||
        old.buffer.cursorX!=now.buffer.cursorX || old.buffer.cursorY!=now.buffer.cursorY ||
        old.buffer.getText()!=now.buffer.getText())throw StateError('mismatch ${item.key}');
    }
    a.removeAt(0);b.removeAt(0);
    final ma=(a.toList()..sort())[a.length~/2],mb=(b.toList()..sort())[b.length~/2];
    print(jsonEncode({'sample':item.key, 'units':len*iterations, 'baselineUs':a,'candidateUs':b,'medianUs':[ma,mb],'pct':100*(mb/ma-1)}));
  }
}
"""


if __name__ == "__main__":
    main()
