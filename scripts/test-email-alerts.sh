#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────────────────────
# ZuppTrade — email alert check / simulation, run ON THE AZURE VM (next to docker-compose.yml).
#
#   ./test-email-alerts.sh check                 config + SMTP reachability + relay started? (sends nothing)
#   ./test-email-alerts.sh test     [--user ID]  queue ONE test email, then watch it get delivered
#   ./test-email-alerts.sh simulate [--user ID]  queue one email per trade-trigger alert (9 emails:
#                                                entry, slippage, T1 watch, readjust, exit, exit completed,
#                                                exit failed [CRITICAL], futures confirmed, futures invalidated)
#   ./test-email-alerts.sh status               last 20 deliveries (SENT / FAILED + SMTP error)
#
#   --user <profile-uuid>  send to that user's email instead of ZUPPTRADE_NOTIFY_ADMIN_RECIPIENTS
#
# Safe: touches no trade, order or critical-alert card — it only queues notifications. Every simulated
# email body starts with "[SIMULATION — not a real trade]".
#
# How it calls Agent 3: inside the agent3 container, to localhost:8083, with the container's own
# X_API_KEY (nothing secret is printed or passed on the command line). Agent 3 is not published on the
# host, and the public edge strips X-API-Key, so this only works from the VM.
#
# Env overrides: COMPOSE_DIR (default: current dir), AGENT3_SERVICE (agent3), AGENT5_SERVICE (agent5).
# ─────────────────────────────────────────────────────────────────────────────────────────────
set -uo pipefail

CMD="${1:-help}"; shift || true
USER_ID=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --user) USER_ID="${2:-}"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done
if [[ -n "$USER_ID" && ! "$USER_ID" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]]; then
  echo "--user must be a profile UUID (user_profiles.id)" >&2; exit 2
fi

cd "${COMPOSE_DIR:-.}" || exit 2
[[ -f docker-compose.yml || -f compose.yml || -f docker-compose.yaml ]] || {
  echo "No docker-compose.yml here — run from the deploy folder or set COMPOSE_DIR" >&2; exit 2; }
if docker compose version >/dev/null 2>&1; then DC=(docker compose); else DC=(docker-compose); fi
A3="${AGENT3_SERVICE:-agent3}"
A5="${AGENT5_SERVICE:-agent5}"
API=/api/v1/agent3/notifications

ok()   { printf '  \033[32m✔\033[0m %s\n' "$*"; }
bad()  { printf '  \033[31m✘\033[0m %s\n' "$*"; }
warn() { printf '  \033[33m!\033[0m %s\n' "$*"; }

# HTTP call inside the agent3 container over bash /dev/tcp (no curl needed in the image).
# Prints "<status>\n<body>". HTTP/1.0 so the response is not chunked and the socket closes.
http() {
  local method="$1" path="$2"
  "${DC[@]}" exec -T -e ZT_USER="$USER_ID" -e ZT_METHOD="$method" -e ZT_PATH="$path" "$A3" bash -c '
    exec 3<>/dev/tcp/127.0.0.1/8083 || { echo "000"; exit 0; }
    {
      printf "%s %s HTTP/1.0\r\nHost: localhost\r\nX-API-Key: %s\r\n" "$ZT_METHOD" "$ZT_PATH" "${X_API_KEY:-}"
      [ -n "$ZT_USER" ] && printf "X-User-Id: %s\r\n" "$ZT_USER"
      printf "Content-Length: 0\r\nConnection: close\r\n\r\n"
    } >&3
    resp=$(timeout 20 cat <&3 | tr -d "\r")
    printf "%s\n" "$(printf "%s" "$resp" | head -1 | cut -d" " -f2)"
    printf "%s" "$resp" | sed "1,/^$/d"
  ' 2>/dev/null
}

pretty() {  # pretty-print JSON when python3 exists, else raw
  if command -v python3 >/dev/null 2>&1; then python3 -m json.tool 2>/dev/null || cat; else cat; fi
}

