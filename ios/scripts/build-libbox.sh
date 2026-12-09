#!/usr/bin/env bash
set -euo pipefail

VERSION="${SINGBOX_VERSION:-v1.14.7}"
MIERU_VERSION="${MIERU_VERSION:-v3.40.0}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_DIR="$IOS_ROOT/Frameworks"
WORK_DIR="$(mktemp -d)"

cleanup() {
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

echo "==> Cloning sing-box $VERSION ..."
git clone --depth 1 --branch "$VERSION" https://github.com/SagerNet/sing-box.git "$WORK_DIR/sing-box"
cd "$WORK_DIR/sing-box"

echo "==> Injecting in-process Mieru $MIERU_VERSION bridge into experimental/libbox ..."
cp "$SCRIPT_DIR/mieru_bridge.go" "$WORK_DIR/sing-box/experimental/libbox/mieru_bridge.go"
go get "github.com/enfein/mieru/v3@${MIERU_VERSION}"
go mod tidy

echo "==> Patching sagernet/quic-go for iOS NetworkExtension raw UDP stability (bypass XNU msg_x/DF/ECN OOB bug) ..."
go mod download github.com/sagernet/quic-go
QUIC_GO_DIR="$(go list -m -f '{{.Dir}}' github.com/sagernet/quic-go)"
cp -R "$QUIC_GO_DIR" "$WORK_DIR/quic-go-patched"
chmod -R u+w "$WORK_DIR/quic-go-patched"
python3 - "$WORK_DIR/quic-go-patched/sys_conn.go" <<'PYEOF'
import sys

path = sys.argv[1]
with open(path, "r", encoding="utf-8") as f:
    src = f.read()

target1 = """\t_ = setReceiveBuffer(sysConn)
\t_ = setSendBuffer(sysConn)
\tsupportsDF := true
\tif isDatagramSocket(sysConn) {
\t\tvar err error
\t\tsupportsDF, err = setDF(sysConn)
\t\tif err != nil {
\t\t\treturn nil, err
\t\t}
\t}
\tconn, err := newConn(pc, sysConn, supportsDF)"""

repl1 = """\t_ = setReceiveBuffer(sysConn)
\t_ = setSendBuffer(sysConn)
\tif true {
\t\treturn &basicConn{PacketConn: pc, supportsDF: false}, nil
\t}
\tsupportsDF := false
\tconn, err := newConn(pc, sysConn, supportsDF)"""

target2 = """\t_ = setReceiveBuffer(sysConn)
\t_ = setSendBuffer(sysConn)
\tsupportsDF := true
\tif isDatagramSocket(sysConn) {
\t\tvar err error
\t\tsupportsDF, err = setDF(sysConn)
\t\tif err != nil {
\t\t\treturn nil, err
\t\t}
\t}
\tconn, err := newConnectedConn(c, sysConn, supportsDF)"""

repl2 = """\t_ = setReceiveBuffer(sysConn)
\t_ = setSendBuffer(sysConn)
\tif true {
\t\treturn &basicConnectedConn{Conn: c, remoteAddr: c.RemoteAddr(), supportsDF: false}, nil
\t}
\tsupportsDF := false
\tconn, err := newConnectedConn(c, sysConn, supportsDF)"""

assert target1 in src, "target1 not found in quic-go/sys_conn.go"
assert target2 in src, "target2 not found in quic-go/sys_conn.go"
src = src.replace(target1, repl1, 1).replace(target2, repl2, 1)
with open(path, "w", encoding="utf-8") as f:
    f.write(src)
print("Successfully patched quic-go/sys_conn.go -> basicConn/basicConnectedConn")
PYEOF
go mod edit -replace "github.com/sagernet/quic-go=$WORK_DIR/quic-go-patched"
go mod tidy

unset GOBIN
export GOTOOLCHAIN=auto
GO_BIN="$(go env GOPATH)/bin"
export PATH="$GO_BIN:$PATH"

echo "==> Installing sagernet gomobile & gobind v0.1.13 ..."
go install -v github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
go install -v github.com/sagernet/gomobile/cmd/gobind@v0.1.13

echo "==> Building Libbox.xcframework (iOS arm64 + with_low_memory + Mieru bridge) ..."
go run ./cmd/internal/build_libbox -target apple -platform ios

FRAMEWORK_PATH="$(find "$WORK_DIR/sing-box" -maxdepth 3 -type d -name 'Libbox.xcframework' | head -n 1)"
if [ -z "$FRAMEWORK_PATH" ]; then
  echo "ERROR: Libbox.xcframework was not generated" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
rm -rf "$OUT_DIR/Libbox.xcframework"
cp -R "$FRAMEWORK_PATH" "$OUT_DIR/Libbox.xcframework"
echo "==> Successfully built $OUT_DIR/Libbox.xcframework"
