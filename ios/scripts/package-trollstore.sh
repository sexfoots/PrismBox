#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
APP_BUNDLE="${1:-$IOS_ROOT/build/Build/Products/Release-iphoneos/PrismBox.app}"
OUT_DIR="${2:-$IOS_ROOT/dist}"

if [ ! -d "$APP_BUNDLE" ]; then
  echo "ERROR: PrismBox.app not found at $APP_BUNDLE" >&2
  exit 1
fi

if ! command -v ldid >/dev/null 2>&1; then
  echo "ERROR: ldid is required to embed TrollStore CoreTrust entitlements" >&2
  exit 1
fi

mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
APP_BUNDLE="$(cd "$(dirname "$APP_BUNDLE")" && pwd)/$(basename "$APP_BUNDLE")"
STAGE_DIR="$(mktemp -d)"
cleanup() {
  rm -rf "$STAGE_DIR"
}
trap cleanup EXIT

mkdir -p "$STAGE_DIR/Payload"
cp -R "$APP_BUNDLE" "$STAGE_DIR/Payload/PrismBox.app"

# Strip any empty Xcode ad-hoc _CodeSignature folders before writing ldid fake signatures
rm -rf "$STAGE_DIR/Payload/PrismBox.app/_CodeSignature"
rm -rf "$STAGE_DIR/Payload/PrismBox.app/PlugIns/PrismBoxTunnel.appex/_CodeSignature"

# Inside-out signing required by iOS CoreTrust & nesessionmanager:
# 1. Sign NEPacketTunnelProvider App Extension first
echo "==> Signing PrismBoxTunnel.appex with TrollStore NetworkExtension entitlements ..."
ldid -S"$IOS_ROOT/Config/Tunnel.entitlements" \
  "$STAGE_DIR/Payload/PrismBox.app/PlugIns/PrismBoxTunnel.appex/PrismBoxTunnel"

# 2. Sign main SwiftUI Application
echo "==> Signing PrismBox.app with TrollStore platform entitlements ..."
ldid -S"$IOS_ROOT/Config/App.entitlements" \
  "$STAGE_DIR/Payload/PrismBox.app/PrismBox"

echo "==> Verifying embedded entitlements ..."
ldid -e "$STAGE_DIR/Payload/PrismBox.app/PlugIns/PrismBoxTunnel.appex/PrismBoxTunnel"
ldid -e "$STAGE_DIR/Payload/PrismBox.app/PrismBox"

(
  cd "$STAGE_DIR"
  rm -f "$OUT_DIR/PrismBox-TrollStore.ipa" "$OUT_DIR/PrismBox-TrollStore.tipa"
  zip -qry "$OUT_DIR/PrismBox-TrollStore.ipa" Payload
  cp "$OUT_DIR/PrismBox-TrollStore.ipa" "$OUT_DIR/PrismBox-TrollStore.tipa"
)

ls -lh "$OUT_DIR/PrismBox-TrollStore.ipa" "$OUT_DIR/PrismBox-TrollStore.tipa"
echo "==> Done! Transfer PrismBox-TrollStore.tipa or .ipa to iPhone and open directly in TrollStore."
