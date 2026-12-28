#!/usr/bin/env bash
set -euo pipefail

HOST="${ANTIROT_VPS_HOST:-antirot}"
PUBLIC_URL="${ANTIROT_BACKEND_URL:-https://api.antirot.org}"
SERVICE="${ANTIROT_BACKEND_SERVICE:-antirot-backend.service}"
BACKEND_DIR="${ANTIROT_BACKEND_DIR:-/opt/antirot}"
LOCAL_BACKEND_URL="${ANTIROT_LOCAL_BACKEND_URL:-http://127.0.0.1:8787}"
LOCAL_EDGE_HOST="${ANTIROT_LOCAL_EDGE_HOST:-api.antirot.org}"

usage() {
    cat <<'EOF'
Usage: scripts/restart-backend-vps.sh <command>

Commands:
  health             Check public HTTPS health plus VPS-local backend health.
  local-health       Check only the Rust backend on 127.0.0.1:8787 from the VPS.
  public-health      Check only the public HTTPS backend URL from this machine.
  status             Show backend systemd status.
  logs               Show recent backend logs.
  restart-backend    Restart only antirot-backend.service and verify health.
  edge-check         Check nginx-to-backend routing on localhost and public HTTPS.
  reload-nginx       Reload nginx, then verify public health.
  restart-nginx      Restart nginx, then verify public health.
  rebuild-backend    Build backend on VPS, install the binary, restart, verify.
  full               Restart backend, try nginx reload if allowed, run all checks.
  rescue             Backend restart, optional nginx reload, logs tail, all checks.

Environment:
  ANTIROT_VPS_HOST          SSH host alias. Default: antirot
                            Use local to run commands directly on the VPS.
  ANTIROT_BACKEND_URL       Public backend URL. Default: https://api.antirot.org
  ANTIROT_BACKEND_SERVICE   systemd service. Default: antirot-backend.service
  ANTIROT_BACKEND_DIR       VPS checkout. Default: /opt/antirot
  ANTIROT_LOCAL_BACKEND_URL VPS-local backend URL. Default: http://127.0.0.1:8787
  ANTIROT_LOCAL_EDGE_HOST   HTTPS vhost to test on 127.0.0.1. Default: api.antirot.org

Notes:
  - Backend restart/status use exact /usr/bin/systemctl paths for sudoers.
  - nginx commands require separate sudoers access or an interactive sudo password.
  - If local health works but public health fails, the Rust backend is probably
    not the problem. Check nginx, DNS, firewall, or host-network reachability.
EOF
}

ssh_vps() {
    if [[ "$HOST" == "local" || "$HOST" == "localhost" ]]; then
        bash -lc "$*"
        return
    fi

    ssh "$HOST" "$@"
}

step() {
    printf '\n==> %s\n' "$1"
}

run_check() {
    local label="$1"
    shift

    step "$label"
    if "$@"; then
        printf 'ok: %s\n' "$label"
        return 0
    fi

    printf 'failed: %s\n' "$label" >&2
    return 1
}

verify_health() {
    node -e '
        const raw = require("node:fs").readFileSync(0, "utf8").trimEnd();
        const boundary = raw.lastIndexOf("\n");
        if (boundary < 0 || raw.slice(boundary + 1) !== "200") process.exit(1);
        let body;
        try { body = JSON.parse(raw.slice(0, boundary)); } catch { process.exit(1); }
        if (body?.ok !== true || body.service !== "antirot-backend") process.exit(1);
        console.log(JSON.stringify(body));
    '
}

public_health() {
    curl -fsS --max-time 12 -w '\n%{http_code}' "$PUBLIC_URL/v1/health" | verify_health
}

local_health() {
    ssh_vps "curl -fsS --max-time 8 -w '\n%{http_code}' '$LOCAL_BACKEND_URL/v1/health'" | verify_health
}

status_backend() {
    ssh_vps "sudo -n /usr/bin/systemctl status $SERVICE --no-pager --full"
}

