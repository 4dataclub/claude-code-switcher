#!/usr/bin/env bash
# switcher-watch.sh — ALLES in einem Fenster:
#   [UI]      State-Events aus der UI  (Provider-Switch, Supermodell AN/AUS, Pool, Failover)
#   [ROUTER]  Routing der Haupt-Session durch ccr  (welches Backend/Modell wirklich antwortet)
#   [DELEG]   Supermodel-Delegation durch llm-cascade  (wohin die Rollen-Subtasks gehen)
#
# Ersetzt router-watch.sh + delegator-watch.sh als eine Anlaufstelle.
#
# Verwendung:
#   ./switcher-watch.sh
# Beendet: Ctrl+C

set -uo pipefail

HEADER_LOCK="/tmp/switcher-watch-header-$$.lock"

SWITCHER_URL="${CLAUDE_SWITCHER_URL:-http://localhost:2000}"
ROUTER_CONTAINER="${ROUTER_CONTAINER:-claude-switcher-router-1}"
CASCADE_URL="${OP_CASCADE_URL:-http://localhost:8091}"
POLL_SECONDS="${DELEGATOR_WATCH_POLL:-1}"

if [[ -t 1 ]]; then
  C_RESET=$'\e[0m'; C_DIM=$'\e[2m'; C_BOLD=$'\e[1m'
  C_GREEN=$'\e[32m'; C_BLUE=$'\e[34m'; C_YELLOW=$'\e[33m'
  C_MAGENTA=$'\e[35m'; C_CYAN=$'\e[36m'; C_RED=$'\e[31m'
else
  C_RESET=""; C_DIM=""; C_BOLD=""
  C_GREEN=""; C_BLUE=""; C_YELLOW=""; C_MAGENTA=""; C_CYAN=""; C_RED=""
fi

_CLEANED=0
cleanup() {
  # Idempotent: the EXIT trap runs cleanup a second time after a signal handler
  # already ran it — guard against doing the work twice.
  [[ "$_CLEANED" == 1 ]] && return
  _CLEANED=1
  # Kill the background jobs AND their descendants (curl SSE, docker exec tail,
  # python parsers). Killing only the subshell PID leaves the grandchildren
  # behind, which is how stale pollers used to leak.
  for _p in "${SSE_PID:-}" "${LOG_PID:-}" "${DELEG_PID:-}"; do
    [[ -n "$_p" ]] || continue
    pkill -TERM -P "$_p" 2>/dev/null
    kill  -TERM    "$_p" 2>/dev/null
  done
  # docker exec does not forward the signal into the container, so the ROUTER
  # tail loop would keep running there and accumulate. Reap it by name
  # (backgrounded + timeout so a slow/unavailable docker never blocks cleanup).
  timeout 5 docker exec "$ROUTER_CONTAINER" pkill -f 'claude-code-router/logs' >/dev/null 2>&1 &
  rm -f "${HEADER_LOCK}"
  # Scroll-Region zurücksetzen und Cursor ans Ende bewegen
  if [[ -t 1 ]]; then
    printf '\e[r'         # Scroll-Region aufheben
    printf '\e[?25h'      # Cursor sichtbar
    LINES=$(tput lines 2>/dev/null || echo 24)
    printf '\e[%d;1H\n' "$LINES"
  fi
}
# HUP + EXIT added: previously cleanup only ran on INT/TERM, so a terminal
# hangup (or any other exit) left the three background loops orphaned to init.
trap 'cleanup; exit 0' INT TERM HUP
trap cleanup EXIT

# ─── Sticky-Header: Status-Text abrufen (nur Text, kein Newline am Ende) ───────
get_status_text() {
  curl -sS --max-time 3 "$SWITCHER_URL/api/status" 2>/dev/null | python3 -c "
import sys, json
try:
    d = json.load(sys.stdin)
    p = d.get('provider', '?'); m = d.get('model', '?')
    pool = d.get('pool', '?'); sm = d.get('supermodel', False); mode = d.get('mode', '?')
    ar = d.get('activeRoute') if isinstance(d.get('activeRoute'), dict) else None
    smtxt = '\033[1;32mAN\033[0m' if sm else '\033[1;31mAUS\033[0m'
    modetxt = '\033[1;32mAuto\033[0m' if mode == 'auto' else '\033[1;33mManuell\033[0m'
    base = f'\033[1m{p}\033[0m / \033[36m{m}\033[0m'
    if ar: base = f'\033[1m{ar.get(\"provider\")}\033[0m / \033[36m{ar.get(\"model\")}\033[0m'
    print(f'{base}   Pool: \033[1;36m{pool}\033[0m   Supermodell: {smtxt}   Failover: {modetxt}', end='')
except Exception:
    print('(unbekannt — Switcher erreichbar?)', end='')
" 2>/dev/null || printf '(Switcher unter %s nicht erreichbar)' "$SWITCHER_URL"
}

