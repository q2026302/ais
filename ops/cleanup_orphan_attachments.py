#!/usr/bin/env python3
"""
cleanup_orphan_attachments.py — AIS 孤儿附件一次性清理

背景
----
历史删除会话时可能漏删 uploads/ 下的附件。本脚本读取 SQLite 中仍然存在的
文件引用，找出没有被引用的物理文件，默认只读体检，只有显式 `--apply` 才删除。

用法
----
  python3 cleanup_orphan_attachments.py                 # 只读体检
  python3 cleanup_orphan_attachments.py --list          # 额外列出孤儿路径
  python3 cleanup_orphan_attachments.py --apply         # 删除孤儿文件
  python3 cleanup_orphan_attachments.py --apply --manifest /path/to/list.txt

环境变量
--------
  AIS_DB          数据库路径（默认 $HOME/ais/data/ais.db）
  AIS_UPLOAD_DIR  上传目录（默认 $HOME/ais/data/uploads）

退出码
------
  0  未发现孤儿，或已成功清理
  1  发现孤儿（dry-run 下不改动）
  2  运行错误 / 清理失败
"""

import argparse
import os
import sqlite3
import sys
import time
from collections import Counter
from pathlib import Path
from urllib.parse import quote

DEFAULT_DB = os.environ.get("AIS_DB") or os.path.expanduser("~/ais/data/ais.db")
DEFAULT_UPLOAD_DIR = (
    os.environ.get("AIS_UPLOAD_DIR") or os.path.expanduser("~/ais/data/uploads")
)
IMAGE_URL_PREFIX = "/api/images/"
ATTACHMENT_URL_PREFIX = "/api/attachments/"


def sqlite_readonly_uri(path):
    return "file:%s?mode=ro" % quote(os.path.abspath(path), safe="/")


def strip_query_and_fragment(value):
    end = len(value)
    for marker in ("?", "#"):
        position = value.find(marker)
        if position >= 0:
            end = min(end, position)
    return value[:end]


def resolve_local_url(url, prefix, base_dir, warn_unsafe=True):
    if not isinstance(url, str) or not url.startswith(prefix):
        return None
    relative = strip_query_and_fragment(url[len(prefix):])
    if not relative.strip():
        return None
    resolved = Path(os.path.abspath(os.path.normpath(base_dir / relative)))
    if not resolved.is_relative_to(base_dir):
        if warn_unsafe:
            print("⚠️  忽略不安全的文件 URL: %s" % url, file=sys.stderr)
        return None
    return resolved


def split_reference_urls(stored):
    if not isinstance(stored, str) or not stored.strip():
        return []
    return [value.strip() for value in stored.split("\n") if value.strip()]


def add_reference_urls(referenced, stored, upload_root, attachment_root):
    for reference in split_reference_urls(stored):
        if reference.startswith(IMAGE_URL_PREFIX):
            resolved = resolve_local_url(
                reference, IMAGE_URL_PREFIX, upload_root, warn_unsafe=False
            )
        elif reference.startswith(ATTACHMENT_URL_PREFIX):
            resolved = resolve_local_url(
                reference, ATTACHMENT_URL_PREFIX, attachment_root, warn_unsafe=False
            )
        else:
            continue
        if resolved is not None:
            referenced.add(resolved)


