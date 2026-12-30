#!/usr/bin/env bash
set -euo pipefail

# Lightweight VPS helper (zero JVM): push branch, watch/trigger GitHub Actions
# parallel workflows, inspect failed logs, and optionally download OpenTouchpad-apk.

MODE="all"
TEST_FILTER=""
DOWNLOAD_APK=0
NO_PUSH=0
POLL_SLEEP="${CI_RUN_POLL_SLEEP:-2}"
PUSH_POLL_ATTEMPTS="${CI_RUN_PUSH_POLL_ATTEMPTS:-4}"
VERIFY_POLL_ATTEMPTS="${CI_RUN_VERIFY_POLL_ATTEMPTS:-5}"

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

if ! command -v jq >/dev/null 2>&1; then
  echo "::error::jq is required by scripts/ci_run.sh" >&2
  exit 1
fi

if [ "$MODE" = "fast" ] && [ "$DOWNLOAD_APK" -eq 1 ]; then
  echo "::error::--download-apk requires a full build and cannot be used with --fast" >&2
  exit 2
fi

BRANCH="$(git rev-parse --abbrev-ref HEAD)"
SHA="$(git rev-parse HEAD)"

if [ "$NO_PUSH" -eq 0 ]; then
  echo "==> Pushing branch '$BRANCH' ($SHA)"
  git push -u origin "$BRANCH"
fi

find_push_run_for_sha() {
  local workflow="$1"
  local sha="$2"
  local runs_json id
  if ! runs_json="$(gh run list --workflow "$workflow" --branch "$BRANCH" --event push --limit 20 \
    --json databaseId,headSha,headBranch,event,status,createdAt)"; then
    echo "::error::Failed to query push runs for ${workflow} on branch ${BRANCH}" >&2
    return 1
  fi
  if [ -z "$runs_json" ]; then
    echo "::error::Empty JSON from gh run list for ${workflow}" >&2
    return 1
  fi
  if ! id="$(printf '%s\n' "$runs_json" | jq -r \
    --arg sha "$sha" \
    --arg branch "$BRANCH" \
    '[.[] | select(.headSha == $sha and .headBranch == $branch and .event == "push") | .databaseId][0] // empty')"; then
    echo "::error::Invalid JSON from gh run list for ${workflow}" >&2
    return 1
  fi
  if [ -n "$id" ] && [[ ! "$id" =~ ^[0-9]+$ ]]; then
    echo "::error::Unexpected non-numeric run id '${id}' from gh run list for ${workflow}" >&2
    return 1
  fi
  printf '%s\n' "$id"
}

verify_run_metadata() {
  local workflow="$1"
  local run_id="$2"
  local expected_sha="$3"
  local expected_event="$4"
  local attempt=0
  local view_json="" actual_sha="" actual_branch="" actual_event=""

  while [ "$attempt" -lt "$VERIFY_POLL_ATTEMPTS" ]; do
    attempt=$((attempt + 1))
    actual_sha=""
    actual_branch=""
    actual_event=""
    if view_json="$(gh run view "$run_id" --json headSha,headBranch,event 2>/dev/null)"; then
      if [ -n "$view_json" ] \
        && actual_sha="$(printf '%s\n' "$view_json" | jq -r '.headSha // empty' 2>/dev/null)" \
        && actual_branch="$(printf '%s\n' "$view_json" | jq -r '.headBranch // empty' 2>/dev/null)" \
        && actual_event="$(printf '%s\n' "$view_json" | jq -r '.event // empty' 2>/dev/null)"; then
        if [ -n "$actual_sha" ] && [ -n "$actual_event" ] && [ -n "$actual_branch" ]; then
          break
        fi
      fi
    fi
    if [ "$attempt" -lt "$VERIFY_POLL_ATTEMPTS" ] && [ "$POLL_SLEEP" != "0" ]; then
      sleep "$POLL_SLEEP"
    fi
  done

  if [ -z "$actual_sha" ] || [ -z "$actual_event" ] || [ -z "$actual_branch" ]; then
    echo "::error::Failed to verify metadata (headSha/headBranch/event) for ${workflow} run ${run_id}" >&2
    return 1
  fi
  if [ "$actual_sha" != "$expected_sha" ]; then
    echo "::error::${workflow} run ${run_id} headSha mismatch: got '${actual_sha}', expected '${expected_sha}'" >&2
    return 1
  fi
  if [ "$actual_event" != "$expected_event" ]; then
    echo "::error::${workflow} run ${run_id} event mismatch: got '${actual_event}', expected '${expected_event}'" >&2
    return 1
  fi
  if [ "$actual_branch" != "$BRANCH" ]; then
    echo "::error::${workflow} run ${run_id} headBranch mismatch: got '${actual_branch}', expected '${BRANCH}'" >&2
    return 1
  fi
}