# ─── render_header: zeichnet die Status-Box in Zeilen 1-4 ───────────────────────
# $1 = optionales Event-JSON (bei Switch/Mode-Event direkt nutzen, nicht /api/status pollen)
render_header() {
  local event_json="${1:-}"
  if [[ ! -t 1 ]]; then
    printf '%sStatus: %s' "${C_DIM}" "${C_RESET}"
    get_status_text
    printf '\n'
    return
  fi
  (
    flock -x 200
    local cur_line
    cur_line=$(tput lines 2>/dev/null || echo 24)
    printf '\e7'
    printf '\e[r'

    if [[ -n "$event_json" ]]; then
      # Live-Event: Header aus Event-JSON + Kaskade (nicht /api/status, da activeRoute dort veraltet sein kann)
      echo "$event_json" | python3 -c "
import sys, json, re, subprocess
W = 64
def plain(s): return re.sub(r'\033\[[0-9;]*m', '', s)
def row(c):
    p = W - 1 - len(plain(c))
    return f'\033[1m║\033[0m {c}{\" \" * max(0,p)}\033[1m║\033[0m'
try:
    d = json.load(sys.stdin)
    p = d.get('provider','?'); m = d.get('model','?')
    pool = d.get('pool','?'); sm = bool(d.get('supermodel')); mode = d.get('mode','?')
    # Bei nicht-anthropic Provider: echtes Backend aus activeRoute oder direkt
    if p != 'anthropic':
        ar = d.get('activeRoute')
        if isinstance(ar, dict):
            p2 = ar.get('provider', p) or p
            m2 = ar.get('model', m) or m
            if p2: p, m = p2, m2
    # Bei Supermodell-AN + anthropic: Kaskade als Wahrheit
    if sm and p == 'anthropic':
        try:
            result = subprocess.run(
                ['curl', '-sS', '--max-time', '2', 'http://localhost:8091/api/cascades'],
                capture_output=True, text=True, timeout=3
            )
            cascades = json.loads(result.stdout)
            target = f'orchestrator-{pool}'
            for c in cascades:
                if c.get('name') == target:
                    cm = c.get('currentModel', '')
                    if ':' in cm:
                        p, m = cm.split(':', 1)
                    break
        except:
            pass
    smtxt = '\033[1;32mAN\033[0m' if sm else '\033[1;31mAUS\033[0m'
    fotxt = '\033[1;32mAuto\033[0m' if mode=='auto' else '\033[1;33mManuell\033[0m'
    l1 = f'\033[1m{p}\033[0m / \033[36m{m}\033[0m   Pool: \033[1;36m{pool}\033[0m'
    l2 = f'Supermodell: {smtxt}   Failover: {fotxt}'
    sys.stdout.write('\033[1;1H\033[2K\033[1m╔' + '═'*W + '╗\033[0m')
    sys.stdout.write('\033[2;1H\033[2K' + row(l1))
    sys.stdout.write('\033[3;1H\033[2K' + row(l2))
    sys.stdout.write('\033[4;1H\033[2K\033[1m╚' + '═'*W + '╝\033[0m')
    sys.stdout.flush()
except: pass
" 2>/dev/null
    else
      # Normal/Poll: Header aus /api/status + Kaskade
      curl -sS --max-time 3 "$SWITCHER_URL/api/status" 2>/dev/null | python3 -c "
import sys, json, re, subprocess
W = 64
def plain(s): return re.sub(r'\033\[[0-9;]*m', '', s)
def row(c):
    p = W - 1 - len(plain(c))
    return f'\033[1m║\033[0m {c}{\" \" * max(0,p)}\033[1m║\033[0m'
try:
    d = json.load(sys.stdin)
    p = d.get('provider','?'); m = d.get('model','?')
    pool = d.get('pool','?'); sm = bool(d.get('supermodel')); mode = d.get('mode','?')
    ar = d.get('activeRoute') if isinstance(d.get('activeRoute'), dict) else None
    if ar and ar.get('provider'): p, m = ar.get('provider', p), ar.get('model', m)
    if sm and not (ar and ar.get('provider')):
        try:
            result = subprocess.run(
                ['curl', '-sS', '--max-time', '2', 'http://localhost:8091/api/cascades'],
                capture_output=True, text=True, timeout=3
            )
            cascades = json.loads(result.stdout)
            target = f'orchestrator-{pool}'
            for c in cascades:
                if c.get('name') == target:
                    cm = c.get('currentModel', '')
                    if ':' in cm:
                        p, m = cm.split(':', 1)
                    break
        except:
            pass
    smtxt = '\033[1;32mAN\033[0m' if sm else '\033[1;31mAUS\033[0m'
    fotxt = '\033[1;32mAuto\033[0m' if mode=='auto' else '\033[1;33mManuell\033[0m'
    l1 = f'\033[1m{p}\033[0m / \033[36m{m}\033[0m   Pool: \033[1;36m{pool}\033[0m'
    l2 = f'Supermodell: {smtxt}   Failover: {fotxt}'
    sys.stdout.write('\033[1;1H\033[2K\033[1m╔' + '═'*W + '╗\033[0m')
    sys.stdout.write('\033[2;1H\033[2K' + row(l1))
    sys.stdout.write('\033[3;1H\033[2K' + row(l2))
    sys.stdout.write('\033[4;1H\033[2K\033[1m╚' + '═'*W + '╝\033[0m')
    sys.stdout.flush()
except: pass
" 2>/dev/null
    fi

    printf '\e[5;%dr' "$cur_line"
    printf '\e8'
  ) 200>"${HEADER_LOCK}"
}

