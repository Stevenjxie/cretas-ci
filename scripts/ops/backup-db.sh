#!/bin/bash
# PostgreSQL Daily Backup Script
# Cron: 0 3 * * * /www/wwwroot/cretas/scripts/backup-db.sh >> /www/wwwroot/cretas/logs/backup.log 2>&1
#
# 部署位置: 47 上 /www/wwwroot/cretas/scripts/backup-db.sh (本文件是它的源; 2026-10-26 把服务器上的
# 现行版本收回仓库 —— 此前仓库停在初始基线, 没有异地副本一段, 保留期也还是 2 天)。
#
# 2026-08-19 新增异地副本 (阿里云 OSS)
#   在此之前: 备份只存在于本机 /www/wwwroot/cretas/backups 且保留 2 天。
#   47 一旦丢失(实例故障/磁盘损坏), 数据库与它的备份【一起没有】。
#
#   ⛔ 只上传两个【生产】库。test 库不做异地容灾。
#
# 2026-10-26 异地副本改为【只传加密件】(Steve 拍板: 服务器只放公钥, 私钥他离线保管)
#   - 用 age (/usr/local/bin/age, 官方 v1.2.1) 按 /etc/cretas-backup/age-recipient.txt 里的公钥加密成
#     *.sql.gz.age 再上传; 服务器上没有私钥, 拿到异地副本的人解不开。
#   - age 或公钥缺失 → 本次不上传 (⛔ 绝不退回去传明文), 日志写明原因。
#   - 本机副本仍是明文: 库本身就在这台机器上, 本机副本加密不增加保护, 反而让本机快速恢复也要私钥。
#   - 异地保留 30 → 7 天 (Steve 2026-10-26: 每天传、只留 7 天)。
#   - 解密 / 恢复步骤见 docs/security/backup-encryption-and-restore-runbook.md。
#
# 2026-11-26 OSS 之后将同一批加密文件复制到独立的 R2，默认保留 7 天。
#   - 任一异地步骤失败时仍完成其他备份步骤与本地清理，最后退出 1 以触发告警。
#   - R2_REMOTE 可覆盖 remote、桶和上级路径，末级固定为 cretas-prod 以保护删除边界。

set -euo pipefail

TIMESTAMP=$(date +%Y%m%d_%H%M%S)
BACKUP_DIR="${BACKUP_DIR:-/www/wwwroot/cretas/backups}"
RETENTION_DAYS="${RETENTION_DAYS:-7}"           # 2026-08-19: 2 -> 7 天
OSS_BUCKET="${OSS_BUCKET:-oss://cretas-server-backup}"
OSS_PREFIX="${OSS_PREFIX:-cretas-prod}"
OSS_RETENTION_DAYS="${OSS_RETENTION_DAYS:-7}"   # 2026-10-26: 30 -> 7 天
R2_REMOTE="${R2_REMOTE:-r2:cretas/db-backups/cretas-prod}"
R2_REMOTE="${R2_REMOTE%/}"
R2_ENABLED="${R2_ENABLED:-1}"
AGE_BIN="${AGE_BIN:-/usr/local/bin/age}"
AGE_RECIPIENT_FILE="${AGE_RECIPIENT_FILE:-/etc/cretas-backup/age-recipient.txt}"
BACKUP_LOCAL_BIN_DIR="${BACKUP_LOCAL_BIN_DIR:-/usr/local/bin}"
LOG_PREFIX="[backup $(date '+%Y-%m-%d %H:%M:%S')]"

mkdir -p "$BACKUP_DIR"

echo "$LOG_PREFIX Starting database backup..."

# Main database (cretas_prod_db)
echo "$LOG_PREFIX Backing up cretas_prod_db..."
sudo -u postgres pg_dump cretas_prod_db 2>/dev/null | gzip > "$BACKUP_DIR/cretas_prod_db_$TIMESTAMP.sql.gz"
MAIN_SIZE=$(du -sh "$BACKUP_DIR/cretas_prod_db_$TIMESTAMP.sql.gz" | cut -f1)
echo "$LOG_PREFIX cretas_prod_db backup complete: $MAIN_SIZE"

# SmartBI database (smartbi_prod_db)
echo "$LOG_PREFIX Backing up smartbi_prod_db..."
sudo -u postgres pg_dump smartbi_prod_db 2>/dev/null | gzip > "$BACKUP_DIR/smartbi_prod_db_$TIMESTAMP.sql.gz"
SMARTBI_SIZE=$(du -sh "$BACKUP_DIR/smartbi_prod_db_$TIMESTAMP.sql.gz" | cut -f1)
echo "$LOG_PREFIX smartbi_prod_db backup complete: $SMARTBI_SIZE"

# Test databases (optional, smaller) —— 本地保留即可, 不上异地
if sudo -u postgres pg_dump cretas_db 2>/dev/null | gzip > "$BACKUP_DIR/cretas_db_test_$TIMESTAMP.sql.gz"; then
    echo "$LOG_PREFIX cretas_db (test) backup complete"
else
    echo "$LOG_PREFIX cretas_db (test) backup skipped (not available)"
    rm -f "$BACKUP_DIR/cretas_db_test_$TIMESTAMP.sql.gz"
