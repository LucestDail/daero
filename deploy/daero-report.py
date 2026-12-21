#!/usr/bin/env python3
# daero 상태 보고서 — 살아 있는지, 서버 여유, 지난 N시간 API 사용량과 누가 쓰는지를 한 화면에.
# 맥에서 실행하면 밖에서 HTTPS·경로탐색을 재고, 서버에는 SSH로 이 파일을 넘겨 수집만 시킨다.
# 서버에 아무것도 설치·저장하지 않고 알림도 보내지 않는다(필요할 때 사람이 돌리는 점검용).
#
#   python3 deploy/daero-report.py              # 지난 24시간
#   python3 deploy/daero-report.py --hours 72   # 지난 72시간(nginx 로그는 14일 보관)
#
# 종료 코드: 0 정상 · 1 주의 · 2 문제 → 나중에 타이머·알림에 그대로 물릴 수 있다.
# 설정(환경변수): DAERO_URL · DAERO_SSH(user@host) · DAERO_SSH_KEY
import glob
import argparse
import gzip
import json
import os
import re
import shutil
import subprocess
import sys
import time
import unicodedata
import urllib.error
import urllib.request
from collections import Counter
from datetime import datetime, timedelta, timezone
from urllib.parse import urlparse

URL = os.environ.get("DAERO_URL", "https://daero.duckdns.org")
SSH_HOST = os.environ.get("DAERO_SSH", "ubuntu@43.203.124.186")
SSH_KEY = os.path.expanduser(os.environ.get("DAERO_SSH_KEY", "~/DevWorkSpace/ssh/daero.pem"))
UA = "daero-report/1.0"  # 탐침 요청은 이 UA로 보내고 사용량 집계에서 뺀다
KST = timezone(timedelta(hours=9))

SERVER_HOME = "/home/ubuntu/daero"
NGINX_LOG_DIR = "/var/log/nginx"
# 탐침: 서울역 → 종로3가. 1호선 직행이 나와야 정상.
PROBE_ROUTE = "/api/plan/coords?fromLat=37.5547&fromLon=126.9706&toLat=37.5704&toLon=126.9921&time=09:00"

# 판정 기준
SLOW_ROUTE_SEC = 3.0          # 경로 탐침 전체 시간
CERT_WARN_DAYS = 20           # certbot 은 만료 30일 전 갱신 → 20일 남았으면 갱신이 멈춘 것
CERT_FAIL_DAYS = 7
MEM_AVAIL_WARN_MB = 200
DISK_WARN_PCT, DISK_FAIL_PCT = 85, 95
BACKUP_WARN_DAYS = 8          # 주간 크론(일 04:00 UTC)
REALTIME_FAIL_MIN, REALTIME_FAIL_RATIO = 20, 0.5  # TAGO 시간초과는 12월 하루 22~360건(경로 요청이 늘며 같이 늘어요)

ENDPOINTS = [  # (접두어, 이름) — 긴 접두어 먼저
    ("/api/plan/coords", "경로"), ("/api/plan/search", "검색"), ("/api/plan/near", "주변"),
    ("/api/plan", "정류장 경로"), ("/api/realtime", "실시간"), ("/api/gtfs", "상태"),
]
LOG_LINE = re.compile(r'^(\S+) \S+ \S+ \[([^\]]+)\] "([^"]*)" (\d{3}) \S+ "([^"]*)" "([^"]*)"')


# ── 서버에서 수집 ─────────────────────────────────────────────

def sh(*args, timeout=30):
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=timeout).stdout.strip()
    except Exception:
        return ""


def endpoint_name(path):
    for prefix, name in ENDPOINTS:
        if path == prefix or path.startswith(prefix + "/"):
            return name
    return "기타"


