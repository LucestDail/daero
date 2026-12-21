"""지역별 노선의 평일·토·일 배차를 받아요(디지털융합플랫폼 게이트웨이, 계정 키는 secrets 파일에서 읽고 출력하지 않아요).
경기: 노선정보항목(v2) 노선마다 · 대전: 전체 노선 기본정보 · 부산: BIMS 노선정보 전체 · 창원·청주·계룡: TAGO 노선정보항목 노선마다.
이어 받기: 결과 파일이 있으면 받은 노선은 건너뛰어요."""
import json, os, re, sys, time, urllib.parse, urllib.request
HOST = 'https://api.koreaconnect.kr'
KEY = next(l.split('=', 1)[1].strip() for l in open(os.path.expanduser('~/.config/myapi/secrets.properties')) if l.startswith('KOREACONNECT_API_KEY='))
GG = '/01/1/2603101713597416530PDP/LOGIS/6410000/busrouteservice/v2/getBusRouteInfoItemv2'
DJ = '/01/1/2603101713597416530PDP/LOGIS/6300000/busRouteInfo/getRouteInfoAll'
BS = '/01/1/2603101713597416530PDP/LOGIS/6260000/BusanBIMS/busInfo'
TG = '/01/1/2603101713597416530PDP/LOGIS/1613000/BusRouteInfoInqireService/getRouteInfoIem'
TAGO_CITY = {'CWB': '38010', 'CJB': '33010', 'GRB': '34070'}
ids = json.load(open(sys.argv[1])); out_path = sys.argv[2]
out = json.load(open(out_path)) if os.path.exists(out_path) else {}

def get(path, q):
    url = HOST + path + '?' + urllib.parse.urlencode(q)
    req = urllib.request.Request(url, headers={'api_user_key_id': KEY, 'User-Agent': 'daero-busalloc/1.0 (personal)'})
    for a in range(3):
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.read().decode('utf-8', 'replace')
        except Exception as e:
            err = str(e)[:80]; time.sleep(3 + 3 * a)
    return 'ERR ' + err

def save():
    json.dump(out, open(out_path + '.tmp', 'w'), ensure_ascii=False); os.replace(out_path + '.tmp', out_path)

if 'DJ' not in out:
    out['DJ'] = [get(DJ, {'reqPage': p}) for p in (1, 2, 3)]; save()
if 'BS' not in out:
    out['BS'] = get(BS, {}); save()
for pref, city in TAGO_CITY.items():
    for rid in ids.get(pref, []):
        k = 'T:' + rid
        if k in out: continue
        out[k] = get(TG, {'cityCode': city, 'routeId': rid, '_type': 'json'}); time.sleep(1.2)
    save()
n = 0
for rid in ids.get('GGB', []):
    k = 'G:' + rid
    if k in out and not out[k].startswith('ERR'): continue
    out[k] = get(GG, {'routeId': rid[3:], 'format': 'json'}); time.sleep(1.0)
    n += 1
    if n % 50 == 0: save(); print(n, flush=True)
save(); print('done', len(out), flush=True)
