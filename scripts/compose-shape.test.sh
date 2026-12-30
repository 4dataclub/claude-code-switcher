#!/usr/bin/env bash
# Prüft die Compose-Form für detect-or-provision.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
PASS=0; FAIL=0
ok() { echo "  ok: $1"; PASS=$((PASS+1)); }
no() { echo "  FAIL: $1"; FAIL=$((FAIL+1)); }

# Ausgabe erst einsammeln: mit pipefail kippt `... | grep -q` zufaellig (SIGPIPE).
# 1. Default-Profil startet KEIN ollama (Service hinter local-llm).
if grep -qx ollama <<<"$(docker compose config --services 2>/dev/null)"; then
  no "ollama darf im Default-Profil nicht erscheinen"
else
  ok "ollama nur unter Profil local-llm"
fi
# 2. Mit Profil erscheint ollama.
if grep -qx ollama <<<"$(docker compose --profile local-llm config --services 2>/dev/null)"; then
  ok "ollama erscheint mit --profile local-llm"
else
  no "ollama fehlt trotz --profile local-llm"
fi
# 3. llm-cascade hat host.docker.internal extra_host.
# docker compose config normalisiert Doppelpunkt→Gleichzeichen; beide Formen prüfen.
if grep -qE 'host\.docker\.internal[:=]host-gateway' <<<"$(docker compose config 2>/dev/null)"; then
  ok "llm-cascade extra_hosts host.docker.internal gesetzt"
else
  no "extra_hosts host.docker.internal fehlt"
fi
# 4. Kein gemma3:4b-Pull mehr im ollama-Entrypoint.
if grep -q 'gemma3:4b' <<<"$(docker compose --profile local-llm config 2>/dev/null)"; then
  no "alter gemma3:4b-Pull noch im Entrypoint"
else
  ok "kein gemma3:4b-Pull mehr"
fi
# 5. Jeder veroeffentlichte Port ist an 127.0.0.1 gebunden — Basis, Zusatzdateien
#    und die Overrides, die deploy.sh/.ps1 erzeugen.
# Jeder Port-Eintrag hat in der normalisierten Ausgabe genau ein "mode:".
only_local() { # $1=Bezeichnung, Rest = -f Dateien
  local name="$1" out all loc; shift
  out="$(PORT=2000 PROJECT=t VARIANT=prod TARGET_IMG=img docker compose "$@" --profile local-llm config 2>/dev/null)"
  all=$(printf '%s\n' "$out" | grep -cE '^ +(- )?mode: ')
  loc=$(printf '%s\n' "$out" | grep -cE '^ +(- )?host_ip: 127\.0\.0\.1$')
  if [ "$all" -gt 0 ] && [ "$all" -eq "$loc" ]; then ok "$name: Ports nur lokal ($loc)"
  else no "$name: $loc von $all Ports an 127.0.0.1"; fi
}
TMP="$(mktemp -d "${TMPDIR:-/tmp}/shape.XXXXXX")"; trap 'rm -rf "$TMP"' EXIT
only_local "Basis" -f docker-compose.yml
only_local "amd64+gpu" -f docker-compose.yml -f docker-compose.amd64.yml -f docker-compose.gpu.yml
for s in deploy.sh deploy.ps1; do
  sed -n '/<<OVERRIDE$/,/^OVERRIDE$/p' "scripts/$s" | sed '1d;$d' > "$TMP/$s.yml"
  only_local "Override aus $s" -f docker-compose.yml -f "$TMP/$s.yml"
done

# 6. Der Router bekommt nur router-config.json, und Docker legt keinen Ordner an ihrer Stelle an.
R="$(docker compose config router 2>/dev/null)"
if [ "$(printf '%s\n' "$R" | grep -c 'source: ')" -eq 1 ] \
   && grep -qE 'source: .*/\.claude/router-config\.json$' <<<"$R" \
   && grep -q 'create_host_path: false' <<<"$R"; then
  ok "router haengt nur router-config.json ein"
else no "router haengt mehr als router-config.json ein"; fi

# 6b. Der Startbefehl kopiert genau die eingehaengte Datei, sonst laeuft der Router
#     still mit leerer Konfiguration.
target="$(printf '%s\n' "$R" | awk '$1=="target:" && $2 ~ /router-config\.json$/ {print $2; exit}')"
if [ -n "$target" ] && grep -qF "cp $target /root/.claude-code-router/config.json" <<<"$R"; then
  ok "router startet mit der eingehaengten Datei"
else no "router liest nicht die eingehaengte Datei (${target:-kein Ziel})"; fi

# 7. Setup und Deploy legen die Datei an, falls sie fehlt (vor dem Start), und ueberschreiben nichts.
EMPTY='{"Providers":[],"Router":{}}'
for s in scripts/setup-header.sh.tpl scripts/deploy.sh scripts/deploy.ps1 setup.sh; do
  line="$(grep -m1 '^ *ROUTER_CFG=' "$s")"
  H="$TMP/home-$(basename "$s")"; mkdir -p "$H"
  HOME="$H" bash -c "$line" 2>/dev/null
  first="$(cat "$H/.claude/router-config.json" 2>/dev/null)"
  echo keep > "$H/.claude/router-config.json" 2>/dev/null
  HOME="$H" bash -c "$line" 2>/dev/null
  if [ "$first" = "$EMPTY" ] && [ "$(cat "$H/.claude/router-config.json" 2>/dev/null)" = keep ] \
     && awk '/^ *ROUTER_CFG=/{seen=1} /(docker|\$DC).* up -d/{exit !seen}' "$s"; then
    ok "$s legt router-config.json an"
  else no "$s legt router-config.json nicht (richtig) an"; fi
done
# Windows-Setup: hier ohne pwsh nur Textpruefung.
for s in scripts/setup-header.ps1.tpl setup.ps1; do
  if awk '/WriteAllText\(\$RouterCfg/{seen=1} /docker compose .* up -d/{exit !seen}' "$s"; then
    ok "$s legt router-config.json an"
  else no "$s legt router-config.json nicht an"; fi
done

# 8. Die ausgelieferten Setups enthalten die aktuelle docker-compose.yml.
for s in setup.sh setup.ps1; do
  if sed -n '/^__BEGIN_docker_compose_yml__$/,/^__END_docker_compose_yml__$/p' "$s" | sed '1d;$d' \
       | tr -d '\r\n' | base64 -d | cmp -s - docker-compose.yml; then
    ok "$s bringt die aktuelle docker-compose.yml mit"
  else no "$s bringt eine alte docker-compose.yml mit"; fi
done

echo "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