def client_group(ua, referer, own_host):
    """요청을 보낸 쪽을 UA·Referer로 묶는다. 앱 WebView는 Referer가 비어 있어 daero 웹 화면과 갈린다."""
    if own_host and own_host in referer:
        return "daero 웹 화면"
    u = ua.lower()
    if ua.startswith("JARVIS-Transit"):
        return "JARVIS(내 도구)"
    if any(k in u for k in ("bot", "spider", "crawl", "headless", "scan")):
        return "봇"
    if any(k in u for k in ("powershell", "python", "curl/", "wget/", "go-http-client", "axios/", "node-fetch", "java/")):
        return "스크립트·기타"  # PowerShell 은 UA 가 Mozilla/5.0 으로 시작해 브라우저보다 먼저 거른다
    if "okhttp" in u or "dalvik" in u:
        return "안드로이드 앱(네이티브)"
    if "android" in u and "; wv)" in u:
        return "안드로이드 앱(WebView)"
    if ("iphone" in u or "ipad" in u) and "safari/" not in u:
        return "iOS 앱(WebView)"
    if u.startswith("mozilla/"):
        return "웹 브라우저(외부)"
    if ua in ("", "-"):
        return "알 수 없음"
    return "스크립트·기타"


def log_files():
    files = []
    for i in range(0, 15):
        name = "access.log" if i == 0 else f"access.log.{i}" if i == 1 else f"access.log.{i}.gz"
        path = os.path.join(NGINX_LOG_DIR, name)
        if os.path.exists(path):
            files.append(path)
    return files  # 새 것 → 옛 것


def scan_access_logs(cutoff, own_host):
    total = 0
    by_endpoint, by_status, per_minute, ip_count = Counter(), Counter(), Counter(), Counter()
    groups, ip_group, limited_ips, sites = {}, {}, Counter(), Counter()
    web_views = unknown_api = 0
    oldest = None
    for path in log_files():
        opener = gzip.open if path.endswith(".gz") else open
        newest_in_file = 0
        with opener(path, "rt", encoding="utf-8", errors="replace") as f:
            for line in f:
                m = LOG_LINE.match(line)
                if not m:
                    continue
                ip, ts_raw, request, status, referer, ua = m.groups()
                try:
                    ts = datetime.strptime(ts_raw, "%d/%b/%Y:%H:%M:%S %z").timestamp()
                except ValueError:
                    continue
                newest_in_file = max(newest_in_file, ts)
                oldest = ts if oldest is None else min(oldest, ts)
                # 내 감시(daero-report 탐침, 홈랩 oshtop 1분 점검)는 사용량에서 빼요(2026-12-21: 7일 «상태» 14,754건이 거의 oshtop 이었어요)
                if ts < cutoff or ua.startswith("daero-report") or ua.startswith("oshtop"):
                    continue
                parts = request.split(" ")
                req_path = parts[1].split("?", 1)[0] if len(parts) >= 2 else ""
                group = client_group(ua, referer, own_host)
                if req_path == "/" and status == "200" and group != "봇":
                    web_views += 1
                if not req_path.startswith("/api/"):
                    continue
                endpoint = endpoint_name(req_path)
                if endpoint == "기타":  # /api/.env·/api/mcp 같은 없는 주소 — 스캐너라 사용량·오류에서 뺀다
                    unknown_api += 1
                    continue
                total += 1
                by_endpoint[endpoint] += 1
                site = urlparse(referer).hostname if referer.startswith("http") else None
                if site and site != own_host:
                    sites[site] += 1
                by_status[status] += 1
                per_minute[datetime.fromtimestamp(ts, KST).strftime("%m-%d %H:%M")] += 1
                ip_count[ip] += 1
                ip_group.setdefault(ip, group)
                g = groups.setdefault(group, [0, set()])
                g[0] += 1
                g[1].add(ip)
                if status == "429":
                    limited_ips[ip] += 1
        if newest_in_file and newest_in_file < cutoff:
            break  # 더 옛 파일은 볼 필요 없음
    peak = per_minute.most_common(1)
    return {
        "total": total,
        "by_endpoint": dict(by_endpoint),
        "by_status": dict(by_status),
        "peak_minute": list(peak[0]) if peak else None,
        "groups": {k: [v[0], len(v[1])] for k, v in groups.items()},
        "top_ips": [[ip, n, ip_group[ip]] for ip, n in ip_count.most_common(5)],
        "limited_ips": limited_ips.most_common(3),
        "sites": sites.most_common(5),
        "unknown_api": unknown_api,
        "web_views": web_views,
        "oldest_log": oldest,
    }


