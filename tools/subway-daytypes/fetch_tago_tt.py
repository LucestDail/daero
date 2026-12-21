"""TAGO 지하철역별 시간표를 받아요. 키는 환경변수 TAGO_KEY(평문)에서 읽고 출력하지 않아요."""
import json, os, sys, time, urllib.parse, urllib.request
ids = json.load(open(sys.argv[1]))
key = urllib.parse.quote(os.environ['TAGO_KEY'], safe='')
out = {}
for sid in ids:
    out[sid] = {}
    for day in ('01', '02', '03'):
        for ud in ('U', 'D'):
            url = ('https://apis.data.go.kr/1613000/SubwayInfo/GetSubwaySttnAcctoSchdulList?serviceKey=' + key +
                   f'&subwayStationId={urllib.parse.quote(sid)}&dailyTypeCode={day}&upDownTypeCode={ud}&_type=json&numOfRows=1000&pageNo=1')
            items, err = [], None
            for a in range(3):
                try:
                    with urllib.request.urlopen(url, timeout=20) as r:
                        j = json.loads(r.read().decode('utf-8'))
                    b = j['response']['body']
                    it = (b.get('items') or {}) if isinstance(b.get('items'), dict) else {}
                    items = it.get('item') or []
                    if isinstance(items, dict): items = [items]
                    err = None
                    break
                except Exception as e:
                    err = str(e)[:120]; time.sleep(2)
            out[sid][f'{day}{ud}'] = items
            if err: out[sid][f'{day}{ud}_err'] = err
            time.sleep(0.25)
    print(sid, {k: len(v) for k, v in out[sid].items() if not k.endswith('_err')}, flush=True)
json.dump(out, open(sys.argv[2], 'w'), ensure_ascii=False)