# ─── on_winch: bei Terminal-Resize Scroll-Region + Header neu setzen ───────────
on_winch() {
  LINES=$(tput lines 2>/dev/null || echo 24)
  printf '\e[5;%dr' "$LINES"
  render_header
}
trap 'on_winch' WINCH

# ─── Auto-Reload: bei eigener Datei-Änderung neu starten ───────────────────────
SELF_MTIME=$(stat -c%Y "$0" 2>/dev/null || echo 0)
maybe_reload() {
  local cur=$(stat -c%Y "$0" 2>/dev/null || echo 0)
  if [ "$cur" -gt "$SELF_MTIME" ] 2>/dev/null; then
    exec "$0" "$@"
  fi
}

# ─── Banner ausgeben (vor Scroll-Region-Setup) ─────────────────────────────────
printf '%s╔════════════════════════════════════════════════════════════════╗%s\n' "${C_BOLD}" "${C_RESET}"
printf '%s║  Switcher Watch — UI-Events + Router-Routing + Delegator        ║%s\n' "${C_BOLD}" "${C_RESET}"
printf '%s╚════════════════════════════════════════════════════════════════╝%s\n' "${C_BOLD}" "${C_RESET}"
printf '  %s[UI]%s     Provider-Switch · Supermodell AN/AUS · Pool · Failover\n' "${C_MAGENTA}" "${C_RESET}"
printf '  %s[ROUTER]%s welches Backend die Haupt-Session bedient (nur via Router)\n' "${C_BLUE}" "${C_RESET}"
printf '  %s[DELEG]%s  wohin der Delegator die Rollen-Subtasks schickt\n' "${C_CYAN}" "${C_RESET}"
printf '\n'

# ─── Sticky-Header + Scroll-Region einrichten (nur TTY) ───────────────────────
if [[ -t 1 ]]; then
  LINES=$(tput lines 2>/dev/null || echo 24)
  printf '\e[5;%dr' "$LINES"
  render_header
  printf '\e[5;1H'
  printf '\e[J'
  printf '%s  Warte auf Events…%s\n' "${C_DIM}" "${C_RESET}"
else
  # Non-TTY: normaler Start-Status inline
  printf '%sStart-Status: %s' "${C_DIM}" "${C_RESET}"
  get_status_text
  printf '\n\n'
fi