def cert_days(host):
    out = subprocess.run(
        f"echo | openssl s_client -connect 127.0.0.1:443 -servername {host} 2>/dev/null"
        " | openssl x509 -noout -enddate", shell=True, capture_output=True, text=True, timeout=20).stdout
    m = re.search(r"notAfter=(.+)", out)
    if not m:
        return None
    end = datetime.strptime(" ".join(m.group(1).split()), "%b %d %H:%M:%S %Y %Z").replace(tzinfo=timezone.utc)
    return end.timestamp()


def collect(hours):
    now = time.time()
    cutoff = now - hours * 3600
    host = urlparse(URL).hostname or ""
    out = {"now": now, "hours": hours}

    out["units"] = {u: sh("systemctl", "is-active", u)
                    for u in ("daero", "nginx", "daero-watchdog.timer", "certbot.timer")}
    show = dict(line.split("=", 1) for line in sh(
        "systemctl", "show", "daero", "--timestamp=unix",
        "-p", "ActiveEnterTimestamp", "-p", "NRestarts", "-p", "MainPID").splitlines() if "=" in line)
    out["active_since"] = float(show.get("ActiveEnterTimestamp", "@0").lstrip("@") or 0)
    out["n_restarts"] = int(show.get("NRestarts", "0") or 0)

    since = f"@{int(cutoff)}"
    out["watchdog_restarts"] = sh("journalctl", "-t", "daero-watchdog", "--since", since,
                                  "-q", "--no-pager", "-o", "cat").count("FAILED")
    app_log = sh("journalctl", "-u", "daero", "--since", since, "-q", "--no-pager", "-o", "cat", timeout=60)
    out["tago_fail"] = app_log.count("[tago] 도착조회 실패")
    out["seoul_fail"] = app_log.count("[seoul-bus] 도착조회 실패")

    meminfo = {}
    with open("/proc/meminfo") as f:
        for line in f:
            k, v = line.split(":", 1)
            meminfo[k] = int(v.split()[0])  # kB
    out["mem"] = {"total": meminfo["MemTotal"], "avail": meminfo["MemAvailable"],
                  "swap_used": meminfo["SwapTotal"] - meminfo["SwapFree"]}
    proc = {}
    pid = show.get("MainPID", "0")
    if pid not in ("", "0"):
        try:
            with open(f"/proc/{pid}/status") as f:
                for line in f:
                    if line.startswith(("VmRSS:", "VmSwap:")):
                        k, v = line.split(":", 1)
                        proc[k] = int(v.split()[0])
        except OSError:
            pass
    out["proc"] = proc
    out["load"] = os.getloadavg()[0]
    out["cpus"] = os.cpu_count()
    du = shutil.disk_usage("/")
    out["disk"] = {"used_pct": du.used * 100 / du.total, "free_gb": du.free / 1e9}

    out["cert_end"] = cert_days(host)
    backup_log = os.path.join(SERVER_HOME, "backup", "backup.log")
    out["backup_last"] = None
    if os.path.exists(backup_log):
        with open(backup_log, encoding="utf-8", errors="replace") as f:
            stamps = re.findall(r"\[backup\] (\d{8}-\d{6})", f.read())
        if stamps:
            out["backup_last"] = datetime.strptime(stamps[-1], "%Y%m%d-%H%M%S").replace(tzinfo=timezone.utc).timestamp()
    # 백업은 «돌았다»만이 아니라 최신 사본이 언제 것인지 봐요(12-20 평가: 새 사본이 바로 지워지던 문제)
    out["backup_newest"] = None
    for f in glob.glob(os.path.join(SERVER_HOME, "backup", "timetable.*.bak")):
        m = re.search(r"timetable\.(\d{8}-\d{6})\.bak$", f)
        if m:
            t = datetime.strptime(m.group(1), "%Y%m%d-%H%M%S").replace(tzinfo=timezone.utc).timestamp()
            out["backup_newest"] = max(out["backup_newest"] or 0, t)
    snap = os.path.join(SERVER_HOME, "data", "timetable.bin")
    out["snapshot_mtime"] = os.path.getmtime(snap) if os.path.exists(snap) else None

    out["self_probe"] = probe("/api/gtfs/stats", timeout=10)
    out["access"] = scan_access_logs(cutoff, host)
    return out


