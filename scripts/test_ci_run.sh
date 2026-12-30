#!/usr/bin/env bash
set -euo pipefail

# Offline mock-gh regression suite for scripts/ci_run.sh (designed to run in CI).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CI_RUN="$SCRIPT_DIR/ci_run.sh"

if ! command -v jq >/dev/null 2>&1; then
  echo "FAIL: jq is required to run scripts/test_ci_run.sh" >&2
  exit 1
fi

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TMP_ROOT"' EXIT

ORIGIN_DIR="$TMP_ROOT/origin.git"
REPO_DIR="$TMP_ROOT/repo"
MOCK_BIN="$TMP_ROOT/mock-bin"
mkdir -p "$MOCK_BIN"

git init --bare "$ORIGIN_DIR" >/dev/null 2>&1
git init "$REPO_DIR" >/dev/null 2>&1
git -C "$REPO_DIR" config user.email "ci-test@example.com"
git -C "$REPO_DIR" config user.name "CI Test"
git -C "$REPO_DIR" checkout -b dev/test-branch >/dev/null 2>&1
printf 'hello\n' > "$REPO_DIR/README.txt"
git -C "$REPO_DIR" add README.txt
git -C "$REPO_DIR" commit -m "initial commit" >/dev/null 2>&1
git -C "$REPO_DIR" remote add origin "$ORIGIN_DIR"

HEAD_SHA="$(git -C "$REPO_DIR" rev-parse HEAD)"
SHORT_SHA="${HEAD_SHA:0:7}"
OTHER_SHA="0000000000000000000000000000000000000000"

cat > "$MOCK_BIN/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

STATE="${MOCK_GH_STATE:?MOCK_GH_STATE must be set}"
printf '%s\n' "$*" >> "$STATE/calls.log"

cmd="${1:-}"
shift || true

