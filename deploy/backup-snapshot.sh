#!/bin/bash
# daero 데이터 스냅샷 백업 — timetable.bin(재빌드 가능하나 서버엔 GTFS 원본 없음) + bus_stops.csv.
# 타임스탬프 사본을 ~/daero/backup 에 두고 최근 N개만 보관. 크론/수동 실행.
set -eu
DATA="${DAERO_DATA:-/home/ubuntu/daero/data}"
DEST="${DAERO_BACKUP:-/home/ubuntu/daero/backup}"
KEEP="${DAERO_BACKUP_KEEP:-3}"
STAMP="$(date +%Y%m%d-%H%M%S)"

mkdir -p "$DEST"
for f in timetable.bin bus_stops.csv; do
  if [ -f "$DATA/$f" ]; then
    cp -p "$DATA/$f" "$DEST/${f%.bin}.${STAMP}.bak" 2>/dev/null || cp -p "$DATA/$f" "$DEST/${f}.${STAMP}.bak"
  fi
done

# 오래된 백업 정리(파일별 최근 KEEP개 유지).
# 수정시각(ls -t)이 아니라 이름 속 타임스탬프(YYYYmmdd-HHMMSS, 사전순 = 시간순)로 정렬한다.
# cp -p 가 원본 수정시각을 그대로 옮겨 사본끼리 시각이 같아지면, ls -t 가 이름순으로 기울어
# 방금 만든 사본이 맨 뒤로 가서 바로 지워졌다.
for base in timetable bus_stops.csv; do
  ls -1 "$DEST/${base}".*.bak 2>/dev/null | LC_ALL=C sort -r | tail -n +$((KEEP + 1)) | xargs -r rm -f
done
echo "[backup] $STAMP → $DEST (최근 ${KEEP}개 유지)"
ls -lh "$DEST" 2>/dev/null | tail -n +2
