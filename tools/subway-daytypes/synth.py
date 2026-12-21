"""KTDB 평일 도시철도 시각표 + TAGO 기준역 요일별 시간표 → 요일별 보조 GTFS(overlay).

노선 묶음(지역·호선·방향)마다 기준역 r 에서:
  1) 평일 TAGO 시각과 KTDB 통과 시각을 맞춰 방향(U/D)과 품질을 확인해요(±90초 안 짝 비율).
  2) 토요일(없으면 일요일)·일요일 TAGO 시각마다 가장 가까운 KTDB 통과를 본보기로 골라요.
  3) 짝지은 평일 열차를 그 시각만큼 옮겨 새 운행을 만들어요. 순환선처럼 한 운행이 기준역을 여러 번 지나면
     그 통과부터 다음 통과 + 반 바퀴까지만 잘라 옮겨요(첫 통과는 차고 출발부터).
r 에 맡긴 KTDB 운행은 평일(WK)로 바꾸고, 어느 기준역에도 안 맡긴 운행은 그대로(모든 요일) 둬요.
"""
import bisect, csv, collections, json, re, sys, os

G, PLAN, TT, OUT = sys.argv[1:5]
os.makedirs(OUT, exist_ok=True)

def hms(s):
    h, m, x = s.split(':'); return int(h) * 3600 + int(m) * 60 + int(x)

def fmt(t):
    return f'{t // 3600:02d}:{t % 3600 // 60:02d}:{t % 60:02d}'

def tago_sec(x):
    s = (x.get('depTime') or '').strip() or (x.get('arrTime') or '').strip()
    if len(s) < 6 or not s.isdigit(): return None
    t = int(s[:2]) * 3600 + int(s[2:4]) * 60 + int(s[4:6])
    return t + 86400 if t < 4 * 3600 else t   # 자정 넘은 막차는 KTDB 처럼 24시 넘는 값으로

names = {r['stop_id']: r['stop_name'] for r in csv.DictReader(open(f'{G}/stops.txt', encoding='utf-8-sig'))}

def norm(n):
    n = re.sub(r'\(.*?\)', '', n or '').strip()
    return n[:-1] if n.endswith('역') and len(n) > 2 else n

rows = collections.defaultdict(list)
for r in csv.DictReader(open(f'{G}/rail_stop_times.txt', encoding='utf-8-sig')):
    if r['trip_id'].startswith('RR_ACC1_S-'):
        rows[r['trip_id']].append((int(r['stop_sequence']), r['stop_id'], r['arrival_time'], r['departure_time'],
                                   r['pickup_type'], r['drop_off_type'], r['timepoint']))
for t in rows: rows[t].sort()

def family(t):
    code = t.rsplit('_Ord', 1)[0].split('_', 2)[2]
    _, region, line, vd = code.split('-')
    return region, line, vd[-1]

fam_trips = collections.defaultdict(list)
for t in rows: fam_trips[family(t)].append(t)

# 6호선: KTDB 운행이 봉화산·신내 → 응암 순환 → 봉화산·신내 왕복이라 기준역(돌곶이)을 반대 방향으로 두 번 지나요.
# 순환 끝(두 번째 응암)에서 서쪽행(W, 순환 포함)·동쪽행(E) 반쪽 운행으로 나눠 따로 맞춰요. 반쪽 id 는 «원래#W·#E».
# 토·휴일 운행도 반쪽으로 만들어요 — 순환에서 동쪽으로 계속 가는 사람은 응암에서 갈아타요(평일은 원래 운행 그대로)
EUNGAM = 'RS_ACC1_S-1-2611'
SIX = ('1', '06', '0')
if SIX in fam_trips:
    for t in fam_trips.pop(SIX):
        idx = [i for i, x in enumerate(rows[t]) if x[1] == EUNGAM]
        if len(idx) < 2:
            continue
        rows[t + '#W'] = rows[t][:idx[1] + 1]
        rows[t + '#E'] = rows[t][idx[1]:]
        fam_trips[('1', '06', 'W')].append(t + '#W')
        fam_trips[('1', '06', 'E')].append(t + '#E')
plan = json.load(open(PLAN))
for p in [p for p in plan if (p['region'], p['line'], p['dir']) == ('1', '06', '0')]:
    plan.remove(p)
    for d in ('W', 'E'):
        plan.append(dict(p, dir=d))
tt = {}
for f in TT.split(','):  # 여러 시간표 파일(TAGO, 서울교통공사 SM:역)을 합쳐 읽어요
    tt.update(json.load(open(f)))

