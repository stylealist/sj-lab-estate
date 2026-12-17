# -*- coding: utf-8 -*-
"""
기차역 · 고속버스 터미널 목록과 위치를 만든다(2026-12-17, 먼 거리 대중교통 길찾기).

공공데이터포털 TAGO(열차정보 · 고속버스정보)는 시각표와 역 번호만 주고 **위치를 주지 않는다.**
그래서 주요 역 · 터미널을 손으로 고르고, 번호는 TAGO 에서, 위치는 카카오 장소 검색에서 받아
src/main/resources/transit/intercity-hubs.json 으로 남긴다. 서버는 이 파일만 읽는다.

  TAGO_KEY=<공공데이터포털 키> KAKAO_KEY=<카카오 REST 키> python tools/build-intercity-hubs.py

키는 환경변수로만 받고 화면에 찍지 않는다. 작은 역까지 다 넣지 않는 까닭: 가까운 역을 고를 때
열차가 거의 서지 않는 역이 뽑히면 시각표가 비어 길을 못 찾는다.
"""
import json
import os
import sys
import time
import urllib.parse
import urllib.request

BASE = "https://apis.data.go.kr/1613000"
OUT = os.path.join(os.path.dirname(__file__), "..", "src", "main", "resources", "transit", "intercity-hubs.json")

# TAGO 역 이름 → 카카오 검색어(괄호가 있는 이름만 따로 적는다)
TRAIN = [
    "서울", "용산", "영등포", "광명", "수원", "청량리", "상봉", "행신", "수서", "동탄",
    "천안아산", "천안", "오송", "조치원", "청주", "충주", "대전", "서대전", "계룡", "논산", "공주",
    "익산", "전주", "남원", "곡성", "구례구", "순천", "여천", "여수EXPO", "정읍", "광주송정", "광주",
    "나주", "목포", "김천구미", "김천", "구미", "동대구", "서대구", "대구", "경산", "경주",
    "울산", "태화강", "부산", "구포", "부전", "밀양", "진영", "창원중앙", "창원", "마산",
    "진주", "포항", "원주", "서원주", "만종", "횡성", "둔내", "평창", "진부", "강릉", "정동진",
    "묵호", "동해", "제천", "단양", "영주", "안동", "의성", "홍성", "대천", "온양온천", "군산",
    "오산", "평택", "춘천", "남춘천", "가평",
]
# 평택지제는 SRT 만 서서 TAGO(코레일)에 없다. 울산은 KTX 울산역(통도사)이다.
TRAIN_QUERY = {"울산": "울산역 KTX", "진부": "진부역 오대산", "춘천": "춘천역 경춘선",
               "여수EXPO": "여수엑스포역", "광주": "광주역 기차역", "청주": "청주역 기차역",
               "경주": "경주역 KTX", "대구": "대구역 기차역", "창원": "창원역 기차역"}

# (TAGO 터미널 이름, 번호, 카카오 검색어) — 같은 이름에 번호가 여럿인 곳은 대표 번호 하나만 쓴다
EXPRESS = [
    ("서울경부", "NAEK010", "서울고속버스터미널"), ("센트럴시티(서울)", "NAEK020", "센트럴시티터미널"),
    ("동서울", "NAEK030", "동서울종합터미널"), ("서울남부", "NAEK050", "서울남부터미널"),
    ("상봉", "NAEK040", "상봉터미널"), ("인천", "NAEK100", "인천종합버스터미널"),
    ("수원", "NAEK110", "수원종합버스터미널"), ("성남", "NAEK120", "성남종합버스터미널"),
    ("강릉", "NAEK200", "강릉시외고속버스터미널"), ("동해", "NAEK210", "동해시종합버스터미널"),
    ("속초", "NAEK230", "속초고속버스터미널"), ("원주", "NAEK240", "원주고속버스터미널"),
    ("춘천", "NAEK250", "춘천시외버스터미널"), ("대전복합", "NAEK300", "대전복합터미널"),
    ("유성복합", "NAEK360", "유성복합터미널"), ("천안", "NAEK310", "천안종합버스터미널"),
    ("공주", "NAEK320", "공주종합버스터미널"), ("세종터미널", "NAEK352", "세종고속시외버스터미널"),
    ("청주(고속)", "NAEK400", "청주고속버스터미널"), ("충주", "NAEK420", "충주공용버스터미널"),
    ("제천", "NAEK450", "제천고속버스터미널"), ("광주(유·스퀘어)", "NAEK500", "유스퀘어"),
    ("목포", "NAEK505", "목포종합버스터미널"), ("여수", "NAEK510", "여수종합버스터미널"),
    ("순천", "NAEK515", "순천종합버스터미널"), ("전주", "NAEK600", "전주고속버스터미널"),
    ("군산", "NAEK610", "군산고속버스터미널"), ("익산", "NAEK615", "익산고속버스터미널"),
    ("남원", "NAEK625", "남원공용버스터미널"), ("부산", "NAEK700", "부산종합버스터미널"),
    ("부산사상", "NAEK703", "부산서부시외버스터미널"), ("마산", "NAEK705", "마산고속버스터미널"),
    ("창원", "NAEK710", "창원종합버스터미널"), ("울산", "NAEK715", "울산고속버스터미널"),
    ("진주", "NAEK720", "진주고속버스터미널"), ("통영", "NAEK730", "통영종합버스터미널"),
    ("김해", "NAEK735", "김해여객터미널"), ("동대구", "NAEK800", "동대구복합환승센터"),
    ("서대구", "NAEK805", "서대구고속버스터미널"), ("구미", "NAEK810", "구미종합버스터미널"),
    ("경주", "NAEK815", "경주고속버스터미널"), ("김천", "NAEK820", "김천고속버스터미널"),
    ("포항", "NAEK830", "포항고속버스터미널"), ("안동", "NAEK840", "안동버스터미널"),
    ("영주", "NAEK835", "영주종합버스터미널"), ("상주", "NAEK825", "상주종합버스터미널"),
]


