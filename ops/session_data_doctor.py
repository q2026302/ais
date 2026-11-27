#!/usr/bin/env python3
"""
session_data_doctor.py — AIS 会话数据体检与孤儿修复

背景
----
`sessions` 表与 `messages` 表之间没有数据库级外键约束。
一旦有脚本/操作只删了 `sessions` 父行而没删 `messages`，消息就会变成孤儿：

  1. 会话列表看不到这些会话（列表只查 sessions 表）
  2. `Message.session` 是 EAGER 的 @ManyToOne → 加载到孤儿行抛 EntityNotFoundException，
     该会话（甚至其它会话）的删除接口返回 HTTP 500
  3. `sessions` 表无 AUTOINCREMENT → 删行后新会话复用旧 id，把孤儿消息当自己的内容回显

本脚本默认 **只读体检（dry-run）**，只有显式 `--apply` 才会补缺失的 sessions 行。

用法
----
  python3 session_data_doctor.py                          # 体检
  python3 session_data_doctor.py --apply                  # 体检 + 补行（自动备份）
  python3 session_data_doctor.py --apply --from-backup X  # 指定补行来源备份

环境变量
--------
  AIS_DB  数据库路径（默认 $HOME/ais/data/ais.db）

退出码
------
  0  健康（无孤儿）
  1  发现孤儿（dry-run 下不改动）
  2  运行错误 / 修复失败
"""

import argparse
import datetime
import os
import shutil
import sqlite3
import sys

DEFAULT_DB = os.environ.get("AIS_DB") or os.path.expanduser("~/ais/data/ais.db")


def fmt_ts(value):
    if value is None:
        return "-"
    try:
        v = int(value)
    except (TypeError, ValueError):
        return str(value)[:19]
    if v > 1_000_000_000_000:  # 毫秒
        v /= 1000
    return datetime.datetime.fromtimestamp(v, datetime.timezone.utc).strftime("%Y-%m-%d %H:%M")


def table_columns(cur, table):
    return [r[1] for r in cur.execute("PRAGMA table_info(%s)" % table)]


def collect_orphans(cur):
    return [r[0] for r in cur.execute(
        "SELECT DISTINCT session_id FROM messages "
        "WHERE session_id NOT IN (SELECT id FROM sessions) ORDER BY session_id"
    )]


