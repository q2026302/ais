#!/usr/bin/env bash
# ============================================================
# AIS 密码重置
# 用法: bash reset_password.sh [用户名]      (默认 admin)
#
# 只改 app_users.password_hash 一个字段。
# 不删除、不修改任何会话（sessions）与消息（messages）数据，
# 也不改动附件的物理文件。
#
# 可选环境变量:
#   AIS_DB               数据库路径 (默认 $HOME/ais/data/ais.db)
#   AIS_SERVICE          服务名   (默认 ai-image-studio.service)
#   AIS_SKIP_RESTART=1   不重启服务（仅改库，用于演练/测试）
# ============================================================
set -uo pipefail

DB="${AIS_DB:-$HOME/ais/data/ais.db}"
SERVICE="${AIS_SERVICE:-ai-image-studio.service}"
USERNAME="${1:-admin}"
SKIP_RESTART="${AIS_SKIP_RESTART:-0}"

red() { printf "\033[31m%s\033[0m\n" "$*"; }
grn() { printf "\033[32m%s\033[0m\n" "$*"; }
ylw() { printf "\033[33m%s\033[0m\n" "$*"; }

echo "=============================================="
echo " AIS 密码重置"
echo " 数据库: $DB"
echo " 账号  : $USERNAME"
echo "=============================================="
echo

# ---------- 1. 前置检查 ----------
[ -f "$DB" ] || { red "❌ 数据库不存在: $DB"; exit 1; }
command -v python3 >/dev/null 2>&1 || { red "❌ 缺少 python3"; exit 1; }
python3 -c "import bcrypt" 2>/dev/null || {
    red "❌ 缺少 bcrypt 模块"
    echo "   安装: python3 -m pip install bcrypt"
    exit 1
}

TMPPY="$(mktemp /tmp/ais_reset_pw_XXXXXX.py)"
TMPCHK="$(mktemp /tmp/ais_check_XXXXXX.py)"
trap 'rm -f "$TMPPY" "$TMPCHK"' EXIT

# 账号存在性检查（不交互，可用 stdin）
cat > "$TMPCHK" <<'PY'
import sqlite3, sys
db, user = sys.argv[1], sys.argv[2]
con = sqlite3.connect(db)
n = con.execute("SELECT COUNT(*) FROM app_users WHERE username=?", (user,)).fetchone()[0]
if n != 1:
    print("__NOT_FOUND__")
    for r in con.execute("SELECT id, username, role, enabled FROM app_users ORDER BY id"):
        print("   id=%s  username=%-12s role=%-8s enabled=%s" % r)
else:
    print("__FOUND__")
con.close()
PY

CHECK_OUT="$(python3 "$TMPCHK" "$DB" "$USERNAME")"
if ! printf '%s' "$CHECK_OUT" | grep -q '__FOUND__'; then
    red "❌ 找不到账号: $USERNAME"
    echo "现有账号:"
    printf '%s\n' "$CHECK_OUT" | grep -v '__NOT_FOUND__'
    exit 1
fi
grn "✅ 账号存在: $USERNAME"
echo

# ---------- 2. 备份 ----------
STAMP="$(date +%Y%m%d%H%M%S)"
BAK="$DB.bak-$STAMP"
if ! cp -p "$DB" "$BAK"; then
    red "❌ 备份失败，已中止（未做任何修改）"
    exit 1
fi
grn "✅ 已备份: $BAK"
echo

# ---------- 3. 交互输入 + 生成哈希 + 写库 + 自校验 ----------
# 前端约定: password_hash = BCrypt( MD5(password) 的 32 位小写 hex )
# 全程只 UPDATE app_users 一行；不触碰 sessions / messages / message_attachments。
cat > "$TMPPY" <<'PY'
import sqlite3, sys, getpass, hashlib, bcrypt

db, user = sys.argv[1], sys.argv[2]

