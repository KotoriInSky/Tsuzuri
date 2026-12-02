#!/usr/bin/env python3
"""
覆盖全球六大洲 65 个主要海外地铁城市（不含中国大陆）的精准小框 Overpass 全量拉取器：
- 单城小框查询（1~3 秒/城，不触发大洲级 bbox 超时）
- 严格校验 Overpass remark，绝不缓存超时空响应
- 2 并发双镜像轮询（overpass.openstreetmap.fr / overpass.osm.ch）+ 本地断点缓存
- 统一繁简、车次/直通后缀清洗与官方线路色精修
输出：app/src/main/assets/transit/overseas_metro.json
"""

from __future__ import annotations

import json
import math
import os
import re
import sys
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from typing import Dict, List, Optional, Tuple

OVERPASS_ENDPOINTS = [
    "https://overpass.openstreetmap.fr/api/interpreter",
]

CACHE_DIR = os.path.join("research", "osm_city_cache")
OUT_PATH = os.path.join("app", "src", "main", "assets", "transit", "overseas_metro.json")
HEX_RE = re.compile(r"^#[0-9A-Fa-f]{6}$")

ZH_LANGS = ["name:zh-Hans", "name:zh", "name:zh-Hant", "name", "name:en"]
JA_LANGS = ["name:zh-Hans", "name:zh", "name:ja", "name", "name:en"]
KO_LANGS = ["name:zh-Hans", "name:zh", "name:en", "name", "name:ko"]
EN_LANGS = ["name:en", "name"]
LOCAL_LANGS = ["name", "name:en"]

