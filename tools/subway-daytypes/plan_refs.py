"""KTDB 도시철도 노선 묶음마다 기준역을 고르고 TAGO 지하철역 ID 와 맞춰요."""
import csv, collections, json, re, sys

G, TAGO, OUT = sys.argv[1], sys.argv[2], sys.argv[3]
names = {r['stop_id']: r['stop_name'] for r in csv.DictReader(open(f'{G}/stops.txt', encoding='utf-8-sig'))}
trips = collections.defaultdict(list)
for r in csv.DictReader(open(f'{G}/rail_stop_times.txt', encoding='utf-8-sig')):
    if r['trip_id'].startswith('RR_ACC1_S-'):
        trips[r['trip_id']].append((int(r['stop_sequence']), r['stop_id']))
fam = collections.defaultdict(dict)
for t, st in trips.items():
    rid = t.rsplit('_Ord', 1)[0]                       # RR_ACC1_S-1-01-1D
    _, _, code = rid.split('_', 2)                     # S-1-01-1D
    s, region, line, vd = code.split('-')
    fam[(region, line, vd[-1])][t] = [x[1] for x in sorted(st)]

LINE = {('1', '01'): '1호선', ('1', '02'): '2호선', ('1', '03'): '3호선', ('1', '04'): '4호선', ('1', '05'): '5호선',
        ('1', '06'): '6호선', ('1', '07'): '7호선', ('1', '08'): '8호선', ('1', '09'): '9호선',
        ('1', 'I1'): '인천1호선', ('1', 'I2'): '인천2호선', ('1', 'SB'): '신분당', ('1', 'KJ'): '경의중앙',
        ('1', 'AP'): '공항', ('1', 'GC'): '경춘', ('1', 'UI'): '의정부', ('1', 'EB'): '에버라인', ('1', 'KK'): '경강',
        ('1', 'WS'): '우이신설', ('1', 'SH'): '서해선', ('1', 'KP'): '김포골드라인', ('1', 'SD'): '수인분당',
        ('1', 'SL'): '신림선', ('1', 'XA'): 'GTX-A',
        ('2', '01'): '1호선', ('2', '02'): '2호선', ('2', '03'): '3호선', ('2', '04'): '4호선',
        ('2', 'BG'): '부산김해경전철', ('2', 'DH'): '동해',
        ('3', '01'): '1호선', ('3', '02'): '2호선', ('3', '03'): '3호선', ('3', 'DG'): '대경선',
        ('4', '01'): '1호선', ('5', '01'): '1호선'}
REGION_ID = {'2': ('MTRBS', 'MTRBGB'), '3': ('MTRDG',), '4': ('MTRGJ',), '5': ('MTRDJ',)}
OTHER_REGION = tuple(p for v in REGION_ID.values() for p in v)
tago = json.load(open(TAGO))['response']['body']['items']['item']

def region_ok(region, sid, rname):
    if region in REGION_ID:
        return sid.startswith(REGION_ID[region]) or (region == '2' and rname == '동해') or (region == '3' and rname == '대경선')
    return not sid.startswith(OTHER_REGION) and rname not in ('동해', '대경선')

def base(n):
    return re.sub(r'\(.*?\)', '', n).strip()

def tago_id(region, line, stop):
    rname = LINE.get((region, line))
    b = base(names[stop])
    cands = [x for x in tago if x['subwayRouteName'] == rname and region_ok(region, x['subwayStationId'], rname)]
    for want in (b, b + '역', b[:-1] if b.endswith('역') else None, b.replace('·', '.'), b.replace('.', '·')):
        if not want: continue
        hit = [x for x in cands if x['subwayStationName'] == want]
        if hit: return hit[0]['subwayStationId'], hit[0]['subwayStationName']
    return None, None

plan = []
for (region, line, d), ts in sorted(fam.items()):
    remaining = set(ts)
    refs = []
    tried = set()
    while remaining and len(refs) < 4:
        # 기준역은 열차가 «지나가는» 역(첫·끝 역 아님)으로 골라요. 종점은 TAGO 시간표가 비거나(까치산),
        # 다른 계통이 섞여요(성수지선 열차가 성수에서 출발). 같은 수면 종점으로 쓰이는 일이 적은 역을 먼저.
        inner = collections.Counter(s for t in remaining for s in set(ts[t][1:-1]) if s not in tried)
        ends = collections.Counter(s for t in ts for s in (ts[t][0], ts[t][-1]))
        if not inner: break
        top = max(inner.values())
        if top < max(5, 0.03 * len(ts)): break
        order = sorted((s for s, n in inner.items() if n >= 0.9 * top), key=lambda s: (-inner[s] // max(1, top // 20), ends[s], names[s]))
        s = next((x for x in order if tago_id(region, line, x)[0]), None)
        if s is None:
            print('  no tago', region, line, d, [names[x] for x in order[:3]]); break
        tried.add(s)
        tid, tname = tago_id(region, line, s)
        covered = {t for t in remaining if s in ts[t][:-1]}
        refs.append(dict(stop=s, name=names[s], tagoId=tid, tagoName=tname, covers=len(covered)))
        remaining -= covered
    cov = 1 - len(remaining) / len(ts)
    plan.append(dict(region=region, line=line, dir=d, lineName=LINE.get((region, line)), trips=len(ts), coverage=round(cov, 3), refs=refs))
    print(region, line, d, LINE.get((region, line)), len(ts), f'{cov:.0%}', [(r['name'], r['tagoId'], r['covers']) for r in refs])
json.dump(plan, open(OUT, 'w'), ensure_ascii=False, indent=1)
ids = sorted({r['tagoId'] for p in plan for r in p['refs']})
print('tago stations', len(ids))