# ── 탐침(맥·서버 공용) ────────────────────────────────────────

def probe(path, timeout=15):
    req = urllib.request.Request(URL + path, headers={"User-Agent": UA})
    start = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            body = json.loads(r.read())
            return {"status": r.status, "sec": time.monotonic() - start, "body": body}
    except urllib.error.HTTPError as e:
        return {"status": e.code, "sec": time.monotonic() - start, "error": f"HTTP {e.code}"}
    except Exception as e:  # 연결 실패·TLS·JSON 오류
        return {"status": None, "sec": time.monotonic() - start, "error": str(e)[:120]}


def collect_remote(hours):
    if os.path.isdir(os.path.join(SERVER_HOME, "data")):  # 서버에서 직접 돌린 경우
        return collect(hours), None
    cmd = ["ssh", "-i", SSH_KEY, "-o", "BatchMode=yes", "-o", "ConnectTimeout=10",
           SSH_HOST, "python3", "-", "--collect", "--hours", str(hours)]
    try:
        with open(__file__, "rb") as src:
            r = subprocess.run(cmd, stdin=src, capture_output=True, timeout=180)
    except Exception as e:
        return None, str(e)[:120]
    if r.returncode != 0:
        return None, (r.stderr.decode(errors="replace").strip().splitlines() or ["ssh 실패"])[-1][:160]
    try:
        return json.loads(r.stdout), None
    except ValueError:
        return None, "서버 응답을 읽지 못했어요"


# ── 판정과 출력 ──────────────────────────────────────────────

def width(s):
    return sum(2 if unicodedata.east_asian_width(c) in "WF" else 1 for c in s)


def row(label, value, indent=2, col=16):
    print(" " * indent + label + " " * max(1, col - width(label)) + value)


def kst(ts, fmt="%m-%d %H:%M"):
    return datetime.fromtimestamp(ts, KST).strftime(fmt)


def mb(kb):
    return f"{kb / 1024 / 1024:.1f}GB" if kb >= 1024 * 1024 else f"{kb / 1024:.0f}MB"


