#!/bin/bash
# ============================================================
# deploy.sh — 在目标服务器上直接拉取 GitHub Actions artifact 部署
# ============================================================
# 用法: 在目标服务器上运行
#   GITHUB_TOKEN=ghs_xxx ./deploy.sh <run-id>
#
# 需要: GITHUB_TOKEN 环境变量（GitHub App installation token 或 PAT）
#       有 actions:read 权限
#
# 可选环境变量:
#   AIS_REPO        仓库           (默认 q2026302/ais)
#   AIS_BIN_DIR     二进制目录     (默认 $HOME/ais/bin)
#   AIS_SERVICE     服务名         (默认 ai-image-studio)
#   AIS_PORT        服务端口       (默认 11111)
#   AIS_CONTEXT     应用上下文     (默认 /ais)
#   AIS_ARTIFACT    产物名         (默认 ais-native)
#   AIS_KEEP_BACKUPS 保留备份个数 (默认 3)
# ============================================================

set -euo pipefail

RUN_ID="${1:?Usage: $0 <github-run-id>}"
REPO="${AIS_REPO:-q2026302/ais}"
BIN_DIR="${AIS_BIN_DIR:-$HOME/ais/bin}"
SERVICE="${AIS_SERVICE:-ai-image-studio}"
PORT="${AIS_PORT:-11111}"
CONTEXT="${AIS_CONTEXT:-/ais}"
ARTIFACT_NAME="${AIS_ARTIFACT:-ais-native}"
KEEP="${AIS_KEEP_BACKUPS:-3}"
TOKEN="${GITHUB_TOKEN:?GITHUB_TOKEN is required}"

echo "=== Deploy build #${RUN_ID} ==="
echo "  repo    : ${REPO}"
echo "  bin dir : ${BIN_DIR}"
echo "  service : ${SERVICE}"

# 0. 凭据不进命令行参数
#    curl 的 -H 会把 header 明文写进自身 argv，同机任何用户都能通过
#    /proc/<pid>/cmdline 或 ps 看到。改用 -K - 从 stdin 读 header，
#    token 只存在于本进程的管道里，不落 argv、不落磁盘。
curl_auth() {
  # 用法: curl_auth <curl 其余参数...>   （URL 由调用方给出）
  printf 'header = "Authorization: Bearer %s"\nheader = "Accept: application/vnd.github+json"\n' \
    "${TOKEN}" | curl -K - "$@"
}

# 1. 获取 Native Image artifact ID
echo "[1/6] Fetching artifact info..."
ARTIFACT_JSON=$(curl_auth -sL \
  "https://api.github.com/repos/${REPO}/actions/runs/${RUN_ID}/artifacts")
