#!/system/bin/sh

ROOT=${GOC_ROOT:-}
WORK=${GOC_WORK:-"${ROOT}/data/local/tmp/okavango-goc"}
CANDIDATE=${GOC_CANDIDATE:-"${WORK}/gocsdk"}
STOCK="${GOC_STOCK:-${ROOT}/system/bin/gocsdk}"
PROC_DIR=${GOC_PROC_DIR:-"${ROOT}/proc"}
SOCKET=${GOC_SOCKET:-"${ROOT}/dev/socket/goc_spp"}
SOCKET_GID=${GOC_SOCKET_GID:-}
AP_CHANNEL_FILE="${WORK}/ap-channel"
PTY=${GOC_PTY:-"${ROOT}/dev/pts/1"}
STOP_CMD=${GOC_STOP_CMD:-/system/bin/stop}
START_CMD=${GOC_START_CMD:-/system/bin/start}
GETPROP_CMD=${GOC_GETPROP_CMD:-/system/bin/getprop}
TEST_SECONDS=${GOC_TEST_SECONDS:-180}
READY_SECONDS=${GOC_READY_SECONDS:-90}
LOG="${WORK}/supervisor.log"
STATE="${WORK}/state"
RELEASE="${WORK}/restore"
LAUNCH_PID="${WORK}/supervisor.pid"
OWNER_PID=
AP_MONITOR_PID=
APP_PID=
RESTORING=0

mkdir -p "$WORK" || exit 1

log()
{
    echo "$(date '+%Y-%m-%dT%H:%M:%S%z' 2>/dev/null) $*" >>"$LOG"
    if [ -n "$SOCKET_GID" ]; then
        chown "0:${SOCKET_GID}" "$LOG" 2>/dev/null || true
    fi
    chmod 640 "$LOG" 2>/dev/null || true
}

set_state()
{
    echo "$1" >"$STATE"
    if [ -n "$SOCKET_GID" ]; then
        chown "0:${SOCKET_GID}" "$STATE" 2>/dev/null || true
    fi
    chmod 640 "$STATE" 2>/dev/null || true
}

process_count()
{
    target=$1
    count=0
    for process in "${PROC_DIR}"/[0-9]*; do
        [ -L "${process}/exe" ] || continue
        [ "$(readlink "${process}/exe" 2>/dev/null)" = "$target" ] || continue
        count=$((count + 1))
    done
    echo "$count"
}

now_seconds()
{
    value=$(date '+%s' 2>/dev/null)
    case "$value" in
        ''|*[!0-9]*) value=0 ;;
    esac
    echo "$value"
}

pty_client_count()
{
    count=0
    factory_process_seen=0
    for process in "${PROC_DIR}"/[0-9]*; do
        command=$(cat "${process}/cmdline" 2>/dev/null)
        case "$command" in
            com.nforetek.bt|com.neusoft.geely.btphone.nf)
                factory_process_seen=1
                for descriptor in "${process}"/fd/[0-9]*; do
                    [ -L "$descriptor" ] || continue
                    [ "$(readlink "$descriptor" 2>/dev/null)" = "$PTY" ] || continue
                    count=$((count + 1))
                done
                ;;
        esac
    done
    if [ "$factory_process_seen" -eq 1 ]; then
        echo "$count"
        return 0
    fi
    for descriptor in "${PROC_DIR}"/[0-9]*/fd/[0-9]*; do
        [ -L "$descriptor" ] || continue
        [ "$(readlink "$descriptor" 2>/dev/null)" = "$PTY" ] || continue
        count=$((count + 1))
    done
    echo "$count"
}

