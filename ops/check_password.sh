#!/usr/bin/env bash
# ============================================================
# AIS 登录问题自检：确认库里的 password_hash 与前端的哈希约定是否一致
#
# 前端约定: password_hash = BCrypt( MD5(password) 的 32 位小写 hex )
# 用法: bash check_password.sh [用户名]     (默认 admin)
#
# 只读脚本：只执行 SELECT，不改任何数据。
# 密码通过 getpass 输入，不回显、不落盘、不出现在命令行参数里。
#
# 可选环境变量:
#   AIS_DB   数据库路径 (默认 $HOME/ais/data/ais.db)
# ============================================================
set -uo pipefail

DB="${AIS_DB:-$HOME/ais/data/ais.db}"
USERNAME="${1:-admin}"

[ -f "$DB" ] || { printf '\033[31m❌ 数据库不存在: %s\033[0m\n' "$DB"; exit 1; }
command -v python3 >/dev/null 2>&1 || { printf '\033[31m❌ 缺少 python3\033[0m\n'; exit 1; }

python3 - "$DB" "$USERNAME" <<'PY'
import sys, sqlite3, hashlib, getpass

db, user = sys.argv[1], sys.argv[2]
con = sqlite3.connect("file:%s?mode=ro" % db, uri=True)
row = con.execute(
    "SELECT id, username, enabled, password_hash FROM app_users WHERE username=?", (user,)
).fetchone()
if not row:
    print("找不到账号:", user)
    sys.exit(2)

uid, name, enabled, h = row
print("账号:", name, "id=", uid, "enabled=", enabled,
      "hash_prefix=", h[:7], "hash_len=", len(h))

pw = getpass.getpass("请输入该账号当前使用的密码（不显示）: ")
digest = hashlib.md5(pw.encode("utf-8")).hexdigest()

import bcrypt
try:
    ok_convention = bcrypt.checkpw(digest.encode(), h.encode())
except ValueError as e:
    ok_convention = False
    print("bcrypt 校验异常:", e)

try:
    ok_legacy = bcrypt.checkpw(pw.encode("utf-8"), h.encode())
except ValueError:
    ok_legacy = False

print()
print("按前端约定 BCrypt(MD5(pw)) 校验 :", "匹配 ✅" if ok_convention else "不匹配 ❌")
print("按 BCrypt(pw) 直接校验         :",
      "匹配 ⚠️ (库里的哈希是未经 MD5 的旧格式)" if ok_legacy else "不匹配")
print()
if ok_convention:
    print("结论: 库中哈希格式正确 -> 登录失败不是密码问题，请再查验证码/风控锁定。")
elif ok_legacy:
    print("结论: 库中哈希是 BCrypt(raw) 旧格式，前端提交 MD5 永远不会匹配。")
    print("      修复: bash ops/reset_password.sh", user, " 重新设置密码。")
else:
    print("结论: 该密码与库中哈希完全不匹配（密码本身不是这个），或账号已被改过。")
    print("      修复: bash ops/reset_password.sh", user, " 重新设置密码。")
con.close()
PY