def report(cur):
    """打印体检结果，返回 (orphan_ids, counts)。"""
    n_sessions = cur.execute("SELECT COUNT(*) FROM sessions").fetchone()[0]
    n_messages = cur.execute("SELECT COUNT(*) FROM messages").fetchone()[0]
    msg_sids = cur.execute("SELECT COUNT(DISTINCT session_id) FROM messages").fetchone()[0]
    orphans = collect_orphans(cur)
    n_orphan_msgs = cur.execute(
        "SELECT COUNT(*) FROM messages WHERE session_id NOT IN (SELECT id FROM sessions)"
    ).fetchone()[0]

    print("=" * 68)
    print("AIS 会话数据体检  %s" % DEFAULT_DB)
    print("=" * 68)
    print("  sessions 行数                 : %d" % n_sessions)
    print("  messages 行数                 : %d" % n_messages)
    print("  messages 中出现的 session_id  : %d" % msg_sids)
    print("  孤儿 session_id               : %s" % (orphans if orphans else "无"))
    print("  孤儿消息条数                  : %d" % n_orphan_msgs)

    # 消息数与会话 created_at 的时间倒挂（id 复用症状）
    print("\n  --- 时间倒挂检查（消息早于会话创建 = id 复用串号）---")
    inverted = cur.execute("""
        SELECT s.id, s.title, s.created_at, MIN(m.created_at), COUNT(m.id)
        FROM sessions s JOIN messages m ON m.session_id = s.id
        GROUP BY s.id
        HAVING MIN(m.created_at) < s.created_at
        ORDER BY s.id
    """).fetchall()
    if not inverted:
        print("    无")
    for sid, title, created, first_msg, n in inverted:
        print("    !! id=%s 会话创建 %s，但最早消息 %s（%d 条）  %r"
              % (sid, fmt_ts(created), fmt_ts(first_msg), n, str(title)[:30]))

    # 引用文件消息的父会话是否都在
    ref_bad = [(m, s) for m, s in cur.execute(
        "SELECT id, session_id FROM messages "
        "WHERE reference_file_urls IS NOT NULL AND reference_file_urls != ''"
    ) if s not in {r[0] for r in cur.execute("SELECT id FROM sessions")}]
    print("\n  --- 保留原图的消息，其所属会话是否都存在 ---")
    print("    %s" % (ref_bad if ref_bad else "全部存在"))

    # sessions 是否自增（决定 id 会不会被复用）
    ddl = cur.execute("SELECT sql FROM sqlite_master WHERE name='sessions'").fetchone()
    ddl = ddl[0] if ddl else ""
    print("\n  --- id 复用风险 ---")
    print("    sessions 主键含 AUTOINCREMENT: %s" % ("是" if "AUTOINCREMENT" in ddl.upper() else "否（删行后 id 会被复用）"))
    max_id = cur.execute("SELECT MAX(id) FROM sessions").fetchone()[0]
    print("    当前 max(id) = %s → 下一个新会话将拿到 %s" % (max_id, (max_id or 0) + 1))

    print("\n  --- 逐会话明细 ---")
    for sid, uid, title, n, mn, mx in cur.execute("""
            SELECT s.id, s.user_id, s.title,
                   (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id),
                   (SELECT MIN(created_at) FROM messages m WHERE m.session_id = s.id),
                   (SELECT MAX(created_at) FROM messages m WHERE m.session_id = s.id)
            FROM sessions s ORDER BY s.id
    """):
        print("    id=%-4s user=%s  %4d 条  %s ~ %s  %r"
              % (sid, uid, n, fmt_ts(mn), fmt_ts(mx), str(title)[:30]))

    return orphans, {"sessions": n_sessions, "messages": n_messages}