# (city_id, 中文名, [south, west, north, east], 站名语言优先级)
GLOBAL_CITIES: List[Tuple[str, str, List[float], List[str]]] = [
    # 港澳台
    ("hk", "香港", [22.15, 113.80, 22.56, 114.45], ZH_LANGS),
    ("taipei", "台北", [24.94, 121.35, 25.20, 121.67], ZH_LANGS),
    ("kaohsiung", "高雄", [22.54, 120.24, 22.80, 120.42], ZH_LANGS),
    ("taichung", "台中", [24.08, 120.58, 24.22, 120.76], ZH_LANGS),
    # 日本
    ("tokyo", "东京", [35.50, 139.55, 35.82, 139.95], JA_LANGS),
    ("yokohama", "横滨", [35.34, 139.46, 35.58, 139.70], JA_LANGS),
    ("osaka", "大阪", [34.55, 135.38, 34.80, 135.65], JA_LANGS),
    ("kyoto", "京都", [34.90, 135.68, 35.08, 135.84], JA_LANGS),
    ("kobe", "神户", [34.62, 135.02, 34.74, 135.28], JA_LANGS),
    ("nagoya", "名古屋", [35.06, 136.82, 35.26, 137.05], JA_LANGS),
    ("fukuoka", "福冈", [33.54, 130.28, 33.66, 130.48], JA_LANGS),
    ("sapporo", "札幌", [42.98, 141.24, 43.14, 141.48], JA_LANGS),
    ("sendai", "仙台", [38.20, 140.78, 38.34, 140.96], JA_LANGS),
    # 韩国
    ("seoul", "首尔", [37.40, 126.75, 37.70, 127.20], KO_LANGS),
    ("incheon", "仁川", [37.34, 126.58, 37.62, 126.78], KO_LANGS),
    ("busan", "釜山", [35.04, 128.92, 35.36, 129.22], KO_LANGS),
    ("daegu", "大邱", [35.78, 128.44, 35.96, 128.74], KO_LANGS),
    ("daejeon", "大田", [36.28, 127.30, 36.42, 127.48], KO_LANGS),
    # 东南亚
    ("singapore", "新加坡", [1.22, 103.60, 1.48, 104.04], ZH_LANGS),
    ("bangkok", "曼谷", [13.56, 100.38, 13.96, 100.74], EN_LANGS),
    ("kualalumpur", "吉隆坡", [2.98, 101.52, 3.28, 101.82], EN_LANGS),
    ("manila", "马尼拉", [14.48, 120.94, 14.70, 121.14], EN_LANGS),
    ("jakarta", "雅加达", [-6.32, 106.74, -6.14, 106.92], EN_LANGS),
    # 南亚 & 中东
    ("delhi", "德里", [28.42, 76.96, 28.80, 77.52], EN_LANGS),
    ("mumbai", "孟买", [18.90, 72.78, 19.28, 73.02], EN_LANGS),
    ("bengaluru", "班加罗尔", [12.86, 77.46, 13.08, 77.76], EN_LANGS),
    ("dubai", "迪拜", [24.94, 55.06, 25.32, 55.44], EN_LANGS),
    ("doha", "多哈", [25.14, 51.40, 25.44, 51.64], EN_LANGS),
    ("istanbul", "伊斯坦布尔", [40.86, 28.62, 41.26, 29.34], EN_LANGS),
    ("tehran", "德黑兰", [35.54, 51.14, 35.84, 51.60], EN_LANGS),
    # 欧洲
    ("london", "伦敦", [51.38, -0.48, 51.68, 0.25], EN_LANGS),
    ("paris", "巴黎", [48.78, 2.20, 48.95, 2.48], LOCAL_LANGS),
    ("lyon", "里昂", [45.68, 4.76, 45.82, 4.94], LOCAL_LANGS),
    ("marseille", "马赛", [43.24, 5.34, 43.36, 5.46], LOCAL_LANGS),
    ("brussels", "布鲁塞尔", [50.78, 4.26, 50.92, 4.48], LOCAL_LANGS),
    ("amsterdam", "阿姆斯特丹", [52.28, 4.78, 52.42, 5.02], LOCAL_LANGS),
    ("rotterdam", "鹿特丹", [51.84, 4.28, 52.00, 4.62], LOCAL_LANGS),
    ("berlin", "柏林", [52.40, 13.16, 52.62, 13.66], LOCAL_LANGS),
    ("munich", "慕尼黑", [48.06, 11.44, 48.26, 11.72], LOCAL_LANGS),
    ("hamburg", "汉堡", [53.46, 9.84, 53.70, 10.22], LOCAL_LANGS),
    ("vienna", "维也纳", [48.12, 16.24, 48.30, 16.52], LOCAL_LANGS),
    ("madrid", "马德里", [40.28, -3.88, 40.58, -3.48], LOCAL_LANGS),
    ("barcelona", "巴塞罗那", [41.30, 2.02, 41.48, 2.28], LOCAL_LANGS),
    ("lisbon", "里斯本", [38.68, -9.24, 38.80, -9.08], LOCAL_LANGS),
    ("milan", "米兰", [45.38, 9.04, 45.58, 9.38], LOCAL_LANGS),
    ("rome", "罗马", [41.80, 12.38, 41.98, 12.68], LOCAL_LANGS),
    ("athens", "雅典", [37.88, 23.62, 38.10, 23.96], EN_LANGS),
    ("stockholm", "斯德哥尔摩", [59.22, 17.78, 59.44, 18.20], LOCAL_LANGS),
    ("oslo", "奥斯陆", [59.84, 10.56, 59.98, 10.96], LOCAL_LANGS),
    ("copenhagen", "哥本哈根", [55.60, 12.44, 55.74, 12.68], LOCAL_LANGS),
    ("helsinki", "赫尔辛基", [60.14, 24.64, 60.24, 25.18], LOCAL_LANGS),
    ("warsaw", "华沙", [52.12, 20.88, 52.34, 21.12], LOCAL_LANGS),
    ("prague", "布拉格", [50.00, 14.28, 50.16, 14.62], LOCAL_LANGS),
    ("budapest", "布达佩斯", [47.42, 18.98, 47.60, 19.20], LOCAL_LANGS),
    ("moscow", "莫斯科", [55.52, 37.30, 55.94, 37.92], EN_LANGS),
    ("stpetersburg", "圣彼得堡", [59.80, 30.18, 60.08, 30.54], EN_LANGS),
    # 北美
    ("nyc", "纽约", [40.55, -74.05, 40.92, -73.73], EN_LANGS),
    ("boston", "波士顿", [42.20, -71.26, 42.46, -70.96], EN_LANGS),
    ("dc", "华盛顿", [38.76, -77.52, 39.14, -76.82], EN_LANGS),
    ("philadelphia", "费城", [39.88, -75.30, 40.06, -75.04], EN_LANGS),
    ("chicago", "芝加哥", [41.68, -87.92, 42.08, -87.58], EN_LANGS),
    ("sf", "旧金山", [37.44, -122.52, 38.04, -121.74], EN_LANGS),
    ("la", "洛杉矶", [33.76, -118.50, 34.20, -117.88], EN_LANGS),
    ("toronto", "多伦多", [43.60, -79.58, 43.82, -79.22], EN_LANGS),
    ("montreal", "蒙特利尔", [45.44, -73.76, 45.62, -73.48], LOCAL_LANGS),
    ("vancouver", "温哥华", [49.14, -123.20, 49.30, -122.76], EN_LANGS),
    # 拉美 & 大洋洲 & 非洲
    ("mexicocity", "墨西哥城", [19.26, -99.26, 19.58, -98.94], LOCAL_LANGS),
    ("saopaulo", "圣保罗", [-23.70, -46.78, -23.46, -46.42], LOCAL_LANGS),
    ("santiago", "圣地亚哥", [-33.62, -70.78, -33.34, -70.50], LOCAL_LANGS),
    ("buenosaires", "布宜诺斯艾利斯", [-34.68, -58.52, -34.54, -58.34], LOCAL_LANGS),
    ("sydney", "悉尼", [-33.98, 150.88, -33.68, 151.28], EN_LANGS),
    ("cairo", "开罗", [29.84, 31.14, 30.18, 31.42], EN_LANGS),
]

