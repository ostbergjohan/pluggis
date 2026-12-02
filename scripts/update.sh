#!/usr/bin/env bash
# Hämtar senaste Pluggis från GitHub till /srv/samba/share/pluggis och startar om Docker.
#
#   ./update.sh            hämta main och bygg om
#   ./update.sh --no-build bara hämta koden
#
# .env, secrets/ och data/ rörs inte: de finns inte i git och skrivs aldrig över.
# Allt ligger i main() så att bash läst hela skriptet innan git byter ut filen.
set -euo pipefail

main() {
  local DIR="${PLUGGIS_DIR:-/srv/samba/share/pluggis}"
  local REPO="${PLUGGIS_REPO:-https://github.com/ostbergjohan/pluggis.git}"
  local BRANCH="${PLUGGIS_BRANCH:-main}"
  local git=(git -c "safe.directory=$DIR" -C "$DIR")

  if ! command -v git >/dev/null; then
    echo "==> Installerar git"
    sudo apt-get update -qq && sudo apt-get install -y -qq git
  fi

  mkdir -p "$DIR"
  if [ ! -d "$DIR/.git" ]; then
    # Tom mapp eller en gammal kopia utan git: koppla den till GitHub (egna filer som .env ligger kvar)
    echo "==> Kopplar $DIR till $REPO"
    "${git[@]}" init -q -b "$BRANCH"
    "${git[@]}" remote add origin "$REPO"
  fi

  echo "==> Hämtar $BRANCH"
  local before
  before=$("${git[@]}" rev-parse --short HEAD 2>/dev/null || echo "ingen")
  "${git[@]}" fetch -q origin "$BRANCH"
  # Samma som GitHub: lokala ändringar i spårade filer skrivs över, men otrackade filer (.env, secrets/, data/) står kvar
  "${git[@]}" reset -q --hard "origin/$BRANCH"
  local after
  after=$("${git[@]}" rev-parse --short HEAD)
  echo "    $before -> $after"
  if [ "$before" != "ingen" ] && [ "$before" != "$after" ]; then
    "${git[@]}" log --oneline "$before..$after" | head -15 | sed 's/^/    /'
  fi

  if [ "${1:-}" = "--no-build" ]; then
    return
  fi
  if [ ! -f "$DIR/.env" ]; then
    echo "!! $DIR/.env saknas – kopiera .env.example till .env och fyll i innan du startar." >&2
    exit 1
  fi

  echo "==> Startar om Pluggis"
  cd "$DIR"
  sudo docker compose down
  sudo docker compose up --build -d
  sudo docker compose ps
  echo "==> Klart. Logg: cd $DIR && sudo docker compose logs -f pluggis"
}

main "$@"
exit