case "$cmd" in
  run)
    sub="${1:-}"
    shift || true
    case "$sub" in
      list)
        workflow=""
        while [ $# -gt 0 ]; do
          case "$1" in
            --workflow) workflow="$2"; shift 2 ;;
            *) shift ;;
          esac
        done
        if [ -f "$STATE/run_list_${workflow}.exit" ]; then
          exit "$(cat "$STATE/run_list_${workflow}.exit")"
        fi
        if [ -f "$STATE/run_list_${workflow}.json" ]; then
          cat "$STATE/run_list_${workflow}.json"
        else
          printf '[]\n'
        fi
        ;;
      view)
        run_id="${1:-}"
        shift || true
        is_log_failed=0
        json_fields=""
        while [ $# -gt 0 ]; do
          case "$1" in
            --log-failed) is_log_failed=1; shift ;;
            --json) json_fields="$2"; shift 2 ;;
            *) shift ;;
          esac
        done
        if [ "$is_log_failed" -eq 1 ]; then
          printf 'mock failed log for run %s\n' "$run_id"
          exit 0
        fi
        if [ -f "$STATE/run_view_${run_id}.fail_times" ]; then
          rem="$(cat "$STATE/run_view_${run_id}.fail_times")"
          if [ "$rem" -gt 0 ]; then
            printf '%s\n' $((rem - 1)) > "$STATE/run_view_${run_id}.fail_times"
            echo "HTTP 404: Not Found" >&2
            exit 1
          fi
        fi
        if [ -f "$STATE/run_view_${run_id}.exit" ]; then
          exit "$(cat "$STATE/run_view_${run_id}.exit")"
        fi
        if [ "$json_fields" = "jobs" ] && [ -f "$STATE/run_jobs_${run_id}.json" ]; then
          cat "$STATE/run_jobs_${run_id}.json"
        elif [ -f "$STATE/run_view_${run_id}.json" ]; then
          cat "$STATE/run_view_${run_id}.json"
        else
          echo "mock gh: missing fixture for run view ${run_id} (json=${json_fields})" >&2
          exit 1
        fi
        ;;
      watch)
        run_id="${1:-}"
        if [ -f "$STATE/run_watch_${run_id}.exit" ]; then
          exit "$(cat "$STATE/run_watch_${run_id}.exit")"
        fi
        exit 0
        ;;
      download)
        run_id="${1:-}"
        shift || true
        name=""
        dir=""
        while [ $# -gt 0 ]; do
          case "$1" in
            --name) name="$2"; shift 2 ;;
            --dir) dir="$2"; shift 2 ;;
            *) shift ;;
          esac
        done
        printf '%s %s %s\n' "$run_id" "$name" "$dir" >> "$STATE/downloads.log"
        mkdir -p "$dir"
        printf 'mock-apk-bytes\n' > "$dir/app-release.apk"
        ;;
      *)
        echo "mock gh: unsupported run subcommand: $sub" >&2
        exit 99
        ;;
    esac
    ;;
  api)
    method="GET"
    endpoint=""
    read_stdin=0
    headers=()
    while [ $# -gt 0 ]; do
      case "$1" in
        -X|--method) method="$2"; shift 2 ;;
        -H|--header) headers+=("$2"); shift 2 ;;
        --input)
          if [ "$2" = "-" ]; then
            read_stdin=1
          fi
          shift 2
          ;;
        -*) shift ;;
        *) endpoint="$1"; shift ;;
      esac
    done
    body=""
    if [ "$read_stdin" -eq 1 ]; then
      body="$(cat)"
    fi
    headers_json='[]'
    if [ "${#headers[@]}" -gt 0 ]; then
      headers_json="$(printf '%s\n' "${headers[@]}" | jq -R . | jq -s .)"
    fi
    dispatch_prefix='repos/{owner}/{repo}/actions/workflows/'
    dispatch_suffix='/dispatches'
    artifacts_prefix='repos/{owner}/{repo}/actions/runs/'
    artifacts_suffix='/artifacts'
    case "$endpoint" in
      "${dispatch_prefix}"*"${dispatch_suffix}")
        workflow="${endpoint#"$dispatch_prefix"}"
        workflow="${workflow%"$dispatch_suffix"}"
        jq -n \
          --arg method "$method" \
          --arg endpoint "$endpoint" \
          --arg workflow "$workflow" \
          --arg body "$body" \
          --argjson headers "$headers_json" \
          '{method: $method, endpoint: $endpoint, workflow: $workflow, headers: $headers, body: ($body | fromjson)}' \
          >> "$STATE/dispatches.jsonl"
        if [ -f "$STATE/dispatch_${workflow}.exit" ]; then
          exit "$(cat "$STATE/dispatch_${workflow}.exit")"
        fi
        if [ -f "$STATE/dispatch_${workflow}.json" ]; then
          cat "$STATE/dispatch_${workflow}.json"
        else
          echo "mock gh: missing dispatch fixture for ${workflow}" >&2
          exit 1
        fi
        ;;
      "${artifacts_prefix}"*"${artifacts_suffix}")
        run_id="${endpoint#"$artifacts_prefix"}"
        run_id="${run_id%"$artifacts_suffix"}"
        if [ -f "$STATE/artifacts_${run_id}.exit" ]; then
          exit "$(cat "$STATE/artifacts_${run_id}.exit")"
        fi
        if [ -f "$STATE/artifacts_${run_id}.json" ]; then
          cat "$STATE/artifacts_${run_id}.json"
        else
          printf '{"total_count":0,"artifacts":[]}\n'
        fi
        ;;
      *)
        echo "mock gh: unexpected api endpoint: $endpoint" >&2
        exit 98
        ;;
    esac
    ;;
  *)
    echo "mock gh: unsupported command: $cmd" >&2
    exit 97
    ;;
esac
EOF
chmod +x "$MOCK_BIN/gh"

LAST_RC=0
LAST_OUT=""
PASS_COUNT=0

new_state() {
  local name="$1"
  local dir="$TMP_ROOT/state_${name}"
  rm -rf "$dir" "$REPO_DIR/dist"
  mkdir -p "$dir"
  printf '%s\n' "$dir"
}

