#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
echo "=========================================="
echo " Building Yuyi (语忆) Watch + Phone APKs"
echo "=========================================="
bash "$ROOT_DIR/watch-app/build.sh"
echo ""
bash "$ROOT_DIR/phone-app/build.sh"
echo ""
echo "All APKs built successfully:"
ls -lh "$ROOT_DIR/watch-app/YuyiWatch.apk" "$ROOT_DIR/phone-app/YuyiPhone.apk"
