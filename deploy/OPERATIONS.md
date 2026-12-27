# daero 운영 가이드

프로덕션: **https://daero.duckdns.org** (AWS Lightsail 2GB, Ubuntu 24.04, `ubuntu@43.203.124.186`).
구성: systemd(`daero.service`) + nginx 리버스 프록시(443) + Let's Encrypt + prebuild 스냅샷(`~/daero/data/timetable.bin`).

## 서버 쪽에서 바꿀 것 (improve-2026-12-20 배포 때)
코드만으로는 반영되지 않아요. 배포하면서 손으로 바꿔요.

1. **힙 1500m → 900m** (`/etc/systemd/system/daero.service` 의 `ExecStart`):
   ```
   ExecStart=/usr/bin/java -Xmx900m -jar /home/ubuntu/daero/daero.jar --daero.gtfs.path= --daero.timetable.bin=/home/ubuntu/daero/data/timetable.bin --tago.stops.path=/home/ubuntu/daero/data/bus_stops.csv
   ```
   그다음 `sudo systemctl daemon-reload && sudo systemctl restart daero`. 근거: 살아 있는 힙 ~510MB(로컬 실측, `start-prod.sh` 주석).
   1500m 에서는 RSS 1.1GB + 스왑 600MB 였어요. 새 스냅샷(2025 GTFS)을 올리면 `jcmd`가 없으니 RSS·스왑을 보고 다시 판단해요.
2. **워치독·백업 스크립트 교체**: repo `deploy/daero-watchdog.sh`, `deploy/backup-snapshot.sh` 를 서버 `~/daero/deploy/` 로 복사(실행 권한 유지).
   타이머·크론은 그대로예요.
3. **nginx 는 바꿀 것 없음.** 앱 레이트리밋이 `X-Real-IP` 를 쓰는데, 지금 설정에 `proxy_set_header X-Real-IP $remote_addr;` 가 이미 있어요.
   이 줄을 지우면 모든 요청이 127.0.0.1 하나로 묶여 한도를 함께 써요. 선택: 로그 형식에 `$request_time` 을 넣으면 운영 응답시간 분포를 잴 수 있어요.
4. 실시간 키(`TAGO_KEY`, `SEOUL_BUS_KEY`)는 지금처럼 환경변수로 둬요.

## 동작 요약 (2026-12-20 기준)
- **경로 캐시**: 같은 질의(좌표 소수 4자리·출발 분·대안 수)는 3분, 최대 1,000개. `daero.plan-cache.*`. 1,000개가 차도 힙 +10MB 안쪽(실측).
- **실시간 부착**: 풀 4개·대기열 32, 1.5초 기다림(12-21 0.9초에서 올림), 요청 시각이 지금 ±30분일 때만, 원본별 연속 5번 실패면 60초 쉼. 같은 정류장 결과는 60초 동안 나눠 써요(`share-ms`, stats 의 `shared`). `daero.realtime.*`.
- **대안·철도·기다림(12-22)**: 대안이 모자라면 주요 노선을 빼고 최대 6번(0.7초 안) 더 찾아요. 이 계산은 한 번에 한 요청만, 게이트가 붐비지 않을 때만 해요(12-23, stats 의 `alternatives.filled·skippedBusy`). 그날 TAGO 열차 목록과 안 맞는 KTDB 열차는 막고 최대 2번 다시 찾아요. 첫 차를 40분 넘게 기다리면 `waitNote`, 걷는 게 빠르면(그때는 6km까지) 도보 추천.
- **서울 실시간**: 정류장 CSV 의 4자리 서울 번호에 0을 채워 5자리로 불러요(전에는 서울 정류장 27%가 조용히 빠졌어요).
  서울 API 의 `headerCd` 로 실패(WARN)·정류장 모름(INFO, 10분 캐시)·버스 없음(DEBUG)을 나눠 남겨요.
- **집계**: `/api/gtfs/stats` 의 `realtime`(attempts·ok·noArrivals·notFound·failed·attached·late·rejected·breakerSkipped·outsideWindow)과 `planCache`(hits·misses·size). 기동 후 누적이에요.
- **정류장 CSV**: 따옴표·쉼표 든 이름을 읽어요. 옛 변환본과 20261109판 원본 둘 다 읽혀요.
- 클라이언트 끊김(Broken pipe)은 ERROR 로 남기지 않아요(DEBUG).