write_full_build_view() {
  local state="$1"
  local run_id="$2"
  local sha="$3"
  local branch="$4"
  local event="$5"
  local apk_job="Dev Release APK (Ephemeral CI Key)"
  if [ "$event" = "push" ] && { [ "$branch" = "main" ] || [ "$branch" = "master" ]; }; then
    apk_job="Release APK"
  fi
  jq -n \
    --arg sha "$sha" \
    --arg branch "$branch" \
    --arg event "$event" \
    --arg apk_job "$apk_job" \
    --arg url "https://github.com/example/OpenTouchpad/actions/runs/${run_id}" \
    '{
      headSha: $sha,
      headBranch: $branch,
      event: $event,
      url: $url,
      jobs: [
        {name: "Unit Tests", status: "completed", conclusion: "success"},
        {name: "Kover & Lint", status: "completed", conclusion: "success"},
        {name: $apk_job, status: "completed", conclusion: "success"},
        {name: "Release APK Smoke (R8)", status: "completed", conclusion: "success"}
      ]
    }' > "$state/run_view_${run_id}.json"
}

write_apk_artifact() {
  local state="$1"
  local run_id="$2"
  local expired="${3:-false}"
  jq -n \
    --argjson expired "$expired" \
    '{
      total_count: 1,
      artifacts: [
        {id: 1, name: "OpenTouchpad-apk", expired: $expired, size_in_bytes: 12345}
      ]
    }' > "$state/artifacts_${run_id}.json"
}

write_gmd_view() {
  local state="$1"
  local run_id="$2"
  local sha="$3"
  local branch="$4"
  local event="$5"
  local snap_conclusion="$6"
  local merged_conclusion="${7:-success}"
  jq -n \
    --arg sha "$sha" \
    --arg branch "$branch" \
    --arg event "$event" \
    --arg url "https://github.com/example/OpenTouchpad/actions/runs/${run_id}" \
    --arg snap "$snap_conclusion" \
    --arg merged "$merged_conclusion" \
    '{
      headSha: $sha,
      headBranch: $branch,
      event: $event,
      url: $url,
      jobs: [
        {name: "Unit JaCoCo Exec", status: "completed", conclusion: "success"},
        {name: "GMD (API 35 · UI & Render)", status: "completed", conclusion: "success"},
        {name: "GMD (API 35 · Service E2E)", status: "completed", conclusion: "success"},
        {name: "GMD (API 31 · UI & Render)", status: "completed", conclusion: "success"},
        {name: "GMD (API 31 · Service E2E)", status: "completed", conclusion: "success"},
        {name: "GMD (Pixel Tablet API 35)", status: "completed", conclusion: "success"},
        {name: "GMD (API 28 · UI & Render)", status: "completed", conclusion: "success"},
        {name: "GMD (API 28 · Service E2E)", status: "completed", conclusion: "success"},
        {name: "API 36 · Two-finger input coexistence", status: "completed", conclusion: "success"},
        {name: "API 35 · Dense Snap High-Freq Recording", status: "completed", conclusion: $snap},
        {name: "Merged Coverage Report", status: "completed", conclusion: $merged}
      ]
    }' > "$state/run_view_${run_id}.json"
}

run_ci() {
  local state="$1"
  shift
  local out_file="$state/stdout_stderr.log"
  local rc=0
  (
    cd "$REPO_DIR"
    unset GH_TOKEN GITHUB_TOKEN
    PATH="$MOCK_BIN:$PATH" \
    MOCK_GH_STATE="$state" \
    CI_RUN_POLL_SLEEP=0 \
    CI_RUN_PUSH_POLL_ATTEMPTS=2 \
    CI_RUN_VERIFY_POLL_ATTEMPTS=3 \
    bash "$CI_RUN" "$@"
  ) >"$out_file" 2>&1 || rc=$?
  LAST_RC="$rc"
  LAST_OUT="$(cat "$out_file")"
}

fail_test() {
  local msg="$1"
  echo "FAIL: $msg" >&2
  if [ -n "$LAST_OUT" ]; then
    echo "--- ci_run.sh output ---" >&2
    printf '%s\n' "$LAST_OUT" >&2
    echo "------------------------" >&2
  fi
  exit 1
}