fi

read_age_recipient() {
    if [ ! -x "$AGE_BIN" ]; then
        echo "$LOG_PREFIX Backup encryption FAILED (age executable unavailable)" >&2
        return 1
    fi
    local recipient_file
    recipient_file=$(cat "$AGE_RECIPIENT_FILE" 2>/dev/null) || recipient_file=""
    if [[ "$recipient_file" =~ (^|[[:space:]])(age1[0-9a-z]+) ]]; then
        printf '%s\n' "${BASH_REMATCH[2]}"
    else
        echo "$LOG_PREFIX Backup encryption FAILED (no age public key)" >&2
        return 1
    fi
}

resolve_backup_tool() {
    local tool="$1" fallback="$BACKUP_LOCAL_BIN_DIR/$1"
    if type -P "$tool"; then
        return 0
    fi
    if [ -f "$fallback" ] && [ -x "$fallback" ]; then
        printf '%s\n' "$fallback"
        return 0
    fi
    return 1
}

run_offsite_command() {
    local status
    if "$@" 2>"$offsite_stderr"; then
        return 0
    else
        status=$?
    fi
    # Drop credential-bearing lines and strip request URLs, which may be signed.
    tail -n 5 "$offsite_stderr" | LC_ALL=C awk -v prefix="$LOG_PREFIX offsite stderr" '
        tolower($0) !~ /key|secret|token|password|passwd|credential|authorization|signature|cookie|bearer/ &&
        $0 !~ /[[:cntrl:]]/ && NF {
            gsub(/[Hh][Tt][Tt][Pp][Ss]?:\/\/[^[:space:]]+/, "[redacted URL]")
            print prefix ": " $0
        }
    ' >&2
    return "$status"
}

oss_upload() {
    local enc="$1" name="${1##*/}"
    local obj="$OSS_BUCKET/$OSS_PREFIX/$name"
    local stat_out remote_size="" local_size
    if ! run_offsite_command "$OSSUTIL_BIN" cp "$enc" "$obj" -f >/dev/null; then
        echo "$LOG_PREFIX OSS upload FAILED: $name"
        return 1
    fi
    if ! stat_out=$(run_offsite_command "$OSSUTIL_BIN" stat "$obj"); then
        echo "$LOG_PREFIX OSS stat FAILED: $name"
        return 1
    fi
    if [[ "$stat_out" =~ Content-Length[[:space:]]*:[[:space:]]*([0-9]+) ]]; then
        remote_size="${BASH_REMATCH[1]}"
    fi
    if ! local_size=$(stat -c %s "$enc") || [ "$remote_size" != "$local_size" ]; then
        echo "$LOG_PREFIX OSS upload SIZE MISMATCH: $name local=${local_size:-none} remote=${remote_size:-none}"
        return 1
    fi
    echo "$LOG_PREFIX OSS upload OK: $name ($local_size bytes, encrypted, size verified)"
}

oss_retention() {
    # OSS 沿用文件名中的日期，覆盖旧明文与新加密对象。
    local cutoff listing obj stamp purged=0 failed=0
    cutoff=$(date -d "$OSS_RETENTION_DAYS days ago" +%Y%m%d) || return 1
    if ! listing=$(run_offsite_command "$OSSUTIL_BIN" ls "$OSS_BUCKET/$OSS_PREFIX/"); then
        echo "$LOG_PREFIX OSS retention FAILED (listing unavailable)"
        return 1
    fi
    while read -r obj; do
        [[ "$obj" == "$OSS_BUCKET/$OSS_PREFIX/"* ]] || continue
        [[ "${obj##*/}" =~ ([0-9]{8})_[0-9]{6} ]] || continue
        stamp="${BASH_REMATCH[1]}"
        if [ "$stamp" -lt "$cutoff" ]; then
            if run_offsite_command "$OSSUTIL_BIN" rm "$obj" -f >/dev/null; then
                purged=$((purged+1))
            else
                echo "$LOG_PREFIX OSS retention FAILED: ${obj##*/}"
                failed=1
            fi
        fi
    done < <(awk '/oss:\/\//{print $NF}' <<< "$listing")
    echo "$LOG_PREFIX OSS purged: $purged object(s) older than $OSS_RETENTION_DAYS days (cutoff $cutoff)"
    return "$failed"
}

r2_upload() {
    local enc="$1" name="${1##*/}"
    local obj="$R2_REMOTE/$name"
    local local_size remote_size stat_out
    if ! run_offsite_command timeout --kill-after=10s 1800 "$RCLONE_BIN" copyto "$enc" "$obj" >/dev/null; then
        echo "$LOG_PREFIX R2 upload FAILED: $name"
        return 1
    fi
    if ! stat_out=$(run_offsite_command timeout --kill-after=10s 120 "$RCLONE_BIN" lsjson --stat "$obj"); then
        echo "$LOG_PREFIX R2 stat FAILED: $name"
        return 1
    fi
    remote_size=$(python3 -c 'import json, sys; obj = json.load(sys.stdin); print(obj["Size"] if obj["IsDir"] is False else "")' \
        <<< "$stat_out" 2>/dev/null) || remote_size=""
    if ! local_size=$(stat -c %s "$enc") || [ "$remote_size" != "$local_size" ]; then
        echo "$LOG_PREFIX R2 upload SIZE MISMATCH: $name local=${local_size:-none} remote=${remote_size:-none}"
        return 1
    fi
    echo "$LOG_PREFIX R2 upload OK: $name ($local_size bytes, encrypted, size verified)"
}