ARTIFACT_ID=$(echo "${ARTIFACT_JSON}" | python3 -c "
import sys, json
data = json.load(sys.stdin)
for a in data.get('artifacts', []):
    if a['name'] == '${ARTIFACT_NAME}':
        print(a['id'])
        break
")
if [ -z "${ARTIFACT_ID}" ]; then
  echo "ERROR: No ${ARTIFACT_NAME} artifact found in run ${RUN_ID}" >&2
  echo "       artifacts seen: $(echo "${ARTIFACT_JSON}" | python3 -c "
import sys, json
print([a.get('name') for a in json.load(sys.stdin).get('artifacts', [])])" 2>/dev/null)" >&2
  exit 1
fi
echo "  Artifact ID: ${ARTIFACT_ID}"

# 2. 下载 artifact（GitHub → Azure Blob 302，由 curl -L 跟随）
echo "[2/6] Downloading ${ARTIFACT_NAME}..."
TMPDIR=$(mktemp -d /tmp/ais-deploy-XXXXXX)
trap 'rm -rf "${TMPDIR}"' EXIT
ZIP_PATH="${TMPDIR}/artifact.zip"
curl_auth -fsSL \
  -o "${ZIP_PATH}" \
  "https://api.github.com/repos/${REPO}/actions/artifacts/${ARTIFACT_ID}/zip"
python3 - "${ZIP_PATH}" "${TMPDIR}" <<'PYEOF'
import sys, zipfile
zip_path, tmpdir = sys.argv[1:]
with zipfile.ZipFile(zip_path, 'r') as zf:
    zf.extractall(tmpdir)
print("Downloaded and extracted to %s" % tmpdir)
PYEOF

if [ ! -f "${TMPDIR}/ais" ]; then
  echo "ERROR: extracted archive has no 'ais' binary" >&2
  ls -la "${TMPDIR}" >&2
  exit 1
fi

# 3. 备份旧二进制
echo "[3/6] Backing up old binary..."
mkdir -p "${BIN_DIR}"
HAD_PREVIOUS=0
if [ -f "${BIN_DIR}/ais" ]; then
  cp "${BIN_DIR}/ais" "${BIN_DIR}/ais.build-${RUN_ID}.bak"
  HAD_PREVIOUS=1
  echo "  Backup: ${BIN_DIR}/ais.build-${RUN_ID}.bak"
else
  echo "  首次部署（目标无旧二进制），无备份可生成"
fi

# 4. 清理旧备份（只保留最近 N 个）
#    用 find -print0 + sort -z 处理含空格的路径；列表为空时不会误删。
echo "[4/6] Pruning old backups (keep ${KEEP})..."
PRUNED=0
if [ "${HAD_PREVIOUS}" -eq 1 ]; then
  mapfile -d '' -t BACKUPS < <(
    find "${BIN_DIR}" -maxdepth 1 -type f -name 'ais.build-*.bak' -printf '%T@ %p\0' 2>/dev/null \
      | sort -z -rn | cut -z -d' ' -f2-
  )
  COUNT=${#BACKUPS[@]}
  if [ "${COUNT}" -gt "${KEEP}" ]; then
    for ((i = KEEP; i < COUNT; i++)); do
      rm -v -- "${BACKUPS[$i]}" && PRUNED=$((PRUNED + 1))
    done
  fi
fi
echo "  Pruned ${PRUNED} old backup(s); kept ${KEEP}."

# 5. 替换二进制
echo "[5/6] Replacing binary..."
cp "${TMPDIR}/ais" "${BIN_DIR}/ais.new"
mv "${BIN_DIR}/ais.new" "${BIN_DIR}/ais"
chmod +x "${BIN_DIR}/ais"
ls -lh "${BIN_DIR}/ais"

# 6. 重启服务并验证版本
echo "[6/6] Restarting service..."
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
systemctl --user reset-failed "${SERVICE}" 2>/dev/null || true
systemctl --user restart "${SERVICE}"
sleep 3
if ! systemctl --user is-active --quiet "${SERVICE}"; then
  echo "ERROR: Service ${SERVICE} failed to start" >&2
  systemctl --user status "${SERVICE}" --no-pager 2>&1 | head -20 >&2
  echo "" >&2
  if [ "${HAD_PREVIOUS}" -eq 1 ]; then
    echo "回滚: cp -p ${BIN_DIR}/ais.build-${RUN_ID}.bak ${BIN_DIR}/ais && systemctl --user restart ${SERVICE}" >&2
  else
    echo "本次为首次部署，无旧二进制可回滚；修复服务问题后重跑本脚本即可。" >&2
  fi
  exit 1
fi
echo "Service ${SERVICE} is active"

# 版本接口必须真的返回 JSON；失败不再是"打印一下就算过"。
VERSION_JSON=$(curl -sk --max-time 10 "http://127.0.0.1:${PORT}${CONTEXT}/api/version" 2>/dev/null || true)
echo "--- /api/version ---"
echo "${VERSION_JSON}" | python3 -m json.tool 2>/dev/null || echo "${VERSION_JSON:-<空响应>}"

if [ -z "${VERSION_JSON}" ]; then
  echo "ERROR: /api/version 无响应，无法确认部署版本" >&2
  exit 1
fi

# 与本次 run 的 commit 比对（只在拿到期望 SHA 时才比对，避免误判）
DEPLOYED_COMMIT=$(printf '%s' "${VERSION_JSON}" | python3 -c "
import sys, json
try:
    print(json.load(sys.stdin).get('commit', ''))
except Exception:
    print('')
" 2>/dev/null || true)
if [ -n "${EXPECTED_COMMIT:-}" ] && [ -n "${DEPLOYED_COMMIT}" ] \
   && [[ "${EXPECTED_COMMIT,,}" != "${DEPLOYED_COMMIT,,}"* ]] \
   && [[ "${DEPLOYED_COMMIT,,}" != "${EXPECTED_COMMIT,,}"* ]]; then
  echo "ERROR: 部署版本不匹配 —— 期望 ${EXPECTED_COMMIT}，实际 ${DEPLOYED_COMMIT}" >&2
  exit 1
fi
if [ -n "${EXPECTED_COMMIT:-}" ]; then
  echo "版本校验通过: commit=${DEPLOYED_COMMIT}"
elif [ -n "${DEPLOYED_COMMIT}" ]; then
  echo "运行中 commit=${DEPLOYED_COMMIT}（未提供 EXPECTED_COMMIT，跳过比对）"
  echo "  需要严格校验时：EXPECTED_COMMIT=<目标sha> $0 ${RUN_ID}"
else
  echo "WARN: /api/version 未返回 commit 字段，无法比对" >&2
fi

echo "=== Deploy complete ==="