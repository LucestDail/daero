"""기준역이 아닌 역에서 휴일 시각표가 실제(TAGO 휴일)와 얼마나 맞는지: 07~22시 매 분 «다음 열차까지 기다림» 오차."""
import csv, collections, json, sys, bisect
G, OV, VAL = sys.argv[1:4]
names = {r['stop_id']: r['stop_name'] for r in csv.DictReader(open(f'{G}/stops.txt', encoding='utf-8-sig'))}
def hms(s): h, m, x = s.split(':'); return int(h) * 3600 + int(m) * 60 + int(x)
def tsec(x):
    s = (x.get('depTime') or '').strip()
    if len(s) < 6: return None
    t = int(s[:2]) * 3600 + int(s[2:4]) * 60 + int(s[4:6]); return t + 86400 if t < 4 * 3600 else t
override = {r['trip_id']: r['service_id'] for r in csv.DictReader(open(f'{OV}/trip_service.txt'))}
base = collections.defaultdict(list)   # (stop, family) -> deps
hol = collections.defaultdict(list)
def fam(t):
    code = t.rsplit('_Ord', 1)[0].split('_', 2)[2]; _, r, l, vd = code.split('-')[:4]; return f'{r}-{l}-{vd[-1]}'
last = {}
rows = collections.defaultdict(list)
for r in csv.DictReader(open(f'{G}/rail_stop_times.txt', encoding='utf-8-sig')):
    if r['trip_id'].startswith('RR_ACC1_S-'): rows[r['trip_id']].append((int(r['stop_sequence']), r['stop_id'], hms(r['departure_time'])))
for t, st in rows.items():
    st.sort()
    for _, s, d in st[:-1]:
        base[(s, fam(t))].append(d)
        if override.get(t) != 'WK': hol[(s, fam(t))].append(d)
ov = collections.defaultdict(list)
tripsvc = {r['trip_id']: r['service_id'] for r in csv.DictReader(open(f'{OV}/trips.txt'))}
for r in csv.DictReader(open(f'{OV}/stop_times.txt')):
    ov[r['trip_id']].append((int(r['stop_sequence']), r['stop_id'], hms(r['departure_time'])))
for t, st in ov.items():
    if tripsvc[t] != 'HOL': continue
    st.sort()
    f = fam(t.rsplit('_HOL', 1)[0])
    for _, s, d in st[:-1]: hol[(s, f)].append(d)
def wait_err(model, truth):
    model, truth = sorted(model), sorted(truth)
    errs = []
    for m in range(7 * 3600, 22 * 3600, 60):
        a = bisect.bisect_left(model, m); b = bisect.bisect_left(truth, m)
        if a < len(model) and b < len(truth): errs.append(abs((model[a] - m) - (truth[b] - m)))
    return sum(errs) / len(errs) / 60 if errs else None
val = {}
for f in VAL.split(','): val.update(json.load(open(f)))
want = {'MTRS12239': '홍대입구(2호선)', 'MTRS14433': '사당(4호선)', 'MTRKR1P155': '수원', 'MTRS990915': '여의도(9호선)',
        'MTRDG10130': '반월당(대구1호선)', 'MTRBS20203': '해운대', 'MTRS152541': '왕십리(5호선)', 'MTRS182827': '모란(8호선)',
        'MTRS990922': '신반포', 'MTRS99928': '삼성중앙', 'MTRS172715': '노원(7호선)', 'MTRS172729': '건대입구(7호선)'}
for sid, nm in want.items():
    if sid not in val: continue
    stops = [s for s, n in names.items() if n == nm and s.startswith('RS_ACC1')]
    if not stops: stops = [s for s, n in names.items() if n.startswith(nm.split('(')[0]) and s.startswith('RS_ACC1')]
    for ud in ('U', 'D'):
        W = sorted(v for v in (tsec(x) for x in val[sid].get('01' + ud, [])) if v)
        H = sorted(v for v in (tsec(x) for x in val[sid].get('03' + ud, [])) if v)
        best = None
        for (s, f), deps in base.items():
            if s not in stops: continue
            e = wait_err(deps, W)
            if e is not None and (best is None or e < best[0]): best = (e, s, f)
        if not best or not H: continue
        e, s, f = best
        before, after = wait_err(base[(s, f)], H), wait_err(hol[(s, f)], H)
        print(f'{nm:14s} {ud} fam {f:8s} 평일 맞춤 {e:4.1f}분 | 휴일 열차 TAGO {len(H)} · 전 {len(base[(s,f)])} · 후 {len(hol[(s,f)])} | 기다림 오차 전 {before:4.1f}분 → 후 {after:4.1f}분')