logs_backend() {
    ssh_vps "sudo -n /usr/bin/journalctl -u $SERVICE -n 120 --no-pager"
}

restart_backend() {
    ssh_vps "sudo -n /usr/bin/systemctl restart $SERVICE" || return $?
    wait_for_health
}

wait_for_health() {
    local deadline=$((SECONDS + 20))
    until health_all; do
        (( SECONDS < deadline )) || return 1
        sleep 1
    done
}

edge_check() {
    ssh_vps "curl -k -fsS --max-time 8 -w '\n%{http_code}' --resolve '$LOCAL_EDGE_HOST:443:127.0.0.1' 'https://$LOCAL_EDGE_HOST/v1/health'" | verify_health
}

listener_check() {
    local ports port failed=0
    ports=$(ssh_vps "ss -ltnp") || return $?
    for port in 443 80 8787; do
        if ! awk -v port="$port" '$4 ~ (":" port "$") {print; found=1} END {exit !found}' <<<"$ports"; then
            printf 'Missing listener on port %s\n' "$port" >&2
            failed=1
        fi
    done
    return "$failed"
}

health_all() {
    local failed=0
    run_check "public backend health from local machine" public_health || failed=1
    run_check "VPS-local Rust backend health" local_health || failed=1
    return "$failed"
}

edge_check_all() {
    local failed=0
    run_check "VPS-local nginx HTTPS vhost health" edge_check || failed=1
    run_check "public backend health from local machine" public_health || failed=1
    run_check "VPS listening ports" listener_check || failed=1
    return "$failed"
}

reload_nginx() {
    ssh_vps 'sudo -n /usr/bin/systemctl reload nginx' || return $?
    run_check "public backend health" public_health
}

restart_nginx() {
    ssh_vps 'sudo -n /usr/bin/systemctl restart nginx' || return $?
    run_check "public backend health" public_health
}

rebuild_backend() {
    ssh_vps "cd '$BACKEND_DIR' && git pull --ff-only origin main && /home/antirot/.cargo/bin/cargo build --manifest-path apps/backend/Cargo.toml --release && install -m 755 apps/backend/target/release/antirot-backend apps/backend/antirot-backend && sudo -n /usr/bin/systemctl restart '$SERVICE'"
    wait_for_health
}

full_restart() {
    local failed=0

    run_check "backend service status before restart" status_backend || failed=1
    run_check "backend service restart" restart_backend || failed=1

    if run_check "nginx reload" reload_nginx; then
        :
    else
        failed=1
        printf 'nginx reload failed. If this says sudo password required, add sudoers for nginx reload/restart or run it manually.\n' >&2
    fi

    run_check "edge checks" edge_check_all || failed=1
    return "$failed"
}

rescue() {
    local failed=0

    run_check "backend service restart" restart_backend || failed=1
    run_check "nginx reload" reload_nginx || {
        failed=1
        printf 'nginx reload skipped/failed. Current sudoers may only allow backend restart/status.\n' >&2
    }
    run_check "backend logs tail" logs_backend || failed=1
    run_check "edge checks" edge_check_all || failed=1
    return "$failed"
}

command="${1:-}"
case "$command" in
    health)
        health_all
        ;;
    local-health)
        local_health
        ;;
    public-health)
        public_health
        ;;
    status)
        status_backend
        ;;
    logs)
        logs_backend
        ;;
    restart-backend)
        restart_backend
        ;;
    edge-check)
        edge_check_all
        ;;
    reload-nginx)
        reload_nginx
        ;;
    restart-nginx)
        restart_nginx
        ;;
    rebuild-backend)
        rebuild_backend
        ;;
    full)
        full_restart
        ;;
    rescue)
        rescue
        ;;
    -h|--help|help|"")
        usage
        ;;
    *)
        printf 'Unknown command: %s\n\n' "$command" >&2
        usage >&2
        exit 2
        ;;
esac
