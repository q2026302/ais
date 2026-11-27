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
# 注意：BCrypt 的 72 字节上限针对它实际收到的输入。本链路的输入是
# 32 个字符的 MD5 hex（恒 32 字节），因此原密码长度不受该上限约束；
# 这里只拦一个荒谬的长度上限，防止误粘整个文件进来。
if len(pw.encode("utf-8")) > 1024:
    sys.exit(12)          # 12 = 密码过长（超过 1024 字节）

digest = hashlib.md5(pw.encode("utf-8")).hexdigest()
h = bcrypt.hashpw(digest.encode("utf-8"), bcrypt.gensalt(10)).decode()

con = sqlite3.connect(db)
try:
    # 改前快照：用来证明只动 app_users 一行、其它表零改动
    before = {
        "sessions": con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0],
        "messages": con.execute("SELECT COUNT(*) FROM messages").fetchone()[0],
        "attachments": con.execute("SELECT COUNT(*) FROM message_attachments").fetchone()[0],
        "favorites": con.execute("SELECT COUNT(*) FROM favorites").fetchone()[0],
    }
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

after = {
    "sessions": con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0],
    "messages": con.execute("SELECT COUNT(*) FROM messages").fetchone()[0],
    "attachments": con.execute("SELECT COUNT(*) FROM message_attachments").fetchone()[0],
    "favorites": con.execute("SELECT COUNT(*) FROM favorites").fetchone()[0],
}
changed = {k: (before[k], after[k]) for k in before if before[k] != after[k]}
print()
print("   会话数据改前 → 改后：")
for k in before:
    mark = "  " if before[k] == after[k] else "!!"
    print("   %s %-12s %d → %d" % (mark, k, before[k], after[k]))
if changed:
    print("\033[31m❌ 检测到非预期的行数变化: %s\033[0m" % changed)
    con.close()
    sys.exit(23)          # 23 = 会话数据被意外改动
print("\033[32m✅ 会话数据零改动（%d 张表逐一比对）\033[0m" % len(before))
con.close()
PY

python3 "$TMPPY" "$DB" "$USERNAME"
RC=$?

if [ $RC -ne 0 ]; then
    echo
    case $RC in
        10) red "❌ 两次输入不一致，未做任何修改" ;;
        11) red "❌ 密码少于 8 位，未做任何修改" ;;
        12) red "❌ 密码过长（超过 1024 字节），未做任何修改" ;;
        20) red "❌ 写库失败，正在回滚..." ;;
        21) red "❌ 影响行数异常，正在回滚..." ;;
        22) red "❌ 新哈希自校验失败，正在回滚..." ;;
        23) red "❌ 检测到会话数据被意外改动，正在回滚..." ;;
        *)  red "❌ 未知错误 (code=$RC)，正在回滚..." ;;
    esac
    cp -p "$BAK" "$DB" || { red "❌ 回滚失败，数据库可能未恢复，请人工处理: $BAK"; exit $RC; }
    ylw "↩️  数据库已回滚到: $BAK"
    exit $RC
fi

# ---------- 4. 重启服务 ----------
echo
RESTART_RC=0
if [ "$SKIP_RESTART" = "1" ]; then
    ylw "⏭  跳过重启（AIS_SKIP_RESTART=1）"
    RESTART_RC=0
elif ! command -v systemctl >/dev/null 2>&1; then
    ylw "⚠️  未找到 systemctl，请手动重启 AIS 服务"
    RESTART_RC=3
else
    export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
    if systemctl --user list-unit-files 2>/dev/null | grep -q "^${SERVICE}"; then
        systemctl --user restart "$SERVICE" 2>/dev/null || true
        sleep 2
        if systemctl --user is-active --quiet "$SERVICE"; then
            grn "✅ 服务已重启并运行中: $SERVICE"
            RESTART_RC=0
        else
            red "❌ 服务未正常运行: $SERVICE"
            systemctl --user status "$SERVICE" --no-pager -l 2>&1 | tail -12
            echo
            ylw "密码已在库中更新并生效，但服务未起来 —— 本次操作不算成功。"
            ylw "排查后重跑本脚本即可（同密码重复设置无副作用），或手动重启服务。"
            RESTART_RC=4
        fi
    else
        ylw "⚠️  未找到 $SERVICE（systemctl --user），无法确认服务状态"
        RESTART_RC=3
    fi
fi

echo
echo "=============================================="
if [ "$RESTART_RC" -eq 0 ]; then
    grn " 重置完成"
else
    red " 密码已更新，但服务未确认运行（exit=$RESTART_RC）"
fi
echo "=============================================="
echo " 账号    : $USERNAME"
echo " 备份    : $BAK"
echo " 回滚命令: cp -p $BAK $DB && systemctl --user restart $SERVICE"
echo "=============================================="

exit $RESTART_RC