#!/usr/bin/env bash
set -euo pipefail

# Lightweight VPS helper (zero JVM): push branch, watch/trigger GitHub Actions
# parallel workflows, inspect failed logs, and optionally download OpenTouchpad-apk.

MODE="all"
TEST_FILTER=""
DOWNLOAD_APK=0
NO_PUSH=0

usage() {
  cat <<'EOF'
Usage: scripts/ci_run.sh [options]
  --all                 Trigger/watch both build.yml and smoke-gmd.yml (default)
  --build               Trigger/watch build.yml only
  --gmd                 Trigger/watch smoke-gmd.yml only
  --fast [FILTER]       Dispatch build.yml unit-test only (optional Gradle --tests filter)
  --download-apk        Download OpenTouchpad-apk artifact into dist/ after build succeeds
  --no-push             Skip git push before triggering/watching
  -h, --help            Show this help
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --all) MODE="all"; shift ;;
    --build) MODE="build"; shift ;;
    --gmd) MODE="gmd"; shift ;;
    --fast)
      MODE="fast"
      shift
      if [ $# -gt 0 ] && [[ "$1" != -* ]]; then
        TEST_FILTER="$1"
        shift
      fi
      ;;
    --download-apk) DOWNLOAD_APK=1; shift ;;
    --no-push) NO_PUSH=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

BRANCH="$(git rev-parse --abbrev-ref HEAD)"
SHA="$(git rev-parse HEAD)"

if [ "$NO_PUSH" -eq 0 ]; then
  echo "==> Pushing branch '$BRANCH' ($SHA)"
  git push -u origin "$BRANCH"
fi

find_run_for_sha() {
  local workflow="$1"
  local sha="$2"
  gh run list --workflow "$workflow" --branch "$BRANCH" --limit 10 \
    --json databaseId,headSha,status,createdAt \
    --jq ".[] | select(.headSha == \"${sha}\") | .databaseId" | head -n 1
}

wait_for_run_id() {
  local workflow="$1"
  local sha="$2"
  local id=""
  for _ in $(seq 1 20); do
    id="$(find_run_for_sha "$workflow" "$sha")"
    if [ -n "$id" ]; then
      printf '%s\n' "$id"
      return 0
    fi
    sleep 2
  done
  return 1
}

dispatch_if_missing() {
  local workflow="$1"
  shift
  local id=""
  # Give GitHub a few seconds to register push-triggered runs before dispatching manually.
  for _ in $(seq 1 4); do
    id="$(find_run_for_sha "$workflow" "$SHA")"
    if [ -n "$id" ]; then
      printf '%s\n' "$id"
      return 0
    fi
    sleep 2
  done
  gh workflow run "$workflow" --ref "$BRANCH" "$@" >&2
  wait_for_run_id "$workflow" "$SHA"
}

watch_run() {
  local label="$1"
  local run_id="$2"
  local url
  url="$(gh run view "$run_id" --json url --jq '.url')"
  echo "==> Watching ${label} run ${run_id} (${url})"
  if ! gh run watch "$run_id" --exit-status; then
    echo "::error::${label} failed (${url}); fetching failed job logs:"
    gh run view "$run_id" --log-failed || true
    return 1
  fi
  echo "==> ${label} passed (${url})"
}

if [ "$MODE" = "fast" ]; then
  args=(-f fast_unit_only=true)
  if [ -n "$TEST_FILTER" ]; then
    args+=(-f "test_filter=${TEST_FILTER}")
  fi
  gh workflow run build.yml --ref "$BRANCH" "${args[@]}"
  RUN_ID="$(wait_for_run_id build.yml "$SHA")"
  watch_run "Fast Unit Tests" "$RUN_ID"
  exit 0
fi

BUILD_ID=""
GMD_ID=""

if [ "$MODE" = "all" ] || [ "$MODE" = "build" ]; then
  BUILD_ID="$(dispatch_if_missing build.yml)"
fi
if [ "$MODE" = "all" ] || [ "$MODE" = "gmd" ]; then
  GMD_ID="$(dispatch_if_missing smoke-gmd.yml)"
fi

FAIL=0
if [ -n "$BUILD_ID" ]; then
  watch_run "Build" "$BUILD_ID" || FAIL=1
fi
if [ -n "$GMD_ID" ]; then
  watch_run "GMD Smoke Tests" "$GMD_ID" || FAIL=1
fi

if [ "$FAIL" -ne 0 ]; then
  exit 1
fi

if [ "$DOWNLOAD_APK" -eq 1 ] && [ -n "$BUILD_ID" ]; then
  OUT_DIR="dist/ci-${SHA:0:7}"
  mkdir -p "$OUT_DIR"
  gh run download "$BUILD_ID" --name OpenTouchpad-apk --dir "$OUT_DIR"
  echo "==> Downloaded OpenTouchpad-apk into $OUT_DIR"
  ls -la "$OUT_DIR"
fi
