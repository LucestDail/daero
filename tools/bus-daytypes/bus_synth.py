"""지역 노선정보의 평일·토·일 배차 → KTDB 버스 운행 요일(덧붙일 GTFS: calendar + trip_service).

KTDB 버스는 «평일 하루» 운행표예요. 주말 배차가 평일보다 길면 그 비율만큼 운행을 고르게 솎아 토·휴일에서 빼요.
운행 시각은 그대로 두고 요일만 바꿔요(daero 는 운행별 요일 비트로 가려요).
KTDB 운행 이름(노선ID_Ord001~)은 출발 순서라 stop_times 없이 솎아요.

원천(디지털융합플랫폼, fetch_bus_alloc.py):
  경기 노선정보항목 v2: peekAlloc·nPeekAlloc(평일 최소·최대) / sat·sun 같은 칸
  대전 전체 노선 기본정보: ALLO_INTERVAL / _SAT / _SUN (ROUTE_CD)
  부산 BIMS 노선정보: headwaypeak·headwaynorm(평일) / headwayholi(휴일) — 토요일 칸이 없어 토요일은 그대로
  TAGO 노선정보항목(창원·청주·계룡): intervaltime / intervalsattime / intervalsuntime
"""
import collections, csv, json, os, re, sys

G, ALLOC, OUT = sys.argv[1:4]
os.makedirs(OUT, exist_ok=True)
alloc = json.load(open(ALLOC))

def num(v):
    try:
        x = float(str(v).strip())
        return x if x > 0 else None
    except Exception:
        return None

def avg(*vs):
    vs = [v for v in map(num, vs) if v]
    return sum(vs) / len(vs) if vs else None

ratios = {}  # 지역 노선 키 → (토 비율, 휴일 비율, 원천)
for page in alloc.get('DJ', []):
    for it in re.findall(r'<itemList>(.*?)</itemList>', page, re.S):
        f = dict(re.findall(r'<(\w+)>([^<]*)</\1>', it))
        ratios['DJB' + f.get('ROUTE_CD', '').strip()] = (f.get('ALLO_INTERVAL'), f.get('ALLO_INTERVAL_SAT'), f.get('ALLO_INTERVAL_SUN'), '대전')
for it in re.findall(r'<item>(.*?)</item>', alloc.get('BS', ''), re.S):
    f = dict((k, v.strip()) for k, v in re.findall(r'<(\w+)>([^<]*)</\1>', it))
    wk = avg(f.get('headwaypeak'), f.get('headwaynorm'))
    ratios['BSB' + f.get('lineid', '')] = (wk, None, f.get('headwayholi'), '부산')
for k, body in alloc.items():
    if k.startswith('T:'):
        try:
            it = json.loads(body)['response']['body']['items']['item']
            ratios[k[2:]] = (it.get('intervaltime'), it.get('intervalsattime'), it.get('intervalsuntime'), 'TAGO')
        except Exception:
            pass
    elif k.startswith('G:'):
        try:
            it = json.loads(body)['response']['msgBody']['busRouteInfoItem']
            ratios[k[2:]] = (avg(it.get('peekAlloc'), it.get('nPeekAlloc')), avg(it.get('satPeekAlloc'), it.get('satNPeekAlloc')),
                             avg(it.get('sunPeekAlloc'), it.get('sunNPeekAlloc')), '경기')
        except Exception:
            pass

def ratio(wk, we):
    wk, we = num(wk), num(we)
    if not wk or not we or we <= wk: return 1.0
    return max(0.1, wk / we)

trips = collections.defaultdict(list)
for r in csv.DictReader(open(f'{G}/trips.txt', encoding='utf-8-sig')):
    if r['route_id'].startswith('BR_TAGO_'): trips[r['route_id']].append(r['trip_id'])

def pick(n, k):
    """n 개 중 고르게 k 개(인덱스 집합)"""
    return {int((j + 0.5) * n / k) for j in range(k)} if k > 0 else set()

SAT, HOL = 2, 4
svc = {1: 'WK', 3: 'WKSAT', 5: 'WKHOL'}
override, stat = {}, collections.Counter()
for rid, ts in trips.items():
    key = rid[8:].split('_')[0]
    if key not in ratios: continue
    wk, sat, sun, src = ratios[key]
    rs, rh = ratio(wk, sat), ratio(wk, sun)
    stat[src + ' 노선'] += 1
    if rs >= 1 and rh >= 1: continue
    ts = sorted(ts, key=lambda t: t.rsplit('_Ord', 1)[1])
    n = len(ts)
    keep_s = pick(n, round(n * rs)) if rs < 1 else set(range(n))
    keep_h = pick(n, round(n * rh)) if rh < 1 else set(range(n))
    for i, t in enumerate(ts):
        m = 1 | (SAT if i in keep_s else 0) | (HOL if i in keep_h else 0)
        if m != 7:
            override[t] = svc[m]
            stat[src + ' 토 뺌'] += 0 if i in keep_s else 1
            stat[src + ' 휴일 뺌'] += 0 if i in keep_h else 1
    stat[src + ' 감회 노선'] += 1
    stat[src + ' 운행'] += n

with open(f'{OUT}/calendar.txt', 'w', newline='') as f:
    w = csv.writer(f)
    w.writerow(['service_id', 'monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday', 'start_date', 'end_date'])
    w.writerow(['WK', 1, 1, 1, 1, 1, 0, 0, '20170101', '20301231'])
    w.writerow(['WKSAT', 1, 1, 1, 1, 1, 1, 0, '20170101', '20301231'])
    w.writerow(['WKHOL', 1, 1, 1, 1, 1, 0, 1, '20170101', '20301231'])
with open(f'{OUT}/trip_service.txt', 'w', newline='') as f:
    w = csv.writer(f); w.writerow(['trip_id', 'service_id']); w.writerows(sorted(override.items()))
json.dump(dict(stat), open(f'{OUT}/../bus_report.json', 'w'), ensure_ascii=False, indent=1)
print(json.dumps(dict(sorted(stat.items())), ensure_ascii=False), 'overrides', len(override))