assert_rc() {
  local expected="$1"
  local label="$2"
  if [ "$LAST_RC" -ne "$expected" ]; then
    fail_test "${label}: expected exit code ${expected}, got ${LAST_RC}"
  fi
}

assert_contains() {
  local needle="$1"
  local label="$2"
  if ! grep -Fq -- "$needle" <<<"$LAST_OUT"; then
    fail_test "${label}: expected output to contain '${needle}'"
  fi
}

assert_jq() {
  local file="$1"
  local expr="$2"
  local label="$3"
  if ! jq -e "$expr" "$file" >/dev/null; then
    echo "JSON content of ${file}:" >&2
    cat "$file" >&2
    fail_test "${label}: jq assertion failed: ${expr}"
  fi
}

pass_case() {
  local name="$1"
  PASS_COUNT=$((PASS_COUNT + 1))
  echo "PASS: ${name}"
}

# 1. Full --build auto-pushes, ignores existing workflow_dispatch (--fast) run on same SHA,
#    and actively dispatches build.yml via 2026-03-10 API reading workflow_run_id.
state="$(new_state full_ignores_fast_and_dispatches)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 1001, headSha: $sha, headBranch: "dev/test-branch", event: "workflow_dispatch", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_build.yml.json"
printf '{"workflow_run_id": 2002}\n' > "$state/dispatch_build.yml.json"
write_full_build_view "$state" 2002 "$HEAD_SHA" "dev/test-branch" "workflow_dispatch"
write_apk_artifact "$state" 2002 false

run_ci "$state" --build
assert_rc 0 "test1"
remote_sha="$(git -C "$ORIGIN_DIR" rev-parse refs/heads/dev/test-branch)"
[ "$remote_sha" = "$HEAD_SHA" ] || fail_test "test1: auto-push did not push branch to origin"
grep -Fq "run list --workflow build.yml --branch dev/test-branch --event push" "$state/calls.log" \
  || fail_test "test1: expected gh run list with --event push"
[ -f "$state/dispatches.jsonl" ] || fail_test "test1: expected active workflow dispatch"
assert_jq "$state/dispatches.jsonl" \
  '.method == "POST"
   and .endpoint == "repos/{owner}/{repo}/actions/workflows/build.yml/dispatches"
   and (.headers | index("X-GitHub-Api-Version: 2026-03-10") != null)
   and .body.ref == "dev/test-branch"
   and .body.return_run_details == true
   and ((.body | has("inputs")) | not)' \
  "test1 dispatch payload"
grep -Fq "run watch 2002 --exit-status" "$state/calls.log" || fail_test "test1: expected watching dispatched run 2002"
pass_case "1. full --build pushes, ignores workflow_dispatch run, dispatches via 2026-03-10 API"

# 2. Full --build reuses matching same-workflow/branch/SHA push run without dispatching.
state="$(new_state full_reuses_push_run)"
jq -n --arg sha "$HEAD_SHA" --arg other "$OTHER_SHA" '[
  {databaseId: 3001, headSha: $sha, headBranch: "dev/test-branch", event: "workflow_dispatch", status: "completed", createdAt: "2026-12-29T00:03:00Z"},
  {databaseId: 3002, headSha: $sha, headBranch: "other-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:02:00Z"},
  {databaseId: 3003, headSha: $other, headBranch: "dev/test-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:01:30Z"},
  {databaseId: 3004, headSha: $sha, headBranch: "dev/test-branch", event: "push", status: "in_progress", createdAt: "2026-12-29T00:01:00Z"}
]' > "$state/run_list_build.yml.json"
write_full_build_view "$state" 3004 "$HEAD_SHA" "dev/test-branch" "push"
write_apk_artifact "$state" 3004 false

run_ci "$state" --no-push --build
assert_rc 0 "test2"
[ ! -f "$state/dispatches.jsonl" ] || fail_test "test2: should reuse push run instead of dispatching"
grep -Fq "run watch 3004 --exit-status" "$state/calls.log" || fail_test "test2: expected watching reused push run 3004"
pass_case "2. full --build reuses exact workflow/branch/SHA push run"