wait_for_process_count()
{
    target=$1
    expected=$2
    seconds=$3
    started=$(now_seconds)
    deadline=$((started + seconds))
    while [ "$(now_seconds)" -le "$deadline" ]; do
        actual=$(process_count "$target")
        if [ "$actual" = "$expected" ]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

wait_for_process_at_least()
{
    target=$1
    minimum=$2
    seconds=$3
    started=$(now_seconds)
    deadline=$((started + seconds))
    while [ "$(now_seconds)" -le "$deadline" ]; do
        actual=$(process_count "$target")
        if [ "$actual" -ge "$minimum" ]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

wait_for_pty_clients()
{
    minimum=$1
    seconds=$2
    started=$(now_seconds)
    deadline=$((started + seconds))
    while [ "$(now_seconds)" -le "$deadline" ]; do
        actual=$(pty_client_count)
        if [ "$actual" -ge "$minimum" ]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

stop_candidate_processes()
{
    signal=$1
    for process in "${PROC_DIR}"/[0-9]*; do
        [ -L "${process}/exe" ] || continue
        [ "$(readlink "${process}/exe" 2>/dev/null)" = "$CANDIDATE" ] || continue
        pid=${process##*/}
        kill "-${signal}" "$pid" 2>/dev/null || true
    done
}

monitor_ap_channel()
{
    while [ "$RESTORING" -eq 0 ] && kill -0 "$OWNER_PID" 2>/dev/null; do
        logcat -d -v time hostapd:D '*:S' 2>/dev/null | while IFS= read -r line; do
            case "$line" in
                *"Channel:"*)
                    rest=${line#*Channel:}
                    rest=${rest# }
                    channel=${rest%% *}
                    case "$channel" in
                        ''|*[!0-9]*) continue ;;
                    esac
                    [ "$channel" -ge 1 ] && [ "$channel" -le 196 ] || continue
                    echo "$channel" >"$AP_CHANNEL_FILE"
                    if [ -n "$SOCKET_GID" ]; then
                        chown "0:${SOCKET_GID}" "$AP_CHANNEL_FILE" 2>/dev/null || true
                        chmod 640 "$AP_CHANNEL_FILE" 2>/dev/null || true
                    fi
                    ;;
            esac
        done
        sleep 1
    done
}

restore_stock()
{
    [ "$RESTORING" -eq 0 ] || return 0
    RESTORING=1
    trap - EXIT HUP INT TERM
    set_state RESTORING
    log "Restoring stock gocsdk."

    if [ -n "$AP_MONITOR_PID" ]; then
        kill "$AP_MONITOR_PID" 2>/dev/null || true
    fi
    rm -f "$AP_CHANNEL_FILE"
    stop_candidate_processes TERM
    if ! wait_for_process_count "$CANDIDATE" 0 10; then
        log "Candidate did not exit after SIGTERM; sending SIGKILL."
        stop_candidate_processes KILL
        wait_for_process_count "$CANDIDATE" 0 5 || true
    fi

    if [ -S "$SOCKET" ] && [ "$(process_count "$CANDIDATE")" -eq 0 ]; then
        rm -f "$SOCKET"
    fi

    "$START_CMD" gocsdk
    if wait_for_process_at_least "$STOCK" 1 20 &&
        wait_for_pty_clients 1 20; then
        stock_count=$(process_count "$STOCK")
        pty_clients=$(pty_client_count)
        log "Stock service restored with ${stock_count} controller process and ${pty_clients} PTY client."
        set_state RESTORED
        return 0
    fi

    log "Stock restoration failed; power-cycle is required."
    set_state RESTORE_FAILED
    return 1
}

preflight()
{
    if [ -z "$ROOT" ]; then
        identity=$(id 2>/dev/null)
        case "$identity" in
            0|uid=0\(*) ;;
            *)
                echo "root execution is required for run mode" >&2
                return 1
                ;;
        esac
    fi
    [ -x "$CANDIDATE" ] || {
        echo "candidate is missing or not executable: $CANDIDATE" >&2
        return 1
    }
    [ -x "$STOCK" ] || {
        echo "stock daemon is missing or not executable: $STOCK" >&2
        return 1
    }
    case "$TEST_SECONDS" in
        ''|*[!0-9]*)
            echo "test duration must be an integer" >&2
            return 1
            ;;
    esac
    [ "$(now_seconds)" -gt 0 ] || {
        echo "wall-clock time is unavailable" >&2
        return 1
    }
    [ "$TEST_SECONDS" -eq 0 ] || [ "$TEST_SECONDS" -ge 30 ] && [ "$TEST_SECONDS" -le 600 ] || {
        echo "test duration must be 0 or between 30 and 600 seconds" >&2
        return 1
    }
    case "$READY_SECONDS" in
        ''|*[!0-9]*)
            echo "readiness duration must be an integer" >&2
            return 1
            ;;
    esac
    [ "$READY_SECONDS" -ge 30 ] && [ "$READY_SECONDS" -le 180 ] || {
        echo "readiness duration must be between 30 and 180 seconds" >&2
        return 1
    }
    case "$SOCKET_GID" in
        ''|*[!0-9]*)
            [ -z "$SOCKET_GID" ] || {
                echo "socket GID must be numeric" >&2
                return 1
            }
            ;;
    esac
    if [ "$("$GETPROP_CMD" init.svc.gocsdk 2>/dev/null)" != "running" ]; then
        echo "gocsdk init service is not running" >&2
        return 1
    fi
    [ "$(process_count "$STOCK")" -ge 1 ] || {
        echo "stock gocsdk process was not found" >&2
        return 1
    }
    [ ! -S "$SOCKET" ] || {
        echo "goc_spp unexpectedly exists before takeover" >&2
        return 1
    }
    [ "$(pty_client_count)" -ge 1 ] || {
        echo "factory goc_serial PTY client was not found" >&2
        return 1
    }
    return 0
}

