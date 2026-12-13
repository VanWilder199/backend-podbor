#!/usr/bin/env bash
# Выкладка на VPS с машины разработчика: сборка локально, на сервер уезжают только готовые артефакты.
#   deploy/deploy.sh user@203.0.113.10 [backend] [bot] [admin] [app] [web]
# Без перечня компонентов выкладывается всё, что собирается. Требует на VPS Docker и каталоги /opt/podbor, /srv/www
# (см. DEPLOYMENT.md, раздел «Первая настройка VPS»). Секреты сюда не попадают: prod.env лежит на сервере.
set -euo pipefail

TARGET="${1:?usage: deploy.sh user@host [backend] [bot] [admin] [app] [web]}"
shift || true
COMPONENTS=("$@")
[ ${#COMPONENTS[@]} -eq 0 ] && COMPONENTS=(backend bot admin app)

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEPLOY="$ROOT/deploy"
FRONT="$ROOT/frontend"
# VPS почти наверняка amd64, а на Mac с M-чипом образ по умолчанию arm64 и на сервере не запустится
PLATFORM=linux/amd64

wants() { local c; for c in "${COMPONENTS[@]}"; do [ "$c" = "$1" ] && return 0; done; return 1; }

push_image() { # <имя образа>
  docker save "$1" | gzip | ssh "$TARGET" 'gunzip | docker load'
}

push_static() { # <npm-workspace> <каталог на сервере>
  (cd "$FRONT" && npm run build -w "$1")
  local dist
  dist="$FRONT/apps/${1#@podbor/}/dist/"
  # public/mockServiceWorker.js попадает в dist: в проде ему делать нечего
  rsync -az --delete --exclude mockServiceWorker.js "$dist" "$TARGET:/srv/www/$2/"
}

if wants backend; then
  (cd "$ROOT" && ./gradlew bootJar -x test)
  JAR="$(ls "$ROOT"/build/libs/*.jar | grep -v -- '-plain' | head -n 1)"
  STAGE="$DEPLOY/.stage"
  mkdir -p "$STAGE"
  cp "$JAR" "$STAGE/app.jar"
  docker buildx build --platform "$PLATFORM" -f "$DEPLOY/Dockerfile.backend" -t podbor-backend:latest --load "$STAGE"
  push_image podbor-backend:latest
fi

if wants bot; then
  docker buildx build --platform "$PLATFORM" -t podbor-bot:latest --load "$FRONT/bot"
  push_image podbor-bot:latest
fi

wants admin && push_static @podbor/admin admin
wants app && push_static @podbor/inspector app
# apps/web пока на MUI и не собирается (WEB-1) — выкладывается только явным `web`
wants web && push_static @podbor/web web

# Конфиг прокси и compose едут каждый раз; prod.env на сервере не трогаем
scp "$DEPLOY/docker-compose.prod.yml" "$DEPLOY/Caddyfile" "$TARGET:/opt/podbor/"

REMOTE_UP="cd /opt/podbor && docker compose -f docker-compose.prod.yml --env-file prod.env up -d"
if wants backend || wants bot; then
  ssh "$TARGET" "$REMOTE_UP --force-recreate backend bot"
else
  ssh "$TARGET" "$REMOTE_UP"
fi
# Caddyfile смонтирован файлом: подхватить изменения можно без остановки
ssh "$TARGET" "cd /opt/podbor && docker compose -f docker-compose.prod.yml exec -w /etc/caddy caddy caddy reload" || true

echo "Готово: $TARGET"