## 날짜 반영(2026-12-21 배포)
- 스냅샷 2판: 요일별 도시철도를 덧붙여 만든 `timetable.bin`(195MB)을 올려요. 옛 1판도 읽어요(모든 요일).
  빌드: `java -Xmx10g -jar <jar> --daero.gtfs.path=data/pt_gtfs_2025.zip --daero.gtfs.overlay=data/subway_daytypes_2025.zip --daero.timetable.bin=<out>`.
  덧붙일 GTFS 만들기는 [`tools/subway-daytypes`](../tools/subway-daytypes/README.md). 서버 쪽 설정은 바꿀 것 없어요(스냅샷에 들어 있어요).
- 공휴일: jar 에 2025~2027 목록이 있고, `TAGO_KEY` 로 하루 한 번 올해·내년을 다시 받아 임시공휴일을 더해요(같은 data.go.kr 키, 특일 정보 활용 승인됨).
- 철도 열차·운임: TAGO 열차정보(`1613000/TrainInfo`, 같은 키). (출발역, 도착역, 날짜)마다 6시간 캐시, 풀 4개, 3초 기다림, 연속 5번 실패 시 60초 쉼.
  `/api/gtfs/stats` 의 `railFare` 에 호출·실패·맞춤·그날 없음 수가 나와요. 옛 경로 `TrainInfoService` 는 폐기돼 «서비스가 없거나 폐기됨»이에요.
- 되돌리기: `~/daero/daero.jar.bak-20261221-predaytypes`, `~/daero/backup/timetable.bin.bak-20261221-predaytypes`(1판, 2025 GTFS).
- 11:0x 스냅샷 다시 올림: 7호선 하행 평일 빠진 열차 126개 채움(패턴 31,529).
- 12:5x 스냅샷 3판·jar 올림: 운행별 요일(tripDays) + 버스 주말 감회, 9호선 급행 평일만, 2호선 지선·6호선 요일별(패턴 31,543).
  빌드는 `--daero.gtfs.overlay=data/subway_daytypes_2025.zip,data/bus_daytypes_2025.zip`. 오전판 되돌리기 `daero.jar.bak-20261221-am`, `backup/timetable.bin.bak-20261221-am`
- 2026-12-21 확인: 평일 경로는 이전 운영과 같고(강남→홍대입구 4개 대안 일치), 토요일·공휴일은 도시철도 시각이 달라져요.
  서울→부산 평일 07:00 조회에서 KTDB 의 07:03 오송행 KTX 가 그날 TAGO 에 없어 대안으로 내리고, 07:27 KTX 13(54,400원)을 추천해요.

## 배포 (jar 교체)
로컬에서:
```bash
cd backend && ./mvnw clean package -DskipTests
scp -i <key> target/daero-backend-0.1.0-SNAPSHOT.jar ubuntu@<ip>:~/daero/daero.jar.new
ssh -i <key> ubuntu@<ip> 'cd ~/daero && cp daero.jar daero.jar.bak && mv daero.jar.new daero.jar && sudo systemctl restart daero'
```
- timetable 은 ApplicationReady **이후 ~3초 비동기 로드** → 재시작 직후 `/api/gtfs/stats` 가 잠깐 `loaded:false`로 보이는 건 정상. 수 초 뒤 `loaded:true`.
- 롤백: `mv daero.jar.bak daero.jar && sudo systemctl restart daero`.

## 자가복구 워치독 (행·무응답 자동 재시작)
`daero.service` 의 `Restart=on-failure` 는 프로세스 종료만 커버. 프로세스는 살아있으나 응답이 멈춘
상태(행·GC 폭주)는 **워치독**이 헬스체크로 잡아 재시작한다(2분 주기, 3회 연속 실패 시). 알림 없음.
실패 = `/api/gtfs/stats` 가 200 이 아니거나, 200 이어도 `"loaded":true` 가 없음. 서비스가 켜진 지 5분(`DAERO_WATCHDOG_GRACE_SEC`) 안의
`loaded:false` 는 스냅샷 적재 중으로 보고 세지 않아요.

