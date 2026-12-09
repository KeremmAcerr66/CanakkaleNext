#!/usr/bin/env python3
"""
ÇanakkaleNext — Otomatik Geçmiş Sefer Toplayıcı
================================================
Kentkart canlı API'sini (service.kentkart.com/rl1/api/v2.0, region=007)
periyodik olarak sorgular, her aracın (plaka) hat ve yön bazlı kalkışlarını
tespit ederek günlük JSON dosyalarına (history/YYYY-MM-DD.json), bilinen tüm
plakalara (history/plates.json) ve indekse (history/index.json) kaydeder.

Dosya eşleştirmesi:
- Yön bazlı (kalkış durağı / STOP_ALIASES + yön çifti optimizasyonu)
- BLD / ÖHO filo uyumu (data/fleet.json)
- Bire-bir tekil Macar (Hungarian) atama: farklı araçlara asla aynı dosya no verilmez.

Harici pip bağımlılığı yoktur; yalnızca Python standart kütüphanesi kullanır.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import math
import re
import sys
import time
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

REGION_ID = "007"
API_BASE = "https://service.kentkart.com/rl1/api/v2.0"
TRT = timezone(timedelta(hours=3))
# İşletme günü 05:00'te başlar, ertesi gün 04:59'da biter (gece 00:00-04:59 ve Ç9 gece seferleri önceki güne yazılır)
SERVICE_DAY_CUTOFF_HOURS = 5
SERVICE_DAY_CUTOFF_MIN = SERVICE_DAY_CUTOFF_HOURS * 60

# Çanakkale Garajı (40°08'42.03"N 26°25'28.30"E) ve Kepez BLD Garajı (40°05'38.47"N 26°23'21.62"E)
GARAGE_LAT = 40.1450083
GARAGE_LNG = 26.4245278
GARAGE_RADIUS_METERS = 135.0
KEPEZ_GARAGE_LAT = 40.0940194
KEPEZ_GARAGE_LNG = 26.3893389
KEPEZ_GARAGE_RADIUS_METERS = 80.0
GARAGE_CORE_RADIUS_M = 55.0
GARAGE_CORE_DWELL_SEC = 35.0
GARAGE_DWELL_SEC = 90.0
GARAGE_STATIONARY_MOVE_M = 25.0
ACTIVE_ROUTE_ROAD_GUARD_M = 35.0
# Garajda yatan araçlar ve geçmiş sefer arşivi sınırsız saklanır (0 = sınırsız)
GARAGE_PERSIST_DAYS = 0
GARAGE_BOOTSTRAP_HISTORY_DAYS = 0

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
    ),
    "Accept": "application/json",
    "Origin": "https://m.kentkart.com",
    "Referer": "https://m.kentkart.com/",
}

TR_TRANS = str.maketrans({
    "ç": "C", "Ç": "C",
    "ğ": "G", "Ğ": "G",
    "ı": "I", "İ": "I", "i": "I",
    "ö": "O", "Ö": "O",
    "ş": "S", "Ş": "S",
    "ü": "U", "Ü": "U",
})

STOP_ALIASES: dict[str, set[str]] = {
    "ELBI": {"ELBI", "HUSEYIN", "KAMPUS", "TERZIOGLU", "ARDES", "MUHENDISLIK"},
    "SSK": {"SSK", "ESKISSK"},
    "GAZIMECLISI": {"GAZIMECLISI", "MECLISI", "ESENLER"},
    "NUSRAT": {"NUSRAT", "NUSRATYURDU", "BURSA"},
    "PARK17": {"PARK", "PARK17", "960"},
    "DARDANOS": {"DARDANOS", "YERLESKE"},
    "CINARLI": {"CINARLI", "KALABAKLI", "KOY"},
    "TOKI": {"TOKI", "144", "KEPEZ"},
    "GUZELYALI": {"GUZELYALI", "HALKPLAJ", "PLAJ"},
    "OTOGAR": {"OTOGAR"},
    "DEVLET": {"DEVLET", "MAE", "DHASTANESI"},
    "ESKIHASTANE": {"ESKIHASTANE", "ESKIHST", "EHST", "HALKBAHCE", "HALKBAHCESI"},
    "BAHRIYE": {"BAHRIYE", "UCOK", "BUCOK", "BADEMLI"},
    "GAZIOKULU": {"GAZIOKULU"},
    "KALECENTER": {"KALECENTER"},
}

PLATE_PARTS_RE = re.compile(r"^(\d{2})([A-Z]{1,4})0*(\d+)$")


def normalize_tr(text: str) -> str:
    return re.sub(r"[^A-Z0-9]", "", text.strip().translate(TR_TRANS).upper())


def clean_plate(plate: str) -> str:
    return re.sub(r"[-\s]+", " ", plate.strip()).upper()


def canonical_plate_key(norm_plate: str) -> str | None:
    m = PLATE_PARTS_RE.match(norm_plate)
    if not m:
        return None
    return f"{m.group(1)}{m.group(2)}{m.group(3)}"


def expand_stop_tokens(raw: str) -> set[str]:
    u = normalize_tr(raw)
    if not u:
        return set()
    toks = {u}
    for key, aliases in STOP_ALIASES.items():
        if key in u or any(a in u for a in aliases):
            toks.update(aliases)
    return toks


def haversine_m(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    r = 6371000.0
    p1 = math.radians(lat1)
    p2 = math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lng2 - lng1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))


def parse_clock_min(text: str) -> int | None:
    m = re.match(r"^\s*(\d{1,2})[:.](\d{2})\s*$", text or "")
    if not m:
        return None
    hh = int(m.group(1))
    mm = int(m.group(2))
    if not (0 <= hh <= 23 and 0 <= mm <= 59):
        return None
    return hh * 60 + mm


def format_clock_min(total_min: int) -> str:
    total_min = total_min % 1440
    return f"{total_min // 60:02d}:{total_min % 60:02d}"


def service_date_str(dt: datetime) -> str:
    """05:00 işletme günü kuralına göre seferin ait olduğu tarih (00:00-04:59 -> önceki gün)."""
    return (dt - timedelta(hours=SERVICE_DAY_CUTOFF_HOURS)).strftime("%Y-%m-%d")


def service_order_min(clock_min: int) -> int:
    """05:00'ten başlayıp gece 00:00-04:59'u sona koyan kronolojik dakika sırası."""
    return clock_min + 1440 if clock_min < SERVICE_DAY_CUTOFF_MIN else clock_min


def circular_min_diff(a: int, b: int) -> int:
    """Gece yarısı geçişlerinde (örn. 23:58 ile 00:02) doğru dakika farkını verir."""
    d = abs(a - b)
    return min(d, 1440 - d)


def http_get_json(url: str, timeout: float = 12.0, retries: int = 2) -> dict[str, Any] | None:
    req = urllib.request.Request(url, headers=HEADERS)
    for attempt in range(retries):
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                if resp.status != 200:
                    continue
                raw = resp.read().decode("utf-8", errors="replace")
                return json.loads(raw)
        except Exception:
            if attempt + 1 < retries:
                time.sleep(0.35)
    return None


def fetch_route_list() -> list[str]:
    qs = urllib.parse.urlencode({"region": REGION_ID, "lang": "tr"})
    data = http_get_json(f"{API_BASE}/route/list?{qs}")
    if not data:
        return []
    out: list[str] = []
    seen: set[str] = set()
    for item in data.get("routeList") or []:
        code = str(item.get("displayRouteCode") or "").strip()
        if code and code not in seen:
            seen.add(code)
            out.append(code)
    return out


def fetch_route_info(display_route_code: str, result_type: str) -> dict[str, Any] | None:
    qs = urllib.parse.urlencode({
        "region": REGION_ID,
        "lang": "tr",
        "displayRouteCode": display_route_code,
        "resultType": result_type,
    })
    return http_get_json(f"{API_BASE}/route/info?{qs}")


class FleetLookup:
    """data/fleet.json üzerinden aracın BLD / Kepez BLD olup olmadığını çözer."""

    def __init__(self, fleet_path: Path | None) -> None:
        self.exact: set[str] = set()
        self.canonical: set[str] = set()
        self.prefixes: list[str] = []
        self.kepez_exact: set[str] = set()
        self.kepez_canonical: set[str] = set()
        if not fleet_path or not fleet_path.exists():
            return
        try:
            root = json.loads(fleet_path.read_text(encoding="utf-8"))
        except Exception:
            return
        for raw_key, info in (root.get("plates") or {}).items():
            norm = normalize_tr(str(raw_key))
            if not norm or not isinstance(info, dict):
                continue
            badge = str(info.get("badge") or "").upper()
            oper = str(info.get("operator") or "").upper()
            is_kpz = "KPZ" in badge or "KEPEZ" in oper
            is_bld_entry = is_kpz or "BLD" in badge or "BELEDIYE" in normalize_tr(oper)
            if not is_bld_entry:
                continue
            self.exact.add(norm)
            ck = canonical_plate_key(norm)
            if ck:
                self.canonical.add(ck)
            if is_kpz:
                self.kepez_exact.add(norm)
                if ck:
                    self.kepez_canonical.add(ck)
        for raw_pref, info in (root.get("prefixes") or {}).items():
            norm = normalize_tr(str(raw_pref))
            if not norm:
                continue
            if isinstance(info, dict):
                badge = str(info.get("badge") or "").upper()
                oper = str(info.get("operator") or "").upper()
                if not ("KPZ" in badge or "KEPEZ" in oper or "BLD" in badge or "BELEDIYE" in normalize_tr(oper)):
                    continue
            self.prefixes.append(norm)

    def is_kepez_bld(self, plate: str) -> bool:
        norm = normalize_tr(plate)
        if not norm:
            return False
        if norm in self.kepez_exact:
            return True
        ck = canonical_plate_key(norm)
        return bool(ck and ck in self.kepez_canonical)

    def is_bld(self, plate: str) -> bool:
        norm = normalize_tr(plate)
        if not norm:
            return False
        if norm in self.exact:
            return True
        ck = canonical_plate_key(norm)
        if ck and ck in self.canonical:
            return True
        for pref in self.prefixes:
            if norm.startswith(pref) and (len(norm) == len(pref) or norm[len(pref)].isdigit()):
                return True
        return False


def load_timetable_routes(timetables_path: Path | None, dt: datetime) -> dict[str, dict[str, Any]]:
    """Verilen işletme günü için norm_code -> route dict döndürür."""
    if not timetables_path or not timetables_path.exists():
        return {}
    try:
        db = json.loads(timetables_path.read_text(encoding="utf-8"))
    except Exception:
        return {}

    wd = dt.weekday()  # 0=Pzt .. 4=Cuma, 5=Cmt, 6=Paz
    primary_key = "weekday" if wd < 5 else "weekend"
    routes: dict[str, dict[str, Any]] = {}

    def ingest(section: dict[str, Any] | None) -> None:
        if not isinstance(section, dict):
            return
        for r in section.get("routes") or []:
            code = normalize_tr(str(r.get("code") or ""))
            if code:
                routes[code] = r

    ingest(db.get(primary_key))
    if wd == 4:
        ingest(db.get("friday"))
    _augment_cross_line_routes(routes)
    return routes


def _augment_cross_line_routes(routes: dict[str, dict[str, Any]]) -> None:
    """Ç10 notlarından (Ç14, Ç13, Ç1EKS, OGR2) ve 11Ç tablosundan (Ç11K / Ç11K-E) dosya eşleşmelerini türetir."""
    c10 = routes.get("C10")
    if c10:
        # Ç10 sabah 07:45-10:15 arası Ardes/Mühendislik dönüş seferleri belediye tablosunun
        # 2. yönünde (10:45'ten başlıyor) listelenmez; gidiş varış saatlerinden otomatik türet.
        c10_dirs = c10.get("directions") or []
        if len(c10_dirs) >= 2:
            d0_trips = c10_dirs[0].get("trips") or []
            d1_trips = list(c10_dirs[1].get("trips") or [])
            existing_d1: dict[str, list[int]] = {}
            for tr in d1_trips:
                ds = str(tr.get("dosya") or "").strip()
                fm = next((parse_clock_min(str(x)) for x in (tr.get("times") or []) if parse_clock_min(str(x)) is not None), None)
                if ds and fm is not None:
                    existing_d1.setdefault(ds, []).append(fm)
            added_ret = False
            for tr in d0_trips:
                ds = str(tr.get("dosya") or "").strip()
                times = tr.get("times") or []
                if not ds or len(times) < 2:
                    continue
                dep_m = parse_clock_min(str(times[0]))
                arr_m = next((parse_clock_min(str(x)) for x in times[1:] if parse_clock_min(str(x)) is not None), None)
                if dep_m is None or arr_m is None:
                    continue
                # Yalnızca 2. yönün başlamadığı sabah saatleri (< 10:45) için dönüş türet
                if service_order_min(dep_m) >= 10 * 60 + 45:
                    continue
                if any(circular_min_diff(arr_m, em) <= 18 for em in existing_d1.get(ds, [])):
                    continue
                d1_trips.append({
                    "dosya": ds,
                    "bld": str(tr.get("bld") or "BLD"),
                    "times": [format_clock_min(arr_m), format_clock_min(arr_m + 25)],
                    "note": "",
                })
                existing_d1.setdefault(ds, []).append(arr_m)
                added_ret = True
            if added_ret:
                d1_trips.sort(
                    key=lambda x: service_order_min(
                        next((parse_clock_min(str(v)) for v in (x.get("times") or []) if parse_clock_min(str(v)) is not None), 0)
                    )
                )
                new_c10_dirs = [dict(d) for d in c10_dirs]
                new_c10_dirs[1]["trips"] = d1_trips
                c10 = dict(c10)
                c10["directions"] = new_c10_dirs
                routes["C10"] = c10

        tagged_notes: list[tuple[str, str]] = []
        for d in c10.get("directions") or []:
            for t in d.get("trips") or []:
                ds = str(t.get("dosya") or "").strip()
                nt = str(t.get("note") or "").strip()
                if ds and nt:
                    tagged_notes.append((ds, nt))
        for n in c10.get("notes") or []:
            m = re.match(r"^\s*(\d{1,2})\s*nolu\s*dosya", str(n), flags=re.IGNORECASE)
            if m:
                tagged_notes.append((m.group(1), str(n)))

        def extract(pattern: str) -> list[tuple[int, str]]:
            out: list[tuple[int, str]] = []
            seen: set[str] = set()
            for ds, text in tagged_notes:
                for m in re.finditer(pattern, text, flags=re.IGNORECASE):
                    mins = parse_clock_min(m.group(1))
                    if mins is None:
                        continue
                    tag = f"Ç10-{ds}"
                    k = f"{mins}|{tag}"
                    if k not in seen:
                        seen.add(k)
                        out.append((mins, tag))
            out.sort(key=lambda x: x[0])
            return out

        if "C14" not in routes:
            c14_deps = extract(r"(\d{1,2}:\d{2})(?:\s*['’]?(?:da|de|ta|te))?(?:[^0-9\n]{0,25})\(?\s*[ÇC]-?14\s*\)?")
            c14_seen = {f"{m}|{tag}" for m, tag in c14_deps}
            for ds, text in tagged_notes:
                for m in re.finditer(
                    r"(\d{1,2}:\d{2})\s*[-–]\s*(\d{1,2}:\d{2})(?:\s*['’]?(?:da|de|ta|te))?[^\n]{0,30}[ÇC]-?14",
                    text,
                    flags=re.IGNORECASE,
                ):
                    tag = f"Ç10-{ds}"
                    for g in (1, 2):
                        mins = parse_clock_min(m.group(g))
                        if mins is not None and f"{mins}|{tag}" not in c14_seen:
                            c14_seen.add(f"{mins}|{tag}")
                            c14_deps.append((mins, tag))
            c14_deps.sort(key=lambda x: x[0])
            if c14_deps:
                routes["C14"] = {
                    "code": "Ç14",
                    "name": "Ç-14 NUSRAT YURDU - ELBİ KYK",
                    "directions": [
                        {
                            "title": "Nusrat Yurdu Kalkış → Elbi KYK Varış",
                            "columns": ["Nusrat Yurdu Kalkış", "Elbi KYK Varış"],
                            "trips": [
                                {"dosya": tag, "bld": "BLD", "times": [format_clock_min(m), format_clock_min(m + 35)], "note": ""}
                                for m, tag in c14_deps
                            ],
                        },
                        {
                            "title": "Elbi KYK Kalkış → Nusrat Yurdu Varış",
                            "columns": ["Elbi KYK Kalkış", "Nusrat Yurdu Varış"],
                            "trips": [
                                {"dosya": tag, "bld": "BLD", "times": [format_clock_min(m + 35), format_clock_min(m + 70)], "note": ""}
                                for m, tag in c14_deps
                            ],
                        },
                    ],
                    "notes": [],
                }

        if "C13" not in routes:
            c13_deps = extract(r"(\d{1,2}:\d{2})(?:\s*['’]?(?:da|de|ta|te))?\s*\(?\s*[ÇC]-?13\s*\)?")
            have = {m for m, _ in c13_deps}
            if 8 * 60 + 30 not in have:
                c13_deps.append((8 * 60 + 30, "Ç10-6"))
            if 11 * 60 + 30 not in have:
                c13_deps.append((11 * 60 + 30, "Ç10-6"))
            c13_deps.sort(key=lambda x: x[0])
            routes["C13"] = {
                "code": "Ç13",
                "name": "Ç-13 NUSRAT YURDU - DARDANOS",
                "directions": [
                    {
                        "title": "Nusrat Yurdu Kalkış → Dardanos Varış",
                        "columns": ["Nusrat Yurdu Kalkış", "Dardanos Varış"],
                        "trips": [
                            {"dosya": tag, "bld": "BLD", "times": [format_clock_min(m), format_clock_min(m + 40)], "note": ""}
                            for m, tag in c13_deps
                        ],
                    },
                    {
                        "title": "Dardanos Kalkış → Nusrat Yurdu Varış",
                        "columns": ["Dardanos Kalkış", "Nusrat Yurdu Varış"],
                        "trips": [
                            {"dosya": tag, "bld": "BLD", "times": [format_clock_min(m + 40), format_clock_min(m + 80)], "note": ""}
                            for m, tag in c13_deps
                        ],
                    },
                ],
                "notes": [],
            }

        if "C1EKS" not in routes:
            c1e_deps = extract(r"(\d{1,2}:\d{2})(?:\s*['’]?(?:da|de|ta|te))?\s*\(?\s*[ÇC]-?1\s*EKS(?:PRES)?\s*\)?")
            if c1e_deps:
                routes["C1EKS"] = {
                    "code": "Ç1EKS",
                    "name": "Ç-1 EKSPRES",
                    "directions": [
                        {
                            "title": "Halk Bahçesi Kalkış → Ardes Yurdu Varış",
                            "columns": ["Halk Bahçesi Kalkış", "Ardes Yurdu Varış"],
                            "trips": [
                                {"dosya": tag, "bld": "BLD", "times": [format_clock_min(m), format_clock_min(m + 30)], "note": ""}
                                for m, tag in c1e_deps
                            ],
                        },
                        {
                            "title": "Ardes Yurdu Kalkış → Halk Bahçesi Varış",
                            "columns": ["Ardes Yurdu Kalkış", "Halk Bahçesi Varış"],
                            "trips": [
                                {"dosya": tag, "bld": "BLD", "times": [format_clock_min(m + 30), format_clock_min(m + 60)], "note": ""}
                                for m, tag in c1e_deps
                            ],
                        },
                    ],
                    "notes": [],
                }

        ogr2 = routes.get("OGR2")
        if ogr2:
            ogr2_deps = dict(extract(r"(\d{1,2}:\d{2})[^0-9\n]{0,50}\(?\s*OGR2\s*\)?"))
            if ogr2_deps:
                for d in ogr2.get("directions") or []:
                    for t in d.get("trips") or []:
                        if not str(t.get("dosya") or "").strip():
                            for tv in t.get("times") or []:
                                fm = parse_clock_min(str(tv))
                                if fm is not None:
                                    if fm in ogr2_deps:
                                        t["dosya"] = ogr2_deps[fm]
                                    break

    # 11Ç / Ç11Ç: hafta içi, cuma ve hafta sonu 2. sütundaki "Ç-11K ESENLER - 1.dosya" / "Ç-11K EKSPRES - 7.dosya"
    c11c = routes.get("11C")
    if c11c:
        src_re = re.compile(
            r"(?:[ÇC]-?)?11K\s*-?\s*(ESENLER|EKSPRES|EXPRES)\s*-?\s*(\d{1,2})\s*\.?\s*dosya",
            flags=re.IGNORECASE,
        )
        new_dirs: list[dict[str, Any]] = []
        any_parsed = False
        for d in c11c.get("directions") or []:
            title = str(d.get("title") or "")
            cols = d.get("columns") or []
            norm_title = normalize_tr(title)
            is_from_village = (
                norm_title.startswith("CINARLI")
                or norm_title.startswith("KALABAKLI")
                or ("KOY" in normalize_tr(str(cols[0])) if cols else False)
            )
            clean_cols = (
                ["Çınarlı Köyü Kalkış", "Eski SSK Varış"]
                if is_from_village
                else ["Eski SSK Kalkış", "Çınarlı Varış"]
            )
            new_trips: list[dict[str, Any]] = []
            for t in d.get("trips") or []:
                times = t.get("times") or []
                dep_min = parse_clock_min(str(times[0])) if times else None
                src_text = str(times[1]) if len(times) > 1 else ""
                m = src_re.search(src_text)
                if dep_min is not None and m:
                    kind = normalize_tr(m.group(1))
                    num = m.group(2)
                    tag = f"Ç11KE-{num}" if (kind.startswith("EKS") or kind.startswith("EXP")) else f"Ç11K-{num}"
                    any_parsed = True
                    nt = dict(t)
                    if not str(nt.get("dosya") or "").strip():
                        nt["dosya"] = tag
                    nt["times"] = [format_clock_min(dep_min), format_clock_min(dep_min + 55)]
                    new_trips.append(nt)
                else:
                    new_trips.append(t)
            nd = dict(d)
            nd["columns"] = clean_cols
            nd["trips"] = new_trips
            new_dirs.append(nd)
        if any_parsed:
            nc = dict(c11c)
            nc["directions"] = new_dirs
            routes["11C"] = nc


def resolve_timetable_route(routes_map: dict[str, dict[str, Any]], line: str) -> dict[str, Any] | None:
    norm = normalize_tr(line)
    if norm in routes_map:
        return routes_map[norm]
    if norm.startswith("C") and len(norm) >= 3 and norm[1].isdigit():
        alt = norm[1:]
        if alt in routes_map:
            return routes_map[alt]
    if norm and norm[0].isdigit() and ("C" + norm) in routes_map:
        return routes_map["C" + norm]
    return None


def _expand_dir_endpoint_tokens(col_text: str, title_part: str) -> set[str]:
    toks = expand_stop_tokens(f"{col_text} {title_part}")
    norm_col = normalize_tr(col_text)
    norm_title = normalize_tr(title_part)
    # 11Ç hafta sonu tablosu "Çanakkale Kalkış" derken Kentkart durağı "ESKİ SSK" olarak gelir
    if norm_col.startswith("CANAKKALE") or norm_title.startswith("CANAKKALE"):
        toks.update(STOP_ALIASES["SSK"])
    return toks


def match_direction_index(
    route: dict[str, Any],
    start_stop: str,
    end_stop: str = "",
) -> int | None:
    """Kalkış/varış durak adını tarifedeki yön indeksiyle eşleştirir; güven yoksa None."""
    dirs = route.get("directions") or []
    if len(dirs) <= 1:
        return 0
    s_tok = expand_stop_tokens(start_stop)
    e_tok = expand_stop_tokens(end_stop)
    if not s_tok and not e_tok:
        return None

    dir_pairs: list[tuple[set[str], set[str]]] = []
    for d in dirs:
        cols = d.get("columns") or []
        col_first = str(cols[0]) if cols else ""
        col_last = str(cols[-1]) if len(cols) > 1 else ""
        title = str(d.get("title") or "")
        title_head = title.split("→")[0] if "→" in title else col_first
        title_tail = title.split("→")[-1] if "→" in title else col_last
        dir_pairs.append((
            _expand_dir_endpoint_tokens(col_first, title_head),
            _expand_dir_endpoint_tokens(col_last, title_tail),
        ))

    # 11K / 11K-E hafta sonu: Kentkart "ÇOMÜDARDANOS", tablo "Kepez TOKİ" yazar (aynı güney uç)
    has_dardanos_in_route = any("DARDANOS" in cs or "DARDANOS" in ce for cs, ce in dir_pairs)
    if not has_dardanos_in_route:
        if "DARDANOS" in s_tok:
            s_tok = set(s_tok) | STOP_ALIASES["TOKI"]
        if "DARDANOS" in e_tok:
            e_tok = set(e_tok) | STOP_ALIASES["TOKI"]

    scores: list[int] = []
    for c_start, c_end in dir_pairs:
        match_s = sum(1 for t in s_tok if t in c_start)
        match_e = sum(1 for t in e_tok if t in c_end)
        wrong_s = sum(1 for t in s_tok if t in c_end)
        wrong_e = sum(1 for t in e_tok if t in c_start)
        scores.append(match_s * 3 + match_e * 3 - wrong_s * 2 - wrong_e * 2)

    best_idx = max(range(len(scores)), key=lambda i: scores[i])
    best_score = scores[best_idx]
    # Eşitlik veya sıfır skor varsa yön belirsiz kabul edilir
    if best_score <= 0 or scores.count(best_score) > 1:
        return None
    return best_idx


def match_direction_indices(route: dict[str, Any], start_stop: str) -> list[int]:
    """Ç10 gibi çok yönlü tarifelerde aynı kalkış durağını paylaşan yönlerin tamamını döner."""
    dirs = route.get("directions") or []
    if len(dirs) <= 1:
        return [0] if dirs else []
    s_tok = expand_stop_tokens(start_stop)
    if not s_tok:
        return []
    dir_pairs: list[tuple[set[str], set[str]]] = []
    for d in dirs:
        cols = d.get("columns") or []
        col_first = cols[0] if cols else ""
        col_last = cols[-1] if cols else ""
        title = d.get("title", "")
        title_head = title.split("→")[0] if "→" in title else col_first
        title_tail = title.split("→")[1] if "→" in title else col_last
        dir_pairs.append((
            _expand_dir_endpoint_tokens(col_first, title_head),
            _expand_dir_endpoint_tokens(col_last, title_tail),
        ))
    has_dardanos_in_route = any("DARDANOS" in cs or "DARDANOS" in ce for cs, ce in dir_pairs)
    if not has_dardanos_in_route and "DARDANOS" in s_tok:
        s_tok = set(s_tok) | STOP_ALIASES["TOKI"]

    scores = [
        sum(1 for t in s_tok if t in c_start) * 3 - sum(1 for t in s_tok if t in c_end) * 2
        for c_start, c_end in dir_pairs
    ]
    best_score = max(scores)
    if best_score <= 0:
        return []
    idxs = [i for i, sc in enumerate(scores) if sc == best_score]
    return idxs if len(idxs) < len(dirs) else []


def _first_departure_min(times: list[Any]) -> int | None:
    """Sadece son sütunda (Varış) tek saat olan satırları (örn. Ç4 ['','','08:00']) kalkış saymaz."""
    first_col = -1
    first_min: int | None = None
    for idx, t_str in enumerate(times or []):
        m = parse_clock_min(str(t_str))
        if m is not None:
            first_col = idx
            first_min = m
            break
    if first_min is None:
        return None
    if len(times) >= 2 and first_col == len(times) - 1:
        return None
    return first_min


def extract_dir_departures(route: dict[str, Any], dir_idx: int | None) -> list[int]:
    dirs = route.get("directions") or []
    if not dirs:
        return []
    targets = [dirs[dir_idx]] if (dir_idx is not None and 0 <= dir_idx < len(dirs)) else dirs
    mins: set[int] = set()
    for d in targets:
        for trip in d.get("trips") or []:
            m = _first_departure_min(trip.get("times") or [])
            if m is not None:
                mins.add(m)
    return sorted(mins)


def estimate_route_duration_min(route: dict[str, Any] | None, dir_idx: int | None = None) -> int:
    """Tarifedeki kalkış->varış farklarından hattın gerçek sefer süresini (medyan dakika) hesaplar."""
    if not route:
        return 35
    dirs = route.get("directions") or []
    targets = [dirs[dir_idx]] if (dir_idx is not None and 0 <= dir_idx < len(dirs)) else dirs
    durs: list[int] = []
    for d in targets:
        for trip in d.get("trips") or []:
            clocks = [parse_clock_min(str(t)) for t in (trip.get("times") or [])]
            valid = [m for m in clocks if m is not None]
            if len(valid) >= 2:
                diff = (valid[-1] - valid[0]) % 1440
                if 12 <= diff <= 115:
                    durs.append(diff)
    if not durs:
        return 35
    durs.sort()
    return durs[len(durs) // 2]


CHECKPOINT_GENERIC_WORDS: set[str] = {
    "KALKIS", "VARIS", "DURAK", "DURAGI", "SON", "ILK", "SAAT", "SAATI",
    "HASTANE", "HASTANESI", "FAKULTESI", "CADDESI", "SOKAK", "MAHALLESI", "MEVKII",
}


def resolve_column_stop_index(stops: list[dict[str, Any]], col_name: str) -> int:
    """Tarife ara sütun adını (örn. İskele, Kepez Meydan, Araştırma Hastanesi) Kentkart durak indeksine eşler."""
    if len(stops) < 3 or not (col_name or "").strip():
        return -1
    col_words = [
        normalize_tr(w)
        for w in re.split(r"[\s/\-.,()]+", col_name)
        if w
    ]
    col_words = [w for w in col_words if len(w) >= 2 and w not in CHECKPOINT_GENERIC_WORDS]
    col_clean = "".join(col_words)
    col_aliases = expand_stop_tokens(col_name)
    if not col_clean and not col_aliases:
        return -1

    specific_words = [w for w in col_words if w != "KEPEZ"]
    best_idx = -1
    best_score = 0
    for i, s in enumerate(stops):
        stop_norm = normalize_tr(str(s.get("name") or ""))
        if not stop_norm:
            continue
        score = 0
        if len(col_clean) >= 4 and stop_norm == col_clean:
            score += 120
        elif len(col_clean) >= 5 and (col_clean in stop_norm or stop_norm in col_clean):
            score += 80
        for w in specific_words:
            if len(w) >= 3 and w in stop_norm:
                score += 35
        if "KEPEZ" in col_words and "KEPEZ" in stop_norm:
            score += 30 if not specific_words else 8
        if col_clean == "KEPEZMEYDAN" and "KEPEZBELEDIYE" in stop_norm:
            score += 45
        if score == 0 and ("ARASTIRMA" in col_clean or "ARASTIMA" in col_clean):
            # ÇOMÜ Araştırma Hastanesi durağı Kentkart Ç1/Ç3/Ç4/Ç8 güzergâhlarında "KREŞ" olarak geçer
            # (TIPFAK kullan -> "İMAM HATİP" kelimesindeki "TIP" ile yanlış eşleşmez!)
            if "TIPFAK" in stop_norm or "ARASTIRMA" in stop_norm:
                score += 45
            elif "KRES" in stop_norm:
                score += 30
        if score == 0 and col_aliases:
            s_toks = expand_stop_tokens(str(s.get("name") or ""))
            hits = sum(1 for a in col_aliases if a in s_toks)
            if hits > 0:
                score += hits * 6
        if score > best_score:
            best_score = score
            best_idx = i
    return best_idx if best_score >= 25 else -1


def build_direction_checkpoint_anchors(
    stops: list[dict[str, Any]],
    cum_dist: list[float],
    tt_dir: dict[str, Any] | None,
) -> list[tuple[int, float]]:
    """
    Tarife yönündeki ara sütunlardan monoton ve fiziksel olarak tutarlı (stop_idx, medyan_dk)
    kontrol noktaları üretir. 1-2 duraklık 5 dk yuvarlama sapmalarını (< 8.5–10 km/s) filtreler.
    """
    if not tt_dir or not stops or len(stops) < 3 or len(cum_dist) != len(stops):
        return []
    cols = tt_dir.get("columns") or []
    trips = tt_dir.get("trips") or []
    if len(cols) < 3 or not trips:
        return []

    n_stops = len(stops)
    col_stop_idxs: list[int] = []
    for ci, cname in enumerate(cols):
        if ci == 0:
            col_stop_idxs.append(0)
        elif ci == len(cols) - 1:
            col_stop_idxs.append(n_stops - 1)
        else:
            col_stop_idxs.append(resolve_column_stop_index(stops, str(cname)))

    col_deltas: dict[int, list[int]] = {ci: [] for ci in range(len(cols))}
    for tr in trips:
        times = tr.get("times") or []
        if not times:
            continue
        t0 = parse_clock_min(str(times[0]))
        if t0 is None:
            continue
        col_deltas[0].append(0)
        t0_eff = service_order_min(t0)
        prev_eff = t0_eff
        for ci in range(1, min(len(cols), len(times))):
            tm = parse_clock_min(str(times[ci]))
            if tm is None:
                continue
            eff = service_order_min(tm)
            if eff < prev_eff - 720:
                eff += 1440
            delta = eff - t0_eff
            if 0 < delta <= 120:
                col_deltas[ci].append(delta)
                prev_eff = eff

    raw_anchors: list[tuple[int, float]] = []
    for ci in range(len(cols)):
        si = col_stop_idxs[ci]
        deltas = sorted(col_deltas[ci])
        if si < 0 or not deltas:
            continue
        if ci > 0 and len(deltas) < 2 and len(trips) >= 3:
            continue
        med_min = float(deltas[len(deltas) // 2])
        if not raw_anchors or (si > raw_anchors[-1][0] and med_min > raw_anchors[-1][1]):
            raw_anchors.append((si, med_min))

    if len(raw_anchors) < 3:
        return []

    # 1-2 duraklık 5 dk yuvarlama sapmalarını (örn. 400m -> 5 dk = 4.8 km/s) filtrele
    cleaned: list[tuple[int, float]] = [raw_anchors[0]]
    for k in range(1, len(raw_anchors) - 1):
        si, tm = raw_anchors[k]
        prev_si, prev_tm = cleaned[-1]
        seg_m = cum_dist[si] - cum_dist[prev_si]
        dt_min = tm - prev_tm
        speed_kmh = (seg_m / 1000.0) / (dt_min / 60.0) if dt_min > 0 else 99.0
        if (si - prev_si <= 2 and speed_kmh < 10.0) or (seg_m < 1800.0 and speed_kmh < 8.5):
            continue
        cleaned.append((si, tm))
    cleaned.append(raw_anchors[-1])
    return cleaned if len(cleaned) >= 3 else []


def interpolate_checkpoint_offset_sec(
    anchors: list[tuple[int, float]],
    cum_dist: list[float],
    stop_idx: int,
) -> int:
    """Doğrulanmış (stop_idx, dk) ara kontrol noktaları arasında parçalı doğrusal süre enterpolasyonu."""
    if not anchors or stop_idx <= anchors[0][0]:
        return max(0, int(round(anchors[0][1] * 60.0))) if anchors else 0
    if stop_idx >= anchors[-1][0]:
        return max(60, int(round(anchors[-1][1] * 60.0)))
    for ai in range(len(anchors) - 1):
        s0, t0 = anchors[ai]
        s1, t1 = anchors[ai + 1]
        if s0 <= stop_idx <= s1:
            seg_d = cum_dist[s1] - cum_dist[s0]
            if seg_d > 10.0:
                f_d = max(0.0, min(1.0, (cum_dist[stop_idx] - cum_dist[s0]) / seg_d))
            else:
                f_d = max(0.0, min(1.0, (stop_idx - s0) / float(max(1, s1 - s0))))
            f_i = max(0.0, min(1.0, (stop_idx - s0) / float(max(1, s1 - s0))))
            frac = max(0.0, min(1.0, 0.70 * f_d + 0.30 * f_i))
            return max(60, int(round((t0 + frac * (t1 - t0)) * 60.0)))
    return 0


def estimate_dir_headway_min(departures: list[int]) -> int:
    """Sefer kalkış aralıklarının medyanını döndürür (sık hatlarda snap/eşleşme toleransını sıkılaştırmak için)."""
    if len(departures) < 3:
        return 30
    ordered = sorted(service_order_min(m) for m in departures)
    gaps = [ordered[i] - ordered[i - 1] for i in range(1, len(ordered)) if 3 <= (ordered[i] - ordered[i - 1]) <= 90]
    if not gaps:
        return 30
    gaps.sort()
    return gaps[len(gaps) // 2]


def snap_to_candidates(raw_min: int, candidates: list[int], max_diff_min: int) -> int:
    """Asimetrik tarife hizalaması: 0..+max_diff gecikmeyi planlı kalkışa oturtur, erken yönde en fazla 1 dk alır."""
    if not candidates or max_diff_min <= 0:
        return raw_min
    best_m = raw_min
    best_abs = max_diff_min + 1
    for m in candidates:
        signed_diff = ((raw_min - m + 720) % 1440) - 720
        if -1 <= signed_diff <= max_diff_min:
            ad = abs(signed_diff)
            if ad < best_abs:
                best_abs = ad
                best_m = m
    return best_m if best_abs <= max_diff_min else raw_min


def hungarian_min_assignment(cost_matrix: list[list[float]], unassigned_cost: float) -> list[int]:
    """
    Klasik Kuhn-Munkres (Macar) algoritması ile her araca en fazla bir benzersiz dosya atar.
    Dönüş: assigned[i] = dosya sütun indeksi veya atanmadıysa -1.
    """
    n_rows = len(cost_matrix)
    if n_rows == 0:
        return []
    n_cols = len(cost_matrix[0])
    # Her satır için bir "atanmamış" (dummy) sütun ekle -> toplam sütun m = n_cols + n_rows
    total_cols = n_cols + n_rows
    INF = 1e9

    u = [0.0] * (n_rows + 1)
    v = [0.0] * (total_cols + 1)
    p = [0] * (total_cols + 1)
    way = [0] * (total_cols + 1)

    for i in range(1, n_rows + 1):
        p[0] = i
        j0 = 0
        minv = [INF] * (total_cols + 1)
        used = [False] * (total_cols + 1)
        row_costs = cost_matrix[i - 1]
        while True:
            used[j0] = True
            i0 = p[j0]
            delta = INF
            j1 = 0
            r_c = cost_matrix[i0 - 1]
            for j in range(1, total_cols + 1):
                if used[j]:
                    continue
                if j <= n_cols:
                    cij = r_c[j - 1]
                else:
                    cij = unassigned_cost if (j - n_cols) == i0 else (unassigned_cost + 0.01)
                cur = cij - u[i0] - v[j]
                if cur < minv[j]:
                    minv[j] = cur
                    way[j] = j0
                if minv[j] < delta:
                    delta = minv[j]
                    j1 = j
            for j in range(total_cols + 1):
                if used[j]:
                    u[p[j]] += delta
                    v[j] -= delta
                else:
                    minv[j] -= delta
            j0 = j1
            if p[j0] == 0:
                break
        while True:
            j1 = way[j0]
            p[j0] = p[j1]
            j0 = j1
            if j0 == 0:
                break

    assigned = [-1] * n_rows
    for j in range(1, n_cols + 1):
        if p[j] > 0:
            r_idx = p[j] - 1
            if cost_matrix[r_idx][j - 1] < unassigned_cost:
                assigned[r_idx] = j - 1
    return assigned


def _infer_dosya_operator(dosya: str, bld_ratio: float, kpz_ratio: float) -> str:
    """Dosyanın beklenen işletmeci tipini döndürür: 'KPZ_BLD', 'BLD' veya 'OHO'."""
    norm_d = normalize_tr(dosya)
    if norm_d == "KPZBLD" or kpz_ratio >= 0.5:
        return "KPZ_BLD"
    if norm_d == "BLD" or bld_ratio >= 0.5:
        return "BLD"
    # Yeni sitede Ç1/Ç3/960 üzerindeki 'Ç10 3', 'Ç10 6', 'Ç960 1' satırlarında BLD yazmasa da bunlar BLD araçlarıdır
    if norm_d.startswith("C10") or norm_d.startswith("C960"):
        return "BLD"
    return "OHO"


def _match_trips_unique(
    resolved_trips: list[tuple[int, list[int]]],
    sched_by_dir: dict[int, list[int]],
    max_diff: int,
) -> tuple[int, float, float, set[tuple[int, int]]]:
    """
    Her planlı tarife seferini en fazla 1 gözleme eşleştirir (bire-bir açgözlü en yakın çift).
    Dönüş: (eşleşen_sayı, toplam_dakika_hatası, toplam_yakınlık_kazancı, eşleşen_(dir_idx, sched_idx)_kümesi).
    """
    pairs: list[tuple[int, int, int, int]] = []
    for ti, (sm, d_idxs) in enumerate(resolved_trips):
        target_dirs = d_idxs if d_idxs else list(sched_by_dir.keys())
        for di in target_dirs:
            cands = sched_by_dir.get(di) or []
            for si, c in enumerate(cands):
                diff = circular_min_diff(sm, c)
                if diff <= max_diff:
                    pairs.append((diff, ti, di, si))
    if not pairs:
        return 0, 0.0, 0.0, set()
    pairs.sort()
    used_t: set[int] = set()
    used_s: set[tuple[int, int]] = set()
    matched = 0
    err_sum = 0.0
    gain_sum = 0.0
    for diff, ti, di, si in pairs:
        if ti in used_t or (di, si) in used_s:
            continue
        used_t.add(ti)
        used_s.add((di, si))
        matched += 1
        err_sum += diff
        # Tam isabet (0-2 dk) komşu dosyadan (7 dk) belirgin şekilde yüksek puan alır, yoğun trafik (8-12 dk) yine korunur
        gain_sum += max(1.0, 12.5 - diff * 0.78 - 0.012 * diff * diff)
    return matched, err_sum, gain_sum, used_s


CROSS_SRC_LINE_MAP: dict[str, str] = {
    "C11KE": "11KE",
    "11KE": "11KE",
    "C11K": "11K",
    "11K": "11K",
    "C3E": "C3EKS",
    "C960": "960",
}

EXPLICIT_OHO_PLATE_RE = re.compile(r"^17HO?\d+$")


def is_explicit_oho_plate(plate: str, is_bld: bool) -> bool:
    return (not is_bld) and bool(EXPLICIT_OHO_PLATE_RE.match(normalize_tr(plate)))


def is_strict_bld_cross_dosya(dosya: str) -> bool:
    nd = normalize_tr(dosya)
    return nd.startswith("C10") or nd.startswith("C960")


def parse_cross_line_source(dosya: str) -> tuple[str, str] | None:
    if "-" not in dosya:
        return None
    left, right = dosya.rsplit("-", 1)
    src_norm = normalize_tr(left)
    src_num = right.strip()
    if not src_norm or not src_num or not src_num.isdigit():
        return None
    return (CROSS_SRC_LINE_MAP.get(src_norm, src_norm), src_num)


def solve_unique_dosyas_for_line(
    route: dict[str, Any],
    trips_by_plate: dict[str, list[dict[str, str]]],
    fleet: FleetLookup,
    source_hints: dict[tuple[str, str], str] | None = None,
) -> dict[str, str]:
    """
    Bir hattın gün içindeki TÜM araçlarını toplu değerlendirir:
    - Numaralı dosyalar + KPZ BLD / BLD özel seferleri + İlave seferleri tek çatı altında çözer.
    - 1. Aşama: Kaydırılmış negatif-korumalı maliyetle Macar (Hungarian) ataması -> 1 seferlik araç
      asla 14 seferlik asıl aracın dosyasını çalamaz!
    - Sıkı işletmeci kuralı: Kepez BLD araçları KPZ BLD seferlerine, BLD araçları BLD dosyalarına,
      ÖHO araçları ÖHO dosyalarına yönlendirilir.
    - 2. Aşama: Arıza/vardiya değişimiyle aynı dosyada çakışmayan saatlerde çalışan yedek araçları
      ve İlave sefer araçlarını (örn. ÇT1 17 AEK 778) eşleştirir.
    """
    dirs = route.get("directions") or []
    if not dirs or not trips_by_plate:
        return {}

    # dosya -> {dir_idx: [dep_min, ...]}, dosya -> [bld_yes, kpz_yes, total]
    dosya_sched: dict[str, dict[int, list[int]]] = {}
    dosya_op_counts: dict[str, list[int]] = {}
    ilave_mins: list[int] = []

    for d_idx, d in enumerate(dirs):
        for trip in d.get("trips") or []:
            raw_dosya = str(trip.get("dosya") or "").strip()
            raw_bld = str(trip.get("bld") or "").strip()
            first_min = _first_departure_min(trip.get("times") or [])
            if first_min is None:
                continue

            norm_d = normalize_tr(raw_dosya)
            # ÇT1 gibi hatlardaki 'İlave' satırlarını hem özel ilave havuzuna al hem ayrı tut
            # (birden fazla araç sabah/akşam ilave yapabildiği için 1-to-1 kolonda kilitlenmesin)
            if norm_d == "ILAVE":
                ilave_mins.append(first_min)
                continue

            key = raw_dosya if raw_dosya else raw_bld
            if not key:
                continue

            dosya_sched.setdefault(key, {}).setdefault(d_idx, []).append(first_min)
            cnt = dosya_op_counts.setdefault(key, [0, 0, 0])
            cnt[2] += 1
            bu = raw_bld.upper()
            if "KPZ" in bu:
                cnt[1] += 1
                cnt[0] += 1
            elif "BLD" in bu:
                cnt[0] += 1

    # Hat notlarındaki İLAVE saatlerini de ilave havuzuna ekle (geriye dönük uyumluluk)
    for note in route.get("notes") or []:
        if "ILAVE" not in normalize_tr(str(note)):
            continue
        for m in re.finditer(r"\b(\d{1,2}:\d{2})\b", str(note)):
            parsed = parse_clock_min(m.group(1))
            if parsed is not None:
                ilave_mins.append(parsed)

    plates = sorted(trips_by_plate.keys())
    if not dosya_sched and not ilave_mins:
        return {}

    dosya_list = sorted(dosya_sched.keys())
    dosya_op = {
        d: _infer_dosya_operator(
            d,
            dosya_op_counts[d][0] / max(1, dosya_op_counts[d][2]),
            dosya_op_counts[d][1] / max(1, dosya_op_counts[d][2]),
        )
        for d in dosya_list
    }
    has_kpz_dosya = any(op == "KPZ_BLD" for op in dosya_op.values())
    has_bld_dosya = any(op == "BLD" for op in dosya_op.values())
    has_oho_dosya = any(op == "OHO" for op in dosya_op.values())
    has_mixed_bld = (has_bld_dosya or has_kpz_dosya) and has_oho_dosya

    # Hattın sefer sıklığına göre eşleştirme toleransı (Ç4/11K-E sık hatlarda 15 dk, orta 17 dk, seyrek 20 dk)
    all_deps = extract_dir_departures(route, 0 if dirs else None)
    headway = estimate_dir_headway_min(all_deps)
    if headway <= 10:
        max_diff = 15
    elif headway <= 15:
        max_diff = 17
    else:
        max_diff = 20

    n_dirs = len(dirs)
    orientations = [False, True] if n_dirs == 2 else [False]

    # Maliyet ölçeği: BASE = 200.0 (tüm geçerli maliyetler < UNASSIGNED = 200.0).
    # 0'a tabanlama YOK — böylece 14 seferli araç (-130 kazanç) 1 seferli aracı (-5 kazanç) ezer!
    UNASSIGNED = 200.0
    INF_COST = 1e6

    best_result: dict[str, str] = {}
    best_slots_by_dosya: dict[str, set[tuple[int, int]]] = {}
    best_resolved_by_plate: dict[str, list[tuple[int, list[int]]]] = {}
    best_total_score = 1e18

    if dosya_list:
        for flip_dir in orientations:
            cost_matrix: list[list[float]] = []
            slots_matrix: list[list[set[tuple[int, int]]]] = []
            resolved_by_plate: dict[str, list[tuple[int, list[int]]]] = {}

            for plate in plates:
                p_trips = trips_by_plate[plate]
                p_is_kpz = fleet.is_kepez_bld(plate)
                p_is_bld = fleet.is_bld(plate)
                p_is_explicit_oho = is_explicit_oho_plate(plate, p_is_bld)

                resolved_trips: list[tuple[int, list[int]]] = []
                for t in p_trips:
                    sm = parse_clock_min(t.get("startTime", ""))
                    if sm is None:
                        continue
                    d_idxs = match_direction_indices(route, t.get("from", ""))
                    if not d_idxs and n_dirs == 2:
                        raw_dir = str(t.get("dir") or "").strip()
                        if raw_dir == "0":
                            d_idxs = [1 if flip_dir else 0]
                        elif raw_dir == "1":
                            d_idxs = [0 if flip_dir else 1]
                    elif not d_idxs and n_dirs == 1:
                        d_idxs = [0]
                    resolved_trips.append((sm, d_idxs))
                resolved_by_plate[plate] = resolved_trips

                row_costs: list[float] = []
                row_slots: list[set[tuple[int, int]]] = []

                is_single_dosya = len(dosya_list) == 1
                for dosya in dosya_list:
                    sched_by_dir = dosya_sched[dosya]
                    matched, err_sum, gain_sum, matched_slots = _match_trips_unique(resolved_trips, sched_by_dir, max_diff)
                    if matched == 0:
                        row_costs.append(INF_COST)
                        row_slots.append(set())
                        continue

                    total_obs = len(resolved_trips)
                    avg_err = err_sum / matched
                    unmatched_cnt = total_obs - matched
                    unmatched_ratio = unmatched_cnt / total_obs

                    cross_src = parse_cross_line_source(dosya) if source_hints else None
                    cross_known = source_hints.get((plate, cross_src[0])) if (source_hints and cross_src) else None
                    cross_matches = bool(cross_known and cross_src and cross_known == cross_src[1])
                    cross_conflicts = bool(cross_known and not cross_matches)

                    if unmatched_ratio > 0.70 and not (matched >= 3 and avg_err <= 9.0) and not cross_matches:
                        row_costs.append(INF_COST)
                        row_slots.append(set())
                        continue
                    single_match_max_err = 18.0 if (is_single_dosya or cross_matches) else min(10.0, float(max_diff))
                    if matched == 1 and avg_err > single_match_max_err:
                        row_costs.append(INF_COST)
                        row_slots.append(set())
                        continue
                    overall_max_err = 18.0 if (is_single_dosya or cross_matches) else 14.5
                    if avg_err > overall_max_err:
                        row_costs.append(INF_COST)
                        row_slots.append(set())
                        continue

                    # İşletmeci uyumu cezası / ödülü
                    op = dosya_op[dosya]
                    if (op == "KPZ_BLD" and not p_is_kpz) or (is_strict_bld_cross_dosya(dosya) and not p_is_bld):
                        row_costs.append(INF_COST)
                        row_slots.append(set())
                        continue
                    op_adj = 0.0
                    if has_kpz_dosya and p_is_kpz:
                        op_adj = -14.0 if op == "KPZ_BLD" else 35.0
                    elif has_mixed_bld and p_is_bld and op == "OHO":
                        op_adj = 22.0
                    elif p_is_explicit_oho and op in ("BLD", "KPZ_BLD"):
                        op_adj = 40.0
                    elif has_mixed_bld and (not p_is_bld) and op in ("BLD", "KPZ_BLD"):
                        op_adj = 26.0
                    cross_adj = -14.0 if cross_matches else (18.0 if cross_conflicts else 0.0)

                    # Her tekil eşleşen sefer yakınlığına göre güçlü ödül verir; 1 seferlik aday hafif ödül alır
                    if matched == 1:
                        if is_single_dosya or cross_matches:
                            gain = max(4.5, 14.0 - avg_err * 0.45)
                        else:
                            gain = max(0.5, 6.0 - avg_err * 0.55)
                    else:
                        gain = gain_sum

                    if is_single_dosya:
                        unmatched_pen = unmatched_cnt * 0.8 + unmatched_ratio * 2.0
                    else:
                        unmatched_pen = unmatched_cnt * 2.2 + unmatched_ratio * 8.0
                    cost = UNASSIGNED - gain + unmatched_pen + op_adj + cross_adj

                    if cost < UNASSIGNED - 0.5:
                        row_costs.append(cost)
                        row_slots.append(matched_slots)
                    else:
                        row_costs.append(INF_COST)
                        row_slots.append(set())

                cost_matrix.append(row_costs)
                slots_matrix.append(row_slots)

            assigned = hungarian_min_assignment(cost_matrix, UNASSIGNED)
            total_obj = 0.0
            mapping: dict[str, str] = {}
            used_slots: dict[str, set[tuple[int, int]]] = {}
            for i, col in enumerate(assigned):
                if col >= 0:
                    total_obj += cost_matrix[i][col]
                    d_name = dosya_list[col]
                    mapping[plates[i]] = d_name
                    used_slots.setdefault(d_name, set()).update(slots_matrix[i][col])
                else:
                    total_obj += UNASSIGNED

            if total_obj < best_total_score:
                best_total_score = total_obj
                best_result = mapping
                best_slots_by_dosya = used_slots
                best_resolved_by_plate = resolved_by_plate

    # 2. Aşama: Özel çoklu-araç havuzları & çakışmayan vardiya/arıza yedeği eşleştirmesi
    # (a) İlave seferler (birden fazla araç sabah/akşam İlave yapabilir — örn. ÇT1 17 AEK 778)
    if ilave_mins:
        for plate in plates:
            if plate in best_result:
                continue
            p_trips = trips_by_plate[plate]
            ilave_hits = sum(
                1
                for t in p_trips
                if (sm := parse_clock_min(t.get("startTime", ""))) is not None
                and any(circular_min_diff(sm, im) <= 18 for im in ilave_mins)
            )
            if ilave_hits >= 1:
                best_result[plate] = "İlave"

    # (b) Aynı dosyada çakışmayan saatlerde çalışan yedek/devralan araçlar
    # (örn. sabah 1 sefer yapıp arıza yapan araç + yerine geçen asıl araç, veya gece vardiyası)
    if dosya_list:
        for plate in plates:
            if plate in best_result:
                continue
            resolved_trips = best_resolved_by_plate.get(plate) or []
            if not resolved_trips:
                continue
            p_is_kpz = fleet.is_kepez_bld(plate)
            p_is_bld = fleet.is_bld(plate)
            p_is_explicit_oho = is_explicit_oho_plate(plate, p_is_bld)

            best_backup_dosya = ""
            best_backup_score = 1e9
            best_backup_slots: set[tuple[int, int]] = set()

            for dosya in dosya_list:
                op = dosya_op[dosya]
                if op == "KPZ_BLD" and not p_is_kpz:
                    continue
                if is_strict_bld_cross_dosya(dosya) and not p_is_bld:
                    continue
                cross_src = parse_cross_line_source(dosya) if source_hints else None
                cross_known = source_hints.get((plate, cross_src[0])) if (source_hints and cross_src) else None
                if cross_known and cross_src and cross_known != cross_src[1]:
                    continue
                op_mismatch = (has_mixed_bld and p_is_bld and op == "OHO") or (
                    (not p_is_bld) and op in ("BLD", "KPZ_BLD") and (has_mixed_bld or p_is_explicit_oho)
                )

                sched_by_dir = dosya_sched[dosya]
                matched, err_sum, _gain_sum, matched_slots = _match_trips_unique(resolved_trips, sched_by_dir, min(max_diff, 16))
                if matched == 0:
                    continue

                # Asıl aracın ZATEN yaptığı aynı planlı seferlerle çakışmamalı!
                taken_slots = best_slots_by_dosya.get(dosya) or set()
                free_slots = matched_slots - taken_slots
                if not free_slots:
                    continue
                if len(free_slots) < max(1, (matched + 1) // 2):
                    continue

                avg_err = err_sum / matched
                if op_mismatch:
                    # Farklı işletmeci (örn. gece BLD aracının ÖHO 2. dosyayı devralması) yalnızca
                    # >=2 çakışmayan seferde çok yüksek doğrulukla (<=4 dk) kabul edilir
                    if not (len(free_slots) >= 2 and avg_err <= 4.0 and (matched / len(resolved_trips)) >= 0.70):
                        continue
                if matched == 1 and avg_err > 5.0:
                    continue
                if matched >= 2 and avg_err > 10.0:
                    continue
                if len(resolved_trips) >= 3 and (matched / len(resolved_trips)) < 0.40 and not (len(free_slots) >= 2 and avg_err <= 3.0):
                    continue

                score = avg_err - len(free_slots) * 3.5 + (6.0 if op_mismatch else 0.0)
                if score < best_backup_score:
                    best_backup_score = score
                    best_backup_dosya = dosya
                    best_backup_slots = free_slots

            if best_backup_dosya:
                best_result[plate] = best_backup_dosya
                best_slots_by_dosya.setdefault(best_backup_dosya, set()).update(best_backup_slots)

    return best_result


class TripHistoryCollector:
    def __init__(
        self,
        out_dir: Path,
        timetables_path: Path | None,
        fleet_path: Path | None,
        workers: int = 8,
        retention_days: int = 0,
    ) -> None:
        self.out_dir = out_dir
        self.out_dir.mkdir(parents=True, exist_ok=True)
        self.timetables_path = timetables_path
        self.fleet = FleetLookup(fleet_path)
        self.workers = max(1, min(workers, 12))
        self.retention_days = max(0, retention_days)

        self.state_path = self.out_dir / "_state.json"
        self.index_path = self.out_dir / "index.json"
        self.plates_path = self.out_dir / "plates.json"
        self.garage_path = self.out_dir / "garage.json"

        self.route_codes: list[str] = []
        # key=(line, dir) -> {"stops": [...], "stop_idx": {...}, "offsets": {...}, "start_name": ..., "end_name": ...}
        self.route_geom: dict[tuple[str, str], dict[str, Any]] = {}
        self.bus_state: dict[str, dict[str, Any]] = {}
        self.garage_service_date: str = ""
        self.garage_vehicles: dict[str, dict[str, Any]] = {}
        self._restored_pending_garage: dict[str, dict[str, Any]] = {}
        self.daily_cache: dict[str, list[dict[str, str]]] = {}
        self.dirty_dates: set[str] = set()
        self.new_trips_added: int = 0
        self.tt_cache_date: str = ""
        self.tt_routes_map: dict[str, dict[str, Any]] = {}
        self.checkpoint_anchors_cache: dict[tuple[str, str, int], list[tuple[int, float]]] = {}

        self._load_state()
        self._load_garage()

    def _load_garage(self) -> None:
        if not self.garage_path.exists():
            return
        try:
            raw = json.loads(self.garage_path.read_text(encoding="utf-8"))
            self.garage_service_date = str(raw.get("serviceDate") or "").strip()
            for v in raw.get("vehicles") or []:
                plate = clean_plate(str(v.get("plate") or ""))
                if plate:
                    rec = dict(v)
                    if not rec.get("lastWorkedDate"):
                        rec["lastWorkedDate"] = self.garage_service_date
                    # Eski kayıtlarda inGarageGps=False iken kalmış sahte garageLat/Lng alanlarını temizle
                    if not rec.get("inGarageGps"):
                        rec.pop("garageLat", None)
                        rec.pop("garageLng", None)
                        rec.pop("garageAt", None)
                    pend = self._restored_pending_garage.get(plate)
                    if (
                        pend
                        and not rec.get("inGarageGps")
                        and str(pend.get("serviceDate") or "") == self.garage_service_date
                    ):
                        rec["_pendGarageTs"] = float(pend.get("ts") or 0.0)
                        rec["_pendGarageLat"] = float(pend.get("lat") or 0.0)
                        rec["_pendGarageLng"] = float(pend.get("lng") or 0.0)
                    self.garage_vehicles[plate] = rec
        except Exception:
            self.garage_service_date = ""
            self.garage_vehicles = {}

    def _load_state(self) -> None:
        if not self.state_path.exists():
            return
        try:
            raw = json.loads(self.state_path.read_text(encoding="utf-8"))
            buses = raw.get("buses")
            if isinstance(buses, dict):
                self.bus_state = buses
            pg = raw.get("pendingGarage")
            if isinstance(pg, dict):
                self._restored_pending_garage = pg
        except Exception:
            self.bus_state = {}
            self._restored_pending_garage = {}

    def _save_state(self, now_dt: datetime) -> None:
        cutoff_ts = now_dt.timestamp() - 6 * 3600
        trimmed = {
            plate: st
            for plate, st in self.bus_state.items()
            if float(st.get("lastSeenTs", 0)) >= cutoff_ts
        }
        self.bus_state = trimmed
        pending_garage: dict[str, dict[str, Any]] = {}
        pend_cutoff = now_dt.timestamp() - 45 * 60
        for plate, g_rec in self.garage_vehicles.items():
            if g_rec.get("inGarageGps"):
                continue
            pts = float(g_rec.get("_pendGarageTs") or 0.0)
            plat = float(g_rec.get("_pendGarageLat") or 0.0)
            plng = float(g_rec.get("_pendGarageLng") or 0.0)
            if pts >= pend_cutoff and plat != 0.0 and plng != 0.0:
                pending_garage[plate] = {
                    "ts": pts,
                    "lat": plat,
                    "lng": plng,
                    "serviceDate": self.garage_service_date,
                }
        payload = {
            "updatedAt": now_dt.isoformat(timespec="seconds"),
            "buses": trimmed,
            "pendingGarage": pending_garage,
        }
        self.state_path.write_text(
            json.dumps(payload, ensure_ascii=False, separators=(",", ":")),
            encoding="utf-8",
        )

    def _load_day_trips(self, date_str: str) -> list[dict[str, str]]:
        if date_str in self.daily_cache:
            return self.daily_cache[date_str]
        p = self.out_dir / f"{date_str}.json"
        trips: list[dict[str, str]] = []
        if p.exists():
            try:
                raw = json.loads(p.read_text(encoding="utf-8"))
                for t in raw.get("trips") or []:
                    plate = clean_plate(str(t.get("plate") or ""))
                    line = str(t.get("line") or "").strip()
                    st = str(t.get("startTime") or "").strip()
                    d = str(t.get("dir") or "").strip()
                    dosya = str(t.get("dosya") or "").strip()
                    frm = str(t.get("from") or "").strip()
                    if plate and line and parse_clock_min(st) is not None:
                        entry = {"plate": plate, "line": line, "startTime": st}
                        if d:
                            entry["dir"] = d
                        if frm:
                            entry["from"] = frm
                        if dosya:
                            entry["dosya"] = dosya
                        trips.append(entry)
            except Exception:
                trips = []
        self.daily_cache[date_str] = trips
        return trips

    def _is_duplicate_trip(
        self,
        date_str: str,
        plate: str,
        line: str,
        direction: str,
        start_min: int,
        route_dur_min: int = 35,
    ) -> bool:
        norm_line = normalize_tr(line)
        trips = self._load_day_trips(date_str)
        # Uzun hatlarda (örn. Ç1/Ç3/11K = 70-75 dk) yolculuğun ortasında tekrar yakalanan araç
        # ikinci sahte sefer olarak kaydedilmesin!
        same_dir_window = max(22, min(55, int(round(route_dur_min * 0.72))))
        for existing in trips:
            if existing["plate"] != plate:
                continue
            if normalize_tr(existing["line"]) != norm_line:
                continue
            ex_dir = existing.get("dir", "")
            ex_min = parse_clock_min(existing["startTime"])
            if ex_min is None:
                continue
            window = same_dir_window if (not ex_dir or ex_dir == direction) else 8
            if circular_min_diff(ex_min, start_min) <= window:
                return True
        return False

    def _record_trip(
        self,
        date_str: str,
        plate: str,
        line: str,
        direction: str,
        start_stop: str,
        start_min: int,
        route_dur_min: int = 35,
    ) -> bool:
        if self._is_duplicate_trip(date_str, plate, line, direction, start_min, route_dur_min):
            return False
        trips = self._load_day_trips(date_str)
        entry: dict[str, str] = {
            "plate": plate,
            "line": line,
            "startTime": format_clock_min(start_min),
        }
        if direction:
            entry["dir"] = direction
        if start_stop:
            entry["from"] = start_stop
        trips.append(entry)
        self.dirty_dates.add(date_str)
        self.new_trips_added += 1
        return True

    def _refresh_timetable_cache(self, now_dt: datetime) -> None:
        service_dt = now_dt - timedelta(hours=SERVICE_DAY_CUTOFF_HOURS)
        d_str = service_dt.strftime("%Y-%m-%d")
        if d_str != self.tt_cache_date:
            self.tt_routes_map = load_timetable_routes(self.timetables_path, service_dt)
            self.tt_cache_date = d_str
            self.checkpoint_anchors_cache.clear()

    def _locate_bus_on_route(
        self,
        geom: dict[str, Any] | None,
        stop_id: str,
        lat: float,
        lng: float,
        route_dur_min: int = 35,
        checkpoint_anchors: list[tuple[int, float]] | None = None,
    ) -> tuple[int, int, float, int]:
        """(stop_idx, offset_sec, dist_from_start_m, stop_count) döndürür."""
        if not geom or not geom.get("stops"):
            return (1, 0, 999.0, 0)

        stops: list[dict[str, Any]] = geom["stops"]
        stop_count = len(stops)
        first = stops[0]
        dist_from_start = haversine_m(lat, lng, first["lat"], first["lng"])

        idx = geom["stop_idx"].get(stop_id, -1)
        best_i = 0
        best_d = 1e9
        for i, s in enumerate(stops):
            d = haversine_m(lat, lng, s["lat"], s["lng"])
            if d < best_d:
                best_d = d
                best_i = i
        if idx < 0:
            idx = best_i if best_d <= 1500.0 else 1
        elif 0 <= idx < stop_count:
            sid_d = haversine_m(lat, lng, stops[idx]["lat"], stops[idx]["lng"])
            if sid_d > 400.0 and best_d + 220.0 < sid_d:
                idx = best_i

        offset_sec: int | None = None
        if geom.get("offsets_valid", False):
            cand_off = geom["offsets"].get(stop_id)
            if cand_off is None or (idx > 0 and cand_off <= 0):
                sid_at_idx = stops[idx]["id"] if 0 <= idx < stop_count else ""
                cand = geom["offsets"].get(sid_at_idx)
                if cand is not None and (idx == 0 or cand > 0):
                    cand_off = cand
                else:
                    cand_off = None
            if cand_off is not None and idx > 0:
                last_sid = stops[-1]["id"] if stops else ""
                last_off = geom["offsets"].get(last_sid) or (max(geom["offsets"].values()) if geom["offsets"] else 0)
                if last_off and last_off > 120 and route_dur_min >= 15:
                    ratio = (last_off / 60.0) / float(route_dur_min)
                    if ratio < 0.75 or ratio > 1.15:
                        cand_off = int(round((cand_off / float(last_off)) * route_dur_min * 60.0))
            offset_sec = cand_off
        if offset_sec is None:
            if idx <= 0:
                offset_sec = 0
            elif (
                checkpoint_anchors
                and len(checkpoint_anchors) >= 3
                and geom.get("cum_dist")
                and len(geom["cum_dist"]) == stop_count
            ):
                offset_sec = interpolate_checkpoint_offset_sec(checkpoint_anchors, geom["cum_dist"], idx)
            elif stop_count > 1:
                idx_frac = min(1.0, max(0.0, idx / float(stop_count - 1)))
                cum = geom.get("cum_dist")
                if cum and len(cum) == stop_count and cum[-1] > 50.0:
                    dist_frac = min(1.0, max(0.0, cum[idx] / cum[-1]))
                    progress = 0.70 * dist_frac + 0.30 * idx_frac
                else:
                    progress = idx_frac
                offset_sec = max(60, int(round(progress * route_dur_min * 60)))
            else:
                offset_sec = 0

        return (idx, max(0, int(offset_sec)), dist_from_start, stop_count)

    def poll_once(self, include_geo: bool) -> int:
        now_dt = datetime.now(TRT)
        now_ts = now_dt.timestamp()
        self._refresh_timetable_cache(now_dt)

        if not self.route_codes:
            self.route_codes = fetch_route_list()
        if not self.route_codes:
            print("[WARN] Hat listesi alınamadı.", file=sys.stderr)
            return 0

        result_type = "111111" if include_geo else "001000"

        def worker(code: str) -> tuple[str, dict[str, Any] | None]:
            return (code, fetch_route_info(code, result_type))

        with concurrent.futures.ThreadPoolExecutor(max_workers=self.workers) as pool:
            results = list(pool.map(worker, self.route_codes))

        live_seen_this_poll: dict[str, tuple[str, str, int, int, float, int, str, str, float, float, str, bool, bool]] = {}

        for line, data in results:
            if not data:
                continue
            for p in data.get("pathList") or []:
                direction = str(p.get("direction") or "0").strip()
                geom_key = (line, direction)

                if include_geo:
                    raw_stops = p.get("busStopList") or []
                    if raw_stops:
                        parsed_stops: list[dict[str, Any]] = []
                        stop_idx_map: dict[str, int] = {}
                        offset_map: dict[str, int] = {}
                        for s in raw_stops:
                            sid = str(s.get("stopId") or "").strip()
                            sname = str(s.get("stopName") or "").strip()
                            try:
                                slat = float(s.get("lat") or 0)
                                slng = float(s.get("lng") or 0)
                            except ValueError:
                                continue
                            if not sid or (slat == 0.0 and slng == 0.0):
                                continue
                            stop_idx_map[sid] = len(parsed_stops)
                            parsed_stops.append({"id": sid, "name": sname, "lat": slat, "lng": slng})
                            raw_off = str(s.get("arrival_offset") or "").strip()
                            if raw_off.isdigit():
                                offset_map[sid] = int(raw_off)
                        if parsed_stops:
                            # Geometrik üçgen-sıçrama filtresi: Kentkart'ın yanlış koordinatlı duraklarını
                            # (Ç4 ANAFARTALAR KAMPÜSÜ, ÇT2 DARDANOS CAMİİ, Ç5 CEZAEVİ, 11Ç AHMET PİRİŞTİNA)
                            # gerçek komşu mesafesine indirger; Ç10/Ç13/Ç14/11K-E gerçek otoyol geçişlerini korur!
                            n_st = len(parsed_stops)
                            segs = [
                                haversine_m(
                                    parsed_stops[ci - 1]["lat"],
                                    parsed_stops[ci - 1]["lng"],
                                    parsed_stops[ci]["lat"],
                                    parsed_stops[ci]["lng"],
                                )
                                for ci in range(1, n_st)
                            ]
                            for ci in range(1, n_st - 1):
                                d_prev = segs[ci - 1]
                                d_next = segs[ci]
                                if d_prev > 1200.0 and d_next > 1200.0:
                                    bypass = haversine_m(
                                        parsed_stops[ci - 1]["lat"],
                                        parsed_stops[ci - 1]["lng"],
                                        parsed_stops[ci + 1]["lat"],
                                        parsed_stops[ci + 1]["lng"],
                                    )
                                    if bypass < 0.45 * (d_prev + d_next):
                                        half = max(30.0, bypass / 2.0)
                                        segs[ci - 1] = half
                                        segs[ci] = half
                            cum_dist = [0.0]
                            for seg in segs:
                                cum_dist.append(cum_dist[-1] + max(30.0, seg))
                            tot_dist = max(1.0, cum_dist[-1])

                            # Kentkart arrival_offset iç tutarlılık testi (11K-E Cuma Pazarı 15 dk sıçraması vb. elenir)
                            last_off_val = offset_map.get(parsed_stops[-1]["id"], 0)
                            offsets_valid = False
                            if last_off_val > 120 and tot_dist > 100.0 and len(parsed_stops) >= 4:
                                max_dev = 0.0
                                sample_cnt = 0
                                for oi in range(1, len(parsed_stops)):
                                    ost_id = parsed_stops[oi]["id"]
                                    if ost_id in offset_map:
                                        dev = abs((offset_map[ost_id] / float(last_off_val)) - (cum_dist[oi] / tot_dist))
                                        if dev > max_dev:
                                            max_dev = dev
                                        sample_cnt += 1
                                offsets_valid = sample_cnt >= 3 and max_dev <= 0.16

                            # Yalnızca Çanakkale/Kepez garaj çeperine 260m içindeki güzergâh noktalarını sakla (yol koruması için)
                            near_garage_pts: list[tuple[float, float]] = []
                            for pt in p.get("pointList") or []:
                                try:
                                    plat = float(pt.get("lat") or 0)
                                    plng = float(pt.get("lng") or 0)
                                except ValueError:
                                    continue
                                if plat == 0.0 and plng == 0.0:
                                    continue
                                if (
                                    haversine_m(plat, plng, GARAGE_LAT, GARAGE_LNG) <= 260.0
                                    or haversine_m(plat, plng, KEPEZ_GARAGE_LAT, KEPEZ_GARAGE_LNG) <= 220.0
                                ):
                                    near_garage_pts.append((plat, plng))
                            self.route_geom[geom_key] = {
                                "stops": parsed_stops,
                                "stop_idx": stop_idx_map,
                                "offsets": offset_map,
                                "offsets_valid": offsets_valid,
                                "cum_dist": cum_dist,
                                "near_garage_pts": near_garage_pts,
                                "start_name": parsed_stops[0]["name"],
                                "end_name": parsed_stops[-1]["name"],
                            }

                geom = self.route_geom.get(geom_key)
                start_name = (geom or {}).get("start_name", "")
                end_name = (geom or {}).get("end_name", "")
                tt_route_geo = resolve_timetable_route(self.tt_routes_map, line)
                d_idx_geo = match_direction_index(tt_route_geo, start_name, end_name) if tt_route_geo else None
                route_dur_geo = estimate_route_duration_min(tt_route_geo, d_idx_geo)
                cp_anchors_geo: list[tuple[int, float]] | None = None
                if (
                    geom
                    and not geom.get("offsets_valid", False)
                    and tt_route_geo is not None
                    and d_idx_geo is not None
                ):
                    tt_dirs_geo = tt_route_geo.get("directions") or []
                    if 0 <= d_idx_geo < len(tt_dirs_geo):
                        anc_key = (line, direction, len(geom.get("stops") or []))
                        cp_anchors_geo = self.checkpoint_anchors_cache.get(anc_key)
                        if cp_anchors_geo is None:
                            cp_anchors_geo = build_direction_checkpoint_anchors(
                                geom["stops"], geom.get("cum_dist") or [], tt_dirs_geo[d_idx_geo]
                            )
                            self.checkpoint_anchors_cache[anc_key] = cp_anchors_geo

                for b in p.get("busList") or []:
                    plate = clean_plate(str(b.get("plateNumber") or ""))
                    if not plate:
                        continue
                    try:
                        lat = float(b.get("lat") or 0)
                        lng = float(b.get("lng") or 0)
                    except ValueError:
                        continue
                    if lat == 0.0 and lng == 0.0:
                        continue
                    stop_id = str(b.get("stopId") or "").strip()
                    stop_idx, offset_sec, dist_start, stop_count = self._locate_bus_on_route(
                        geom, stop_id, lat, lng, route_dur_geo, cp_anchors_geo
                    )
                    stop_name = ""
                    if geom and geom.get("stops") and 0 <= stop_idx < len(geom["stops"]):
                        stop_name = str(geom["stops"][stop_idx].get("name") or "")
                    ac_flag = str(b.get("ac") or "") == "1"
                    bike_flag = str(b.get("bike") or "") == "1"
                    prev_cand = live_seen_this_poll.get(plate)
                    if prev_cand is None or stop_idx > prev_cand[2]:
                        live_seen_this_poll[plate] = (
                            line,
                            direction,
                            stop_idx,
                            offset_sec,
                            dist_start,
                            stop_count,
                            start_name,
                            end_name,
                            lat,
                            lng,
                            stop_name,
                            ac_flag,
                            bike_flag,
                        )

        cur_service_date = service_date_str(now_dt)
        # 05:00 gün değişiminde garajda yatan araçları ASLA silme! (GARAGE_PERSIST_DAYS == 0 -> sınırsız)
        self.garage_service_date = cur_service_date
        if GARAGE_PERSIST_DAYS > 0:
            persist_cutoff_ts = now_ts - GARAGE_PERSIST_DAYS * 86400
            for stale_plate in [
                pl
                for pl, gr in self.garage_vehicles.items()
                if float(gr.get("lastSeenTs") or 0.0) > 0.0 and float(gr.get("lastSeenTs") or 0.0) < persist_cutoff_ts
            ]:
                self.garage_vehicles.pop(stale_plate, None)
        now_clock_str = now_dt.strftime("%H:%M")

        added_here = 0
        for plate, (
            line,
            direction,
            stop_idx,
            offset_sec,
            dist_start,
            stop_count,
            start_name,
            end_name,
            lat,
            lng,
            stop_name,
            ac_flag,
            bike_flag,
        ) in live_seen_this_poll.items():
            # Garaj & çok günlü kalıcı araç takibi (hem Belediye hem ÖHO)
            g_rec = self.garage_vehicles.get(plate)
            if g_rec is None:
                g_rec = {"plate": plate, "lines": [], "lastWorkedDate": cur_service_date}
                self.garage_vehicles[plate] = g_rec
            if ac_flag:
                g_rec["ac"] = True
            if bike_flag:
                g_rec["bike"] = True

            if self.fleet.is_kepez_bld(plate):
                tgt_lat, tgt_lng, tgt_rad = KEPEZ_GARAGE_LAT, KEPEZ_GARAGE_LNG, KEPEZ_GARAGE_RADIUS_METERS
            else:
                tgt_lat, tgt_lng, tgt_rad = GARAGE_LAT, GARAGE_LNG, GARAGE_RADIUS_METERS
            dist_g = haversine_m(lat, lng, tgt_lat, tgt_lng)

            # Dış garaj çeperinde (> 55m) kendi güzergâh yolundan geçen araçları (örn. Ç14 arka yol) koru
            geom_cur = self.route_geom.get((line, direction))
            near_pts = (geom_cur or {}).get("near_garage_pts") or []
            on_own_road = (
                dist_g > GARAGE_CORE_RADIUS_M
                and any(haversine_m(lat, lng, plat, plng) <= ACTIVE_ROUTE_ROAD_GUARD_M for plat, plng in near_pts)
            )
            in_garage_zone = (dist_g <= tgt_rad) and not on_own_road

            if in_garage_zone:
                # Garaj sahasında: dün/önceki günlerden yatıp içeride kontak açan aracın
                # lastWorkedDate / eski hat / dosya bilgisini bozma ve sahte sefer yazma!
                prev_worked_date = str(g_rec.get("lastWorkedDate") or "")
                is_resting_from_prev_day = bool(prev_worked_date and prev_worked_date < cur_service_date)
                if g_rec.get("inGarageGps") or is_resting_from_prev_day:
                    g_rec["inGarageGps"] = True
                    g_rec["garageLat"] = round(lat, 6)
                    g_rec["garageLng"] = round(lng, 6)
                    if not g_rec.get("garageAt"):
                        g_rec["garageAt"] = (
                            str(g_rec.get("lastSeenAt") or now_clock_str)
                            if is_resting_from_prev_day
                            else now_clock_str
                        )
                    if not is_resting_from_prev_day:
                        g_rec["lastSeenTs"] = int(now_ts)
                        g_rec["lastSeenAt"] = now_clock_str
                    g_rec.pop("_pendGarageTs", None)
                    g_rec.pop("_pendGarageLat", None)
                    g_rec.pop("_pendGarageLng", None)
                    continue

                g_rec["lastSeenTs"] = int(now_ts)
                g_rec["lastSeenAt"] = now_clock_str
                if not g_rec.get("lastLine") and line:
                    g_rec["lastLine"] = line
                pend_ts = float(g_rec.get("_pendGarageTs") or 0.0)
                pend_lat = float(g_rec.get("_pendGarageLat") or 0.0)
                pend_lng = float(g_rec.get("_pendGarageLng") or 0.0)
                moved_m = haversine_m(pend_lat, pend_lng, lat, lng) if pend_ts > 0.0 else 9999.0
                req_dwell = GARAGE_CORE_DWELL_SEC if dist_g <= GARAGE_CORE_RADIUS_M else GARAGE_DWELL_SEC
                if pend_ts <= 0.0 or moved_m >= GARAGE_STATIONARY_MOVE_M:
                    g_rec["_pendGarageTs"] = now_ts
                    g_rec["_pendGarageLat"] = round(lat, 6)
                    g_rec["_pendGarageLng"] = round(lng, 6)
                elif (now_ts - pend_ts) >= req_dwell:
                    g_rec["inGarageGps"] = True
                    g_rec["garageLat"] = round(lat, 6)
                    g_rec["garageLng"] = round(lng, 6)
                    if not g_rec.get("garageAt"):
                        g_rec["garageAt"] = (
                            str(g_rec.get("lastSeenAt") or now_clock_str)
                            if is_resting_from_prev_day
                            else now_clock_str
                        )
                    g_rec.pop("_pendGarageTs", None)
                    g_rec.pop("_pendGarageLat", None)
                    g_rec.pop("_pendGarageLng", None)
                # Garaj sahası içindeyken (henüz bekleme dolmasa bile) sahte yeni sefer kaydetme!
                continue
            else:
                # Araç garaj dışında aktif seferde -> yeni iş günü başladıysa eski günün hat/dosyasını temizle
                if str(g_rec.get("lastWorkedDate") or "") != cur_service_date:
                    g_rec["lastWorkedDate"] = cur_service_date
                    g_rec["lines"] = []
                    g_rec.pop("dosya", None)
                lines_list: list[str] = list(g_rec.get("lines") or [])
                if line and line not in lines_list:
                    lines_list.append(line)
                g_rec["lines"] = lines_list
                g_rec["lastLine"] = line
                g_rec["lastSeenTs"] = int(now_ts)
                g_rec["lastSeenAt"] = now_clock_str
                if stop_name:
                    g_rec["lastStop"] = stop_name
                g_rec.pop("_pendGarageTs", None)
                g_rec.pop("_pendGarageLat", None)
                g_rec.pop("_pendGarageLng", None)
                if g_rec.get("inGarageGps") or "garageLat" in g_rec or "garageLng" in g_rec:
                    g_rec["inGarageGps"] = False
                    g_rec.pop("garageAt", None)
                    g_rec.pop("garageLat", None)
                    g_rec.pop("garageLng", None)
            prev = self.bus_state.get(plate)
            # İlk durak bekleme cebi (0..380m) ve son durak hazırlık cebi (sidx=1, ELBİ KYK / VİSTA PREMİUM vb.)
            # içindeki araçlara sahte 15-30 dk erken kalkış yazma!
            is_staging_bay = (
                stop_count >= 6
                and stop_idx == 1
                and offset_sec <= 90
                and dist_start < 650.0
                and (
                    prev is None
                    or bool(prev.get("isParked", False))
                    or prev.get("line") != line
                    or prev.get("dir") != direction
                    or int(prev.get("maxStopIdx", 0)) <= 1
                )
            )
            is_parked = (
                stop_idx == 0
                and offset_sec <= 60
                and (dist_start < 380.0 or (prev is None and dist_start < 550.0))
            ) or is_staging_bay

            if is_parked:
                same_line_dir = (
                    prev is not None
                    and prev.get("line") == line
                    and prev.get("dir") == direction
                )
                prev_was_far = (
                    same_line_dir
                    and stop_count >= 6
                    and int(prev.get("maxStopIdx", 0)) >= max(3, int(stop_count * 0.45))
                )
                self.bus_state[plate] = {
                    "line": line,
                    "dir": direction,
                    "stopIdx": 0,
                    "maxStopIdx": 0 if (not same_line_dir or prev_was_far) else int(prev.get("maxStopIdx", 0)),
                    "isParked": True,
                    "lastSeenTs": now_ts,
                }
                continue

            # Park hâlinden ayrılış her zaman yeni sefer başlatır; ancak offset_sec'i sıkıştırma yalnızca
            # son <= 210 sn içinde durakta park hâlinde görüldüyse yapılır (bayat GitHub Actions boşluğunda ezme!)
            prev_age_sec = (now_ts - float(prev.get("lastSeenTs", 0.0))) if prev is not None else 99999.0
            left_parked = (
                prev is not None
                and prev.get("line") == line
                and prev.get("dir") == direction
                and bool(prev.get("isParked", False))
            )
            just_departed = left_parked and 0.0 < prev_age_sec <= 210.0

            eff_offset_sec = (
                min(offset_sec, max(120, int(prev_age_sec) + 30))
                if just_departed
                else min(offset_sec, 95 * 60)
            )
            dep_dt = now_dt - timedelta(seconds=eff_offset_sec)
            trip_date = service_date_str(dep_dt)
            raw_start_min = dep_dt.hour * 60 + dep_dt.minute

            # Yalnızca o yönün tarife kalkış saatlerine hizala (sık hatlarda komşu dosyaya kaymayı önle)
            tt_route = resolve_timetable_route(self.tt_routes_map, line)
            if tt_route is not None:
                d_idx = match_direction_index(tt_route, start_name, end_name)
                dir_deps = extract_dir_departures(tt_route, d_idx)
                route_dur = estimate_route_duration_min(tt_route, d_idx)
                headway = estimate_dir_headway_min(dir_deps)
            else:
                dir_deps = []
                route_dur = 35
                headway = 30
            if headway <= 10:
                snap_tol = 2 if just_departed else 1
            elif headway <= 18:
                snap_tol = 2 if just_departed else 3
            else:
                snap_tol = 3 if just_departed else 4
            final_start_min = snap_to_candidates(raw_start_min, dir_deps, snap_tol)

            is_new_trip = False
            if prev is None:
                is_new_trip = True
            elif left_parked:
                is_new_trip = True
            elif prev.get("line") != line or prev.get("dir") != direction:
                is_new_trip = True
            elif (now_ts - float(prev.get("lastSeenTs", 0))) > 25 * 60:
                is_new_trip = True
            elif (
                stop_count >= 6
                and int(prev.get("maxStopIdx", 0)) >= max(3, int(stop_count * 0.45))
                and stop_idx <= max(3, int(stop_count * 0.22))
            ):
                is_new_trip = True

            if is_new_trip:
                if self._record_trip(trip_date, plate, line, direction, start_name, final_start_min, route_dur):
                    added_here += 1
                self.bus_state[plate] = {
                    "line": line,
                    "dir": direction,
                    "stopIdx": stop_idx,
                    "maxStopIdx": stop_idx,
                    "isParked": False,
                    "tripDate": trip_date,
                    "tripStartMin": final_start_min,
                    "lastSeenTs": now_ts,
                }
            else:
                prev_max = int(prev.get("maxStopIdx", stop_idx))
                self.bus_state[plate] = {
                    "line": line,
                    "dir": direction,
                    "stopIdx": stop_idx,
                    "maxStopIdx": max(prev_max, stop_idx),
                    "isParked": False,
                    "tripDate": prev.get("tripDate", trip_date),
                    "tripStartMin": prev.get("tripStartMin", final_start_min),
                    "lastSeenTs": now_ts,
                }

        # Garaj sahasında görülüp sonraki taramada kontağı/tableti kapatan araçları anında kesinleştir
        for g_plate, g_rec in self.garage_vehicles.items():
            if g_plate in live_seen_this_poll or g_rec.get("inGarageGps"):
                continue
            pend_ts = float(g_rec.get("_pendGarageTs") or 0.0)
            pend_lat = float(g_rec.get("_pendGarageLat") or 0.0)
            pend_lng = float(g_rec.get("_pendGarageLng") or 0.0)
            last_seen_ts = float(g_rec.get("lastSeenTs") or 0.0)
            if (
                pend_ts > 0.0
                and last_seen_ts > 0.0
                and pend_lat != 0.0
                and pend_lng != 0.0
                and (now_ts - last_seen_ts) >= GARAGE_DWELL_SEC
            ):
                g_rec["inGarageGps"] = True
                g_rec["garageLat"] = pend_lat
                g_rec["garageLng"] = pend_lng
                if not g_rec.get("garageAt"):
                    g_rec["garageAt"] = str(g_rec.get("lastSeenAt") or now_clock_str)
                g_rec.pop("_pendGarageTs", None)
                g_rec.pop("_pendGarageLat", None)
                g_rec.pop("_pendGarageLng", None)

        print(
            f"[{now_dt.strftime('%H:%M:%S')}] {len(live_seen_this_poll)} canlı araç tarandı, "
            f"+{added_here} yeni sefer kaydedildi.",
            flush=True,
        )
        return added_here

    def flush(self) -> bool:
        now_dt = datetime.now(TRT)
        updated_iso = now_dt.isoformat(timespec="seconds")

        if self.retention_days > 0:
            cutoff_date = (now_dt - timedelta(days=self.retention_days)).strftime("%Y-%m-%d")
            for f in sorted(self.out_dir.glob("????-??-??.json")):
                if f.stem < cutoff_date:
                    try:
                        f.unlink()
                    except OSError:
                        pass

        for date_str in sorted(self.dirty_dates):
            trips = self._load_day_trips(date_str)
            try:
                day_dt = datetime.strptime(date_str, "%Y-%m-%d").replace(tzinfo=TRT)
                day_routes = load_timetable_routes(self.timetables_path, day_dt)
            except Exception:
                day_routes = self.tt_routes_map

            # Hat bazında 2 geçişli bire-bir tekil dosya ataması:
            # 1) Önce kaynak hatları (Ç10, 11K-E, Ç3EKS, 11K, 960) çöz -> çapraz hat ipuçlarını topla
            # 2) Tüm hatları çapraz hat ipuçlarıyla (Ç14, Ç13, 11Ç, Ç1, Ç3, Ç8, 960, 11K) nihai çöz!
            if day_routes:
                by_line: dict[str, dict[str, list[dict[str, str]]]] = {}
                for t in trips:
                    norm_line = normalize_tr(t["line"])
                    by_line.setdefault(norm_line, {}).setdefault(t["plate"], []).append(t)

                primary_lines = ("C10", "11KE", "C3EKS", "11K", "960")
                source_hints: dict[tuple[str, str], str] = {}
                first_pass_solved: dict[str, dict[str, str]] = {}
                for p_line in primary_lines:
                    p_map = by_line.get(p_line)
                    p_tt = resolve_timetable_route(day_routes, p_line)
                    if not p_map or not p_tt:
                        continue
                    p_sol = solve_unique_dosyas_for_line(p_tt, p_map, self.fleet)
                    first_pass_solved[p_line] = p_sol
                    for pl, ds in p_sol.items():
                        if len(p_map.get(pl) or []) >= 2 and ds.isdigit():
                            source_hints[(pl, p_line)] = ds

                for norm_line, plates_map in by_line.items():
                    tt_route = resolve_timetable_route(day_routes, norm_line)
                    if not tt_route:
                        continue
                    has_cross = any(
                        "-" in str(tr.get("dosya") or "")
                        for dr in (tt_route.get("directions") or [])
                        for tr in (dr.get("trips") or [])
                    )
                    if has_cross and source_hints:
                        solved = solve_unique_dosyas_for_line(tt_route, plates_map, self.fleet, source_hints=source_hints)
                    elif norm_line in first_pass_solved:
                        solved = first_pass_solved[norm_line]
                    else:
                        solved = solve_unique_dosyas_for_line(tt_route, plates_map, self.fleet)
                    for plate, p_trips in plates_map.items():
                        assigned_dosya = solved.get(plate, "")
                        for x in p_trips:
                            if assigned_dosya:
                                x["dosya"] = assigned_dosya
                            else:
                                x.pop("dosya", None)

            trips.sort(
                key=lambda t: (
                    service_order_min(parse_clock_min(t["startTime"]) or 0),
                    normalize_tr(t["line"]),
                    t["plate"],
                )
            )
            payload = {
                "date": date_str,
                "updatedAt": updated_iso,
                "trips": trips,
            }
            out_file = self.out_dir / f"{date_str}.json"
            out_file.write_text(
                json.dumps(payload, ensure_ascii=False, separators=(",", ":")),
                encoding="utf-8",
            )

        self._save_state(now_dt)

        dates_meta: list[dict[str, Any]] = []
        known_plates: set[str] = set()
        if self.plates_path.exists():
            try:
                old_plates = json.loads(self.plates_path.read_text(encoding="utf-8")).get("plates") or []
                for p in old_plates:
                    cp = clean_plate(str(p))
                    if cp:
                        known_plates.add(cp)
            except Exception:
                pass

        for plate in self.bus_state.keys():
            cp = clean_plate(plate)
            if cp:
                known_plates.add(cp)

        for f in sorted(self.out_dir.glob("????-??-??.json"), reverse=True):
            try:
                raw = json.loads(f.read_text(encoding="utf-8"))
                t_list = raw.get("trips") or []
                for t in t_list:
                    cp = clean_plate(str(t.get("plate") or ""))
                    if cp:
                        known_plates.add(cp)
                dates_meta.append({
                    "date": f.stem,
                    "count": len(t_list),
                    "updatedAt": raw.get("updatedAt") or updated_iso,
                })
            except Exception:
                continue

        index_payload = {
            "schemaVersion": 1,
            "updatedAt": updated_iso,
            "dates": dates_meta,
        }
        self.index_path.write_text(
            json.dumps(index_payload, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

        plates_payload = {
            "updatedAt": updated_iso,
            "plates": sorted(known_plates),
        }
        self.plates_path.write_text(
            json.dumps(plates_payload, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )

        # Çok günlü kalıcı garaj / çalışmış araç özetini (history/garage.json) yaz
        cur_service_date = service_date_str(now_dt)
        self.garage_service_date = cur_service_date
        now_ts_flush = now_dt.timestamp()
        persist_cutoff_ts = (now_ts_flush - GARAGE_PERSIST_DAYS * 86400) if GARAGE_PERSIST_DAYS > 0 else 0.0

        # Bugünün sefer kayıtlarından dosya bilgilerini güncelle
        day_trips = self._load_day_trips(cur_service_date)
        dosya_by_plate_line: dict[tuple[str, str], str] = {}
        seen_trip_plate_lines: set[tuple[str, str]] = set()
        for t in day_trips:
            p = clean_plate(str(t.get("plate") or ""))
            if not p:
                continue
            g_rec = self.garage_vehicles.get(p)
            if g_rec is None:
                g_rec = {"plate": p, "lines": [], "lastWorkedDate": cur_service_date}
                self.garage_vehicles[p] = g_rec
            elif str(g_rec.get("lastWorkedDate") or "") != cur_service_date:
                g_rec["lastWorkedDate"] = cur_service_date
                g_rec["lines"] = []
                g_rec.pop("dosya", None)
                g_rec["inGarageGps"] = False
                g_rec.pop("garageLat", None)
                g_rec.pop("garageLng", None)
                g_rec.pop("garageAt", None)
            ln = str(t.get("line") or "").strip()
            if ln:
                ll = list(g_rec.get("lines") or [])
                if ln not in ll:
                    ll.append(ln)
                g_rec["lines"] = ll
                if not g_rec.get("lastLine"):
                    g_rec["lastLine"] = ln
                seen_trip_plate_lines.add((p, normalize_tr(ln)))
            ds = str(t.get("dosya") or "").strip()
            if ds and ln:
                dosya_by_plate_line[(p, normalize_tr(ln))] = ds
            if not g_rec.get("lastSeenAt") and t.get("startTime"):
                g_rec["lastSeenAt"] = str(t["startTime"])

        # Geçmiş sefer dosyalarında çalışmış olup henüz garage.json'da yer almayan araçları
        # (GARAGE_BOOTSTRAP_HISTORY_DAYS == 0 -> tüm arşivden en yeniden eskiye) otomatik ekle
        bootstrap_cutoff = (
            (now_dt - timedelta(days=GARAGE_BOOTSTRAP_HISTORY_DAYS)).strftime("%Y-%m-%d")
            if GARAGE_BOOTSTRAP_HISTORY_DAYS > 0
            else ""
        )
        for f in sorted(self.out_dir.glob("????-??-??.json"), reverse=True):
            d_stem = f.stem
            if d_stem >= cur_service_date or (bootstrap_cutoff and d_stem < bootstrap_cutoff):
                continue
            try:
                hist_raw = json.loads(f.read_text(encoding="utf-8"))
                hist_trips = hist_raw.get("trips") or []
            except Exception:
                continue
            by_p_hist: dict[str, list[dict[str, Any]]] = {}
            for t in hist_trips:
                cp = clean_plate(str(t.get("plate") or ""))
                if cp and cp not in self.garage_vehicles:
                    by_p_hist.setdefault(cp, []).append(t)
            for cp, pts in by_p_hist.items():
                pts_sorted = sorted(
                    pts,
                    key=lambda x: service_order_min(parse_clock_min(str(x.get("startTime") or "")) or 0),
                )
                last_t = pts_sorted[-1]
                lines_u: list[str] = []
                for x in pts_sorted:
                    xl = str(x.get("line") or "").strip()
                    if xl and xl not in lines_u:
                        lines_u.append(xl)
                last_ln = str(last_t.get("line") or "").strip()
                last_st = str(last_t.get("startTime") or "").strip()
                last_ds = str(last_t.get("dosya") or "").strip()
                last_fm = parse_clock_min(last_st)
                est_ts = 0
                est_at = last_st
                if last_fm is not None:
                    try:
                        base_d = datetime.strptime(d_stem, "%Y-%m-%d").replace(tzinfo=TRT)
                        if last_fm < SERVICE_DAY_CUTOFF_MIN:
                            base_d = base_d + timedelta(days=1)
                        est_dt = base_d + timedelta(minutes=last_fm + 40)
                        if est_dt > now_dt:
                            est_dt = now_dt
                        est_ts = int(est_dt.timestamp())
                        est_at = est_dt.strftime("%H:%M")
                    except Exception:
                        est_ts = 0
                rec_hist: dict[str, Any] = {
                    "plate": cp,
                    "lines": lines_u,
                    "lastLine": last_ln,
                    "lastWorkedDate": d_stem,
                    "lastSeenTs": est_ts,
                    "lastSeenAt": est_at,
                }
                if last_ds:
                    rec_hist["dosya"] = last_ds
                if last_t.get("from"):
                    rec_hist["lastStop"] = str(last_t["from"])
                self.garage_vehicles[cp] = rec_hist

        garage_list = []
        for p in sorted(self.garage_vehicles.keys()):
            live_rec = self.garage_vehicles[p]
            last_seen_ts = float(live_rec.get("lastSeenTs") or 0.0)
            if persist_cutoff_ts > 0.0 and last_seen_ts > 0.0 and last_seen_ts < persist_cutoff_ts:
                continue
            pend_ts = float(live_rec.get("_pendGarageTs") or 0.0)
            pend_lat = float(live_rec.get("_pendGarageLat") or 0.0)
            pend_lng = float(live_rec.get("_pendGarageLng") or 0.0)
            # Garaj içine girip tableti hemen kapatan araç: ≥ 90 sn çevrimdışıysa son garaj GPS'ini kesinleştir
            if (
                not live_rec.get("inGarageGps")
                and pend_ts > 0.0
                and last_seen_ts > 0.0
                and pend_lat != 0.0
                and pend_lng != 0.0
                and (now_ts_flush - last_seen_ts) >= GARAGE_DWELL_SEC
            ):
                live_rec["inGarageGps"] = True
                live_rec["garageLat"] = pend_lat
                live_rec["garageLng"] = pend_lng
                if not live_rec.get("garageAt"):
                    live_rec["garageAt"] = str(live_rec.get("lastSeenAt") or "")
                live_rec.pop("_pendGarageTs", None)
                live_rec.pop("_pendGarageLat", None)
                live_rec.pop("_pendGarageLng", None)

            rec = dict(live_rec)
            rec.pop("_pendGarageTs", None)
            rec.pop("_pendGarageLat", None)
            rec.pop("_pendGarageLng", None)
            if not rec.get("lastWorkedDate"):
                rec["lastWorkedDate"] = cur_service_date
            if not rec.get("inGarageGps"):
                rec.pop("garageLat", None)
                rec.pop("garageLng", None)
                rec.pop("garageAt", None)
            last_line_norm = normalize_tr(str(rec.get("lastLine") or ""))
            if str(rec.get("lastWorkedDate") or "") == cur_service_date and last_line_norm:
                if (p, last_line_norm) in dosya_by_plate_line:
                    rec["dosya"] = dosya_by_plate_line[(p, last_line_norm)]
                elif (p, last_line_norm) in seen_trip_plate_lines:
                    rec.pop("dosya", None)
            garage_list.append(rec)

        garage_payload = {
            "schemaVersion": 2,
            "serviceDate": cur_service_date,
            "updatedAt": updated_iso,
            "garageLat": GARAGE_LAT,
            "garageLng": GARAGE_LNG,
            "vehicles": garage_list,
        }
        self.garage_path.write_text(
            json.dumps(garage_payload, ensure_ascii=False, separators=(",", ":")),
            encoding="utf-8",
        )
        # Kesinleşmemiş (< 90 sn) garaj girişlerini bir sonraki GitHub Actions koşusuna taşı
        self._save_state(now_dt)
        return len(self.dirty_dates) > 0


def main() -> int:
    parser = argparse.ArgumentParser(description="ÇanakkaleNext Geçmiş Sefer Toplayıcı")
    parser.add_argument("--out-dir", default="history", help="Günlük JSON çıktı klasörü")
    parser.add_argument("--timetables", default="data/timetables.json", help="Sefer saatleri JSON yolu")
    parser.add_argument("--fleet", default="data/fleet.json", help="Belediye filo JSON yolu")
    parser.add_argument("--duration", type=int, default=0, help="Toplam çalışma süresi (sn); 0 = tek tarama")
    parser.add_argument("--interval", type=int, default=75, help="Taramalar arası bekleme süresi (sn)")
    parser.add_argument("--workers", type=int, default=8, help="Eşzamanlı HTTP iş parçacığı")
    parser.add_argument("--retention-days", type=int, default=0, help="Saklanacak gün sayısı (0 = sınırsız)")
    args = parser.parse_args()

    out_dir = Path(args.out_dir)
    tt_path = Path(args.timetables) if args.timetables else None
    fleet_path = Path(args.fleet) if args.fleet else None

    collector = TripHistoryCollector(
        out_dir=out_dir,
        timetables_path=tt_path,
        fleet_path=fleet_path,
        workers=args.workers,
        retention_days=args.retention_days,
    )

    start_mono = time.monotonic()
    poll_idx = 0

    while True:
        include_geo = (poll_idx == 0) or (poll_idx % 12 == 0)
        collector.poll_once(include_geo=include_geo)
        poll_idx += 1

        if args.duration <= 0:
            break
        elapsed = time.monotonic() - start_mono
        remaining = args.duration - elapsed
        if remaining <= 10:
            break
        sleep_s = min(max(15, args.interval), remaining)
        time.sleep(sleep_s)

    changed = collector.flush()
    print(
        f"[DONE] {poll_idx} tarama tamamlandı, toplam +{collector.new_trips_added} yeni sefer "
        f"(değişiklik={'evet' if changed else 'hayır'}).",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