# 3. --fast with filter never calls gh run list, passes fast_unit_only and test_filter safely.
state="$(new_state fast_with_filter)"
printf '{"workflow_run_id": 4001}\n' > "$state/dispatch_build.yml.json"
jq -n --arg sha "$HEAD_SHA" '{
  headSha: $sha,
  headBranch: "dev/test-branch",
  event: "workflow_dispatch",
  url: "https://github.com/example/OpenTouchpad/actions/runs/4001",
  jobs: [
    {name: "Unit Tests", status: "completed", conclusion: "success"},
    {name: "Kover & Lint", status: "completed", conclusion: "skipped"},
    {name: "Release APK", status: "completed", conclusion: "skipped"},
    {name: "Release APK Smoke (R8)", status: "completed", conclusion: "skipped"}
  ]
}' > "$state/run_view_4001.json"

run_ci "$state" --no-push --fast '*TouchpadMath*test"quoted"'
assert_rc 0 "test3"
if grep -Fq "run list" "$state/calls.log"; then
  fail_test "test3: --fast must not reuse old runs via gh run list"
fi
assert_jq "$state/dispatches.jsonl" \
  '.method == "POST"
   and (.headers | index("X-GitHub-Api-Version: 2026-03-10") != null)
   and .body.ref == "dev/test-branch"
   and .body.return_run_details == true
   and .body.inputs.fast_unit_only == "true"
   and .body.inputs.test_filter == "*TouchpadMath*test\"quoted\""' \
  "test3 fast dispatch payload"
grep -Fq "run watch 4001 --exit-status" "$state/calls.log" || fail_test "test3: expected watching fast run 4001"
pass_case "3. --fast with special-char filter dispatches fresh run and passes inputs safely"

# 4. --fast without filter passes fast_unit_only="true" and omits test_filter.
state="$(new_state fast_without_filter)"
printf '{"workflow_run_id": 4002}\n' > "$state/dispatch_build.yml.json"
cp "$TMP_ROOT/state_fast_with_filter/run_view_4001.json" "$state/run_view_4002.json"

run_ci "$state" --no-push --fast
assert_rc 0 "test4"
assert_jq "$state/dispatches.jsonl" \
  '.body.inputs.fast_unit_only == "true" and ((.body.inputs | has("test_filter")) | not)' \
  "test4 fast no-filter payload"
pass_case "4. --fast without filter omits test_filter"

# 5. Dispatch fails clearly when workflow_run_id is missing (e.g. 204 empty response).
state="$(new_state dispatch_missing_run_id)"
: > "$state/dispatch_build.yml.json"

run_ci "$state" --no-push --fast
assert_rc 1 "test5"
assert_contains "did not return a numeric workflow_run_id" "test5"
pass_case "5. dispatch fails clearly on empty/missing workflow_run_id"

# 6. Dispatch fails clearly when returned run headSha mismatches local HEAD.
state="$(new_state dispatch_sha_mismatch)"
printf '{"workflow_run_id": 5001}\n' > "$state/dispatch_build.yml.json"
write_full_build_view "$state" 5001 "$OTHER_SHA" "dev/test-branch" "workflow_dispatch"

run_ci "$state" --no-push --fast
assert_rc 1 "test6"
assert_contains "headSha mismatch" "test6"
if grep -Fq "run watch" "$state/calls.log"; then
  fail_test "test6: must not watch run after headSha mismatch"
fi
pass_case "6. dispatch fails clearly on headSha mismatch"

# 7. Dispatch fails clearly when returned run event mismatches workflow_dispatch.
state="$(new_state dispatch_event_mismatch)"
printf '{"workflow_run_id": 5002}\n' > "$state/dispatch_build.yml.json"
write_full_build_view "$state" 5002 "$HEAD_SHA" "dev/test-branch" "push"

run_ci "$state" --no-push --fast
assert_rc 1 "test7"
assert_contains "event mismatch" "test7"
pass_case "7. dispatch fails clearly on event mismatch"

