#!/bin/sh
# PluginCallPolicy lives inside ServerConfigPlugin.swift, which needs Capacitor;
# lift just the policy out so it compiles on the host.
set -eu
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
python3 - ios/App/App/ServerConfigPlugin.swift scripts/plugin-gate-ios-test/main.swift "$out/main.swift" <<'PYTHON'
from pathlib import Path
import sys
source = Path(sys.argv[1]).read_text()
policy = source[source.index("enum PluginCallPolicy {"):source.index("/// A bridge-free view of the exact origin")]
Path(sys.argv[3]).write_text("import Foundation\n" + policy + Path(sys.argv[2]).read_text())
PYTHON
swiftc -module-cache-path "$out/modules" -o "$out/gate-test" "$out/main.swift"
"$out/gate-test"
