#!/bin/bash
# daero 헬스 워치독 — 무응답/행(hang)/시간표 미적재 자가복구.
# systemd Restart=on-failure 는 '프로세스 종료'만 커버하므로, 프로세스는 살아있는데
# 응답만 멈춘 상태(행·데드락·GC 폭주)나 시간표를 못 올린 상태(loaded:false)를 잡아 재시작한다.
#
# 3회 연속(각 5초 간격) 실패 시에만 재시작 → 순간 블립 오탐 방지.
# 실패 = HTTP 200 이 아님, 또는 200 이지만 본문에 "loaded":true 가 없음.
# 기동 직후에는 스냅샷 로드(수 초) 동안 loaded:false 가 정상이라, 서비스가 켜진 지 GRACE 초 안이면
# loaded:false 는 실패로 세지 않는다(HTTP 실패는 그대로 센다).
# 알림 없음(자가복구 전용) — systemd 저널(logger)에만 기록.
set -u
URL="${DAERO_HEALTH_URL:-http://localhost:8090/api/gtfs/stats}"
UNIT="${DAERO_UNIT:-daero}"
GRACE="${DAERO_WATCHDOG_GRACE_SEC:-300}"

# 서비스가 켜진 뒤 지난 초(모르면 큰 값 → 유예 없음)
uptime_sec() {
  local ts
  ts=$(systemctl show -p ActiveEnterTimestampMonotonic --value "$UNIT" 2>/dev/null || echo 0)
  if [ -z "$ts" ] || [ "$ts" = "0" ]; then echo 999999; return; fi
  local now
  now=$(awk '{printf "%d", $1 * 1000000}' /proc/uptime 2>/dev/null || echo 0)
  echo $(( (now - ts) / 1000000 ))
}

code=""; why=""
for i in 1 2 3; do
  body=$(curl -s -m 5 -w '\n%{http_code}' "$URL" || printf '\n000')
  code="${body##*$'\n'}"
  if [ "$code" = "200" ]; then
    case "$body" in
      *'"loaded":true'*) exit 0 ;;
    esac
    if [ "$(uptime_sec)" -lt "$GRACE" ]; then exit 0; fi
    why="loaded:false"
  else
    why="http=$code"
  fi
  sleep 5
done
logger -t daero-watchdog "health check FAILED ($why) → systemctl restart $UNIT"
systemctl restart "$UNIT"
