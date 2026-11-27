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

# 1. 获取 Native Image artifact ID
echo "[1/6] Fetching artifact info..."
ARTIFACT_JSON=$(curl -sL -H "Authorization: Bearer ${TOKEN}" \
  -H "Accept: application/vnd.github+json" \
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
curl -fsSL \
  -H "Authorization: Bearer ${TOKEN}" \
  -H "Accept: application/vnd.github+json" \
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
if [ -f "${BIN_DIR}/ais" ]; then
  cp "${BIN_DIR}/ais" "${BIN_DIR}/ais.build-${RUN_ID}.bak"
  echo "  Backup: ${BIN_DIR}/ais.build-${RUN_ID}.bak"
fi

# 4. 清理旧备份（只保留最近 N 个）
echo "[4/6] Pruning old backups (keep ${KEEP})..."
BACKUPS=$(ls -t "${BIN_DIR}"/ais.build-*.bak 2>/dev/null || true)
COUNT=$(printf '%s\n' "${BACKUPS}" | grep -c . || true)
if [ "${COUNT}" -gt "${KEEP}" ]; then
  DEL=$((COUNT - KEEP))
  echo "  Removing ${DEL} old backup(s)..."
  printf '%s\n' "${BACKUPS}" | tail -n "${DEL}" | xargs -r rm -v
fi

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
if systemctl --user is-active --quiet "${SERVICE}"; then
  echo "Service ${SERVICE} is active"
  echo "--- /api/version ---"
  curl -sk "http://127.0.0.1:${PORT}${CONTEXT}/api/version" 2>/dev/null | python3 -m json.tool || true
else
  echo "ERROR: Service ${SERVICE} failed to start" >&2
  systemctl --user status "${SERVICE}" --no-pager 2>&1 | head -20 >&2
  echo "" >&2
  echo "回滚: cp -p ${BIN_DIR}/ais.build-${RUN_ID}.bak ${BIN_DIR}/ais && systemctl --user restart ${SERVICE}" >&2
  exit 1
fi

echo "=== Deploy complete ==="