run_test()
{
    lifecycle_started=$(now_seconds)
    if ! preflight; then
        set_state PREFLIGHT_FAILED
        log "Preflight failed; stock daemon was not stopped."
        return 1
    fi
    preflight_finished=$(now_seconds)
    log "Preflight complete after $((preflight_finished - lifecycle_started))s."
    if [ -r "$WORK/app.pid" ]; then
        APP_PID=$(cat "$WORK/app.pid" 2>/dev/null)
        case "$APP_PID" in ''|*[!0-9]*) APP_PID= ;; esac
    fi
    if [ -e "$RELEASE" ] ||
        ([ -n "$APP_PID" ] && ! kill -0 "$APP_PID" 2>/dev/null); then
        log "Restoration requested during preflight."
        set_state RESTORED
        return 0
    fi

    rm -f "$AP_CHANNEL_FILE"
    trap 'restore_stock' EXIT HUP INT TERM
    set_state STOPPING_STOCK
    log "Stopping stock gocsdk service."
    "$STOP_CMD" gocsdk
    if ! wait_for_process_count "$STOCK" 0 20; then
        log "Stock daemon did not stop; attempting restore."
        restore_stock
        return 1
    fi
    log "Stock gocsdk stopped after $(( $(now_seconds) - preflight_finished ))s."
    if [ -e "$RELEASE" ] ||
        ([ -n "$APP_PID" ] && ! kill -0 "$APP_PID" 2>/dev/null); then
        log "Restoration requested after stock stopped."
        restore_stock
        return 0
    fi

    set_state STARTING_CANDIDATE
    log "Starting candidate from $CANDIDATE."
    (
        cd /
        exec "$CANDIDATE"
    ) >>"$LOG" 2>&1 &
    OWNER_PID=$!
    echo "$OWNER_PID" >"${WORK}/candidate.pid"
    monitor_ap_channel >>"$LOG" 2>&1 &
    AP_MONITOR_PID=$!

    started=$(now_seconds)
    deadline=$((started + READY_SECONDS))
    ready=0
    process_seen=0
    socket_seen=0
    while [ "$(now_seconds)" -le "$deadline" ]; do
        if [ -e "$RELEASE" ] ||
            ([ -n "$APP_PID" ] && ! kill -0 "$APP_PID" 2>/dev/null); then
            log "Restoration requested while waiting for candidate readiness."
            restore_stock
            return 0
        fi
        candidate_running=0
        socket_ready=0
        if [ "$(process_count "$CANDIDATE")" -ge 1 ]; then
            candidate_running=1
            if [ "$process_seen" -eq 0 ]; then
                process_seen=1
                log "Candidate process observed $(( $(now_seconds) - started ))s after launch."
            fi
        fi
        if [ -S "$SOCKET" ]; then
            socket_ready=1
            if [ "$socket_seen" -eq 0 ]; then
                socket_seen=1
                log "Candidate reserved socket observed $(( $(now_seconds) - started ))s after launch."
            fi
        fi
        if [ "$candidate_running" -eq 1 ] &&
            [ "$socket_ready" -eq 1 ] &&
            [ "$(pty_client_count)" -ge 1 ]; then
            if ! chmod 600 "$SOCKET"; then
                log "Could not restrict goc_spp to mode 0600."
                restore_stock
                return 1
            fi
            ready=1
            break
        fi
        sleep 1
    done
    if [ "$ready" -eq 0 ]; then
        log "Candidate readiness timed out."
        restore_stock
        return 1
    fi

    if [ -n "$SOCKET_GID" ]; then
        if ! chown "0:${SOCKET_GID}" "$SOCKET" || ! chmod 660 "$SOCKET"; then
            log "Could not grant the configured UID group access to goc_spp."
            restore_stock
            return 1
        fi
        log "Candidate goc_spp granted to root:GID ${SOCKET_GID} with mode 0660."
    fi

    if [ -n "$SOCKET_GID" ]; then
        log "Candidate ready with goc_spp mode 0660 for GID ${SOCKET_GID}; bounded test window is ${TEST_SECONDS}s."
    else
        log "Candidate ready with root-only goc_spp mode; bounded test window is ${TEST_SECONDS}s."
    fi
    log "Candidate ready elapsed=$(( $(now_seconds) - lifecycle_started ))s preflight=$((preflight_finished - lifecycle_started))s."
    set_state READY
    started=$(now_seconds)
    deadline=$((started + TEST_SECONDS))
    while [ "$TEST_SECONDS" -eq 0 ] || [ "$(now_seconds)" -le "$deadline" ]; do
        if [ -e "$RELEASE" ]; then
            log "Restoration requested by release marker."
            restore_stock
            return 0
        fi
        if ! kill -0 "$OWNER_PID" 2>/dev/null; then
            log "Candidate exited unexpectedly."
            restore_stock
            return 1
        fi
        if [ ! -S "$SOCKET" ]; then
            log "Candidate goc_spp socket disappeared."
            restore_stock
            return 1
        fi
        if [ -n "$APP_PID" ] && ! kill -0 "$APP_PID" 2>/dev/null; then
            log "Owning application process exited."
            restore_stock
            return 0
        fi
        sleep 1
    done

    log "Bounded test window expired."
    restore_stock
}

case "${1:-check}" in
    recover)
        restore_stock
        ;;
    check)
        preflight
        ;;
    detach)
        if [ -e "$LAUNCH_PID" ]; then
            old_pid=$(cat "$LAUNCH_PID" 2>/dev/null)
            if [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then
                echo "supervisor already running as PID $old_pid" >&2
                exit 1
            fi
        fi
        nohup "$0" run >>"$LOG" 2>&1 </dev/null &
        echo "$!" >"$LAUNCH_PID"
        echo "detached supervisor PID $!"
        ;;
    run)
        run_test
        ;;
    *)
        echo "usage: $0 {check|detach|run}" >&2
        exit 2
        ;;
esac