# 기준역을 손으로 정한 묶음(2026-12-21)
# - 2호선 성수·신정지선: TAGO 에 지선 역 시간표가 없어 서울교통공사 열차시간표(SM:역, fetch_sm.py)를 써요
# - 9호선: 일반열차만 서는 언주의 휴일 189편 = 고속터미널 휴일 전체 189편이라 휴일엔 급행이 없어요(급행은 평일만).
#   언주 기준역으로 일반열차 토·휴일 운행을 만들고, 급행은 평일만 다니게 해요.
#   KTDB 9호선 일반열차 시각은 TAGO 와 ±90초 안 53~73/125 회만 맞아요(2025-03 뒤 시간표 개정으로 봐요) → 기준 0.4
SPECIAL = {
    ('1', '02', 'I'): [{'stop': 'RS_ACC1_S-1-0244', 'name': '용답', 'tagoId': 'SM:용답'},
                       {'stop': 'RS_ACC1_S-1-0248', 'name': '양천구청', 'tagoId': 'SM:양천구청'},
                       {'stop': 'RS_ACC1_S-1-0222', 'name': '강남(2호선)', 'tagoId': 'MTRS12222'}],
    ('1', '09', 'D'): [{'stop': 'RS_ACC1_S-1-4126', 'name': '언주', 'tagoId': 'MTRS99926', 'minScore': 0.4},
                       {'stop': 'RS_ACC1_S-1-4123', 'name': '고속터미널(9호선)', 'tagoId': 'MTRS990923', 'weekdayOnly': True}],
}
SPECIAL[('1', '02', 'O')] = SPECIAL[('1', '02', 'I')]
# 신정지선 내선은 양천구청 평일 내선을 끝내 못 받아(원천 502·빈 응답) 이웃 신정네거리로 해요
SPECIAL[('1', '02', 'I')] = [SPECIAL[('1', '02', 'I')][0],
                             {'stop': 'RS_ACC1_S-1-0249', 'name': '신정네거리', 'tagoId': 'SM:신정네거리'},
                             SPECIAL[('1', '02', 'I')][2]]
SPECIAL[('1', '09', 'U')] = SPECIAL[('1', '09', 'D')]
for p in plan:
    k = (p['region'], p['line'], p['dir'])
    if k in SPECIAL and all(r['tagoId'] in tt for r in SPECIAL[k]):
        p['refs'] = SPECIAL[k]

def calibrate(W, P):
    """±90초 안 짝 수(두 포인터) / max(|W|,|P|), 짝이 된 P 위치"""
    i = j = m = 0
    hit, hitW = set(), set()
    while i < len(W) and j < len(P):
        d = W[i] - P[j]
        if abs(d) <= 90: m += 1; hit.add(j); hitW.add(i); i += 1; j += 1
        elif d < 0: i += 1
        else: j += 1
    calibrate.hitW = hitW
    return m / max(len(W), len(P), 1), m, hit

