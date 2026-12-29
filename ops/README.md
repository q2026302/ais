# 运维脚本（ops）

这里放 AIS 生产环境的运维脚本。**所有脚本都纳入 Git 管理** —— 改动必须走提交、审查、CI，
不允许再直接在服务器上编辑运行、绕过评审。

## 脚本清单

| 脚本 | 用途 | 是否写库 | 失败影响 |
|---|---|---|---|
| `deploy.sh` | 在目标服务器拉取 GitHub Actions 的 Native Image 产物并部署 | 否（只换二进制 + 重启服务） | 服务启动失败时打印回滚命令 |
| `reset_password.sh` | 重置指定账号的密码 | 只写 `app_users` 表的一行（`password_hash` + `updated_at`） | 任一步失败自动用备份回滚 |
| `check_password.sh` | 只读自检：库里哈希是否符合前端约定 | 否（只 SELECT） | 无副作用 |
| `session_data_doctor.py` | 只读体检 + 可选修复：会话行与消息的孤儿关系 | 仅在 `--apply` 时补缺失会话行 | 默认 dry-run；`--apply` 前自动备份 |
| `cleanup_orphan_attachments.py` | 只读体检 + 可选清理：uploads 下无数据库引用的孤儿附件 | 否（仅删除文件，不写库） | 默认 dry-run；`--apply` 才删除文件并清空子目录 |

## 通用约定

- **DB 路径**统一走 `AIS_DB`，默认 `$HOME/ais/data/ais.db`。
- **服务名**统一走 `AIS_SERVICE`，默认 `ai-image-studio`。
- 所有脚本在写库前先 `cp -p` 备份，失败路径打印可执行的回滚命令。
- 脚本内不写死主机地址、数据库密码、token。凭据一律从环境变量读。
- 交互式密码输入用 `getpass`，**必须在真实终端下运行**：无控制终端时 Python 会
  `GetPassWarning` 后退回读 stdin，无输入即 `EOFError`（不会静默成功，但会中止）。
  在 CI / systemd / `echo | ...` 等无 tty 场景下不要使用这两个密码脚本。
- 交互式密码输入不出现在命令行参数、不回显、不落盘。

## reset_password.sh 的行为边界（重要）

**只重置密码，不动会话数据。**

历史事故：早期版本在重置密码后还执行了
`DELETE FROM sessions WHERE user_id=(SELECT id FROM app_users WHERE username=?)`，
只删 `sessions` 父行、没有删 `messages` / `message_attachments`，
导致 13 个会话行消失、633 条消息成为孤儿。连锁后果：

1. 侧栏只显示剩下的会话，历史消息无法访问
2. `sessions` 表无 `AUTOINCREMENT`，删行后新会话复用旧 id → 新会话显示别人的历史消息
3. `Message.session` 是 EAGER 的 `@ManyToOne`，加载到孤儿行抛 `EntityNotFoundException` →
   任何会话都删不掉（HTTP 500）

因此该脚本**只允许写 `app_users` 表的一行**（`password_hash` 与新值、`updated_at` 记时间）。
除此之外不允许出现任何针对 `sessions` / `messages` / `message_attachments` 的写操作。
若确实需要清理某个账号的会话，在应用内删除（走正常业务逻辑，会同时处理消息与附件引用），
不要用脚本直接操作。

脚本末尾会以只读方式打印 `sessions` / `messages` 行数，作为"数据未被触碰"的当场证据。

## deploy.sh 的凭据

`GITHUB_TOKEN` 由调用方提供（GitHub App installation token）。脚本本身不签发 token、
不缓存 token、不在日志里回显 token。

凭据助手路径等实际值留在仓库外。示例用占位符：

```bash
TOKEN=$(<在你的凭据助手上取 installation token 的命令>)
ssh <server> "GITHUB_TOKEN='${TOKEN}' ~/ais/ops/deploy.sh <run-id>"
```

`deploy.sh` 内部用 `curl -K -`（header 从 stdin 读）发请求，**token 不会出现在 curl 的
命令行参数里**，因此 `ps` / `/proc/<pid>/cmdline` 看不到它。上面的 `ssh` 一行仍会把 token
放在远程 `bash -c` 的参数里 —— 这是 SSH 传环境变量的固有限制，只在部署瞬间存在。若要求
更严格，可用 `ssh -o SendEnv=GITHUB_TOKEN <server>`（服务端 `AcceptEnv` 放行）或从服务器
本地凭据助手读取，让 token 完全不出现在任何命令行上。

### 版本比对

脚本会读 `/api/version` 并要求它返回 JSON；拿不到就非 0 退出。若要严格校验部署版本，
传入期望的 commit SHA：

```bash
GITHUB_TOKEN=... EXPECTED_COMMIT=<sha> ./deploy.sh <run-id>
```

不传 `EXPECTED_COMMIT` 时会打印当前运行版本并跳过比对（仅适用于人工确认的场景）。

## 部署后校验

```bash
curl -sk "http://127.0.0.1:${AIS_PORT:-11111}${AIS_CONTEXT:-/ais}/api/version"
```

返回的 `commit` 必须与本次 CI 的 commit SHA 一致，否则不算部署成功。