def repair(db, orphans, from_backup):
    """从备份补齐缺失的 sessions 行。单事务，失败全回滚。"""
    if not from_backup:
        print("\n❌ --apply 需要 --from-backup 指定一个含历史 sessions 行的备份文件")
        return False
    if not os.path.exists(from_backup):
        print("\n❌ 备份文件不存在: %s" % from_backup)
        return False

    stamp = datetime.datetime.now().strftime("%Y%m%d%H%M%S")
    pre = "%s.bak-%s-pre-doctor" % (db, stamp)
    # 同名备份可能在同一秒内重复运行产生，加 PID 后缀避免覆盖已有备份
    if os.path.exists(pre):
        pre = "%s-%d" % (pre, os.getpid())
    shutil.copy2(db, pre)
    print("\n已备份当前库 → %s" % pre)

    # WAL 模式下主库文件可能不含最新已提交页；本轮修复只补行、不依赖读快照，
    # 但回滚时若把旧主库文件覆盖回去会丢掉 -wal 里的内容，故提前提示。
    wal = db + "-wal"
    if os.path.exists(wal) and os.path.getsize(wal) > 0:
        print("⚠️  检测到 %s (%d 字节)：库处于 WAL 模式且有未 checkpoint 的内容。"
              % (os.path.basename(wal), os.path.getsize(wal)))
        print("    本次修复走的是活连接事务，不受影响；但若需用 %s 回滚，"
              % os.path.basename(pre))
        print("    必须先停服务再连同 -wal/-shm 一起处理，不能只覆盖主库文件。")

    con = sqlite3.connect(db)
    bak = sqlite3.connect("file:%s?mode=ro" % from_backup, uri=True)
    try:
        cur = con.cursor()
        cols = table_columns(cur, "sessions")
        bak_cols = table_columns(bak.cursor(), "sessions")
        if cols != bak_cols:
            print("❌ 源备份与当前库的 sessions 表结构不一致，中止")
            print("   当前: %s" % cols)
            print("   备份: %s" % bak_cols)
            return False

        # 列名相同不代表结构兼容：逐个比对声明的类型 / NOT NULL / 默认值 / 主键
        def schema_signature(cursor):
            return {
                r[1]: (str(r[2]).upper(), r[3], r[4], r[5])
                for r in cursor.execute("PRAGMA table_info(sessions)")
            }

        sig_cur = schema_signature(cur)
        sig_bak = schema_signature(bak.cursor())
        diff = {k: (sig_bak.get(k), sig_cur.get(k))
                for k in set(sig_bak) | set(sig_cur) if sig_bak.get(k) != sig_cur.get(k)}
        if diff:
            print("❌ 源备份与当前库的 sessions 列定义不一致，中止（可能丢失约束/类型）")
            for k, (from_bak, to_cur) in sorted(diff.items()):
                print("   %-24s 备份=%s  当前=%s" % (k, from_bak, to_cur))
            return False

        inserted, skipped = [], []
        for sid in orphans:
            row = bak.execute(
                "SELECT %s FROM sessions WHERE id=?" % ",".join(cols), (sid,)
            ).fetchone()
            if row is None:
                skipped.append(sid)
                continue
            cur.execute(
                "INSERT INTO sessions (%s) VALUES (%s)"
                % (",".join(cols), ",".join("?" * len(cols))), row
            )
            inserted.append(sid)

        # 全有或全无：补完后若仍有孤儿（备份覆盖不全），整笔回滚，
        # 不允许留下「部分修复」的中间态。
        remaining = collect_orphans(cur)
        if remaining:
            con.rollback()
            print("❌ 备份覆盖不全，仍有孤儿: %s" % remaining)
            print("   已整笔回滚，目标库未发生任何改动。")
            print("   请换一个覆盖全部历史会话的备份再试。")
            return False

        con.commit()
        print("✅ 补入 %d 行: %s" % (len(inserted), inserted))
        if skipped:
            print("   备份中不存在、未补入: %s" % skipped)
        print("\n自校验：剩余孤儿 session_id = 无")
        return True
    except Exception as exc:  # noqa: BLE001
        con.rollback()
        print("❌ 修复失败，已回滚: %s" % exc)
        print("   可执行回滚: cp -p %s %s" % (pre, db))
        return False
    finally:
        con.close()
        bak.close()


def main():
    ap = argparse.ArgumentParser(
        description="AIS 会话数据体检 / 孤儿修复（默认只读）")
    ap.add_argument("--apply", action="store_true",
                    help="实际补入缺失的 sessions 行（需配合 --from-backup）")
    ap.add_argument("--from-backup", default=None,
                    help="补行来源的 ais.db 备份文件")
    ap.add_argument("--db", default=DEFAULT_DB, help="目标数据库（默认 $AIS_DB 或 ~/ais/data/ais.db）")
    args = ap.parse_args()

    if not os.path.exists(args.db):
        print("❌ 数据库不存在: %s" % args.db)
        return 2

    con = sqlite3.connect("file:%s?mode=ro" % args.db, uri=True)
    try:
        orphans, _ = report(con.cursor())
    finally:
        con.close()

    if not orphans:
        print("\n✅ 数据健康，无孤儿会话。")
        return 0

    print("\n⚠️  发现 %d 个孤儿会话（有消息但没有 sessions 行）。" % len(orphans))
    if not args.apply:
        print("    本次为只读体检，未改动任何数据。")
        print("    修复: python3 %s --apply --from-backup <含历史会话的 ais.db 备份>"
              % os.path.basename(sys.argv[0]))
        return 1

    ok = repair(args.db, orphans, args.from_backup)
    return 0 if ok else 2


if __name__ == "__main__":
    sys.exit(main())