show_rows() {  # $1 = JSON from /outbox → compact table (oldest first)
  python3 - "$1" <<'PY' 2>/dev/null || echo "$1"
import json, sys
rows = json.loads(sys.argv[1]).get("rows", [])
if not rows: print("    (no deliveries in this window yet)")
for r in reversed(rows):
    err = (r.get("lastError") or "")[:90]
    print(f"    {r['status']:<8} {r['type']:<8} {r['event']:<24} try={r['attempts']} to={r.get('recipient') or '-'} {err}")
PY
}

in_flight() {  # $1 = JSON from /outbox → number of rows still PENDING/SENDING ("?" if unparsable)
  python3 -c 'import json,sys; print(sum(1 for r in json.loads(sys.argv[1]).get("rows", []) if r["status"] in ("PENDING","SENDING")))' "$1" 2>/dev/null || echo "?"
}

watch_delivery() {  # $1 = queuedAt (ISO instant)
  local since="$1" i resp status body="" pending
  echo; echo "Watching delivery (every 5 s, up to 90 s)…"
  for i in $(seq 1 18); do
    sleep 5
    resp=$(http GET "$API/outbox?since=$since&limit=20"); status=$(head -1 <<<"$resp"); body=$(tail -n +2 <<<"$resp")
    if [[ "$status" != "200" ]]; then bad "status call returned HTTP ${status:-none}"; echo "$body"; return 1; fi
    pending=$(in_flight "$body")
    if [[ "$pending" == "0" ]]; then
      echo; show_rows "$body"
      echo; echo "Done. SENT = handed to Gmail (check inbox + spam). FAILED/SKIPPED → see the error column and './test-email-alerts.sh check'."
      return 0
    fi
    printf '    …%s still queued/sending (%ss)\n' "$pending" $((i*5))
  done
  echo; show_rows "$body"
  warn "Still pending after 90 s — is the relay running? (./test-email-alerts.sh check; ${DC[*]} logs $A3 | grep notify.relay)"
}

queue() {  # $1 = test|simulate
  local resp status body queued_at
  resp=$(http POST "$API/$1"); status=$(head -1 <<<"$resp"); body=$(tail -n +2 <<<"$resp")
  case "$status" in
    202) ;;
    404) bad "HTTP 404 — this agent3 image has no $API/$1. Pull + redeploy the new images first."; return 1 ;;
    401|403) bad "HTTP $status — X_API_KEY is missing/blank in agent3 (set INTERNAL_API_KEY in .env)."; return 1 ;;
    000|"") bad "Could not reach agent3 on :8083 inside the container — is it running? (${DC[*]} ps)"; return 1 ;;
    *) bad "HTTP $status"; echo "$body" | pretty; return 1 ;;
  esac
  echo "$body" | pretty
  queued_at=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["queuedAt"])' "$body" 2>/dev/null)
  [[ -n "$queued_at" ]] && watch_delivery "$queued_at"
}