# 8. Transient 404 retry during metadata verification succeeds cleanly.
state="$(new_state verify_transient_404_retry)"
printf '{"workflow_run_id": 5003}\n' > "$state/dispatch_build.yml.json"
printf '1\n' > "$state/run_view_5003.fail_times"
write_full_build_view "$state" 5003 "$HEAD_SHA" "dev/test-branch" "workflow_dispatch"

run_ci "$state" --no-push --fast
assert_rc 0 "test8"
pass_case "8. transient 404 retry on metadata verification succeeds"

# 9. Full --build --download-apk fails when required jobs are skipped and does NOT download.
state="$(new_state full_build_skipped_job)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 6001, headSha: $sha, headBranch: "dev/test-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_build.yml.json"
jq -n --arg sha "$HEAD_SHA" '{
  headSha: $sha,
  headBranch: "dev/test-branch",
  event: "push",
  url: "https://github.com/example/OpenTouchpad/actions/runs/6001",
  jobs: [
    {name: "Unit Tests", status: "completed", conclusion: "success"},
    {name: "Kover & Lint", status: "completed", conclusion: "skipped"},
    {name: "Release APK", status: "completed", conclusion: "skipped"},
    {name: "Release APK Smoke (R8)", status: "completed", conclusion: "skipped"}
  ]
}' > "$state/run_view_6001.json"
write_apk_artifact "$state" 6001 false

run_ci "$state" --no-push --build --download-apk
assert_rc 1 "test9"
assert_contains "Kover & Lint (skipped)" "test9"
[ ! -f "$state/downloads.log" ] || fail_test "test9: must not download APK when required jobs are skipped"
pass_case "9. full --build fails on skipped required jobs and skips APK download"

# 10. Full --build --download-apk fails when OpenTouchpad-apk artifact is expired or missing.
state="$(new_state full_build_expired_apk)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 6002, headSha: $sha, headBranch: "dev/test-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_build.yml.json"
write_full_build_view "$state" 6002 "$HEAD_SHA" "dev/test-branch" "push"
write_apk_artifact "$state" 6002 true

run_ci "$state" --no-push --build --download-apk
assert_rc 1 "test10a"
assert_contains "OpenTouchpad-apk" "test10a"
[ ! -f "$state/downloads.log" ] || fail_test "test10a: must not download APK when artifact is expired"

state="$(new_state full_build_missing_apk)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 6004, headSha: $sha, headBranch: "dev/test-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_build.yml.json"
write_full_build_view "$state" 6004 "$HEAD_SHA" "dev/test-branch" "push"
printf '{"total_count":1,"artifacts":[{"id":2,"name":"unit-test-report","expired":false}]}\n' > "$state/artifacts_6004.json"

run_ci "$state" --no-push --build --download-apk
assert_rc 1 "test10b"
assert_contains "OpenTouchpad-apk" "test10b"
[ ! -f "$state/downloads.log" ] || fail_test "test10b: must not download APK when artifact is missing"
pass_case "10. full --build fails when OpenTouchpad-apk artifact is expired or missing"

# 11. Full --build --download-apk succeeds and downloads APK when jobs & artifact pass.
state="$(new_state full_build_download_ok)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 6003, headSha: $sha, headBranch: "dev/test-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_build.yml.json"
write_full_build_view "$state" 6003 "$HEAD_SHA" "dev/test-branch" "push"
write_apk_artifact "$state" 6003 false

run_ci "$state" --no-push --build --download-apk
assert_rc 0 "test11"
grep -Fq "6003 OpenTouchpad-apk dist/ci-${SHORT_SHA}" "$state/downloads.log" \
  || fail_test "test11: expected OpenTouchpad-apk download into dist/ci-${SHORT_SHA}"
[ -s "$REPO_DIR/dist/ci-${SHORT_SHA}/app-release.apk" ] \
  || fail_test "test11: expected downloaded APK file"
pass_case "11. full --build --download-apk verifies jobs/artifact and downloads APK"