def load_referenced_files(cur, upload_root, attachment_root):
    referenced = set()

    for (image_url,) in cur.execute(
        "SELECT image_url FROM messages WHERE image_url IS NOT NULL AND image_url <> ''"
    ):
        resolved = resolve_local_url(image_url, IMAGE_URL_PREFIX, upload_root)
        if resolved is not None:
            referenced.add(resolved)

    for (file_url,) in cur.execute(
        "SELECT file_url FROM message_attachments "
        "WHERE file_url IS NOT NULL AND file_url <> ''"
    ):
        resolved = resolve_local_url(file_url, ATTACHMENT_URL_PREFIX, attachment_root)
        if resolved is not None:
            referenced.add(resolved)

    for (stored,) in cur.execute(
        "SELECT reference_file_urls FROM messages "
        "WHERE reference_file_urls IS NOT NULL AND reference_file_urls <> '' "
        "AND deleted = 0"
    ):
        add_reference_urls(referenced, stored, upload_root, attachment_root)

    for (image_url,) in cur.execute(
        "SELECT image_url FROM favorites "
        "WHERE image_url IS NOT NULL AND image_url <> ''"
    ):
        resolved = resolve_local_url(image_url, IMAGE_URL_PREFIX, upload_root)
        if resolved is not None:
            referenced.add(resolved)

    for (stored,) in cur.execute(
        "SELECT reference_file_urls FROM favorites "
        "WHERE reference_file_urls IS NOT NULL AND reference_file_urls <> ''"
    ):
        add_reference_urls(referenced, stored, upload_root, attachment_root)

    return referenced


def scan_regular_files(upload_root):
    if not upload_root.is_dir():
        raise RuntimeError("上传目录不存在或不是目录: %s" % upload_root)

    files = []
    for current_root, directory_names, filenames in os.walk(
        upload_root, followlinks=False
    ):
        current_path = Path(current_root)
        directory_names[:] = [
            name
            for name in directory_names
            if not (current_path / name).is_symlink()
        ]
        for filename in filenames:
            path = current_path / filename
            try:
                if path.is_file() and not path.is_symlink():
                    files.append(path.resolve())
            except OSError as exc:
                print("⚠️  无法检查文件 %s: %s" % (path, exc), file=sys.stderr)
    return sorted(files)


def is_thumbnail_filename(filename):
    return filename.endswith("_thumb_") or filename.endswith("_thumb.png") or (
        "_thumb_" in filename and filename.endswith(".png")
    )


def file_name_without_extension(filename):
    return Path(filename).stem


def original_base_name(filename):
    thumb_position = filename.rfind("_thumb_")
    if thumb_position > 0:
        return filename[:thumb_position]
    return filename


def is_referenced_or_thumbnail(path, referenced_files):
    filename = path.name
    if not is_thumbnail_filename(filename):
        return path in referenced_files
    if path in referenced_files:
        return True

    expected_base = original_base_name(filename)
    try:
        siblings = path.parent.iterdir()
        for sibling in siblings:
            if sibling == path or sibling.is_symlink() or not sibling.is_file():
                continue
            if file_name_without_extension(sibling.name) == expected_base:
                if sibling.resolve() in referenced_files:
                    return True
    except OSError as exc:
        print("⚠️  无法检查缩略图同目录文件 %s: %s" % (path, exc), file=sys.stderr)
    return False


def find_orphans(files, referenced_files):
    return [
        path
        for path in files
        if not is_referenced_or_thumbnail(path, referenced_files)
    ]


def remove_empty_directories(upload_root, attachment_root):
    for current_root, directory_names, filenames in os.walk(
        upload_root, topdown=False, followlinks=False
    ):
        directory = Path(current_root).resolve()
        if directory == upload_root or directory == attachment_root:
            continue
        if directory.is_symlink() or filenames:
            continue
        if directory_names:
            continue
        try:
            directory.rmdir()
        except OSError as exc:
            print("⚠️  无法删除空目录 %s: %s" % (directory, exc), file=sys.stderr)


def write_manifest(manifest_path, orphans):
    path = Path(manifest_path).expanduser().resolve()
    with path.open("w", encoding="utf-8", newline="\n") as stream:
        for orphan in orphans:
            stream.write(str(orphan) + "\n")
    return path