설치(최초 1회):
```bash
# repo deploy/ 를 서버 ~/daero/deploy/ 로 복사한 뒤
chmod +x ~/daero/deploy/daero-watchdog.sh ~/daero/deploy/backup-snapshot.sh
sudo cp ~/daero/deploy/daero-watchdog.service /etc/systemd/system/
sudo cp ~/daero/deploy/daero-watchdog.timer   /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now daero-watchdog.timer
```
확인: `systemctl list-timers daero-watchdog.timer` · 동작 로그 `journalctl -t daero-watchdog`.

## 상태 보고서 (사람이 돌리는 점검)
워치독은 다시 띄우기만 하고 알리지 않는다. 지금 상태와 사용량은 로컬에서 한 번에 본다.
```bash
python3 deploy/daero-report.py              # 지난 24시간
python3 deploy/daero-report.py --hours 168  # 지난 7일(nginx 로그 보관 30일 — 2026-12-21 부터)
```
- 밖에서 HTTPS·경로 탐침을 재고, 서버에는 SSH로 스크립트를 넘겨 수집만 한다(서버에 설치·저장 없음).
- 보는 것: 서비스·워치독 재시작·인증서·메모리/스왑·디스크·백업, API 요청·응답 코드·분당 최대, TAGO 실패,
  누가 쓰나(UA·Referer로 앱 WebView/네이티브/외부 사이트 구분), 많이 부른 IP.
- 없는 `/api/*` 주소(스캐너)는 사용량·오류에서 뺀다. 탐침은 UA `daero-report/1.0`으로 보내고 집계에서 뺀다.
- 종료 코드 0 정상 · 1 주의 · 2 문제. 접속 설정은 `DAERO_SSH`(기본 `ubuntu@43.203.124.186`)·`DAERO_SSH_KEY`·`DAERO_URL`.

## 인증서 (Let's Encrypt 자동 갱신 + nginx 자동 반영)
- certbot.timer 가 만료 30일 전 자동 갱신. 갱신 성공 시
  `/etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh`(`systemctl reload nginx`)가 자동 실행되어
  **새 인증서가 즉시 반영**된다(수동 SSL 블록 구성이라 reload 필수 — 이 훅으로 해결).
- 점검: `sudo certbot renew --dry-run` (성공해야 정상). 서빙 인증서 확인은 **서버 내부**에서
  `echo | openssl s_client -connect 127.0.0.1:443 | openssl x509 -noout -enddate`
  (회사망 등 Zscaler TLS 검사 환경에선 외부에서 본 만료일이 가짜일 수 있음 → 서버 내부에서 확인).

## 백업 / 복구 / 재빌드
서버엔 GTFS 원본이 없고 **스냅샷(`timetable.bin`)과 `bus_stops.csv`만** 상주.
- 백업: `~/daero/deploy/backup-snapshot.sh` → `~/daero/backup/` 에 타임스탬프 사본(최근 3개, 이름 속 타임스탬프 순으로 정리).
  2026-12-20 전 판은 `ls -t` 로 정리해서 `cp -p` 로 시각이 같은 새 사본을 바로 지웠어요. 서버 백업이 7·8월 사본 3개뿐인 이유예요. 크론 예:
  `0 4 * * 0 /home/ubuntu/daero/deploy/backup-snapshot.sh >> /home/ubuntu/daero/backup/backup.log 2>&1`(매주 일 04:00).
- 스냅샷 손상/유실 복구: 백업본을 `~/daero/data/timetable.bin` 로 복원 후 `sudo systemctl restart daero`.
- KTDB 전국 GTFS 는 `calendar.txt` 서비스가 하나(모든 요일)뿐이라 요일 구분이 없어요. 스냅샷 형식에도 요일 정보는 없어요.
- 스냅샷 **재빌드**(데이터 갱신 시)는 GTFS 원본이 있는 로컬/개발 머신에서:
  `./start-backend.sh`(GTFS 로드→빌드→`data/timetable.bin` 저장) → 새 `timetable.bin` 을 서버로 scp.
