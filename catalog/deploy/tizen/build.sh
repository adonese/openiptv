#!/usr/bin/env bash
set -euo pipefail
umask 077
if [[ $# -ne 1 || -z "$1" ]]; then
  echo "Usage: bash deploy/tizen/build.sh <certificate-profile>" >&2
  exit 2
fi
tizen_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
tizen_cli=${TIZEN_CLI:-tizen}
stage=$(mktemp -d "${TMPDIR:-/tmp}/openiptv-tizen.XXXXXX")
trap 'rm -rf -- "$stage"' EXIT
python3 "$tizen_dir/prepare.py" "$stage/app"
mkdir -p "$stage/package" "$tizen_dir/out"
"$tizen_cli" build-web -- "$stage/app"
"$tizen_cli" package -t wgt -s "$1" -o "$stage/package" -- "$stage/app/.buildResult"
test -s "$stage/package/OpenIPTV.wgt"
mv -f -- "$stage/package/OpenIPTV.wgt" "$tizen_dir/out/OpenIPTV.wgt"
echo "Package: $tizen_dir/out/OpenIPTV.wgt"