TRAD_MAP = str.maketrans(
    "綫線鐵灣觀島將東蘆環銀樂藏淺戶運駅臺車門內園達狀長難橋濱湯機場國際號停義營軍馬",
    "线线铁湾观岛将东芦环银乐藏浅户运站台车门内园达状长难桥滨汤机场国际号停义营军马",
)
HK_MTR_KEYWORDS = ("荃湾", "观塘", "港岛", "南港岛", "将军澳", "东涌", "迪士尼", "机场快", "东铁", "屯马")

LINE_COLOR_OVERRIDES: Dict[str, Dict[str, str]] = {
    "hk": {
        "南港岛": "#BAC429", "荃湾": "#E2231A", "观塘": "#00AB4E", "港岛": "#007DC5",
        "将军澳": "#7D499D", "东涌": "#F7943E", "迪士尼": "#F173AC",
        "机场快": "#00888A", "东铁": "#53B7E8", "屯马": "#923011",
    },
    "taipei": {
        "淡水信义": "#E3002C", "板南": "#0070BD", "松山新店": "#008659",
        "中和新芦": "#F8B61C", "文湖": "#C48C31", "环状": "#FFDB00",
    },
    "tokyo": {
        "银座": "#FF9500", "丸之内": "#F62E36", "日比谷": "#B5B5AC", "东西": "#009BBF",
        "千代田": "#00BB85", "有乐町": "#C1A470", "半藏门": "#8F76D6", "南北": "#00AC9B",
        "副都心": "#9C5E31", "浅草": "#E85298", "三田": "#0079C2", "新宿": "#6CBB5A", "大江户": "#B6007A",
    },
    "london": {
        "Bakerloo": "#B36305", "Central": "#E32017", "Circle": "#FFD300", "District": "#00782A",
        "Hammersmith": "#F3A9BB", "Jubilee": "#A0A5A9", "Metropolitan": "#9B0056", "Northern": "#000000",
        "Piccadilly": "#003688", "Victoria": "#0098D4", "Waterloo": "#95CDBA", "Elizabeth": "#6950A1",
    },
    "nyc": {
        "1": "#EE352E", "2": "#EE352E", "3": "#EE352E", "4": "#00933C", "5": "#00933C", "6": "#00933C",
        "7": "#B933AD", "A": "#0039A6", "C": "#0039A6", "E": "#0039A6",
        "B": "#FF6319", "D": "#FF6319", "F": "#FF6319", "M": "#FF6319",
        "G": "#6CBE45", "J": "#996633", "Z": "#996633", "L": "#A7A9AC",
        "N": "#FCCC0A", "Q": "#FCCC0A", "R": "#FCCC0A", "W": "#FCCC0A", "S": "#808183",
    },
}


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(min(1.0, max(0.0, a))))