def get(url, headers=None):
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers=headers or {})
            with urllib.request.urlopen(req, timeout=25) as res:
                return json.loads(res.read().decode("utf-8"))
        except Exception as e:  # 키가 섞인 주소를 찍지 않는다
            if attempt == 2:
                raise RuntimeError(type(e).__name__)
            time.sleep(1)


def items(body):
    node = ((body.get("response") or {}).get("body") or {}).get("items") or {}
    item = node.get("item") if isinstance(node, dict) else None
    if item is None:
        return []
    return item if isinstance(item, list) else [item]


def kakao_place(query, key, want):
    url = "https://dapi.kakao.com/v2/local/search/keyword.json?size=5&query=" + urllib.parse.quote(query)
    docs = get(url, {"Authorization": "KakaoAK " + key}).get("documents") or []
    for doc in docs:
        if want in (doc.get("category_name") or ""):
            return doc
    return docs[0] if docs else None


def main():
    tago = os.environ.get("TAGO_KEY", "").strip()
    kakao = os.environ.get("KAKAO_KEY", "").strip()
    if not tago or not kakao:
        sys.exit("TAGO_KEY · KAKAO_KEY 환경변수가 필요합니다.")
    key = tago if "%" in tago else urllib.parse.quote(tago, safe="")
    stations = {}
    for city in items(get(f"{BASE}/TrainInfo/GetCtyCodeList?serviceKey={key}&_type=json")):
        url = f"{BASE}/TrainInfo/GetCtyAcctoTrainSttnList?serviceKey={key}&cityCode={city['citycode']}&numOfRows=500&pageNo=1&_type=json"
        for row in items(get(url)):
            stations.setdefault(row["nodename"], row["nodeid"])
    hubs, missing = [], []
    for name in TRAIN:
        node = stations.get(name)
        doc = kakao_place(TRAIN_QUERY.get(name, name + "역"), kakao, "기차역") if node else None
        if not node or not doc:
            missing.append(("train", name, "번호 없음" if not node else "위치 없음"))
            continue
        hubs.append({"mode": "train", "id": node, "name": name + "역", "lon": round(float(doc["x"]), 6),
                     "lat": round(float(doc["y"]), 6), "place": doc.get("place_name")})
    for name, terminal, query in EXPRESS:
        doc = kakao_place(query, kakao, "터미널")
        if not doc:
            missing.append(("express", name, "위치 없음"))
            continue
        hubs.append({"mode": "express", "id": terminal, "name": name + (" 터미널" if "터미널" not in name else ""),
                     "lon": round(float(doc["x"]), 6), "lat": round(float(doc["y"]), 6), "place": doc.get("place_name")})
    with open(OUT, "w", encoding="utf-8", newline="\n") as f:
        json.dump({"source": "공공데이터포털 TAGO 열차정보 · 고속버스정보(번호), 카카오 장소 검색(위치)",
                   "built": time.strftime("%Y-%m-%d"), "hubs": hubs}, f, ensure_ascii=False, indent=1)
    print(f"기차역 {sum(h['mode'] == 'train' for h in hubs)}곳 · 터미널 {sum(h['mode'] == 'express' for h in hubs)}곳")
    for hub in hubs:
        print(f"  {hub['mode']:7} {hub['name']:10} → {hub['place']}")
    for row in missing:
        print("  빠짐:", *row)


if __name__ == "__main__":
    main()