def judge(ext, route, rem, rem_err):
    fail, warn = [], []
    ext_ok = ext["status"] == 200
    self_ok = bool(rem) and rem["self_probe"]["status"] == 200
    if not ext_ok and not self_ok:
        fail.append("daero에 닿지 않아요")
    elif not ext_ok:
        warn.append("이 맥에서는 안 열려요. 서버 안에서는 정상이라 이 맥의 네트워크 문제일 수 있어요")
    stats = ext.get("body") or (rem["self_probe"].get("body") if rem else None) or {}
    if (ext_ok or self_ok) and stats.get("loaded") is False:
        fail.append("시각표를 불러오지 못했어요")
    if ext_ok:
        if route["status"] != 200 or not (route.get("body") or {}).get("found"):
            fail.append("경로 탐색이 결과를 내지 못해요")
        elif route["sec"] > SLOW_ROUTE_SEC:
            warn.append(f"경로 탐색이 느려요({route['sec']:.1f}초)")

    if rem is None:
        warn.append(f"서버에 접속하지 못해 안쪽은 못 봤어요({rem_err})")
        return fail, warn
    units = rem["units"]
    for unit, name in (("daero", "daero 서비스"), ("nginx", "nginx")):
        if units[unit] != "active":
            fail.append(f"{name}가 꺼져 있어요({units[unit]})")
    for unit, name in (("daero-watchdog.timer", "워치독 타이머"), ("certbot.timer", "인증서 갱신 타이머")):
        if units[unit] != "active":
            warn.append(f"{name}가 꺼져 있어요")
    if rem["watchdog_restarts"]:
        warn.append(f"워치독이 daero를 {rem['watchdog_restarts']}번 다시 띄웠어요")
    if rem["cert_end"]:
        days = (rem["cert_end"] - rem["now"]) / 86400
        if days < CERT_FAIL_DAYS:
            fail.append(f"인증서가 {days:.0f}일 뒤 만료돼요")
        elif days < CERT_WARN_DAYS:
            warn.append(f"인증서가 {days:.0f}일 남았어요. 자동 갱신이 멈췄을 수 있어요")
    else:
        warn.append("인증서 만료일을 읽지 못했어요")
    if rem["mem"]["avail"] / 1024 < MEM_AVAIL_WARN_MB:
        warn.append(f"메모리 여유가 {rem['mem']['avail'] // 1024}MB뿐이에요")
    disk = rem["disk"]["used_pct"]
    if disk >= DISK_FAIL_PCT:
        fail.append(f"디스크가 {disk:.0f}% 찼어요")
    elif disk >= DISK_WARN_PCT:
        warn.append(f"디스크가 {disk:.0f}% 찼어요")
    if rem["backup_last"] is None:
        warn.append("백업 기록을 찾지 못했어요")
    elif (rem["now"] - rem["backup_last"]) / 86400 > BACKUP_WARN_DAYS:
        warn.append(f"주간 백업이 {(rem['now'] - rem['backup_last']) / 86400:.0f}일째 돌지 않았어요")
    if rem.get("backup_newest") is None:
        warn.append("시각표 백업 사본이 없어요")
    elif (rem["now"] - rem["backup_newest"]) / 86400 > BACKUP_WARN_DAYS:
        warn.append(f"가장 새 시각표 백업 사본이 {(rem['now'] - rem['backup_newest']) / 86400:.0f}일 전 것이에요")

    acc = rem["access"]
    st = acc["by_status"]
    n5xx = sum(n for s, n in st.items() if s.startswith("5") and s != "503")
    if n5xx:
        warn.append(f"API 오류(5xx)가 {n5xx}건 있었어요")
    if st.get("503"):
        warn.append(f"경로 탐색이 몰려 {st['503']}번 거절했어요(503)")
    if st.get("429"):
        warn.append(f"호출 한도에 {st['429']}번 걸렸어요(429)")
    realtime = acc["by_endpoint"].get("실시간", 0)
    if rem["tago_fail"] >= REALTIME_FAIL_MIN and rem["tago_fail"] >= REALTIME_FAIL_RATIO * max(1, realtime):
        warn.append(f"실시간 조회 실패가 많아요(TAGO {rem['tago_fail']}건)")
    return fail, warn