# ─── [UI] SSE-Stream für State-Events ──────────────────────────────────────
(
  curl -sS --no-buffer "$SWITCHER_URL/api/events" 2>/dev/null | \
  while IFS= read -r line; do
    # Backstop against orphaning: if the main watcher process is gone (e.g. it
    # was SIGKILLed and the EXIT trap never ran), stop instead of polling forever.
    kill -0 "$$" 2>/dev/null || break
    maybe_reload
    case "$line" in
      "event:switch"|"event: switch")
        read -r data_line
        json="${data_line#data:}"; json="${json# }"
        echo "$json" | python3 -u -c "
import sys, json
try:
    d = json.load(sys.stdin)
    p = d.get('provider'); m = d.get('model')
    ar = d.get('activeRoute') or {}
    real_p = ar.get('provider') or p; real_m = ar.get('model') or m
    tag = '\033[1;35m[UI]\033[0m'
    if p == 'anthropic':
        out = f'\n{tag} \033[1;33m▼▼▼ SWITCH ▼▼▼\033[0m → \033[1;33mANTHROPIC direkt\033[0m / \033[1;36m{m}\033[0m (kein Router)\n'
    else:
        out = f'\n{tag} \033[1;33m▼▼▼ SWITCH ▼▼▼\033[0m → echtes Backend: \033[1;35m{real_p}\033[0m / \033[1;36m{real_m}\033[0m\n'
    sys.stdout.write(out); sys.stdout.flush()
except: pass
" 2>/dev/null
        render_header "$json"
        ;;
      "event:auto-switched"|"event: auto-switched")
        read -r data_line
        json="${data_line#data:}"; json="${json# }"
        echo "$json" | python3 -c "
import sys, json
try:
    d = json.load(sys.stdin)
    t = d.get('to', {})
    print(f'\n\033[1;35m[UI]\033[0m \033[1;33m▼▼▼ AUTO-SWITCH (Failover) ▼▼▼ → \033[1;35m{t.get(\"provider\")}\033[0m \033[1;33m/ \033[1;36m{t.get(\"model\")}\033[0m\n')
except: pass
" 2>/dev/null
        render_header "$json"
        ;;
      "event:mode"|"event: mode")
        read -r data_line
        json="${data_line#data:}"; json="${json# }"
        curl -sS --max-time 2 "$SWITCHER_URL/api/status" 2>/dev/null | python3 -c "
import sys, json
try:
    d = json.load(sys.stdin)
    pool = d.get('pool','?'); sm = bool(d.get('supermodel')); mode = d.get('mode','?')
    smtxt = '\033[1;32mAN\033[0m' if sm else '\033[1;31mAUS\033[0m'
    fotxt = '\033[1;32mAuto\033[0m' if mode=='auto' else '\033[1;33mManuell\033[0m'
    print(f'\033[2m[UI]\033[0m  Pool: \033[1;36m{pool}\033[0m   Supermodell: {smtxt}   Failover: {fotxt}')
except: pass
" 2>/dev/null
        render_header "$json"
        ;;
      "event:auto-config"|"event: auto-config")
        read -r data_line
        json="${data_line#data:}"; json="${json# }"
        curl -sS --max-time 2 "$SWITCHER_URL/api/status" 2>/dev/null | python3 -c "
import sys, json
try:
    d = json.load(sys.stdin)
    pool = d.get('pool','?'); sm = bool(d.get('supermodel')); mode = d.get('mode','?')
    smtxt = '\033[1;32mAN\033[0m' if sm else '\033[1;31mAUS\033[0m'
    fotxt = '\033[1;32mAuto\033[0m' if mode=='auto' else '\033[1;33mManuell\033[0m'
    print(f'\033[2m[UI]\033[0m  Pool: \033[1;36m{pool}\033[0m   Supermodell: {smtxt}   Failover: {fotxt}')
except: pass
" 2>/dev/null
        render_header "$json"
        ;;
      "event:warn"|"event: warn")
        read -r data_line
        printf '%s[UI]%s %s⚠ 90%%-Warnung%s\n' "${C_MAGENTA}" "${C_RESET}" "${C_YELLOW}" "${C_RESET}"
        ;;
      "event:chain-promoted"|"event: chain-promoted")
        printf '%s[UI]%s %s↺ Zurück auf Anthropic%s\n' "${C_MAGENTA}" "${C_RESET}" "${C_GREEN}" "${C_RESET}"
        # No data line for this event -> poll /api/status instead of passing a
        # possibly-unset $json (would trip `set -u` and kill the SSE loop).
        render_header
        ;;
    esac
  done
) &
SSE_PID=$!