dispatch_workflow() {
  local workflow="$1"
  local fast_unit_only="${2:-}"
  local test_filter="${3:-}"
  local payload response run_id

  if [ -n "$fast_unit_only" ] && [ -n "$test_filter" ]; then
    if ! payload="$(jq -n \
      --arg ref "$BRANCH" \
      --arg fast "$fast_unit_only" \
      --arg filter "$test_filter" \
      '{ref: $ref, return_run_details: true, inputs: {fast_unit_only: $fast, test_filter: $filter}}')"; then
      echo "::error::Failed to build dispatch payload for ${workflow}" >&2
      return 1
    fi
  elif [ -n "$fast_unit_only" ]; then
    if ! payload="$(jq -n \
      --arg ref "$BRANCH" \
      --arg fast "$fast_unit_only" \
      '{ref: $ref, return_run_details: true, inputs: {fast_unit_only: $fast}}')"; then
      echo "::error::Failed to build dispatch payload for ${workflow}" >&2
      return 1
    fi
  else
    if ! payload="$(jq -n \
      --arg ref "$BRANCH" \
      '{ref: $ref, return_run_details: true}')"; then
      echo "::error::Failed to build dispatch payload for ${workflow}" >&2
      return 1
    fi
  fi

  if ! response="$(printf '%s\n' "$payload" | gh api -X POST \
    -H 'Accept: application/vnd.github+json' \
    -H 'X-GitHub-Api-Version: 2026-03-10' \
    "repos/{owner}/{repo}/actions/workflows/${workflow}/dispatches" \
    --input -)"; then
    echo "::error::Failed to dispatch workflow ${workflow} on ref ${BRANCH}" >&2
    return 1
  fi

  if ! run_id="$(printf '%s\n' "$response" | jq -r '.workflow_run_id // empty')"; then
    echo "::error::Invalid JSON response from workflow dispatch for ${workflow}" >&2
    return 1
  fi
  if [[ ! "$run_id" =~ ^[0-9]+$ ]]; then
    echo "::error::Workflow dispatch for ${workflow} did not return a numeric workflow_run_id (got: '${run_id}')" >&2
    return 1
  fi

  verify_run_metadata "$workflow" "$run_id" "$SHA" "workflow_dispatch" || return 1
  printf '%s\n' "$run_id"
}

dispatch_if_missing() {
  local workflow="$1"
  local attempt=0
  local id=""
  # Give GitHub a few seconds to register push-triggered runs before dispatching manually.
  while [ "$attempt" -lt "$PUSH_POLL_ATTEMPTS" ]; do
    attempt=$((attempt + 1))
    id="$(find_push_run_for_sha "$workflow" "$SHA")" || return 1
    if [ -n "$id" ]; then
      verify_run_metadata "$workflow" "$id" "$SHA" "push" || return 1
      echo "==> Reusing push run ${id} for ${workflow} (${BRANCH}@${SHA:0:7})" >&2
      printf '%s push\n' "$id"
      return 0
    fi
    if [ "$attempt" -lt "$PUSH_POLL_ATTEMPTS" ] && [ "$POLL_SLEEP" != "0" ]; then
      sleep "$POLL_SLEEP"
    fi
  done
  echo "==> No push run found for ${workflow} (${BRANCH}@${SHA:0:7}); dispatching manually" >&2
  local dispatched_id
  dispatched_id="$(dispatch_workflow "$workflow")" || return 1
  printf '%s workflow_dispatch\n' "$dispatched_id"
}

watch_run() {
  local label="$1"
  local run_id="$2"
  local view_json url
  if ! view_json="$(gh run view "$run_id" --json url)"; then
    echo "::error::Failed to fetch URL for ${label} run ${run_id}" >&2
    return 1
  fi
  if [ -z "$view_json" ]; then
    echo "::error::Empty URL JSON for ${label} run ${run_id}" >&2
    return 1
  fi
  if ! url="$(printf '%s\n' "$view_json" | jq -r '.url // empty')"; then
    echo "::error::Invalid URL JSON for ${label} run ${run_id}" >&2
    return 1
  fi
  echo "==> Watching ${label} run ${run_id} (${url})"
  if ! gh run watch "$run_id" --exit-status; then
    echo "::error::${label} failed (${url}); fetching failed job logs:" >&2
    gh run view "$run_id" --log-failed || true
    return 1
  fi
  echo "==> ${label} passed (${url})"
}

