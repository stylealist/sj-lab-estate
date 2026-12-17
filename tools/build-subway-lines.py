# -*- coding: utf-8 -*-
"""
수도권 전철 선로 자료 만들기(2026-12-17) — src/main/resources/transit/subway-lines.json

OpenStreetMap(Overpass)에서 수도권 전철 노선(relation)과 선로(way)를 받아, 노선마다 선로 조각을
모으고 단순하게(4m) 줄인다. 선로가 만나는 점(갈라지는 곳 · 이어지는 곳)은 지우지 않는다.
서버(TransitShapes)는 이 자료로 두 역 사이를 선로를 따라 잇는다.

  python tools/build-subway-lines.py      # 저장소 맨 위에서 실행, 1~3분

자료 출처: © OpenStreetMap contributors, ODbL 1.0. 새 노선이 열리면 다시 만든다.
"""
import collections, json, math, re, sys, urllib.parse, urllib.request

OVERPASS = 'https://overpass-api.de/api/interpreter'
BBOX = '36.85,126.3,38.3,127.9'
OUT = 'src/main/resources/transit/subway-lines.json'


def overpass(query):
    req = urllib.request.Request(OVERPASS, data=urllib.parse.urlencode({'data': query}).encode(),
                                 headers={'User-Agent': 'transit-shape-builder/1.0'})
    return json.loads(urllib.request.urlopen(req, timeout=400).read())

def line_key(t):
    name = t.get('name') or ''
    head = name.split(':')[0].strip()
    if not head or '경부고속' in head or '자기부상' in head or '월미' in head or '셔틀트레인' in head or '서화성' in head:
        return None
    net = t.get('network') or ''
    if net in ('KTX', '코레일', 'SRT') or any(x in head for x in ('KTX', 'ITX', '무궁화', '새마을', 'Kaesong', 'Pyongyang', 'Sinuiju')):
        return None
    m = re.match(r'인천 도시철도 (\d)호선', head)
    if m: return '인천' + m.group(1) + '호선'
    if head.startswith('인천국제공항철도'): return '공항철도'
    head = re.sub(r'^(수도권 전철|서울 지하철|서울 경전철|수도권 광역급행철도)\s*', '', head)
    head = re.sub(r'\s*(급행|셔틀|특급|경인·경원 계통)$', '', head).strip()
    head = re.sub(r'^2호선 .*지선$', '2호선', head)
    if head == 'A선': return 'GTX-A'
    return head

tags = overpass('[out:json][timeout:240];relation["route"~"^(subway|light_rail|monorail|train)$"](%s);out tags;' % BBOX)
groups = collections.defaultdict(list)
for el in tags['elements']:
    k = line_key(el.get('tags', {}))
    if k:
        groups[k].append(el['id'])
ids = sorted({i for v in groups.values() for i in v})
geom = overpass('[out:json][timeout:300];relation(id:%s);out body;way(r);out geom;' % ','.join(map(str, ids)))
rels = {e['id']: e for e in geom['elements'] if e['type'] == 'relation'}
ways = {e['id']: e for e in geom['elements'] if e['type'] == 'way'}
TRACK = {'rail', 'subway', 'light_rail', 'monorail', 'narrow_gauge', 'construction', 'preserved'}
ALIASES = {
    '수인·분당선': ['분당선', '수인선', '수인분당선', '수인·분당선'],
    '경의·중앙선': ['경의선', '중앙선', '경의중앙선', '경의·중앙선'],
    '공항철도': ['공항철도', '인천국제공항철도', 'AREX'],
    '용인 경전철': ['에버라인', '용인경전철', '용인에버라인'],
    '김포 골드라인': ['김포골드라인', '김포도시철도'],
    '우이신설선': ['우이신설선', '우이신설경전철'],
    '신림선': ['신림선', '신림경전철'],
    '의정부경전철': ['의정부경전철', '의정부선'],
    'GTX-A': ['GTX-A', 'GTXA', 'A선'],
    '인천1호선': ['인천1호선', '인천지하철1호선', '인천도시철도1호선'],
    '인천2호선': ['인천2호선', '인천지하철2호선', '인천도시철도2호선'],
}
def key(lon, lat): return (round(lon, 6), round(lat, 6))
def meters(a, b):
    x = (b[0] - a[0]) * 88200; y = (b[1] - a[1]) * 111000
    return math.hypot(x, y)
def dp(points, tol):
    if len(points) < 3: return points
    a, b = points[0], points[-1]
    ax, ay = a[0] * 88200, a[1] * 111000; bx, by = b[0] * 88200, b[1] * 111000
    dx, dy = bx - ax, by - ay; L = dx * dx + dy * dy
    best, idx = -1, 0
    for i in range(1, len(points) - 1):
        px, py = points[i][0] * 88200, points[i][1] * 111000
        t = 0 if L == 0 else max(0, min(1, ((px - ax) * dx + (py - ay) * dy) / L))
        d = math.hypot(px - (ax + t * dx), py - (ay + t * dy))
        if d > best: best, idx = d, i
    if best <= tol: return [a, b]
    return dp(points[:idx + 1], tol)[:-1] + dp(points[idx:], tol)
out = []
total_pts = 0
for line, rids in sorted(groups.items()):
    wids = []
    for rid in rids:
        for m in rels[rid].get('members', []):
            if m['type'] == 'way' and m['ref'] in ways and m['ref'] not in wids:
                w = ways[m['ref']]; t = w.get('tags', {})
                if t.get('railway') in TRACK and 'geometry' in w:
                    wids.append(m['ref'])
    count = collections.Counter()
    for wid in wids:
        pts = [key(p['lon'], p['lat']) for p in ways[wid]['geometry']]
        for p in set(pts): count[p] += 1
        count[pts[0]] += 5; count[pts[-1]] += 5
    line_ways = []
    for wid in wids:
        pts = [key(p['lon'], p['lat']) for p in ways[wid]['geometry']]
        keep = [i for i, p in enumerate(pts) if count[p] > 1 or i in (0, len(pts) - 1)]
        simp = []
        for a, b in zip(keep, keep[1:]):
            seg = dp(pts[a:b + 1], 4.0)
            simp.extend(seg if not simp else seg[1:])
        if len(simp) >= 2: line_ways.append(simp)
    # 연결 요소 수
    parent = {}
    def find(x):
        while parent.setdefault(x, x) != x:
            parent[x] = parent[parent[x]]; x = parent[x]
        return x
    for w in line_ways:
        for a, b in zip(w, w[1:]): parent[find(a)] = find(b)
    comps = len({find(p) for w in line_ways for p in w})
    pts_n = sum(len(w) for w in line_ways); total_pts += pts_n
    print(f'{line}: 선로 {len(line_ways)}조각 · 점 {pts_n} · 끊긴 덩어리 {comps}')
    out.append({'line': line, 'aliases': ALIASES.get(line, [line]),
                'ways': [[c for p in w for c in p] for w in line_ways]})
res = {'source': 'OpenStreetMap', 'license': 'ODbL 1.0 — © OpenStreetMap contributors',
       'built': __import__('datetime').date.today().isoformat(), 'lines': out}
s = json.dumps(res, ensure_ascii=False, separators=(',', ':'))
open(OUT, 'w', encoding='utf-8').write(s)
print('점 합계', total_pts, '크기', len(s.encode()))
