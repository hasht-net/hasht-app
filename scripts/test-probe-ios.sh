#!/bin/sh
# ProbeRedirect lives inside ServerConfigPlugin.swift, which needs Capacitor;
# lift just it out so it compiles on the host.
set -eu
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
python3 - ios/App/App/ServerConfigPlugin.swift scripts/probe-ios-test/main.swift "$out/main.swift" <<'PYTHON'
from pathlib import Path
import sys
source = Path(sys.argv[1]).read_text()
probe = source[source.index("enum ProbeRedirect {"):source.index("/// A bridge-free view of the exact origin")]
Path(sys.argv[3]).write_text("import Foundation\n" + probe + Path(sys.argv[2]).read_text())
PYTHON
swiftc -module-cache-path "$out/modules" -o "$out/probe-test" "$out/main.swift"
"$out/probe-test"