def render(hours, ext, route, rem, rem_err):
    fail, warn = judge(ext, route, rem, rem_err)
    print(f"daero 상태 · {kst(time.time())} KST · 지난 {hours}시간")
    if fail:
        print(f"판정  문제 {len(fail)}건" + (f" · 주의 {len(warn)}건" if warn else ""))
    elif warn:
        print(f"판정  주의 {len(warn)}건")
    else:
        print("판정  정상")
    for msg in fail:
        print(f"  ✕ {msg}")
    for msg in warn:
        print(f"  · {msg}")

    print("\n살아 있나")
    row("밖에서 연결", f"{ext['status']} · {ext['sec']:.2f}초" if ext["status"] else f"실패 · {ext['error']}")
    rb = route.get("body") or {}
    if route["status"] == 200 and rb.get("found"):
        lines = " → ".join(leg.get("route", "도보") for leg in rb.get("legs", []) if leg.get("mode") != "WALK")
        row("경로 탐색", f"찾음 · 서울역→종로3가 {rb.get('durationMin')}분({lines}) · 엔진 {rb.get('queryMs')}ms · 전체 {route['sec']:.2f}초")
    elif route["status"] is not None or ext["status"]:
        row("경로 탐색", f"실패 · {route.get('error') or '결과 없음'}")
    if rem:
        sp = rem["self_probe"]
        row("서버 안 연결", f"{sp['status']} · {sp['sec']:.2f}초" if sp["status"] else f"실패 · {sp['error']}")
        state = {"active": "켜짐", "inactive": "꺼짐", "failed": "실패"}.get(rem["units"]["daero"], rem["units"]["daero"])
        since = kst(rem["active_since"]) + "부터" if rem["active_since"] else "-"
        row("서비스", f"daero {state} · {since} · 워치독 재시작 {rem['watchdog_restarts']}회")
        if rem["cert_end"]:
            row("인증서", f"{(rem['cert_end'] - rem['now']) / 86400:.0f}일 남음({kst(rem['cert_end'], '%Y-%m-%d')})")

        print("\n서버")
        m = rem["mem"]
        row("메모리", f"여유 {mb(m['avail'])} / {mb(m['total'])} · 스왑 사용 {mb(m['swap_used'])}")
        p = rem["proc"]
        if p:
            row("daero 프로세스", f"{mb(p.get('VmRSS', 0))} · 스왑 {mb(p.get('VmSwap', 0))}")
        row("부하", f"{rem['load']:.2f} ({rem['cpus']}코어)")
        row("디스크", f"{rem['disk']['used_pct']:.0f}% 사용 · 여유 {rem['disk']['free_gb']:.0f}GB")
        row("백업", (kst(rem["backup_last"]) + " 실행" if rem["backup_last"] else "기록 없음")
            + (" · 최신 사본 " + kst(rem["backup_newest"]) if rem.get("backup_newest") else " · 사본 없음"))
        if rem["snapshot_mtime"]:
            row("시각표 스냅샷", kst(rem["snapshot_mtime"], "%Y-%m-%d") + " 빌드")

        acc = rem["access"]
        print(f"\nAPI 사용 (지난 {hours}시간)")
        if acc["oldest_log"] and acc["oldest_log"] > rem["now"] - hours * 3600 + 3600:
            row("주의", f"로그가 {kst(acc['oldest_log'])}부터만 있어요")
        peak = f" · 분당 최대 {acc['peak_minute'][1]}건({acc['peak_minute'][0]})" if acc["peak_minute"] else ""
        row("요청", f"{acc['total']:,}건{peak}")
        eps = sorted(acc["by_endpoint"].items(), key=lambda kv: -kv[1])
        row("엔드포인트", " · ".join(f"{k} {v:,}" for k, v in eps) or "-")
        st = acc["by_status"]
        ok = sum(n for s, n in st.items() if s.startswith("2"))
        bad4 = sum(n for s, n in st.items() if s.startswith("4") and s != "429")
        n5xx = sum(n for s, n in st.items() if s.startswith("5") and s != "503")
        row("응답", f"성공 {ok:,} · 잘못된 요청 {bad4} · 한도 429 {st.get('429', 0)} · 혼잡 503 {st.get('503', 0)} · 오류 5xx {n5xx}")
        if acc["limited_ips"]:
            row("한도 걸린 IP", " · ".join(f"{ip} {n}건" for ip, n in acc["limited_ips"]))
        row("실시간 실패", f"TAGO {rem['tago_fail']} · 서울 {rem['seoul_fail']}")
        row("웹 화면 열람", f"{acc['web_views']:,}회")
        row("없는 API 주소", f"{acc['unknown_api']}건(스캐너, 위 집계에서 뺌)")

        print("\n누가 쓰나 (API 요청 기준)")
        for name, (n, ips) in sorted(acc["groups"].items(), key=lambda kv: -kv[1][0]):
            row(name, f"{n:,}건 · IP {ips}곳", col=26)
        if acc["sites"]:
            print("  부르는 사이트(Referer)")
            for site, n in acc["sites"]:
                row(site, f"{n:,}건", indent=4, col=44)
        if acc["top_ips"]:
            print("  많이 부른 IP")
            for ip, n, group in acc["top_ips"]:
                row(ip, f"{n:,}건 · {group}", indent=4, col=18)
    return 2 if fail else 1 if warn else 0


def main():
    ap = argparse.ArgumentParser(description="daero 상태 보고서")
    ap.add_argument("--hours", type=int, default=24, help="집계 기간(시간, 기본 24)")
    ap.add_argument("--collect", action="store_true", help=argparse.SUPPRESS)  # 서버 쪽 수집(JSON 출력)
    args = ap.parse_args()
    hours = max(1, min(args.hours, 14 * 24))
    if args.collect:
        json.dump(collect(hours), sys.stdout, ensure_ascii=False)
        return 0
    ext = probe("/api/gtfs/stats")
    route = probe(PROBE_ROUTE, timeout=30) if ext["status"] == 200 else {"status": None, "sec": 0, "error": "연결 실패로 건너뜀"}
    rem, rem_err = collect_remote(hours)
    return render(hours, ext, route, rem, rem_err)


if __name__ == "__main__":
    sys.exit(main())
