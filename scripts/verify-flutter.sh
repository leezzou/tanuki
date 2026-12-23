#!/bin/bash
# 独立检查 Flutter 对话界面。共享宿主使用与 app/build.gradle.kts 相同的 SDK 路径。
set -euo pipefail
project="$(cd "$(dirname "$0")/.." && pwd)"
export FLUTTER_ROOT="${FLUTTER_ROOT:-$project/.build/rewrite/flutter}"
export FLUTTER_SUPPRESS_ANALYTICS=true DART_SUPPRESS_ANALYTICS=true
if [[ "$FLUTTER_ROOT" != /* ]] || [ ! -x "$FLUTTER_ROOT/bin/flutter" ] || [ ! -x "$FLUTTER_ROOT/bin/dart" ]; then
  echo '请将 FLUTTER_ROOT 设为 Flutter 3.50.4 SDK 目录的绝对路径，见 docs/AGENT-QUICKSTART.md。' >&2
  exit 2
fi
cd "$project/flutter_ui"
if [ ! -s pubspec.lock ] || [ -e pubspec_overrides.yaml ]; then
  echo '请使用仓库内的 pubspec.lock，验证时不能使用本地 pubspec_overrides.yaml。' >&2
  exit 2
fi
python3 - <<'PY'
import json
import os
from pathlib import Path
import re
import subprocess

sdk = Path(os.environ["FLUTTER_ROOT"])
version = json.loads(subprocess.check_output([sdk / "bin/flutter", "--version", "--machine"], text=True))
expected = {
    "frameworkVersion": "3.50.4",
    "frameworkRevision": "fd84ba6db81a704a5cc59ea539c3ecc244c930b3",
    "dartSdkVersion": "3.14.4",
}
if any(version.get(name) != value for name, value in expected.items()):
    raise SystemExit("需要官方 Flutter 3.50.4 和随附的 Dart 3.14.4，请检查 FLUTTER_ROOT。")
gradle = Path("../app/build.gradle.kts").read_text()
engine = re.findall(r'^val engineRevision\s*=\s*"([0-9a-f]{40})"', gradle, re.M)
if engine != [version.get("engineRevision")] or (sdk / "bin/cache/engine.stamp").read_text().strip() != engine[0]:
    raise SystemExit("Flutter 引擎与 app/build.gradle.kts 的 engineRevision 不匹配。")
print("Flutter 3.50.4 · Dart 3.14.4 · Android engine " + engine[0])
PY
"$FLUTTER_ROOT/bin/flutter" pub get --enforce-lockfile
"$FLUTTER_ROOT/bin/dart" format --output=none --set-exit-if-changed lib test
"$FLUTTER_ROOT/bin/flutter" analyze --no-pub
"$FLUTTER_ROOT/bin/flutter" test --no-pub