verify_required_jobs() {
  local label="$1"
  local run_id="$2"
  shift 2
  local jobs_json bad_jobs
  if ! jobs_json="$(gh run view "$run_id" --json jobs)"; then
    echo "::error::Failed to fetch jobs for ${label} run ${run_id}" >&2
    return 1
  fi
  if [ -z "$jobs_json" ]; then
    echo "::error::Empty jobs JSON for ${label} run ${run_id}" >&2
    return 1
  fi
  if ! bad_jobs="$(printf '%s\n' "$jobs_json" | jq -r '
    (if (.jobs | type) == "array" then .jobs else error("missing jobs array") end) as $jobs
    | [ $ARGS.positional[] as $req
        | ($jobs | map(select(.name == $req))) as $matches
        | if ($matches | length) == 0 then
            "\($req) (missing)"
          elif any($matches[]; .conclusion == "success") then
            empty
          elif any($matches[]; .conclusion == "skipped") then
            "\($req) (skipped)"
          else
            "\($req) (\($matches[0].conclusion // $matches[0].status // "unknown"))"
          end
      ]
    | join(", ")
  ' --args "$@")"; then
    echo "::error::Invalid jobs JSON for ${label} run ${run_id}" >&2
    return 1
  fi
  if [ -n "$bad_jobs" ]; then
    echo "::error::${label} run ${run_id} missing or non-success required jobs: ${bad_jobs}" >&2
    return 1
  fi
}

verify_artifact_exists() {
  local run_id="$1"
  local artifact_name="$2"
  local artifacts_json found
  if ! artifacts_json="$(gh api \
    -H 'Accept: application/vnd.github+json' \
    "repos/{owner}/{repo}/actions/runs/${run_id}/artifacts")"; then
    echo "::error::Failed to list artifacts for run ${run_id}" >&2
    return 1
  fi
  if [ -z "$artifacts_json" ]; then
    echo "::error::Empty artifacts JSON for run ${run_id}" >&2
    return 1
  fi
  if ! found="$(printf '%s\n' "$artifacts_json" | jq -r \
    --arg name "$artifact_name" \
    'any((.artifacts // [])[]; .name == $name and ((.expired // false) == false))')"; then
    echo "::error::Invalid artifacts JSON for run ${run_id}" >&2
    return 1
  fi
  if [ "$found" != "true" ]; then
    echo "::error::Expected non-expired artifact '${artifact_name}' not found on run ${run_id}" >&2
    return 1
  fi
}

verify_full_build_run() {
  local run_id="$1"
  local expected_event="${2:-push}"
  local apk_job="Dev Release APK (Ephemeral CI Key)"
  if [ "$expected_event" = "push" ] && { [ "$BRANCH" = "main" ] || [ "$BRANCH" = "master" ]; }; then
    apk_job="Release APK"
  fi
  verify_required_jobs "Build" "$run_id" \
    "Unit Tests" \
    "Kover & Lint" \
    "$apk_job" \
    "Release APK Smoke (R8)" || return 1
  verify_artifact_exists "$run_id" "OpenTouchpad-apk" || return 1
}

verify_full_gmd_run() {
  local run_id="$1"
  local required_jobs=(
    "Unit JaCoCo Exec"
    "GMD (API 35 · UI & Render)"
    "GMD (API 35 · Service E2E)"
    "GMD (API 31 · UI & Render)"
    "GMD (API 31 · Service E2E)"
    "GMD (Pixel Tablet API 35)"
    "GMD (API 28 · UI & Render)"
    "GMD (API 28 · Service E2E)"
    "API 36 · Two-finger input coexistence"
    "Merged Coverage Report"
  )
  if [ "$BRANCH" = "main" ]; then
    required_jobs+=("API 35 · Dense Snap High-Freq Recording")
  fi
  verify_required_jobs "GMD Smoke Tests" "$run_id" "${required_jobs[@]}" || return 1
}

if [ "$MODE" = "fast" ]; then
  RUN_ID="$(dispatch_workflow build.yml true "$TEST_FILTER")"
  watch_run "Fast Unit Tests" "$RUN_ID"
  verify_required_jobs "Fast Unit Tests" "$RUN_ID" "Unit Tests"
  exit 0
fi

BUILD_ID=""
BUILD_EVENT="push"
GMD_ID=""

if [ "$MODE" = "all" ] || [ "$MODE" = "build" ]; then
  BUILD_OUT="$(dispatch_if_missing build.yml)"
  BUILD_ID="${BUILD_OUT%% *}"
  BUILD_EVENT="${BUILD_OUT#* }"
  if [ "$BUILD_EVENT" = "$BUILD_ID" ]; then
    BUILD_EVENT="push"
  fi
fi
if [ "$MODE" = "all" ] || [ "$MODE" = "gmd" ]; then
  GMD_OUT="$(dispatch_if_missing smoke-gmd.yml)"
  GMD_ID="${GMD_OUT%% *}"
fi

FAIL=0
if [ -n "$BUILD_ID" ]; then
  if watch_run "Build" "$BUILD_ID"; then
    verify_full_build_run "$BUILD_ID" "$BUILD_EVENT" || FAIL=1
  else
    FAIL=1
  fi
fi
if [ -n "$GMD_ID" ]; then
  if watch_run "GMD Smoke Tests" "$GMD_ID"; then
    verify_full_gmd_run "$GMD_ID" || FAIL=1
  else
    FAIL=1
  fi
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