check_agent() {  # $1 = service
  local svc="$1" out
  echo "[$svc]"
  if ! "${DC[@]}" ps --services --filter status=running 2>/dev/null | grep -qx "$svc"; then bad "not running"; return; fi
  out=$("${DC[@]}" exec -T "$svc" bash -c '
    echo "enabled=${ZUPPTRADE_NOTIFY_ENABLED:-}"
    echo "host=${SPRING_MAIL_HOST:-}"
    echo "port=${SPRING_MAIL_PORT:-}"
    echo "user=${SPRING_MAIL_USERNAME:-}"
    echo "from=${ZUPPTRADE_NOTIFY_EMAIL_FROM:-}"
    echo "admins=${ZUPPTRADE_NOTIFY_ADMIN_RECIPIENTS:-}"
    echo "pwlen=${#SPRING_MAIL_PASSWORD}"
    case "${SPRING_MAIL_PASSWORD:-}" in *" "*) echo "pwspace=yes";; *) echo "pwspace=no";; esac
    echo "apikey=$([ -n "${X_API_KEY:-}" ] && echo set || echo blank)"
    if [ -n "${SPRING_MAIL_HOST:-}" ] && timeout 5 bash -c "</dev/tcp/${SPRING_MAIL_HOST}/${SPRING_MAIL_PORT:-587}" 2>/dev/null; then
      echo "smtp=reachable"; else echo "smtp=unreachable"; fi' 2>/dev/null)
  get() { sed -n "s/^$1=//p" <<<"$out"; }
  [[ "$(get enabled)" == "true" ]] && ok "ZUPPTRADE_NOTIFY_ENABLED=true" || bad "ZUPPTRADE_NOTIFY_ENABLED='$(get enabled)' (must be true for this agent to send)"
  [[ -n "$(get host)" ]] && ok "SPRING_MAIL_HOST=$(get host):$(get port)" || bad "SPRING_MAIL_HOST is blank"
  [[ -n "$(get user)" ]] && ok "SPRING_MAIL_USERNAME=$(get user)" || bad "SPRING_MAIL_USERNAME is blank"
  case "$(get pwlen)" in
    16) [[ "$(get pwspace)" == "no" ]] && ok "SPRING_MAIL_PASSWORD set (16 chars)" || bad "SPRING_MAIL_PASSWORD contains spaces — remove them" ;;
    0)  bad "SPRING_MAIL_PASSWORD is blank" ;;
    *)  warn "SPRING_MAIL_PASSWORD is $(get pwlen) chars (a Gmail App Password is 16, no spaces)" ;;
  esac
  [[ -n "$(get admins)" ]] && ok "ZUPPTRADE_NOTIFY_ADMIN_RECIPIENTS=$(get admins)" || warn "ZUPPTRADE_NOTIFY_ADMIN_RECIPIENTS blank — 'test'/'simulate' without --user will be SKIPPED (no recipient)"
  [[ -n "$(get from)" ]] && ok "ZUPPTRADE_NOTIFY_EMAIL_FROM=$(get from)" || warn "ZUPPTRADE_NOTIFY_EMAIL_FROM blank — the SMTP username is used as From"
  [[ "$(get smtp)" == "reachable" ]] && ok "SMTP port reachable from the container" || bad "cannot open a TCP connection to $(get host):$(get port)"
  [[ "$svc" == "$A3" ]] && { [[ "$(get apikey)" == "set" ]] && ok "X_API_KEY set (needed by this script)" || bad "X_API_KEY blank in agent3"; }
  local relay
  relay=$("${DC[@]}" logs --no-color "$svc" 2>/dev/null | grep -E "notify\.(relay\.started|relay\.no_channels|channel\.not_ready)" | tail -1)
  if grep -q "relay.started" <<<"$relay"; then ok "relay started (log: notify.relay.started)"
  elif [[ -n "$relay" ]]; then bad "relay problem in log: ${relay:0:200}"
  else warn "no notify.relay.started in the log — delivery off here, or an old image (pull + redeploy)"; fi
}

case "$CMD" in
  check)
    echo "Email alert configuration (sends nothing)"; echo
    check_agent "$A3"; echo; check_agent "$A5"; echo
    resp=$(http GET "$API/outbox?limit=1"); st=$(head -1 <<<"$resp")
    case "$st" in
      200) ok "agent3 test endpoints present (new image)";;
      404) bad "agent3 has no $API endpoints — pull + redeploy the new images";;
      *)   bad "agent3 status endpoint returned HTTP ${st:-none}";;
    esac
    echo; echo "One agent with ✔ everywhere is enough — the relay in Agent 3 or Agent 5 delivers every alert."
    ;;
  test)     queue test ;;
  simulate) queue simulate ;;
  status)
    resp=$(http GET "$API/outbox?limit=20"); st=$(head -1 <<<"$resp"); body=$(tail -n +2 <<<"$resp")
    [[ "$st" == "200" ]] && show_rows "$body" || { bad "HTTP ${st:-none}"; echo "$body"; }
    ;;
  *) sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//' ;;
esac
