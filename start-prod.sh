#!/usr/bin/env bash
# 운영 실행: prebuild 스냅샷(data/timetable.bin)이 있으면 GTFS 없이 로드 → 2GB 인스턴스에서 구동.
# 스냅샷이 없으면 최초 1회 GTFS로 빌드 후 스냅샷을 저장하므로, 그 최초 실행은 메모리 여유 있는 머신에서.
set -e
cd "$(dirname "$0")/backend"
# 힙 기본 900m: 2026-12-20 로컬 실측(전국 스냅샷, 동시 경로탐색 4) 적재 직후 살아 있는 힙 ~330MB,
# 경로 1,400건 + 캐시 1,000개 뒤 Full GC 후 ~510MB. 900m 면 1.75배 여유, RSS ~1.1GB 로 2GB 인스턴스에서 스왑 없이 돈다.
# (1500m 일 때는 G1 이 힙을 1.4GB 까지 키워 RSS 1.6GB → 서버 스왑 600MB 였다.) 스냅샷을 바꾸면 다시 잰다.
XMX="${1:-900m}"
echo "[daero] 운영 기동 (-Xmx$XMX, 포트 8090)"
echo "  · data/timetable.bin 있으면 스냅샷 로드(저메모리), 없으면 GTFS 빌드+스냅샷 저장"
./mvnw spring-boot:run \
  -Dspring-boot.run.jvmArguments="-Xmx$XMX" \
  -Dspring-boot.run.arguments="--daero.gtfs.path=../data/pt_gtfs_2024.zip --daero.timetable.bin=../data/timetable.bin"
