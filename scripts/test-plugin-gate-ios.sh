#!/bin/sh
# Extract the bridge gate and auth context policies to test without Capacitor.
set -eu
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
python3 - ios/App/App/ServerConfigPlugin.swift ios/App/App/NativeAuthPlugin.swift scripts/plugin-gate-ios-test/main.swift "$out/main.swift" <<'PYTHON'
from pathlib import Path
import sys
source = Path(sys.argv[1]).read_text()
policy = source[source.index("enum PluginCallPolicy {"):source.index("/// A bridge-free view of the exact origin")]
auth = Path(sys.argv[2]).read_text()
context_start = auth.index("enum NativeAuthContext {")
context = auth[context_start:auth.index("\n}", context_start) + 2]
Path(sys.argv[4]).write_text("import Foundation\n" + policy + context + "\n" + Path(sys.argv[3]).read_text())
PYTHON
swiftc -module-cache-path "$out/modules" -o "$out/gate-test" "$out/main.swift"
"$out/gate-test"
