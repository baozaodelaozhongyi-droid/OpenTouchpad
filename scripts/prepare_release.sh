#!/usr/bin/env bash
set -euo pipefail

# Lightweight zero-JVM release preparation helper for OpenTouchpad.
# Bumps versionCode/versionName in app/build.gradle.kts and scaffolds
# CHANGELOG/CHANGELOG-vX.Y.Z.md from git commits since the last v* tag.

DRY_RUN=0
ALLOW_DIRTY=0
SINCE_TAG=""
RAW_VERSION=""

usage() {
  cat <<'EOF'
Usage: scripts/prepare_release.sh <version> [options]

Arguments:
  <version>             Semver version X.Y.Z or vX.Y.Z (e.g. 0.7.0 or v0.7.0)

Options:
  --since <tag>         Base tag/ref for changelog commit list (default: latest v* tag)
  --dry-run             Preview changes without modifying files
  --allow-dirty         Allow running with uncommitted working tree changes
  -h, --help            Show this help
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY_RUN=1; shift ;;
    --allow-dirty) ALLOW_DIRTY=1; shift ;;
    --since)
      shift
      [ $# -gt 0 ] || { echo "Error: --since requires a value" >&2; exit 2; }
      SINCE_TAG="$1"
      shift
      ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "Error: unknown option '$1'" >&2; usage >&2; exit 2 ;;
    *)
      if [ -n "$RAW_VERSION" ]; then
        echo "Error: unexpected extra argument '$1'" >&2
        usage >&2
        exit 2
      fi
      RAW_VERSION="$1"
      shift
      ;;
  esac
done

if [ -z "$RAW_VERSION" ]; then
  echo "Error: missing <version> argument" >&2
  usage >&2
  exit 2
fi

VERSION="${RAW_VERSION#v}"
if ! printf '%s' "$VERSION" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$'; then
  echo "Error: version '$RAW_VERSION' must follow semver X.Y.Z (e.g. 0.7.0)" >&2
  exit 1
fi
TAG="v${VERSION}"

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"

GRADLE_FILE="app/build.gradle.kts"
NOTES_FILE="CHANGELOG/CHANGELOG-${TAG}.md"

if [ "$ALLOW_DIRTY" -eq 0 ] && [ "$DRY_RUN" -eq 0 ]; then
  if [ -n "$(git status --porcelain)" ]; then
    echo "Error: working tree is not clean. Commit/stash changes or pass --allow-dirty." >&2
    exit 1
  fi
fi

if git rev-parse -q --verify "refs/tags/${TAG}" >/dev/null 2>&1; then
  echo "Error: tag '${TAG}' already exists." >&2
  exit 1
fi

if [ -e "$NOTES_FILE" ]; then
  echo "Error: ${NOTES_FILE} already exists." >&2
  exit 1
fi

CUR_CODE="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$GRADLE_FILE" | head -n 1)"
CUR_NAME="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$GRADLE_FILE" | head -n 1)"

if [ -z "$CUR_CODE" ] || [ -z "$CUR_NAME" ]; then
  echo "Error: failed to read versionCode/versionName from ${GRADLE_FILE}" >&2
  exit 1
fi

NEXT_CODE=$((CUR_CODE + 1))

if [ -z "$SINCE_TAG" ]; then
  SINCE_TAG="$(git tag --list 'v*' --sort=-v:refname | head -n 1 || true)"
fi

if [ -n "$SINCE_TAG" ]; then
  COMMITS="$(git log "${SINCE_TAG}..HEAD" --no-merges --pretty=format:'- %s (%h)')"
else
  COMMITS="$(git log -n 20 --no-merges --pretty=format:'- %s (%h)')"
fi

if [ -z "$COMMITS" ]; then
  COMMITS="- Maintenance release"
fi

echo "==> Release plan:"
echo "    Current : versionCode=${CUR_CODE}, versionName=${CUR_NAME}"
echo "    Next    : versionCode=${NEXT_CODE}, versionName=${VERSION} (tag ${TAG})"
echo "    Notes   : ${NOTES_FILE} (since ${SINCE_TAG:-<initial>})"

if [ "$DRY_RUN" -eq 1 ]; then
  echo ""
  echo "--- Preview ${NOTES_FILE} ---"
  cat <<EOF
# OpenTouchpad ${TAG}

### Changes

${COMMITS}

## Install

\`versionCode ${NEXT_CODE}\`, \`versionName ${VERSION}\`, same signing key as before. Installs over previous versions.
EOF
  exit 0
fi

python3 - "$GRADLE_FILE" "$CUR_CODE" "$NEXT_CODE" "$CUR_NAME" "$VERSION" <<'PY'
import pathlib, re, sys

path = pathlib.Path(sys.argv[1])
cur_code, next_code, cur_name, next_name = sys.argv[2:6]
text = path.read_text(encoding="utf-8")

text, n1 = re.subn(
    r'(versionCode\s*=\s*)' + re.escape(cur_code) + r'\b',
    r'\g<1>' + next_code,
    text,
    count=1,
)
text, n2 = re.subn(
    r'(versionName\s*=\s*")' + re.escape(cur_name) + r'"',
    r'\g<1>' + next_name + '"',
    text,
    count=1,
)
if n1 != 1 or n2 != 1:
    sys.exit(f"Failed to update {path} (code_repl={n1}, name_repl={n2})")
path.write_text(text, encoding="utf-8")
PY

cat > "$NOTES_FILE" <<EOF
# OpenTouchpad ${TAG}

### Changes

${COMMITS}

## Install

\`versionCode ${NEXT_CODE}\`, \`versionName ${VERSION}\`, same signing key as before. Installs over previous versions.
EOF

echo ""
echo "==> Updated ${GRADLE_FILE} and created ${NOTES_FILE}."
echo "==> Next steps:"
echo "    1. Edit ${NOTES_FILE} (and update CHANGELOG.md) to polish user-facing release notes."
echo "    2. Commit & push: git add ${GRADLE_FILE} ${NOTES_FILE} CHANGELOG.md && git commit -m \"release: ${TAG}\" && git push"
echo "    3. Wait for CI to pass (scripts/ci_run.sh), then tag & push:"
echo "       git tag -a ${TAG} -m \"OpenTouchpad ${TAG}\" && git push origin ${TAG}"