def overpass_query(query: str, prefer_idx: int) -> dict:
    data = urllib.parse.urlencode({"data": query}).encode("utf-8")
    order = OVERPASS_ENDPOINTS[prefer_idx % len(OVERPASS_ENDPOINTS):] + OVERPASS_ENDPOINTS[:prefer_idx % len(OVERPASS_ENDPOINTS)]
    last_err: Optional[Exception] = None
    for endpoint in order:
        for attempt in range(2):
            try:
                req = urllib.request.Request(
                    endpoint,
                    data=data,
                    headers={"User-Agent": "TsuzuriTransit/1.0"},
                )
                with urllib.request.urlopen(req, timeout=35) as resp:
                    payload = json.loads(resp.read().decode("utf-8"))
                    remark = str(payload.get("remark", ""))
                    if "error" in remark.lower() or "timed out" in remark.lower():
                        raise RuntimeError(f"Overpass remark: {remark}")
                    return payload
            except Exception as exc:
                last_err = exc
                time.sleep(1.5 + attempt * 1.5)
    raise RuntimeError(f"Overpass failed: {last_err}")


def pick_tag(tags: dict, keys: List[str]) -> str:
    for k in keys:
        v = tags.get(k)
        if v and str(v).strip():
            return str(v).strip()
    return ""


def normalize_hex(raw: str) -> str:
    v = (raw or "").strip()
    if not v:
        return ""
    if not v.startswith("#") and re.fullmatch(r"[0-9A-Fa-f]{6}", v):
        v = "#" + v
    return v.upper() if HEX_RE.fullmatch(v) else ""


def clean_station_name(cid: str, raw: str) -> str:
    n = re.split(r"\s*[(（]\s*", raw.strip())[0].strip()
    n = n.translate(TRAD_MAP)
    n = re.sub(r"\s+", " ", n)
    if cid in ("hk", "taipei", "kaohsiung", "taichung") and not n.endswith("站") and any("\u4e00" <= ch <= "\u9fff" for ch in n):
        n += "站"
    return n[:24].strip()