encrypted_files=()
offsite_stderr=$(mktemp)
cleanup_backup_temps() {
    rm -f -- "$offsite_stderr"
    if [ "${#encrypted_files[@]}" -gt 0 ]; then
        rm -f -- "${encrypted_files[@]}"
    fi
}
trap cleanup_backup_temps EXIT

oss_uploaded=0 oss_failed=0 oss_retention_failed=0
r2_uploaded=0 r2_failed=0 r2_retention_failed=0
recipient=$(read_age_recipient) || recipient=""
production_dbs=(cretas_prod_db smartbi_prod_db)
if ! OSSUTIL_BIN=$(resolve_backup_tool ossutil64); then
    echo "$LOG_PREFIX OSS FAILED (ossutil64 not found in PATH=$PATH or $BACKUP_LOCAL_BIN_DIR)"
fi
for db in "${production_dbs[@]}"; do
    f="$BACKUP_DIR/${db}_$TIMESTAMP.sql.gz"
    enc="$f.age"
    if [ -z "$recipient" ] || [ ! -s "$f" ] \
            || ! "$AGE_BIN" -r "$recipient" -o "$enc" "$f" >/dev/null 2>&1 \
            || [ "$(head -c 21 "$enc" 2>/dev/null)" != "age-encryption.org/v1" ]; then
        echo "$LOG_PREFIX Backup encryption FAILED: $db"
        rm -f -- "$enc" || echo "$LOG_PREFIX Backup encryption cleanup FAILED: $db"
        oss_failed=$((oss_failed+1))
        continue
    fi
    encrypted_files+=("$enc")
    if [ -n "$OSSUTIL_BIN" ] && oss_upload "$enc"; then
        oss_uploaded=$((oss_uploaded+1))
    else
        oss_failed=$((oss_failed+1))
    fi
done
if [ "$oss_uploaded" -eq 0 ]; then
    echo "$LOG_PREFIX OSS WARNING: 本次没有通过校验的 OSS 副本"
fi
if [ -n "$OSSUTIL_BIN" ] && [ "${#encrypted_files[@]}" -gt 0 ]; then
    oss_retention || oss_retention_failed=1
fi

if [ "$R2_ENABLED" != 0 ]; then
    # 防止删除落到桶根、上级或旁支前缀，或被路径归一化越界。
    if [[ ! "$R2_REMOTE" =~ ^[[:alnum:]_-]+:[[:alnum:]][[:alnum:]._-]*(/[[:alnum:]_-][[:alnum:]._-]*)*/cretas-prod$ ]]; then
        echo "$LOG_PREFIX R2 FAILED (R2_REMOTE must specify a bucket and end in /cretas-prod)"
        r2_failed=${#production_dbs[@]}
    elif ! RCLONE_BIN=$(resolve_backup_tool rclone); then
        echo "$LOG_PREFIX R2 FAILED (rclone not found in PATH=$PATH or $BACKUP_LOCAL_BIN_DIR)"
        r2_failed=${#production_dbs[@]}
    else
        r2_failed=$((${#production_dbs[@]}-${#encrypted_files[@]}))
        for enc in "${encrypted_files[@]}"; do
            if r2_upload "$enc"; then
                r2_uploaded=$((r2_uploaded+1))
            else
                r2_failed=$((r2_failed+1))
            fi
        done
        if [ "${#encrypted_files[@]}" -gt 0 ] \
                && ! run_offsite_command timeout --kill-after=10s 120 "$RCLONE_BIN" delete "$R2_REMOTE/" --min-age 7d >/dev/null; then
            echo "$LOG_PREFIX R2 retention FAILED"
            r2_retention_failed=1
        fi
    fi
fi
echo "$LOG_PREFIX Offsite summary: oss_uploaded=$oss_uploaded oss_failed=$oss_failed r2_uploaded=$r2_uploaded r2_failed=$r2_failed oss_retention_failed=$oss_retention_failed r2_retention_failed=$r2_retention_failed"

# Cleanup old backups
DELETED=$(find "$BACKUP_DIR" -name "*.sql.gz" -mtime +$RETENTION_DAYS -delete -print | wc -l)
echo "$LOG_PREFIX Cleaned up $DELETED old backup files (retention: ${RETENTION_DAYS} days)"

# Verify backup integrity (check file size > 0)
for f in "$BACKUP_DIR"/*_$TIMESTAMP.sql.gz; do
    if [ -f "$f" ] && [ ! -s "$f" ]; then
        echo "$LOG_PREFIX WARNING: Empty backup file: $f"
    fi
done

if (( oss_failed + r2_failed + oss_retention_failed + r2_retention_failed > 0 )); then
    exit 1
fi