print("--- 设置新密码 ---")
pw = getpass.getpass("请输入新密码: ")
if pw != getpass.getpass("请再输一次: "):
    sys.exit(10)          # 10 = 两次不一致
if len(pw) < 8:
    sys.exit(11)          # 11 = 太短
if len(pw.encode("utf-8")) > 72:
    sys.exit(12)          # 12 = 超 bcrypt 72 字节上限

digest = hashlib.md5(pw.encode("utf-8")).hexdigest()
h = bcrypt.hashpw(digest.encode("utf-8"), bcrypt.gensalt(10)).decode()

con = sqlite3.connect(db)
try:
    cur = con.execute(
        "UPDATE app_users SET password_hash=?, updated_at=datetime('now') WHERE username=?",
        (h, user))
    con.commit()
except Exception:
    con.rollback()
    sys.exit(20)          # 20 = 写库失败

if cur.rowcount != 1:
    con.rollback()
    sys.exit(21)          # 21 = 影响行数异常（不是恰好一行）

row = con.execute("SELECT password_hash FROM app_users WHERE username=?", (user,)).fetchone()
if not row or not bcrypt.checkpw(digest.encode("utf-8"), row[0].encode()):
    sys.exit(22)          # 22 = 新哈希自校验失败

print()
print("\033[32m✅ 密码已更新\033[0m")
print("   哈希前缀: %s   长度: %d" % (row[0][:7], len(row[0])))

# 只读核对：确认会话数据未被触碰
ns = con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0]
nm = con.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
print("\033[32m✅ 会话数据未改动\033[0m  sessions=%d  messages=%d" % (ns, nm))
con.close()
PY

python3 "$TMPPY" "$DB" "$USERNAME"
RC=$?

if [ $RC -ne 0 ]; then
    echo
    case $RC in
        10) red "❌ 两次输入不一致，未做任何修改" ;;
        11) red "❌ 密码少于 8 位，未做任何修改" ;;
        12) red "❌ 密码超过 72 字节（bcrypt 上限），未做任何修改" ;;
        20) red "❌ 写库失败，正在回滚..." ;;
        21) red "❌ 影响行数异常，正在回滚..." ;;
        22) red "❌ 新哈希自校验失败，正在回滚..." ;;
        *)  red "❌ 未知错误 (code=$RC)，正在回滚..." ;;
    esac
    cp -p "$BAK" "$DB" || { red "❌ 回滚失败，数据库可能未恢复，请人工处理: $BAK"; exit $RC; }
    ylw "↩️  数据库已回滚到: $BAK"
    exit $RC
fi

# ---------- 4. 重启服务 ----------
echo
if [ "$SKIP_RESTART" = "1" ]; then
    ylw "⏭  跳过重启（AIS_SKIP_RESTART=1）"
elif ! command -v systemctl >/dev/null 2>&1; then
    ylw "⚠️  未找到 systemctl，请手动重启 AIS 服务"
else
    export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
    if systemctl --user list-unit-files 2>/dev/null | grep -q "^${SERVICE}"; then
        systemctl --user restart "$SERVICE" 2>/dev/null
        sleep 2
        if systemctl --user is-active --quiet "$SERVICE"; then
            grn "✅ 服务已重启并运行中: $SERVICE"
        else
            red "⚠️  服务未正常运行，最近日志:"
            systemctl --user status "$SERVICE" --no-pager -l 2>&1 | tail -12
            echo
            ylw "数据库修改已完成（密码已生效），仅服务状态异常"
        fi
    else
        ylw "⚠️  未找到 $SERVICE（systemctl --user），请手动重启 AIS 服务"
    fi
fi

echo
echo "=============================================="
grn " 重置完成"
echo "=============================================="
echo " 账号    : $USERNAME"
echo " 备份    : $BAK"
echo " 回滚命令: cp -p $BAK $DB && systemctl --user restart $SERVICE"
echo "=============================================="