def clean_line_name(cid: str, raw: str, tags: dict) -> str:
    n = raw.strip()
    if not n:
        return ""
    n = re.split(r"\s*[:：→➔—–]\s*|\s*[(（]", n)[0].strip()
    n = n.translate(TRAD_MAP)
    for prefix in (
        "東京メトロ", "东京地铁", "都営地下鉄", "都营地铁", "都营",
        "Osaka Metro", "大阪メトロ", "MTR ", "港铁", "台北捷运", "新北捷运",
        "SMRT ", "SBS ", "NYC Subway ", "Métro ", "Metro ", "U-Bahn ", "Subway ",
    ):
        if n.startswith(prefix) and len(n) > len(prefix) + 1:
            n = n[len(prefix):].strip()

    if cid == "paris":
        ref = tags.get("ref", "").strip()
        if ref and len(ref) <= 4:
            n = f"M{ref}"
    elif cid == "nyc":
        ref = tags.get("ref", "").strip() or n
        n = ref.strip("<>").strip()
        n = re.sub(r"\s+Line$", "", n, flags=re.IGNORECASE).strip()
        if n in ("HOB", "JSQ", "NWK", "WTC"):
            n = "PATH"
    elif cid == "london":
        n = re.sub(r"\s+Line$", "", n, flags=re.IGNORECASE).strip()
        if n.startswith("Hammersmith"):
            n = "Hammersmith"
        elif n.startswith("Waterloo"):
            n = "Waterloo"
    elif cid in ("seoul", "incheon", "busan", "daegu", "daejeon"):
        m = re.search(r"(\d+)\s*(?:호선|号线|Line)", n, re.IGNORECASE)
        if m:
            n = f"{m.group(1)}号线"
        elif re.fullmatch(r"\d+", n):
            n = f"{n}号线"
    elif cid == "taipei":
        n = n.replace("捷运", "")
        if "机场" in n:
            n = "机场捷运"
        elif n in ("G", "台電大樓", "松山", "新店", "松山新店"):
            n = "松山新店线"
        elif "淡水" in n or "信义" in n:
            n = "淡水信义线"
        elif "板南" in n or n == "BL":
            n = "板南线"
        elif "中和" in n or "新芦" in n or n == "O":
            n = "中和新芦线"
        elif "文湖" in n or n == "BR":
            n = "文湖线"
        else:
            n = n.split()[0]
    elif cid == "tokyo":
        n = re.split(r"\s*[-－–]\s*|直通", n.lstrip("-"))[0].strip()
        n = re.sub(r"\s+(各站停车|各駅停車|快速|通勤快速|急行|准急|特急).*$", "", n).strip()
        n = n.replace("蔵", "藏").replace("ノ内", "之内")
    elif cid == "osaka":
        n = n.replace("四つ桥", "四桥").replace("つ", "").split()[0].strip()
    elif cid == "singapore":
        n = re.sub(r"\s+MRT\s+Line$|\s+Line$", "", n, flags=re.IGNORECASE).replace("－", "").replace("-", "").strip()
    else:
        ref = tags.get("ref", "").strip()
        if ref and len(ref) <= 5 and not any("\u4e00" <= ch <= "\u9fff" for ch in n):
            n = ref
        else:
            n = re.sub(r"\s+Line$", "", n, flags=re.IGNORECASE).strip()
    return n[:14].strip()


def resolve_color(cid: str, line_name: str, tags: dict) -> str:
    c = normalize_hex(tags.get("colour", "") or tags.get("color", ""))
    for kw, hex_col in LINE_COLOR_OVERRIDES.get(cid, {}).items():
        if kw == line_name or kw in line_name or tags.get("ref", "") == kw:
            return hex_col
    return c or "#1677FF"