cal_rows, trip_rows, st_rows, override, report = [], [], [], {}, []
seq_no = [0]
for p in plan:
    key = (p['region'], p['line'], p['dir'])
    fts = fam_trips[key]
    assigned = set()
    for ref in p['refs']:
        r, sid = ref['stop'], ref['tagoId']
        def departing(t):  # r 에서 떠나는 통과(종착은 빼요 — TAGO 출발 시간표에 없어요)
            return [i for i, x in enumerate(rows[t][:-1]) if x[1] == r]
        data = tt.get(sid, {})
        variants = sorted({t.rsplit('_Ord', 1)[0] for t in fts if departing(t)})
        keep = set(variants)
        for _round in range(2):
            passes = sorted((hms(rows[t][i][3]), t, i) for t in fts if t.rsplit('_Ord', 1)[0] in keep for i in departing(t))
            P = [x[0] for x in passes]
            best = None
            for ud in ('U', 'D'):
                W = sorted(v for v in (tago_sec(x) for x in data.get('01' + ud, []) if (x.get('depTime') or '').strip()) if v is not None)
                sc, m, hit = calibrate(W, P)
                if best is None or sc > best[0]: best = (sc, ud, len(W), m, hit, set(calibrate.hitW))
            sc, ud, nW, m, hit, hitW = best
            # 계통(route_id)마다 기준역 시간표와 맞는 비율을 봐요. 30% 아래면 다른 승강장·다른 열차라 이 기준역에서 빼요
            per = collections.Counter(); tot = collections.Counter()
            for j, (_, t, _) in enumerate(passes):
                v = t.rsplit('_Ord', 1)[0]; tot[v] += 1; per[v] += j in hit
            drop = {v for v in keep if tot[v] and per[v] / tot[v] < 0.3}
            if not drop: break
            keep -= drop
        mine = [t for t in fts if t not in assigned and t.rsplit('_Ord', 1)[0] in keep and departing(t)]
        rec = dict(family='-'.join(key), ref=ref['name'], tago=sid, dir=ud, ktdbPasses=len(P), tagoWeekday=nW,
                   matched=m, score=round(sc, 3), mine=len(mine), dropped=sorted(set(variants) - keep))
        def ends(n):  # «불암산(당고개)» → {'불암산', '당고개'}
            n = n or ''
            return frozenset(x for x in (norm(n), *re.findall(r'\((.*?)\)', n)) if x)

        def entries(k):  # (출발 초, 행선지 이름들) — 행선지가 비면 빈 집합
            return sorted((tago_sec(x), ends(x.get('endSubwayStationNm'))) for x in data.get(k + ud, [])
                          if (x.get('depTime') or '').strip() and tago_sec(x) is not None)
        sat, hol = entries('02'), entries('03')
        if not sat: sat, rec['satFrom'] = hol, 'HOL'
        # KTDB 가 평일 열차를 빠뜨린 묶음(7호선 하행은 16시 이후만 있어요): KTDB 운행은 TAGO 와 거의 다 맞는데
        # TAGO 가 1.3배 넘게 많으면, 짝이 없는 TAGO 평일 출발을 같은 행선지 운행 모양으로 채워요.
        fill = sc < ref.get('minScore', 0.6) and len(P) and m / len(P) >= 0.8 and nW > 1.3 * len(P)
        if fill: rec['fillPrecision'] = round(m / len(P), 3)
        if ref.get('weekdayOnly'):  # 평일만 다니는 계통(9호선 급행): 남은 운행을 평일로만 두고 새로 만들지 않아요
            assigned.update(mine)
            for t in mine: override[t.split('#')[0]] = 'WK'
            rec['weekdayOnly'] = True
            report.append(rec); print(rec); continue
        thr = ref.get('minScore', 0.6)
        if (sc < thr and not fill) or not hol:
            rec['skip'] = 'low score' if sc < 0.6 else 'no holiday data'
            report.append(rec); print(rec); continue
        assigned.update(mine)
        mine_set = set(mine)
        for t in mine: override[t.split('#')[0]] = 'WK'
        pass_idx = collections.defaultdict(list)
        for t in mine: pass_idx[t] = departing(t)
        term = {t: norm(names[rows[t][-1][1]]) for t in mine}
        by_term = collections.defaultdict(list)
        for j, (_, t, _) in enumerate(passes):
            if t in mine_set and len(pass_idx[t]) == 1: by_term[term[t]].append(j)

        def nearest(cands, v):
            js = [passes[j][0] for j in cands]
            x = bisect.bisect_left(js, v)
            best = min((y for y in (x - 1, x) if 0 <= y < len(cands)), key=lambda y: abs(js[y] - v), default=None)
            return None if best is None else cands[best]

        def row(x, delta):
            return (x[1], hms(x[2]) + delta, hms(x[3]) + delta, x[4], x[5], x[6])

        days = [('SAT', sat), ('HOL', hol)]
        if fill:
            wk = entries('01')
            days.insert(0, ('WK', [e for k2, e in enumerate(wk) if k2 not in hitW]))
        for svc, L in days:
            # 본보기: 행선지가 같은 평일 열차 중 가장 가까운 것(30분 안). 없거나 행선지 정보가 없으면 가장 가까운 열차.
            # 같은 본보기를 여러 번 써도 돼요 — 운행 모양·소요 시간만 빌려요.
            # (처음엔 순서를 지키는 일대일 짝(DP)이었는데 휴일이 더 촘촘한 시간대에서 짝이 최대 40분 밀렸고,
            #  행선지를 안 보던 때는 4호선 사당행·오이도행처럼 갈리는 곳에서 오히려 나빠졌어요)
            # 행선지가 빈 열차는 «이름이 나온 행선지가 아닌 곳»으로 가요. TAGO 는 서울교통공사 구간 밖
            # (4호선 오이도·안산행 등) 행선지를 비워 둬요.
            named = set().union(*(e for _, e in L)) if L else set()
            unnamed = sorted(j for tm, js in by_term.items() if tm not in named for j in js)
            pairs = []
            for a, (v, end) in enumerate(L):
                cands = sorted(j for tm in end for j in by_term.get(tm, [])) if end else unnamed
                b = nearest(cands, v) if cands else None
                if b is None or abs(passes[b][0] - v) > 1800:
                    b = nearest(list(range(len(passes))), v)
                pairs.append((a, b))
            emitted, shifts = 0, []
            out = []  # 운행마다 [(stop, arr, dep, pickup, drop, tp)]
            # 한 번만 지나는 운행: 통째로 옮겨요
            multi = []
            for a, b in pairs:
                _, t, i = passes[b]
                if t not in mine_set: continue
                if len(pass_idx[t]) > 1: multi.append((a, b)); continue
                delta = L[a][0] - P[b]
                out.append((t.rsplit('_Ord', 1)[0], [row(x, delta) for x in rows[t]])); shifts.append(abs(delta))
            # 순환선처럼 여러 번 지나는 운행: 기준역에서 기준역까지 한 바퀴씩 옮기고, 도착한 뒤 가장 먼저 떠나는
            # 휴일 열차(10분 안)의 바퀴를 이어 붙여 한 열차로 만들어요. 겹치는 «유령 열차»가 생기지 않아요.
            multi.sort(key=lambda ab: L[ab[0]][0])
            free = [ab for ab in multi]
            used = set()
            for a, b in multi:
                if a in used: continue
                chain = []
                route = passes[b][1].rsplit('_Ord', 1)[0]
                while True:
                    used.add(a)
                    _, t, i = passes[b]
                    idx = pass_idx[t]; k = idx.index(i)
                    delta = L[a][0] - P[b]; shifts.append(abs(delta))
                    start = 0 if (not chain and k == 0) else i
                    end_i = idx[k + 1] if k < len(idx) - 1 else len(rows[t]) - 1
                    seg = [row(x, delta) for x in rows[t][start:end_i + 1]]
                    if chain:  # 기준역에서 이어 붙임: 도착은 앞 바퀴, 출발은 이번 바퀴
                        prev = chain[-1]
                        chain[-1] = (prev[0], prev[1], seg[0][2], prev[3], prev[4], prev[5])
                        seg = seg[1:]
                    chain.extend(seg)
                    if k == len(idx) - 1: break
                    arr_ref = chain[-1][1]
                    nxt = next(((a2, b2) for a2, b2 in free if a2 not in used and arr_ref <= L[a2][0] <= arr_ref + 600), None)
                    if nxt is None: break
                    a, b = nxt
                out.append((route, chain))
            for route, sl in out:
                if len(sl) < 2: continue
                seq_no[0] += 1
                nt = f'{route}_{svc}{seq_no[0]:05d}'
                trip_rows.append((route, svc, nt))
                for n, x in enumerate(sl):
                    st_rows.append((nt, fmt(x[1]), fmt(x[2]), x[0], n + 1, x[3], x[4], x[5]))
            rec[svc] = len(L); rec[svc + 'Emitted'] = len(out)
            rec[svc + 'MedianShiftSec'] = sorted(shifts)[len(shifts) // 2] if shifts else None
        report.append(rec); print(rec)

with open(f'{OUT}/calendar.txt', 'w', newline='') as f:
    w = csv.writer(f)
    w.writerow(['service_id', 'monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday', 'start_date', 'end_date'])
    w.writerow(['WK', 1, 1, 1, 1, 1, 0, 0, '20170101', '20301231'])
    w.writerow(['SAT', 0, 0, 0, 0, 0, 1, 0, '20170101', '20301231'])
    w.writerow(['HOL', 0, 0, 0, 0, 0, 0, 1, '20170101', '20301231'])
with open(f'{OUT}/trips.txt', 'w', newline='') as f:
    w = csv.writer(f); w.writerow(['route_id', 'service_id', 'trip_id']); w.writerows(trip_rows)
with open(f'{OUT}/stop_times.txt', 'w', newline='') as f:
    w = csv.writer(f); w.writerow(['trip_id', 'arrival_time', 'departure_time', 'stop_id', 'stop_sequence', 'pickup_type', 'drop_off_type', 'timepoint'])
    w.writerows(st_rows)
with open(f'{OUT}/trip_service.txt', 'w', newline='') as f:
    w = csv.writer(f); w.writerow(['trip_id', 'service_id']); w.writerows(sorted(override.items()))
json.dump(report, open(f'{OUT}/../overlay_report.json', 'w'), ensure_ascii=False, indent=1)
tot = len(rows)
print('trips', tot, 'weekday-only', len(override), 'new', len(trip_rows), 'stop_times', len(st_rows))