# ─── [ROUTER] Live-Log vom ccr-Container ───────────────────────────────────
(
  # Aeussere Schleife: reconnectet nach Router-Container-Restart
  # (z.B. beim Switch auf einen Nicht-anthropic-Provider, der ccr neu startet).
  # Ohne sie stirbt die docker-exec-Pipe beim Restart und ROUTER bleibt fuer immer stumm.
  while true; do
  kill -0 "$$" 2>/dev/null || break   # main gone -> stop producer, python sees EOF and exits
  docker exec "$ROUTER_CONTAINER" sh -c '
    while true; do
      LATEST=$(ls -t /root/.claude-code-router/logs/*.log 2>/dev/null | head -1)
      [ -n "$LATEST" ] && tail -F "$LATEST" 2>/dev/null
      sleep 2
    done
  ' 2>/dev/null
  sleep 2
  done | python3 -u -c "
import sys, json, re, subprocess
from datetime import datetime
def color(s, c): return f'\033[{c}m{s}\033[0m'

# currentModel -> Kategorie-Map aus /api/cascades (z.B. 'anthropic:claude-opus-4-8' -> 'orchestrator-cloud')
model_to_cat = {}
try:
    r = subprocess.run(['curl','-sS','--max-time','3','http://localhost:8091/api/cascades'],
        capture_output=True, text=True)
    for cas in json.loads(r.stdout):
        cm = cas.get('currentModel','')
        if cm: model_to_cat[cm] = cas.get('name','')
except: pass

orch_cat = ''
try:
    data = json.loads(subprocess.run(['curl','-sS','--max-time','3','http://localhost:2000/api/status'],
        capture_output=True, text=True).stdout)
    if data.get('supermodel', False):
        orch_cat = f'orchestrator-{data.get(\"pool\", \"cloud\")}'
except: pass

pending = {}
for line in sys.stdin:
    try: d = json.loads(line)
    except: continue
    msg = d.get('msg', ''); rid = d.get('reqId', '')
    if msg == 'incoming request':
        req = d.get('req', {})
        if '/health' not in req.get('url', '') and req.get('method') == 'POST':
            pending[rid] = {'started': datetime.now().strftime('%H:%M:%S')}
            # Body direkt aus incoming request parsen (falls kein separater request-body-Event)
            try:
                rb = json.loads(req.get('body', '{}'))
                pending[rid]['claude_model'] = rb.get('model', '?')
                msgs = rb.get('messages', [])
                if msgs:
                    last = None
                    for m in reversed(msgs):
                        if m.get('role') == 'user':
                            last = m.get('content', '')
                            break
                    if last is None:
                        last = msgs[-1].get('content', '?') if msgs else '?'
                    if isinstance(last, list): last = last[0].get('text', '?') if last else '?'
                    pending[rid]['user_text'] = (str(last)[:80] + '…') if len(str(last)) > 80 else str(last)
            except: pass
    elif d.get('type') == 'request body' and rid in pending:
        body = d.get('data', {})
        pending[rid]['claude_model'] = body.get('model', '?')
        msgs = body.get('messages', [])
        if msgs:
            last = None
            for m in reversed(msgs):
                if m.get('role') == 'user':
                    last = m.get('content', '')
                    break
            if last is None:
                last = msgs[-1].get('content', '?') if msgs else '?'
            if isinstance(last, list): last = last[0].get('text', '?') if last else '?'
            pending[rid]['user_text'] = (str(last)[:80] + '…') if len(str(last)) > 80 else str(last)
    elif msg == 'final request' and rid in pending:
        pending[rid]['upstream_url'] = d.get('requestUrl', '?')
    elif msg == 'request completed' and rid in pending:
        p = pending.pop(rid)
        rt_ms = d.get('responseTime', 0)
        status = d.get('res', {}).get('statusCode', '?')
        url = p.get('upstream_url', '')
        if 'generativelanguage.googleapis.com' in url: real, cc = 'GOOGLE GEMINI', '32'
        elif 'openrouter.ai' in url: real, cc = 'OPENROUTER', '35'
        elif 'anthropic.com' in url: real, cc = 'ANTHROPIC (DIRECT)', '33'
        else: real, cc = url[:40], '37'
        m = re.search(r'/models/([^:?/]+)', url)
        real_model = m.group(1) if m else p.get('claude_model', '?')
        # Cascade-Kategorie nachschlagen: provider:model -> cascadeName
        prov_key = ('anthropic' if 'anthropic.com' in url else
                    'openrouter' if 'openrouter.ai' in url else
                    'gemini' if 'googleapis.com' in url else '')
        # Rolle nicht aus Modell geraten, sondern aus Supermodel-Status
        cat = orch_cat if orch_cat else model_to_cat.get(f'{prov_key}:{real_model}', '')
        cat_s = f' {color(\"[\"+cat+\"]\",\"1;33\")}' if cat else ''
        ok = '✓' if status == 200 else '✗'; ok_c = '32' if status == 200 else '31'
        print(f\"{color('[ROUTER]','34')} {color(p['started'], '2')} {color(ok, ok_c)} \"
              f\"{color(real, cc)} {color(real_model, '36;1')}{cat_s} {color(f'({int(rt_ms)}ms)', '2')}\", flush=True)
        ut = p.get('user_text', '')
        print(f\"          {color('→', '2')} {color(ut if ut else '<screenshot 785>', '37')}\", flush=True)
" 2>/dev/null
) &
LOG_PID=$!

# ─── [DELEG] Delegator-Calls aus llm-cascade pollen ────────────────────────
(
  LAST_ID=$(curl -fsS --max-time 5 "${CASCADE_URL}/api/stats/calls" 2>/dev/null | python3 -c '
import sys, json
try: print(max((c.get("id", 0) for c in json.load(sys.stdin)), default=0))
except Exception: print(0)
' 2>/dev/null)
  LAST_ID="${LAST_ID:-0}"
  HDR_TICK=0
  while true; do
    kill -0 "$$" 2>/dev/null || break   # main gone -> stop polling instead of orphaning
    NEW=$(curl -fsS --max-time 5 "${CASCADE_URL}/api/stats/calls" 2>/dev/null | LAST_ID="$LAST_ID" python3 -c '
import sys, os, json, datetime
last = int(os.environ.get("LAST_ID", "0"))
try: d = json.load(sys.stdin)
except Exception: sys.exit(0)
new = sorted((c for c in d if c.get("id", 0) > last), key=lambda c: c.get("id", 0))
if not new: sys.exit(0)
print(new[-1]["id"])
G="\033[32m"; R="\033[31m"; C="\033[36m"; D="\033[2m"; X="\033[0m"
for c in new:
    mark = f"{G}✓{X}" if c.get("success") else f"{R}✗{X}"
    t_raw = c.get("calledAt") or ""
    try:
        dt = datetime.datetime.fromisoformat(t_raw)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        t = dt.astimezone().strftime("%H:%M:%S")
    except Exception:
        t = t_raw[11:19] if len(t_raw) >= 19 else ""
    prov = c.get("provider") or "?"; model = c.get("model") or "?"
    svc = c.get("service") or ""; chars = c.get("outputChars")
    cat = c.get("category") or ""
    if not cat: continue
    cat_s = f"\033[1;33m[{cat}]\033[0m"
    extra = f"{D}{chars} chars{X}" if chars else ""
    line = f"\033[36m[DELEG]\033[0m {D}{t}{X} {mark} {C}{prov}:{model}{X} {cat_s} {extra}".rstrip()
    # Bei Klassifikator-Calls (__routing__): die gewaehlte Zielkategorie hervorheben.
    out = c.get("output")
    if out and svc == "__routing__":
        line += f" {D}→{X} \033[1;35m{out}\033[0m"
    snip = c.get("promptSnippet")  # nur befuellt wenn Datenschutz-Schalter logPromptSnippet=AN
    if snip:
        s = snip if len(snip) <= 70 else snip[:70] + "…"
        line += f" {D}→{X} \"{s}\""
    print(line, flush=True)
' 2>/dev/null)
    if [ -n "$NEW" ]; then
      LAST_ID=$(printf '%s\n' "$NEW" | head -1)
      printf '%s\n' "$NEW" | tail -n +2
    fi
    HDR_TICK=$((HDR_TICK+1))
    if [ "$HDR_TICK" -ge 5 ]; then HDR_TICK=0; render_header; fi
    sleep "$POLL_SECONDS"
  done
) &
DELEG_PID=$!

wait