def fetch_and_parse_city(idx: int, item: Tuple[str, str, List[float], List[str]]) -> Optional[dict]:
    cid, cname, bounds, st_langs = item
    os.makedirs(CACHE_DIR, exist_ok=True)
    cache_file = os.path.join(CACHE_DIR, f"{cid}.json")
    raw = None
    if os.path.isfile(cache_file):
        with open(cache_file, "r", encoding="utf-8") as f:
            cached = json.load(f)
            if cached.get("elements"):
                raw = cached

    s, w, n, e = bounds
    if raw is None:
        query = f"""
[out:json][timeout:25];
(
  node["railway"="station"]["station"="subway"]({s},{w},{n},{e});
  node["public_transport"="stop_position"]["subway"="yes"]({s},{w},{n},{e});
)->.st;
.st out body;
rel(bn.st)["type"="route"]["route"="subway"];
out body;
""".strip()
        raw = overpass_query(query, idx)
        if raw.get("elements"):
            with open(cache_file, "w", encoding="utf-8", newline="\n") as f:
                json.dump(raw, f, ensure_ascii=False)

    elements = raw.get("elements", [])
    nodes: Dict[int, dict] = {}
    relations: List[dict] = []
    for el in elements:
        t = el.get("type")
        if t == "node":
            nodes[el["id"]] = el
        elif t == "relation":
            relations.append(el)

    line_langs = ["name:zh-Hans", "name:zh", "short_name", "ref", "name:en", "name"]
    clusters: List[dict] = []
    for rel in relations:
        rtags = rel.get("tags", {})
        raw_line = pick_tag(rtags, line_langs)
        ln = clean_line_name(cid, raw_line, rtags)
        if not ln:
            continue
        if cid == "hk" and not any(k in ln for k in HK_MTR_KEYWORDS):
            continue
        col = resolve_color(cid, ln, rtags)
        for m in rel.get("members", []):
            if m.get("type") != "node":
                continue
            role = m.get("role", "")
            if role and "stop" not in role and "platform" not in role:
                continue
            nd = nodes.get(m["ref"])
            if not nd:
                continue
            lat, lon = nd.get("lat"), nd.get("lon")
            if lat is None or lon is None:
                continue
            lat, lon = float(lat), float(lon)
            if not (s <= lat <= n and w <= lon <= e):
                continue
            raw_st = pick_tag(nd.get("tags", {}), st_langs)
            st_name = clean_station_name(cid, raw_st)
            if not st_name:
                continue
            key = st_name.lower()
            found = None
            for cl in clusters:
                if cl["key"] == key and haversine_m(cl["lat"], cl["lon"], lat, lon) <= 380.0:
                    found = cl
                    break
            if found is None:
                found = {"key": key, "n": st_name, "lat_sum": lat, "lon_sum": lon, "cnt": 1, "lat": lat, "lon": lon, "lines": {}}
                clusters.append(found)
            else:
                found["lat_sum"] += lat
                found["lon_sum"] += lon
                found["cnt"] += 1
                found["lat"] = found["lat_sum"] / found["cnt"]
                found["lon"] = found["lon_sum"] / found["cnt"]
            if ln not in found["lines"]:
                found["lines"][ln] = col

    stations = []
    for cl in clusters:
        pairs = [[ln, col] for ln, col in sorted(cl["lines"].items())][:6]
        if pairs:
            stations.append({"n": cl["n"], "lat": round(cl["lat"], 5), "lon": round(cl["lon"], 5), "l": pairs})
    stations.sort(key=lambda x: x["n"])
    print(f"[{cid:13s}] {cname}: {len(stations):3d} stations ({len(relations)} routes)", flush=True)
    if not stations:
        return None
    return {"id": cid, "name": cname, "bounds": bounds, "stations": stations}


def main() -> int:
    results: Dict[str, dict] = {}
    failed: List[str] = []
    with ThreadPoolExecutor(max_workers=2) as pool:
        futs = {pool.submit(fetch_and_parse_city, idx, item): item[0] for idx, item in enumerate(GLOBAL_CITIES)}
        for fut in as_completed(futs):
            cid = futs[fut]
            try:
                res = fut.result()
                if res:
                    results[cid] = res
            except Exception as exc:
                failed.append(cid)
                print(f"[{cid:13s}] ERROR: {exc}", file=sys.stderr, flush=True)

    # 按定义顺序稳定输出
    cities_out = [results[item[0]] for item in GLOBAL_CITIES if item[0] in results]
    total_stations = sum(len(c["stations"]) for c in cities_out)
    payload = {
        "version": 2,
        "source": "OpenStreetMap Global Overseas Subway (72 major cities)",
        "cities": cities_out,
    }
    os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
    text = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    with open(OUT_PATH, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print(f"\nDONE: {len(cities_out)}/{len(GLOBAL_CITIES)} cities, {total_stations} stations, {len(text.encode('utf-8')) / 1024:.1f} KB (failed={failed})", flush=True)
    return 0 if cities_out else 1


if __name__ == "__main__":
    raise SystemExit(main())