def print_report(db_path, upload_root, files, orphans, list_orphans):
    orphan_bytes = 0
    directory_counts = Counter()
    for path in orphans:
        try:
            orphan_bytes += path.stat().st_size
        except OSError as exc:
            print("⚠️  无法读取文件大小 %s: %s" % (path, exc), file=sys.stderr)
        try:
            group = str(path.parent.relative_to(upload_root))
        except ValueError:
            group = str(path.parent)
        if group == ".":
            group = "(uploads 根目录)"
        directory_counts[group] += 1

    print("=" * 68)
    print("AIS 孤儿附件清理  %s" % db_path)
    print("  上传目录          : %s" % upload_root)
    print("=" * 68)
    print("  文件总数          : %d" % len(files))
    print("  孤儿数            : %d" % len(orphans))
    print("  孤儿字节数        : %d" % orphan_bytes)
    print("  按目录分组        :")
    if not directory_counts:
        print("    无")
    for directory, count in sorted(directory_counts.items()):
        print("    %s: %d" % (directory, count))

    if list_orphans:
        print("  孤儿文件:")
        for orphan in orphans:
            print("    %s" % orphan)
    print("=" * 68)


def main():
    ap = argparse.ArgumentParser(
        description="AIS 孤儿附件一次性清理（默认只读体检）"
    )
    ap.add_argument("--apply", action="store_true", help="实际删除孤儿文件")
    ap.add_argument("--list", action="store_true", help="逐行列出孤儿绝对路径")
    ap.add_argument("--manifest", default=None, help="删除前写入孤儿路径清单")
    ap.add_argument(
        "--min-age-minutes",
        type=int,
        default=60,
        help="只清理修改时间早于 N 分钟前的文件（默认 60，0 表示不限）",
    )
    ap.add_argument("--db", default=DEFAULT_DB, help="SQLite 数据库路径")
    ap.add_argument("--upload-dir", default=DEFAULT_UPLOAD_DIR, help="上传目录路径")
    args = ap.parse_args()

    db_path = Path(args.db).expanduser().resolve()
    upload_root = Path(args.upload_dir).expanduser().resolve()
    attachment_root = (upload_root / "attachments").resolve()

    if not db_path.is_file():
        print("❌ 数据库不存在: %s" % db_path, file=sys.stderr)
        return 2
    if not upload_root.is_dir():
        print("❌ 上传目录不存在: %s" % upload_root, file=sys.stderr)
        return 2
    if args.manifest and not args.apply:
        print("❌ --manifest 需要与 --apply 一起使用", file=sys.stderr)
        return 2

    try:
        con = sqlite3.connect(sqlite_readonly_uri(db_path), uri=True)
        try:
            referenced_files = load_referenced_files(
                con.cursor(), upload_root, attachment_root
            )
        finally:
            con.close()

        files = scan_regular_files(upload_root)
        orphans = find_orphans(files, referenced_files)
        if args.min_age_minutes > 0:
            cutoff = time.time() - args.min_age_minutes * 60
            fresh = []
            for path in orphans:
                try:
                    if path.stat().st_mtime > cutoff:
                        fresh.append(path)
                except OSError:
                    pass
            if fresh:
                print(
                    "跳过 %d 个最近 %d 分钟内修改的文件（并发写入保护，可用 --min-age-minutes 0 关闭）"
                    % (len(fresh), args.min_age_minutes)
                )
                orphans = [path for path in orphans if path not in set(fresh)]
    except (OSError, RuntimeError, sqlite3.Error) as exc:
        print("❌ 扫描失败: %s" % exc, file=sys.stderr)
        return 2

    print_report(db_path, upload_root, files, orphans, args.list)

    if not orphans:
        print("✅ 未发现孤儿附件。")
        return 0
    if not args.apply:
        print("⚠️  dry-run：未删除任何文件。")
        return 1

    if args.manifest:
        try:
            manifest_path = write_manifest(args.manifest, orphans)
        except OSError as exc:
            print("❌ 写入清单失败，未删除文件: %s" % exc, file=sys.stderr)
            return 2
        print("已写入删除清单: %s" % manifest_path)

    deleted = 0
    failed = 0
    for orphan in orphans:
        try:
            orphan.unlink()
            deleted += 1
        except FileNotFoundError:
            pass
        except OSError as exc:
            failed += 1
            print("❌ 删除失败 %s: %s" % (orphan, exc), file=sys.stderr)

    remove_empty_directories(upload_root, attachment_root)
    print("删除结果: 成功 %d，失败 %d" % (deleted, failed))
    return 0 if failed == 0 else 2


if __name__ == "__main__":
    sys.exit(main())
