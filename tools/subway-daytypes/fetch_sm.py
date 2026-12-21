"""서울교통공사 열차시간표(myapi 공통 통로) → TAGO 지하철역별 시간표와 같은 꼴. 2호선 지선용(TAGO 에 시간표가 없어요)."""
import json, sys, time, urllib.parse, urllib.request
B = 'http://127.0.0.1/myapi/api/v1/datago/call?path=/B553766/schedule/getTrainSch&dataType=JSON&tmprTmtblYn=N&numOfRows=400&pageNo=1'
out = {}
for st in sys.argv[2:]:
    d = out.setdefault('SM:' + st, {})
    for wk, day in (('평일', '01'), ('주말', '03')):
        for ud, k in (('내선', 'U'), ('외선', 'D')):
            q = '&' + urllib.parse.urlencode({'lineNm': '2호선', 'stnNm': st, 'wkndSe': wk, 'upbdnbSe': ud})
            items = None
            for a in range(4):
                try:
                    r = json.load(urllib.request.urlopen(B + q, timeout=30))
                    if r.get("ok") and (r["data"].get("items") or []): items = r["data"]["items"]; break
                except Exception: pass
                time.sleep(4)
            d[day + k] = [{'depTime': x['trainDptreTm'].replace(':', ''), 'arrTime': (x.get('trainArvlTm') or '').replace(':', ''),
                           'endSubwayStationNm': x.get('arvlStnNm'), 'brln': x.get('brlnNm'), 'trainNo': x.get('trainno')}
                          for x in (items or []) if x.get('stnNm') == st]
            if items is None: d[day + k + '_err'] = 'fetch failed'
            print(st, wk, ud, len(d[day + k]), flush=True)
            time.sleep(2.5)
json.dump(out, open(sys.argv[1], 'w'), ensure_ascii=False)
