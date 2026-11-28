#!/usr/bin/env bash
# GUARDS=scripts/ota/lib/ota-cdn.sh
# 2026-11-28 车30 OTA 事故: OSS key 失效, ossutil cp 全部失败, 但 push-bundle 照样
# 登记了 manifest, 公网下载 404 NoSuchKey。原因: push-bundle 用 OSS_DEST="$(ota_upload_bundle_to_oss …)"
# 调用, bash 的命令替换里默认不继承 set -e, 函数里中途失败被吞掉, 最后一句 printf 成功 ⇒ rc=0。
# 本用例钉: 上传任何一步失败, 命令替换的退出码必须非 0(阳性), 全部成功时为 0 且打出目的地(阴性对照)。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/bin" "$WORK/dist/_expo/static/js/android" "$WORK/dist/assets"
printf 'hbc' > "$WORK/dist/_expo/static/js/android/index-abc.hbc"
printf 'a' > "$WORK/dist/assets/a1"
: > "$WORK/oss.cfg"

# 假 ossutil: FAIL_ON=<子命令> 时那个子命令返回 1, 其余成功; 每次调用记一行。
cat > "$WORK/bin/fake-ossutil" <<'STUB'
#!/usr/bin/env bash
echo "$1" >> "$CALL_LOG"
[ "${FAIL_ON:-}" = "$1" ] && exit 1
exit 0
STUB
chmod +x "$WORK/bin/fake-ossutil"

export OSSUTIL_BIN="$WORK/bin/fake-ossutil" OTA_OSS_CONFIG="$WORK/oss.cfg" OTA_HBC_CONTENT_ENCODING=none
export CALL_LOG="$WORK/calls.log"
# shellcheck source=/dev/null
source "$ROOT/scripts/ota/lib/ota-cdn.sh"

run_case() {  # $1=FAIL_ON  → 打印 rc
  : > "$CALL_LOG"
  local rc=0 out
  out="$(FAIL_ON="$1" ota_upload_bundle_to_oss "$WORK/dist" 1.0.5 production 123)" || rc=$?
  echo "$rc|$out"
}

fail=0
# 阴性对照: 全部成功 ⇒ rc=0, 输出目的地, 且确实调到了 cp 与 stat(证明桩接上了)
r="$(run_case '')"
[ "${r%%|*}" = 0 ] && [[ "${r#*|}" == oss://*/1.0.5/production/123 ]] || { echo "FAIL baseline: $r"; fail=1; }
grep -qx cp "$CALL_LOG" && grep -qx stat "$CALL_LOG" || { echo "FAIL baseline: stub not called ($(tr '\n' ' ' < "$CALL_LOG"))"; fail=1; }

# 阳性: cp 失败(key 失效的实况) ⇒ 必须非 0
r="$(run_case cp)"
[ "${r%%|*}" != 0 ] || { echo "FAIL cp-failure swallowed: $r"; fail=1; }

# 阳性: 最后的 stat 核对失败 ⇒ 必须非 0
r="$(run_case stat)"
[ "${r%%|*}" != 0 ] || { echo "FAIL stat-failure swallowed: $r"; fail=1; }

[ "$fail" = 0 ] && echo "PASS ota upload fails loud" || exit 1
