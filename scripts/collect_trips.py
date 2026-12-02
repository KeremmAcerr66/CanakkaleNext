#!/usr/bin/env python3
"""
ÇanakkaleNext — Otomatik Geçmiş Sefer Toplayıcı
================================================
Kentkart canlı API'sini (service.kentkart.com/rl1/api/v2.0, region=007)
periyodik olarak sorgular, her aracın (plaka) hat bazlı kalkışlarını tespit
ederek günlük JSON dosyalarına (history/YYYY-MM-DD.json) ve indeks dosyasına
(history/index.json) kaydeder.

Harici pip bağımlılığı yoktur; yalnızca Python standart kütüphanesi kullanır.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import math
import os
import re
import sys
import time
import urllib.error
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


def normalize_tr(text: str) -> str:
    return re.sub(r"\s+", "", text.strip()).translate(TR_TRANS).upper()


def clean_plate(plate: str) -> str:
    return re.sub(r"[-\s]+", " ", plate.strip()).upper()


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


def load_timetable_data(
    timetables_path: Path | None,
    dt: datetime,
) -> tuple[dict[str, list[int]], dict[str, dict[str, list[int]]]]:
    """
    Verilen tarihin aktif tarifesinden:
    1) departures_by_line: norm_line -> [kalkış_dk, ...]
    2) dosya_times_by_line: norm_line -> {dosya: [kalkış_dk, ...]}
    döndürür.
    """
    if not timetables_path or not timetables_path.exists():
        return {}, {}
    try:
        db = json.loads(timetables_path.read_text(encoding="utf-8"))
    except Exception:
        return {}, {}

    wd = dt.weekday()  # 0=Pzt .. 4=Cuma, 5=Cmt, 6=Paz
    primary_key = "weekday" if wd < 5 else "weekend"

    def extract_section(
        section: dict[str, Any] | None,
    ) -> tuple[dict[str, list[int]], dict[str, dict[str, list[int]]]]:
        deps: dict[str, list[int]] = {}
        dosyas: dict[str, dict[str, list[int]]] = {}
        if not isinstance(section, dict):
            return deps, dosyas
        for route in section.get("routes") or []:
            code = normalize_tr(str(route.get("code") or ""))
            if not code:
                continue
            mins_all: set[int] = set()
            by_dosya: dict[str, set[int]] = {}
            for d in route.get("directions") or []:
                for trip in d.get("trips") or []:
                    dosya = str(trip.get("dosya") or "").strip()
                    first_min: int | None = None
                    for t_str in trip.get("times") or []:
                        m = parse_clock_min(str(t_str))
                        if m is not None:
                            first_min = m
                            break
                    if first_min is not None:
                        mins_all.add(first_min)
                        if dosya:
                            by_dosya.setdefault(dosya, set()).add(first_min)
            if mins_all:
                deps[code] = sorted(mins_all)
            if by_dosya:
                dosyas[code] = {k: sorted(v) for k, v in by_dosya.items()}
        return deps, dosyas

    departures, dosya_map = extract_section(db.get(primary_key))
    if wd == 4:
        fri_deps, fri_dosyas = extract_section(db.get("friday"))
        departures.update(fri_deps)
        dosya_map.update(fri_dosyas)
    return departures, dosya_map


def match_dosya_for_times(
    norm_line: str,
    start_mins: list[int],
    dosya_times_by_line: dict[str, dict[str, list[int]]],
    tolerance_min: int = 8,
) -> str:
    """Bir aracın o gün aynı hattaki tüm kalkış saatlerini tarife dosyalarıyla eşleştirir."""
    by_dosya = dosya_times_by_line.get(norm_line)
    if not by_dosya or not start_mins:
        return ""
    best_dosya = ""
    best_score: tuple[int, float] = (0, -1e9)  # (eşleşen_sefer_sayısı, -ortalama_hata)
    for dosya, sched_mins in by_dosya.items():
        if not sched_mins:
            continue
        matched = 0
        err_sum = 0.0
        for sm in start_mins:
            min_diff = min(circular_min_diff(sm, t) for t in sched_mins)
            if min_diff <= tolerance_min:
                matched += 1
                err_sum += min_diff
        if matched > 0:
            avg_err = err_sum / matched
            score = (matched, -avg_err)
            if score > best_score:
                best_score = score
                best_dosya = dosya
    return best_dosya


def snap_to_timetable(
    norm_line: str,
    raw_min: int,
    departures_by_line: dict[str, list[int]],
    max_diff_min: int,
) -> int:
    candidates = departures_by_line.get(norm_line)
    if not candidates:
        return raw_min
    best_m = raw_min
    best_diff = max_diff_min + 1
    for m in candidates:
        diff = circular_min_diff(m, raw_min)
        if diff < best_diff:
            best_diff = diff
            best_m = m
    return best_m if best_diff <= max_diff_min else raw_min


class TripHistoryCollector:
    def __init__(
        self,
        out_dir: Path,
        timetables_path: Path | None,
        workers: int = 8,
        retention_days: int = 90,
    ) -> None:
        self.out_dir = out_dir
        self.out_dir.mkdir(parents=True, exist_ok=True)
        self.timetables_path = timetables_path
        self.workers = max(1, min(workers, 12))
        self.retention_days = max(7, retention_days)

        self.state_path = self.out_dir / "_state.json"
        self.index_path = self.out_dir / "index.json"
        self.plates_path = self.out_dir / "plates.json"

        self.route_codes: list[str] = []
        # key=(line, dir) -> {"stops": [...], "stop_idx": {id: idx}, "offsets": {id: sec}}
        self.route_geom: dict[tuple[str, str], dict[str, Any]] = {}
        self.bus_state: dict[str, dict[str, Any]] = {}
        self.daily_cache: dict[str, list[dict[str, str]]] = {}
        self.dirty_dates: set[str] = set()
        self.new_trips_added: int = 0
        self.departures_cache_date: str = ""
        self.departures_by_line: dict[str, list[int]] = {}
        self.dosya_times_by_line: dict[str, dict[str, list[int]]] = {}

        self._load_state()

    def _load_state(self) -> None:
        if not self.state_path.exists():
            return
        try:
            raw = json.loads(self.state_path.read_text(encoding="utf-8"))
            buses = raw.get("buses")
            if isinstance(buses, dict):
                self.bus_state = buses
        except Exception:
            self.bus_state = {}

    def _save_state(self, now_dt: datetime) -> None:
        # 6 saatten eski pasif araç durumlarını temizle
        cutoff_ts = now_dt.timestamp() - 6 * 3600
        trimmed = {
            plate: st
            for plate, st in self.bus_state.items()
            if float(st.get("lastSeenTs", 0)) >= cutoff_ts
        }
        self.bus_state = trimmed
        payload = {
            "updatedAt": now_dt.isoformat(timespec="seconds"),
            "buses": trimmed,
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
                    if plate and line and parse_clock_min(st) is not None:
                        entry = {"plate": plate, "line": line, "startTime": st}
                        if d:
                            entry["dir"] = d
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
    ) -> bool:
        norm_line = normalize_tr(line)
        trips = self._load_day_trips(date_str)
        for existing in trips:
            if existing["plate"] != plate:
                continue
            if normalize_tr(existing["line"]) != norm_line:
                continue
            ex_dir = existing.get("dir", "")
            ex_min = parse_clock_min(existing["startTime"])
            if ex_min is None:
                continue
            # Aynı hat & aynı yön için 22 dk içi tek sefer sayılır; yön yoksa 12 dk
            window = 22 if (not ex_dir or ex_dir == direction) else 8
            if circular_min_diff(ex_min, start_min) <= window:
                return True
        return False

    def _record_trip(
        self,
        date_str: str,
        plate: str,
        line: str,
        direction: str,
        start_min: int,
    ) -> bool:
        if self._is_duplicate_trip(date_str, plate, line, direction, start_min):
            return False
        trips = self._load_day_trips(date_str)
        entry: dict[str, str] = {
            "plate": plate,
            "line": line,
            "startTime": format_clock_min(start_min),
        }
        if direction:
            entry["dir"] = direction
        trips.append(entry)
        self.dirty_dates.add(date_str)
        self.new_trips_added += 1
        return True

    def _refresh_timetable_cache(self, now_dt: datetime) -> None:
        service_dt = now_dt - timedelta(hours=SERVICE_DAY_CUTOFF_HOURS)
        d_str = service_dt.strftime("%Y-%m-%d")
        if d_str != self.departures_cache_date:
            self.departures_by_line, self.dosya_times_by_line = load_timetable_data(
                self.timetables_path, service_dt
            )
            self.departures_cache_date = d_str

    def _locate_bus_on_route(
        self,
        geom: dict[str, Any] | None,
        stop_id: str,
        lat: float,
        lng: float,
    ) -> tuple[int, int, float, int]:
        """(stop_idx, offset_sec, dist_from_start_m, stop_count) döndürür."""
        if not geom or not geom.get("stops"):
            return (1, 0, 999.0, 0)

        stops: list[dict[str, Any]] = geom["stops"]
        stop_count = len(stops)
        first = stops[0]
        dist_from_start = haversine_m(lat, lng, first["lat"], first["lng"])

        idx = geom["stop_idx"].get(stop_id, -1)
        if idx < 0:
            best_i = 0
            best_d = 1e9
            for i, s in enumerate(stops):
                d = haversine_m(lat, lng, s["lat"], s["lng"])
                if d < best_d:
                    best_d = d
                    best_i = i
            idx = best_i if best_d <= 450.0 else 1

        offset_sec = geom["offsets"].get(stop_id)
        if offset_sec is None or (idx > 0 and offset_sec <= 0):
            sid_at_idx = stops[idx]["id"] if 0 <= idx < stop_count else ""
            cand = geom["offsets"].get(sid_at_idx)
            if cand is not None and (idx == 0 or cand > 0):
                offset_sec = cand
            else:
                offset_sec = None
        if offset_sec is None:
            if idx <= 0:
                offset_sec = 0
            elif stop_count > 1:
                progress = min(1.0, idx / float(stop_count - 1))
                # Ortalama hat süresi tahmini ~28 dakika
                offset_sec = max(60, int(round(progress * 28 * 60)))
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
        results: list[tuple[str, dict[str, Any] | None]] = []

        def worker(code: str) -> tuple[str, dict[str, Any] | None]:
            return (code, fetch_route_info(code, result_type))

        with concurrent.futures.ThreadPoolExecutor(max_workers=self.workers) as pool:
            results = list(pool.map(worker, self.route_codes))

        live_seen_this_poll: dict[str, tuple[str, str, int, int, float, int]] = {}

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
                            try:
                                slat = float(s.get("lat") or 0)
                                slng = float(s.get("lng") or 0)
                            except ValueError:
                                continue
                            if not sid or (slat == 0.0 and slng == 0.0):
                                continue
                            stop_idx_map[sid] = len(parsed_stops)
                            parsed_stops.append({"id": sid, "lat": slat, "lng": slng})
                            raw_off = str(s.get("arrival_offset") or "").strip()
                            if raw_off.isdigit():
                                offset_map[sid] = int(raw_off)
                        if parsed_stops:
                            self.route_geom[geom_key] = {
                                "stops": parsed_stops,
                                "stop_idx": stop_idx_map,
                                "offsets": offset_map,
                            }

                geom = self.route_geom.get(geom_key)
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
                        geom, stop_id, lat, lng
                    )
                    # Aynı plaka iki yönde birden gelirse ilerlemiş olanı tercih et
                    prev_cand = live_seen_this_poll.get(plate)
                    if prev_cand is None or stop_idx > prev_cand[2]:
                        live_seen_this_poll[plate] = (
                            line,
                            direction,
                            stop_idx,
                            offset_sec,
                            dist_start,
                            stop_count,
                        )

        added_here = 0
        for plate, (line, direction, stop_idx, offset_sec, dist_start, stop_count) in live_seen_this_poll.items():
            is_parked = (stop_idx == 0 and offset_sec <= 30 and dist_start < 140.0)
            prev = self.bus_state.get(plate)

            if is_parked:
                # İlk durakta beklemede: kalkış anını yakalamak için durumu sakla ama henüz sefer yazma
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

            # Araç hareket halinde — kalkış zamanını hesapla
            just_departed = (
                prev is not None
                and prev.get("line") == line
                and prev.get("dir") == direction
                and bool(prev.get("isParked", False))
            )

            eff_offset_sec = min(offset_sec, 180) if just_departed else min(offset_sec, 95 * 60)
            dep_dt = now_dt - timedelta(seconds=eff_offset_sec)
            trip_date = service_date_str(dep_dt)
            raw_start_min = dep_dt.hour * 60 + dep_dt.minute
            norm_line = normalize_tr(line)
            snap_tol = 3 if just_departed else 5
            final_start_min = snap_to_timetable(norm_line, raw_start_min, self.departures_by_line, snap_tol)

            is_new_trip = False
            if prev is None:
                is_new_trip = True
            elif just_departed:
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
                if self._record_trip(trip_date, plate, line, direction, final_start_min):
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

        print(
            f"[{now_dt.strftime('%H:%M:%S')}] {len(live_seen_this_poll)} canlı araç tarandı, "
            f"+{added_here} yeni sefer kaydedildi.",
            flush=True,
        )
        return added_here

    def flush(self) -> bool:
        now_dt = datetime.now(TRT)
        updated_iso = now_dt.isoformat(timespec="seconds")

        # Eski günleri (retention_days üzeri) temizle
        cutoff_date = (now_dt - timedelta(days=self.retention_days)).strftime("%Y-%m-%d")
        for f in sorted(self.out_dir.glob("????-??-??.json")):
            if f.stem < cutoff_date:
                try:
                    f.unlink()
                except OSError:
                    pass

        for date_str in sorted(self.dirty_dates):
            trips = self._load_day_trips(date_str)
            # Gün sonu / toplu dosya eşleştirmesi: (plate, norm_line) bazında o günün tüm kalkışlarıyla
            try:
                day_dt = datetime.strptime(date_str, "%Y-%m-%d").replace(tzinfo=TRT)
                _, day_dosyas = load_timetable_data(self.timetables_path, day_dt)
            except Exception:
                day_dosyas = self.dosya_times_by_line

            if day_dosyas:
                grouped: dict[tuple[str, str], list[dict[str, str]]] = {}
                for t in trips:
                    grouped.setdefault((t["plate"], normalize_tr(t["line"])), []).append(t)
                for (_, norm_line), group_trips in grouped.items():
                    mins = [
                        m for m in (parse_clock_min(x["startTime"]) for x in group_trips)
                        if m is not None
                    ]
                    matched_dosya = match_dosya_for_times(norm_line, mins, day_dosyas)
                    if matched_dosya:
                        for x in group_trips:
                            x["dosya"] = matched_dosya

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

        # index.json ve bilinen tüm plakalar (plates.json) yeniden üret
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
        return len(self.dirty_dates) > 0


def main() -> int:
    parser = argparse.ArgumentParser(description="ÇanakkaleNext Geçmiş Sefer Toplayıcı")
    parser.add_argument("--out-dir", default="history", help="Günlük JSON çıktı klasörü")
    parser.add_argument("--timetables", default="data/timetables.json", help="Sefer saatleri JSON yolu")
    parser.add_argument("--duration", type=int, default=0, help="Toplam çalışma süresi (sn); 0 = tek tarama")
    parser.add_argument("--interval", type=int, default=75, help="Taramalar arası bekleme süresi (sn)")
    parser.add_argument("--workers", type=int, default=8, help="Eşzamanlı HTTP iş parçacığı")
    parser.add_argument("--retention-days", type=int, default=90, help="Saklanacak gün sayısı")
    args = parser.parse_args()

    out_dir = Path(args.out_dir)
    tt_path = Path(args.timetables) if args.timetables else None

    collector = TripHistoryCollector(
        out_dir=out_dir,
        timetables_path=tt_path,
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
