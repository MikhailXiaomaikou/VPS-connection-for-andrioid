#!/usr/bin/env bash
# Standalone Linux AMD64 server build. Does not install or restart anything.
set -euo pipefail
cd "$(dirname "$0")"
here=$PWD
export GOTOOLCHAIN=local GOWORK=off
[[ "$(go env GOVERSION)" == go1.26.12 ]] || { echo "Use Go 1.26.12"; exit 1; }
out=$here/../../build/server
mkdir -p "$out"
work=$(mktemp -d "$out/build.XXXXXXXX")
trap 'rm -rf "$work"' EXIT

copy_module() {
    local spec=$1 sum=$2 modsum=$3 destination=$4 dir
    dir=$(go mod download -json "$spec" | python3 -c '
import json, sys
data = json.load(sys.stdin)
if data.get("Sum") != sys.argv[1] or data.get("GoModSum") != sys.argv[2]:
    raise SystemExit("Pinned module checksum mismatch")
print(data["Dir"])
' "$sum" "$modsum")
    cp -R "$dir" "$work/$destination"
    chmod -R u+w "$work/$destination"
}
copy_module github.com/sagernet/sing-box@v1.14.12 \
    h1:w0HdF9007DAy8ZQ1p4bpCtAWnkUuSJ+e/QfLMgpdWsQ= h1:t9XTOGlyRYQwSfOMy8UiPswKCT6CAl5fQoFb/uLBOME= server
copy_module github.com/sagernet/quic-go@v0.61.0-sing-box-mod.16 \
    h1:lbYSW7JcDaNnBKIc6x4c8FHGrQXQ9i5DuYXQrzbe5QA= h1:hmLC8GJPp+BrpBgrgJnacvI4fZGIhasuy1ROJJ8GR4E= quic

patch -s -F0 -d "$work/quic" -p0 < "$here/recovery.patch"
cp "$here"/return_loss{,_test}.go "$work/quic/"
(cd "$work/quic"; go test -mod=readonly -race -run '^TestRecovery' .)
cd "$work/server"
[[ $(go list -mod=readonly -m -f '{{.Version}}' github.com/sagernet/quic-go) == v0.61.0-sing-box-mod.16 ]]
go mod edit -replace=github.com/sagernet/quic-go=../quic
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -buildvcs=false -mod=readonly \
    -tags 'with_quic,with_utls,with_gvisor,tfogo_checklinkname0,badlinkname,http2legacy' \
    -trimpath -ldflags "-X 'github.com/sagernet/sing-box/constant.Version=1.14.12-yundu.adaptive' -checklinkname=0 -s -w -buildid=" \
    -o "$out/sing-box" ./cmd/sing-box
go mod verify
sha256sum "$out/sing-box"