# 12. --gmd on non-main allows snap-demo-recording skipped, rejects core skipped;
#     on main rejects snap-demo-recording skipped and passes when all 11 succeed.
state="$(new_state gmd_dev_snap_skipped_ok)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 7001, headSha: $sha, headBranch: "dev/test-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_smoke-gmd.yml.json"
write_gmd_view "$state" 7001 "$HEAD_SHA" "dev/test-branch" "push" "skipped" "success"

run_ci "$state" --no-push --gmd
assert_rc 0 "test12a"

state="$(new_state gmd_dev_core_skipped_fail)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 7002, headSha: $sha, headBranch: "dev/test-branch", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_smoke-gmd.yml.json"
write_gmd_view "$state" 7002 "$HEAD_SHA" "dev/test-branch" "push" "skipped" "skipped"

run_ci "$state" --no-push --gmd
assert_rc 1 "test12b"
assert_contains "Merged Coverage Report (skipped)" "test12b"

git -C "$REPO_DIR" checkout -B main >/dev/null 2>&1
state="$(new_state gmd_main_snap_skipped_fail)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 7003, headSha: $sha, headBranch: "main", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_smoke-gmd.yml.json"
write_gmd_view "$state" 7003 "$HEAD_SHA" "main" "push" "skipped" "success"

run_ci "$state" --no-push --gmd
assert_rc 1 "test12c"
assert_contains "API 35 · Dense Snap High-Freq Recording (skipped)" "test12c"

state="$(new_state gmd_main_all_ok)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 7004, headSha: $sha, headBranch: "main", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_smoke-gmd.yml.json"
write_gmd_view "$state" 7004 "$HEAD_SHA" "main" "push" "success" "success"

run_ci "$state" --no-push --gmd
assert_rc 0 "test12d"
pass_case "12. --gmd enforces snap-demo-recording on main and core matrix everywhere"

# 13. --fast --download-apk is rejected with exit 2.
state="$(new_state fast_download_apk_rejected)"
run_ci "$state" --no-push --fast --download-apk
assert_rc 2 "test13"
assert_contains "--download-apk requires a full build" "test13"
pass_case "13. --fast --download-apk rejected clearly"

# 14. Trusted main push requires official "Release APK", whereas main workflow_dispatch requires ephemeral dev APK.
git -C "$REPO_DIR" checkout -B main >/dev/null 2>&1
state="$(new_state main_push_requires_official_apk)"
jq -n --arg sha "$HEAD_SHA" '[
  {databaseId: 8001, headSha: $sha, headBranch: "main", event: "push", status: "completed", createdAt: "2026-12-29T00:00:00Z"}
]' > "$state/run_list_build.yml.json"
write_full_build_view "$state" 8001 "$HEAD_SHA" "main" "push"
write_apk_artifact "$state" 8001 false
run_ci "$state" --no-push --build
assert_rc 0 "test14a"

state="$(new_state main_dispatch_requires_dev_apk)"
printf '{"workflow_run_id": 8002}\n' > "$state/dispatch_build.yml.json"
jq -n --arg sha "$HEAD_SHA" '{
  headSha: $sha,
  headBranch: "main",
  event: "workflow_dispatch",
  url: "https://github.com/example/OpenTouchpad/actions/runs/8002",
  jobs: [
    {name: "Unit Tests", status: "completed", conclusion: "success"},
    {name: "Kover & Lint", status: "completed", conclusion: "success"},
    {name: "Release APK", status: "completed", conclusion: "skipped"},
    {name: "Dev Release APK (Ephemeral CI Key)", status: "completed", conclusion: "success"},
    {name: "Release APK Smoke (R8)", status: "completed", conclusion: "success"}
  ]
}' > "$state/run_view_8002.json"
write_apk_artifact "$state" 8002 false
run_ci "$state" --no-push --build
assert_rc 0 "test14b"
pass_case "14. main push requires Release APK while workflow_dispatch requires Dev Release APK"

echo "All ${PASS_COUNT} ci_run.sh mock-gh regression tests passed."
