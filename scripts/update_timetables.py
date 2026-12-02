#!/usr/bin/env python3
"""
Çanakkale Belediyesi (ulasim.canakkale.bel.tr) Hafta İçi ve Hafta Sonu
otobüs sefer saatleri PDF ayrıştırıcı ve otomatik güncelleyici.

- Belediye sayfasındaki güncel PDF linklerini otomatik tespit eder.
- Her sefer için: Dosya No, BLD / KPZ BLD (yalnızca PDF'te yazıyorsa),
  durak geçiş saatleri (Kalkış / Ara Durak / Varış), özel sefer notu ve
  dosya numaralı Hat Notları verilerini çıkarır.
- Çıktıyı hem Android gömülü asset'ine (app/src/main/assets/timetables.json)
  hem de GitHub Raw üzerinden uygulama içi otomatik güncelleme için
  (data/timetables.json) yazar.
"""

import argparse
import datetime
import hashlib
import html as html_mod
import json
import os
import re
import sys
import tempfile
import time
import urllib.parse
import urllib.request
import pdfplumber

MUNICIPALITY_URL = "https://ulasim.canakkale.bel.tr/rehber/hatlar-otobus-saatleri/"
MUNICIPALITY_WP_API = "https://ulasim.canakkale.bel.tr/wp-json/wp/v2/rehber?slug=hatlar-otobus-saatleri"
USER_AGENT = "Mozilla/5.0 (compatible; CanakkaleNext-TimetableUpdater/2.0)"

TIME_RE = re.compile(r"\b(\d{1,2}:\d{2})\b")

TR_MONTHS = {
    "OCAK": "01",
    "SUBAT": "02",
    "ŞUBAT": "02",
    "MART": "03",
    "NISAN": "04",
    "NİSAN": "04",
    "MAYIS": "05",
    "HAZIRAN": "06",
    "HAZİRAN": "06",
    "TEMMUZ": "07",
    "AGUSTOS": "08",
    "AĞUSTOS": "08",
    "EYLUL": "09",
    "EYLÜL": "09",
    "EKIM": "10",
    "EKİM": "10",
    "KASIM": "11",
    "ARALIK": "12",
}

ROUTE_COLORS = {
    "OGR1": "#7D0000",
    "OGR2": "#730000",
    "Ç1": "#1C1781",
    "Ç3": "#CD0B1C",
    "Ç3EKS": "#EF4444",
    "Ç4": "#DF4F37",
    "Ç5": "#156207",
    "Ç7": "#CA8A04",
    "Ç8": "#EAB308",
    "Ç9": "#95380E",
    "Ç10": "#9333EA",
    "960": "#4F46E5",
    "ÇT3": "#57534E",
    "ÇT3E": "#BA7249",
    "11K": "#7E4C29",
    "11K-E": "#92400E",
    "11G": "#925711",
    "11Ç": "#0284C7",
    "ÇT1": "#475569",
    "ÇT2": "#334155",
}


def clean(val):
    if val is None:
        return ""
    s = " ".join(str(val).replace("\r", " ").replace("\n", " ").split())
    s = re.sub(r"Sayfa\s*\d+", "", s, flags=re.IGNORECASE).strip()
    s = s.replace("G AZİ", "GAZİ")
    return " ".join(s.split())


def norm_tr_upper(text):
    return (
        text.replace("i", "İ")
        .replace("ı", "I")
        .upper()
    )


def norm_time(t):
    m = TIME_RE.search(t or "")
    if not m:
        return ""
    hh, mm = m.group(1).split(":")
    return f"{int(hh):02d}:{mm}"


def extract_time_and_note(cell):
    s = clean(cell)
    if not s:
        return "", ""
    m = TIME_RE.search(s)
    if not m:
        return "", s
    t = norm_time(m.group(1))
    rem = (s[:m.start()] + " " + s[m.end():]).strip(" -•")
    rem = " ".join(rem.split())
    rem = re.sub(r"\bçınarlı\b", "Çınarlı", rem, flags=re.IGNORECASE)
    rem = re.sub(r"\bkalabaklı\b", "Kalabaklı", rem, flags=re.IGNORECASE)
    rem = re.sub(r"\bBİTİŞ SAATİ\b", "", rem, flags=re.IGNORECASE).strip(" -")
    rem = re.sub(r"\bBİTİŞ\b", "", rem, flags=re.IGNORECASE).strip(" -")
    return t, rem


def format_dosya_short(raw_dosya):
    """Sefer satırı sol sütununda yer kaplamayacak kısa dosya etiketi döndürür."""
    s = clean(raw_dosya)
    if not s:
        return ""
    u = norm_tr_upper(s)
    if u in ("BLD", "KPZ BLD", "KPZ"):
        return ""
    if re.fullmatch(r"\d{1,2}", s):
        return s
    # Örn: "11-K EKSPRES 7.DOSYA" -> "11KE-7"
    m = re.match(r"^(?:Ç-?)?11-?K\s*EKSPRES\s*(\d+)\s*\.?\s*(?:DOSYA)?$", u)
    if m:
        return f"11KE-{m.group(1)}"
    m = re.match(r"^Ç-?3\s*EKSPRES\s*(\d+)\s*\.?\s*(?:DOSYA)?$", u)
    if m:
        return f"Ç3E-{m.group(1)}"
    m = re.match(r"^(Ç\d+|ÇT\d+|960)\s*(\d+)\s*\.?\s*(?:DOSYA)?$", u)
    if m:
        return f"{m.group(1)}-{m.group(2)}"
    if len(s) <= 8:
        return s
    return s[:8]


def format_dosya_note(raw_dosya, bld, text):
    """Hat Notları için '11 nolu dosya: ...' biçiminde okunabilir not üretir."""
    body = clean(text).strip(" -:")
    body = re.sub(r"(\d{1,2}:\d{2})\s*-\s*", r"\1 ", body)
    body = re.sub(r"\s*-\s*", " - ", body)
    body = " ".join(body.split())
    # Başındaki tekrarlı "6. DOSYA" / "1. DOSYA" ifadelerini standardize et
    m_lead = re.match(r"^(\d{1,2})\s*\.\s*DOSYA\b[\s:\-]*(.*)$", body, flags=re.IGNORECASE)
    if m_lead:
        num = m_lead.group(1)
        rest = m_lead.group(2).strip(" -:")
        bld_part = f" ({bld})" if bld else ""
        return f"{num} nolu dosya{bld_part}: {rest}" if rest else f"{num} nolu dosya{bld_part}"

    d = clean(raw_dosya)
    du = norm_tr_upper(d)
    bld_part = f" ({bld})" if bld else ""

    if not d or du in ("BLD", "KPZ BLD"):
        if bld:
            return f"{bld}: {body}"
        return body

    if re.fullmatch(r"\d{1,2}", d):
        return f"{d} nolu dosya{bld_part}: {body}"

    if du == "İLAVE":
        prefix = f"{bld} İlave" if bld else "İlave"
        return f"{prefix}: {body}"

    # Örn: "Ç10 1. DOSYA", "Ç4 2. DOSYA" -> "Ç10 1 nolu dosya"
    m_other = re.match(r"^([A-ZÇĞİÖŞÜ0-9\-]+)\s+(\d{1,2})\s*\.?\s*(?:DOSYA)?$", du)
    if m_other:
        return f"{m_other.group(1)} {m_other.group(2)} nolu dosya{bld_part}: {body}"

    return f"{d}{bld_part}: {body}"


def extract_rows_with_meta(page):
    """
    Sayfadaki ilk tablonun her satırını (cells, dosya_raw, bld_flag) olarak çıkarır.
    BLD / KPZ BLD etiketleri tablonun sol çizgisi dışında kalsa bile satırın Y koordinatı
    üzerinden %100 doğrulukla yakalanır.
    """
    tables = page.find_tables()
    if not tables:
        return []
    tbl = tables[0]
    raw_rows = tbl.extract()
    words = page.extract_words()

    enriched = []
    for row_obj, raw_cells in zip(tbl.rows, raw_rows):
        cells = [clean(c) for c in raw_cells]
        top, bottom = row_obj.bbox[1], row_obj.bbox[3]

        # İlk saat sütununun (col 2) sol X sınırını bul
        x_limit = 160.0
        if len(row_obj.cells) > 2 and row_obj.cells[2] is not None:
            x_limit = row_obj.cells[2][0]
        elif len(row_obj.cells) > 1 and row_obj.cells[1] is not None:
            x_limit = row_obj.cells[1][2]

        left_words = [
            w["text"]
            for w in words
            if (w["top"] + w["bottom"]) / 2.0 >= top - 1.5
            and (w["top"] + w["bottom"]) / 2.0 <= bottom + 1.5
            and w["x0"] < x_limit - 1.0
        ]
        left_upper = norm_tr_upper(" ".join(left_words))

        c0_u = norm_tr_upper(cells[0]) if len(cells) > 0 else ""
        c1_u = norm_tr_upper(cells[1]) if len(cells) > 1 else ""

        if ("KPZ" in left_upper and "BLD" in left_upper) or "KPZ BLD" in c0_u or "KPZ BLD" in c1_u:
            bld = "KPZ BLD"
        elif re.search(r"\bBLD\b", left_upper):
            bld = "BLD"
        else:
            bld = ""

        dosya_raw = cells[1] if len(cells) > 1 else ""
        enriched.append({
            "cells": cells,
            "dosya_raw": dosya_raw,
            "dosya": format_dosya_short(dosya_raw),
            "bld": bld,
        })
    return enriched


def make_trip(times, dosya="", bld="", note=""):
    return {
        "dosya": dosya,
        "bld": bld,
        "times": times,
        "note": note,
    }


def trip_sort_key(trip, allow_early_morning_order=False):
    for t in trip["times"]:
        if t and TIME_RE.fullmatch(t):
            h, m = map(int, t.split(":"))
            mins = h * 60 + m
            if not allow_early_morning_order and h < 5:
                mins += 24 * 60
            return mins
    return 99999


def find_header_row_idx(rows):
    for idx, row in enumerate(rows[:6]):
        joined = norm_tr_upper(" ".join(row["cells"]))
        if "KALKIŞ" in joined or "VARIŞ" in joined or "HAREKET" in joined:
            return idx
    return min(3, max(0, len(rows) - 1))


def extract_route_paths(rows, header_idx):
    paths = []
    for row in rows[:header_idx]:
        txt = clean(row["cells"][0]) if row["cells"] else ""
        u = norm_tr_upper(txt)
        if not txt or "GÜZ DÖNEMİ" in u or "BAHAR DÖNEMİ" in u or "YAZ DÖNEMİ" in u or "HAFTA" in u:
            continue
        if "-" in txt and len(txt) > 15:
            paths.append(txt)
    return paths


def parse_standard_two_way(
    rows,
    start_row,
    left_cols,
    right_cols,
    left_idxs,
    right_idxs,
    code,
    name,
    summary,
    route_paths,
    left_title,
    left_short,
    right_title,
    right_short,
    extra_notes=None,
    row_handler=None,
    sort_trips=True,
    preserve_night_order=False,
):
    left_trips = []
    right_trips = []
    notes = list(extra_notes or [])

    for row in rows[start_row:]:
        cells = row["cells"]
        dosya_raw = row["dosya_raw"]
        dosya = row["dosya"]
        bld = row["bld"]

        if not any(cells):
            continue

        if row_handler:
            handled = row_handler(row, left_trips, right_trips, notes)
            if handled:
                continue

        non_empty = [c for c in cells if c]
        if any(
            "DOSYA" in norm_tr_upper(c)
            and any(k in norm_tr_upper(c) for k in ("DEVAM", "ÇT3", "Ç11G", "Ç960", "Ç8", "Ç1", "Ç3"))
            for c in non_empty
        ):
            note_texts = [
                c for c in non_empty
                if "DOSYA" in norm_tr_upper(c) or "DEVAM" in norm_tr_upper(c)
            ]
            for nt in note_texts:
                formatted = format_dosya_note(dosya_raw, bld, nt)
                if formatted not in notes:
                    notes.append(formatted)
            has_left_time = any(
                norm_time(cells[i])
                for i in left_idxs
                if i < len(cells) and "DOSYA" not in norm_tr_upper(cells[i]) and "DEVAM" not in norm_tr_upper(cells[i])
            )
            has_right_time = any(
                norm_time(cells[i])
                for i in right_idxs
                if i < len(cells) and "DOSYA" not in norm_tr_upper(cells[i]) and "DEVAM" not in norm_tr_upper(cells[i])
            )
            if not has_left_time and not has_right_time:
                continue

        # Sol yön
        l_times = []
        l_notes = []
        for idx in left_idxs:
            val = cells[idx] if idx < len(cells) else ""
            vu = norm_tr_upper(val)
            if "DEVAM" in vu or "DOSYA" in vu:
                l_times.append("")
                continue
            t, n = extract_time_and_note(val)
            l_times.append(t)
            if n:
                l_notes.append(n)
        if any(l_times):
            left_trips.append(make_trip(l_times, dosya, bld, " • ".join(dict.fromkeys(l_notes))))

        # Sağ yön
        r_times = []
        r_notes = []
        for idx in right_idxs:
            val = cells[idx] if idx < len(cells) else ""
            vu = norm_tr_upper(val)
            if "DEVAM" in vu or "DOSYA" in vu:
                r_times.append("")
                continue
            t, n = extract_time_and_note(val)
            r_times.append(t)
            if n:
                r_notes.append(n)
        if any(r_times):
            right_trips.append(make_trip(r_times, dosya, bld, " • ".join(dict.fromkeys(r_notes))))

    if sort_trips:
        left_trips.sort(key=lambda x: trip_sort_key(x, allow_early_morning_order=preserve_night_order))
        right_trips.sort(key=lambda x: trip_sort_key(x, allow_early_morning_order=preserve_night_order))

    directions = []
    if left_trips:
        directions.append({
            "title": left_title,
            "shortTitle": left_short,
            "columns": left_cols,
            "trips": left_trips,
        })
    if right_trips:
        directions.append({
            "title": right_title,
            "shortTitle": right_short,
            "columns": right_cols,
            "trips": right_trips,
        })

    return {
        "code": code,
        "name": name,
        "color": ROUTE_COLORS.get(code, "#2563EB"),
        "routeSummary": summary,
        "routePaths": route_paths,
        "notes": list(dict.fromkeys(notes)),
        "directions": directions,
    }


def detect_page_route_key(rows, prev_key=None):
    """Sayfadaki tablonun hangi hatta ait olduğunu başlık hücresinden dinamik tespit eder."""
    if not rows or len(rows[0]["cells"]) < 3:
        return None

    h_idx = find_header_row_idx(rows)
    # 11K-E devam sayfası (örn. Cuma Kepez Ekspres 3. sayfa: 8 sütunlu akşam tablosu)
    if h_idx < len(rows):
        hdr_joined = norm_tr_upper(" ".join(rows[h_idx]["cells"]))
        if prev_key == "11K-E" and "GAZİ OKULU" in hdr_joined and ("144 TOKİ" in hdr_joined or "KEPEZ EXP" in hdr_joined or "KEPEZ MEYDAN" in hdr_joined):
            return "11K-E"

    # Öncelikle gerçek başlık satırındaki (KALKIŞ/VARIŞ) 0. hücreye, sonra kısa başlıklara bak
    candidate_indices = [h_idx] + [i for i in range(min(5, len(rows))) if i != h_idx]
    for idx in candidate_indices:
        if idx >= len(rows):
            continue
        c0 = norm_tr_upper(rows[idx]["cells"][0]) if rows[idx]["cells"] else ""
        if not c0:
            continue
        # Uzun güzergâh satırlarını (3+ tire içeren) atla
        if c0.count("-") >= 3 and "ÖĞRENCİ" not in c0:
            continue
        if "ÖĞRENCİ" in c0 and "SEFER" in c0:
            return "OGR"
        if "Ç-1 ESENLER" in c0 or c0 == "Ç1 ESENLER":
            return "Ç1"
        if "Ç-3 EKSPRES" in c0 or "Ç3 EKSPRES" in c0:
            return "Ç3EKS"
        if "Ç-3 ESENLER" in c0 or c0 == "Ç3 ESENLER":
            return "Ç3"
        if "Ç-4" in c0 or c0.startswith("Ç4 "):
            return "Ç4"
        if "Ç-5" in c0 or c0.startswith("Ç5 "):
            return "Ç5"
        if "Ç-7" in c0 or c0.startswith("Ç7 "):
            return "Ç7"
        if "Ç-8" in c0 or c0.startswith("Ç8 "):
            return "Ç8"
        if "Ç-9 OTOGAR" in c0 or c0 == "Ç9 OTOGAR":
            return "Ç9"
        if "Ç-10" in c0 or c0.startswith("Ç10 "):
            return "Ç10"
        if "960" in c0 and "TOKİ" in c0:
            return "960"
        if "ÇT-3 EKSPRES" in c0 or "ÇT3 EKSPRES" in c0:
            return "ÇT3E"
        if "ÇT-3 ESENLER" in c0 or "ÇT3 ESENLER" in c0:
            return "ÇT3"
        if ("11K" in c0 or "11-K" in c0) and "EKSPRES" in c0:
            return "11K-E"
        if "11K" in c0 or "11-K" in c0:
            return "11K"
        if "11G" in c0 or "11-G" in c0:
            return "11G"
        if "11Ç" in c0 or "11-Ç" in c0 or "ÇINARLI" in c0:
            return "11Ç"
        if "ÇT-1" in c0 or "ÇT1" in c0:
            return "ÇT1"
        if "ÇT-2" in c0 or "ÇT2" in c0:
            return "ÇT2"
    return None


def parse_period_label(pdf, source_url):
    """PDF başlık satırından ve dosya adından dönem/tarih etiketini otomatik üretir."""
    season = "Güz Dönemi"
    year = str(datetime.date.today().year)
    for page in pdf.pages[:4]:
        txt = norm_tr_upper(page.extract_text() or "")
        if "BAHAR DÖNEMİ" in txt:
            season = "Bahar Dönemi"
        elif "YAZ DÖNEMİ" in txt:
            season = "Yaz Dönemi"
        elif "GÜZ DÖNEMİ" in txt:
            season = "Güz Dönemi"
        m_y = re.search(r"\b(20\d{2})\b", txt)
        if m_y:
            year = m_y.group(1)
            break

    filename = urllib.parse.unquote(os.path.basename(urllib.parse.urlparse(source_url).path))
    fname_u = norm_tr_upper(filename)
    m_date = re.search(r"(\d{1,2})[\-_.\s]+([A-ZÇĞİÖŞÜ]+)", fname_u)
    if m_date:
        day = int(m_date.group(1))
        mon_word = m_date.group(2)
        mon = TR_MONTHS.get(mon_word)
        if mon:
            return f"{season} • {day:02d}.{mon}.{year}"
    return f"{season} • {year}"


def extract_page_header_paths(page):
    """Tablo üstünde düz metin olarak yer alan güzergâh satırlarını çıkarır (örn. Ç4 Cuma)."""
    txt = page.extract_text() or ""
    lines = [clean(ln) for ln in txt.splitlines() if clean(ln)]
    buf = []
    for ln in lines[:8]:
        u = norm_tr_upper(ln)
        if "KALKIŞ" in u or "VARIŞ" in u or "Ç-4 ESENLER" in u:
            break
        if "GÜZ DÖNEMİ" in u or "BAHAR DÖNEMİ" in u or "YAZ DÖNEMİ" in u or "HAFTA" in u:
            continue
        if "-" in ln and len(ln) > 15:
            buf.append(ln)
    if not buf:
        return []
    merged = " ".join(buf)
    merged = re.sub(r"\s*-\s*", " - ", merged)
    return [" ".join(merged.split())]


def parse_pdf(pdf_path, is_weekday, source_url, is_friday=False):
    routes = []

    with pdfplumber.open(pdf_path) as pdf:
        period = parse_period_label(pdf, source_url)

        # Önce tüm sayfaları route_key bazında grupla (11K-E gibi 2 sayfaya taşan tablolar otomatik birleşir)
        page_entries = []
        for page in pdf.pages:
            rows = extract_rows_with_meta(page)
            if not rows:
                continue
            prev_key = page_entries[-1][0] if page_entries else None
            key = detect_page_route_key(rows, prev_key=prev_key)
            if not key:
                continue
            if page_entries and page_entries[-1][0] == key:
                # Devam sayfası (başlık satırını atla, sütun sayısı 1 eksikse sola hizala)
                cont_h_idx = find_header_row_idx(rows)
                cont_hdr_u = norm_tr_upper(" ".join(rows[cont_h_idx]["cells"]))
                prev_cols = len(page_entries[-1][1][find_header_row_idx(page_entries[-1][1])]["cells"])
                cont_cols = len(rows[cont_h_idx]["cells"])
                cont_rows = rows[cont_h_idx + 1:]

                if key == "11K-E" and cont_cols == prev_cols - 1:
                    # Cuma 11K-E sayfa 3: 8 sütun (col 0 = dosya, col 1..7 = saatler) -> 9 sütuna hizala
                    if "144 TOKİ" in cont_hdr_u or "KEPEZ TOKİ" in cont_hdr_u:
                        page_entries[-1][1].append({
                            "cells": ["", "", "KEPEZ TOKİ"] + [""] * (prev_cols - 3),
                            "dosya_raw": "",
                            "dosya": "",
                            "bld": "",
                        })
                    aligned = []
                    for r in cont_rows:
                        c0 = r["cells"][0] if r["cells"] else ""
                        # Tam genişlikli dipnot satırlarını koru
                        if len(c0) > 20 and not any(r["cells"][1:]):
                            aligned.append({
                                "cells": [c0] + [""] * (prev_cols - 1),
                                "dosya_raw": "",
                                "dosya": "",
                                "bld": "",
                            })
                        else:
                            new_cells = [""] + r["cells"]
                            aligned.append({
                                "cells": new_cells,
                                "dosya_raw": c0,
                                "dosya": format_dosya_short(c0),
                                "bld": r["bld"],
                            })
                    page_entries[-1][1].extend(aligned)
                else:
                    page_entries[-1][1].extend(cont_rows)
            else:
                page_entries.append((key, rows, extract_page_header_paths(page)))

        for key, rows, page_paths in page_entries:
            h_idx = find_header_row_idx(rows)
            start = h_idx + 1
            paths = extract_route_paths(rows, h_idx) or page_paths

            if key == "OGR":
                routes.append({
                    "code": "OGR1",
                    "name": "BLD-OGR1 ÖĞRENCİ SERVİSİ",
                    "color": ROUTE_COLORS["OGR1"],
                    "routeSummary": "Kepez TOKİ ↔ Esenler ↔ Tacettin Aslan Lisesi",
                    "routePaths": [
                        "KEPEZ TOKİ - ATATÜRK CADDESİ - EĞİTİM FAKÜLTESİ - ESENLER - SSK - ESENLER - EĞİTİM FAKÜLTESİ - ESKİ HASTANE - ATATÜRK CADDESİ - KEPEZ TOKİ"
                    ],
                    "notes": ["Sadece eğitim-öğretim dönemi hafta içi günlerde çalışır."],
                    "directions": [{
                        "title": "Okul Gidiş & Dönüş Seferleri",
                        "shortTitle": "Öğrenci Seferleri",
                        "columns": ["Kalkış", "Güzergâh"],
                        "trips": [
                            make_trip(["07:30", "Kepez → Esenler → Tacettin Aslan & İbn-i Sina Lisesi"], "", "BLD", "Sabah Okul Gidişi"),
                            make_trip(["17:10", "Tacettin Aslan Lisesi → SSK → Kepez"], "", "BLD", "Akşam Okul Çıkışı"),
                        ],
                    }],
                })
                routes.append({
                    "code": "OGR2",
                    "name": "BLD-OGR2 ÖĞRENCİ SERVİSİ",
                    "color": ROUTE_COLORS["OGR2"],
                    "routeSummary": "Devlet Hst. / Kepez ↔ Tacettin Aslan Lisesi",
                    "routePaths": [
                        "KEPEZ TOKİ - ATATÜRK CADDESİ - PİRİ REİS CADDESİ - ATİKHİSAR CADDESİ - ORGANİZE SANAYİ - TACETTİN ASLAN OKULU - STADYUM - ATATÜRK CADDESİ - KEPEZ TOKİ"
                    ],
                    "notes": ["Sadece eğitim-öğretim dönemi hafta içi günlerde çalışır."],
                    "directions": [{
                        "title": "Okul Gidiş & Dönüş Seferleri",
                        "shortTitle": "Öğrenci Seferleri",
                        "columns": ["Kalkış", "Güzergâh"],
                        "trips": [
                            make_trip(["07:35", "Devlet Hastanesi → Rauf Denktaş Cad. → Kepez → Okullar"], "", "BLD", "Sabah Okul Gidişi"),
                            make_trip(["17:10", "Tacettin Aslan & İbn-i Sina Sağlık Meslek Lisesi → Kepez"], "", "BLD", "Akşam Okul Çıkışı"),
                        ],
                    }],
                })

            elif key == "Ç1":
                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Hüseyin Elbi Kalkış", "Araştırma Hst.", "İskele", "Gazi Meclisi Varış"],
                    ["Gazi Meclisi Kalkış", "İskele", "Hüseyin Elbi Varış"],
                    [2, 3, 4, 5], [6, 7, 8],
                    "Ç1", "Ç-1 ESENLER", "Terzioğlu Kampüs ↔ Esenler (Gazi Meclisi)",
                    paths,
                    "Hüseyin Elbi Kalkış → Gazi Meclisi Varış", "→ Gazi Meclisi",
                    "Gazi Meclisi Kalkış → Hüseyin Elbi Varış", "→ Hüseyin Elbi",
                ))

            elif key == "Ç3":
                def c3_handler(row, lt, rt, notes):
                    cells = row["cells"]
                    if not cells[2] and norm_time(cells[3]) and "Ç10" in norm_tr_upper(row["dosya_raw"]):
                        lt.append(make_trip(
                            ["", norm_time(cells[3]), norm_time(cells[4]), norm_time(cells[5])],
                            row["dosya"], row["bld"], "Araştırma Hst. kalkışlı"
                        ))
                        if norm_time(cells[6]):
                            rt.append(make_trip(
                                [norm_time(cells[6]), norm_time(cells[7]), norm_time(cells[8])],
                                row["dosya"], row["bld"], ""
                            ))
                        return True
                    return False

                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Hüseyin Elbi Kalkış", "Araştırma Hst.", "İskele", "SSK Varış"],
                    ["SSK Kalkış", "İskele", "Hüseyin Elbi Varış"],
                    [2, 3, 4, 5], [6, 7, 8],
                    "Ç3", "Ç-3 ESENLER", "Terzioğlu Kampüs ↔ Esenler (Eski SSK)",
                    paths,
                    "Hüseyin Elbi Kalkış → Eski SSK Varış", "→ Eski SSK",
                    "Eski SSK Kalkış → Hüseyin Elbi Varış", "→ Hüseyin Elbi",
                    row_handler=c3_handler,
                ))

            elif key == "Ç3EKS":
                def c3e_handler(row, lt, rt, notes):
                    cells = row["cells"]
                    if "960 TOKİ" in norm_tr_upper(cells[2]):
                        notes.append(format_dosya_note(row["dosya_raw"], row["bld"], cells[2]))
                        return True
                    return False

                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Hüseyin Elbi Kalkış", "Araştırma Hst.", "Eski Hst. Varış"],
                    ["Eski Hst. Kalkış", "İskele", "Hüseyin Elbi Varış"],
                    [2, 3, 4], [5, 6, 7],
                    "Ç3EKS", "Ç-3 EKSPRES", "Terzioğlu Kampüs ↔ Eski Hastane",
                    paths,
                    "Hüseyin Elbi Kalkış → Eski Hastane Varış", "→ Eski Hastane",
                    "Eski Hastane Kalkış → Hüseyin Elbi Varış", "→ Hüseyin Elbi",
                    row_handler=c3e_handler,
                ))

            elif key == "Ç4":
                num_cols = len(rows[h_idx]["cells"])
                c4_ev = {"flag": False}

                if num_cols >= 10:
                    # Hafta İçi (10 sütun)
                    def c4_wd_handler(row, lt, rt, notes):
                        cells = row["cells"]
                        c2u = norm_tr_upper(cells[2])
                        if "HÜSEYİN ELBİ" in c2u and "KALKIŞ" in c2u:
                            c4_ev["flag"] = True
                            return True
                        if "JANDARMA" in c2u or "ÇATALTEPE" in c2u:
                            notes.append(format_dosya_note(row["dosya_raw"], row["bld"], cells[2]))
                            return True
                        if "KEPEZ MEYDAN" in c2u:
                            notes.append(format_dosya_note(row["dosya_raw"], row["bld"], cells[2]))
                            if norm_time(cells[6]):
                                rt.append(make_trip(
                                    [norm_time(cells[6]), norm_time(cells[7]), norm_time(cells[8]), norm_time(cells[9])],
                                    row["dosya"], row["bld"], ""
                                ))
                            return True
                        if c4_ev["flag"]:
                            l_t0 = norm_time(cells[2])
                            l_t1 = norm_time(cells[3])
                            l_t2 = norm_time(cells[4])
                            l_t3, l_n3 = extract_time_and_note(cells[5])
                            if l_t0:
                                note = "Bahriye Üçok Cad. varışlı" if "BAHRİYE" in norm_tr_upper(l_n3) else "Eski Hastane varışlı"
                                lt.append(make_trip([l_t0, l_t1, l_t2, l_t3], row["dosya"], row["bld"], note))
                            r_t0 = norm_time(cells[6])
                            r_t1 = norm_time(cells[7])
                            r_t3 = norm_time(cells[9])
                            if r_t0:
                                rt.append(make_trip(["", r_t0, r_t1, r_t3], row["dosya"], row["bld"], "Eski Hastane kalkışlı"))
                            return True
                        return False

                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Hüseyin Elbi Kalkış", "Araştırma Hst.", "İskele", "B.Üçok / E.Hst. Varış"],
                        ["B.Üçok Kalkış", "Eski Hst.", "İskele", "Hüseyin Elbi Varış"],
                        [2, 3, 4, 5], [6, 7, 8, 9],
                        "Ç4", "Ç-4 ESENLER", "Terzioğlu Kampüs ↔ Bahriye Üçok / Eski Hastane",
                        paths,
                        "Hüseyin Elbi Kalkış → B.Üçok / E.Hst. Varış", "→ B.Üçok / E.Hst.",
                        "B.Üçok / E.Hst. Kalkış → Hüseyin Elbi Varış", "→ Hüseyin Elbi",
                        extra_notes=["18:20 itibarıyla seferler Eski Hastane kalkış/varışlıdır (işaretliler Bahriye Üçok'a devam eder)."],
                        row_handler=c4_wd_handler,
                    ))
                elif is_friday:
                    # Cuma günü Ç4 (9 sütun: 2..5 = Hüseyin Elbi -> B.Üçok/E.Hst., 6..8 = Dönüş)
                    def c4_fri_handler(row, lt, rt, notes):
                        cells = row["cells"]
                        c2u = norm_tr_upper(cells[2])
                        if "HÜSEYİN ELBİ" in c2u and "KALKIŞ" in c2u:
                            c4_ev["flag"] = True
                            return True
                        if "JANDARMA" in c2u or "ÇATALTEPE" in c2u or "GAZİ OKULU" in c2u:
                            notes.append(format_dosya_note(row["dosya_raw"], row["bld"], cells[2]))
                            return True
                        if "KEPEZ MEYDAN" in c2u:
                            arr_hint = f" (B.Üçok varış {norm_time(cells[5])})" if len(cells) > 5 and norm_time(cells[5]) else ""
                            notes.append(format_dosya_note(row["dosya_raw"], row["bld"], cells[2] + arr_hint))
                            if len(cells) > 6 and norm_time(cells[6]):
                                rt.append(make_trip(
                                    [norm_time(cells[6]), norm_time(cells[7]), norm_time(cells[8])],
                                    row["dosya"], row["bld"], ""
                                ))
                            return True
                        if c4_ev["flag"]:
                            l_t0 = norm_time(cells[2])
                            l_t1 = norm_time(cells[3])
                            l_t2 = norm_time(cells[4])
                            l_t3, l_n3 = extract_time_and_note(cells[5])
                            is_bahriye = "BAHRİYE" in norm_tr_upper(l_n3) or "BAHRİYE" in norm_tr_upper(cells[5])
                            if l_t0:
                                note_l = "Bahriye Üçok Cad. varışlı" if is_bahriye else "Eski Hastane varışlı"
                                lt.append(make_trip([l_t0, l_t1, l_t2, l_t3], row["dosya"], row["bld"], note_l))
                            r_t0 = norm_time(cells[6])
                            if r_t0:
                                note_r = "Bahriye Üçok Cad." if is_bahriye else "Eski Hastane kalkışlı"
                                rt.append(make_trip(
                                    [r_t0, norm_time(cells[7]), norm_time(cells[8])],
                                    row["dosya"], row["bld"], note_r
                                ))
                            return True
                        return False

                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Hüseyin Elbi Kalkış", "Araştırma Hst.", "İskele", "B.Üçok / E.Hst. Varış"],
                        ["B.Üçok / E.Hst. Kalkış", "İskele", "Hüseyin Elbi Varış"],
                        [2, 3, 4, 5], [6, 7, 8],
                        "Ç4", "Ç-4 ESENLER", "Terzioğlu Kampüs ↔ Bahriye Üçok / Eski Hastane",
                        paths,
                        "Hüseyin Elbi Kalkış → B.Üçok / E.Hst. Varış", "→ B.Üçok / E.Hst.",
                        "B.Üçok / E.Hst. Kalkış → Hüseyin Elbi Varış", "→ Hüseyin Elbi",
                        extra_notes=["18:20 itibarıyla seferler Eski Hastane kalkış/varışlıdır (işaretliler Bahriye Üçok'a devam eder)."],
                        row_handler=c4_fri_handler,
                    ))
                else:
                    # Hafta Sonu (9 sütun)
                    def c4_we_handler(row, lt, rt, notes):
                        cells = row["cells"]
                        c2u = norm_tr_upper(cells[2])
                        if "HÜSEYİN ELBİ" in c2u and "KALKIŞ" in c2u:
                            c4_ev["flag"] = True
                            return True
                        if c4_ev["flag"]:
                            is_bahriye = "BAHRİYE" in norm_tr_upper(cells[5])
                            note_l = "Bahriye Üçok Cad. uzatmalı" if is_bahriye else "Eski Hastane varışlı"
                            note_r = "Bahriye Üçok Cad." if is_bahriye else "Eski Hastane kalkışlı"
                            if norm_time(cells[2]):
                                lt.append(make_trip(
                                    [norm_time(cells[2]), norm_time(cells[3]), norm_time(cells[4]), ""],
                                    row["dosya"], row["bld"], note_l
                                ))
                            if norm_time(cells[6]):
                                rt.append(make_trip(
                                    [norm_time(cells[6]), norm_time(cells[7]), norm_time(cells[8])],
                                    row["dosya"], row["bld"], note_r
                                ))
                            return True
                        return False

                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Hüseyin Elbi Kalkış", "Araştırma Hst.", "Eski Hst.", "B.Üçok Varış"],
                        ["B.Üçok / E.Hst. Kalkış", "İskele", "Hüseyin Elbi Varış"],
                        [2, 3, 4, 5], [6, 7, 8],
                        "Ç4", "Ç-4 EKSPRES / ESENLER", "Terzioğlu Kampüs ↔ Bahriye Üçok / Eski Hastane",
                        paths,
                        "Hüseyin Elbi Kalkış → B.Üçok / E.Hst. Varış", "→ B.Üçok / E.Hst.",
                        "B.Üçok / E.Hst. Kalkış → Hüseyin Elbi Varış", "→ Hüseyin Elbi",
                        extra_notes=["18:10 itibarıyla seferler Eski Hastane kalkış/varışlıdır (işaretli seferler Bahriye Üçok'a gider)."],
                        row_handler=c4_we_handler,
                    ))

            elif key == "Ç5":
                c5_trips = []
                c5_notes = []
                afternoon = False
                for row in rows[start:]:
                    cells = row["cells"]
                    c1u = norm_tr_upper(cells[1])
                    if "KARACAÖREN" in c1u:
                        c5_notes.append(format_dosya_note("", row["bld"] or "BLD", cells[1]))
                        continue
                    if "15:30" in c1u and "NUSRAT" in c1u:
                        afternoon = True
                        continue
                    t0 = norm_time(cells[2]) if len(cells) > 2 else ""
                    if t0:
                        c5_trips.append(make_trip(
                            [t0, norm_time(cells[3]), norm_time(cells[4])],
                            row["dosya"] or "1",
                            row["bld"] or "BLD",
                            "Cezaevi-Belediye-Esenler ringi" if afternoon else "Sabah ringi",
                        ))
                routes.append({
                    "code": "Ç5",
                    "name": "Ç-5 NUSRAT YURDU",
                    "color": ROUTE_COLORS["Ç5"],
                    "routeSummary": "Nusrat Yurdu ↔ Eğitim Fakültesi (Ring)",
                    "routePaths": [
                        "NUSRAT YURDU - AHMET PİRİŞTİNA CAD. - GAZİ MECLİSİ - ESENLER - EĞİTİM FAKÜLTESİ - PİRİ REİS - TUĞSAVUL - ATİKHİSAR - NUSRAT YURDU",
                        "15:30 İTİBARİYLE: NUSRAT YURDU - CEZAEVİ - TUĞSAVUL - CUMA PAZARI - BELEDİYE - EĞİTİM FAKÜLTESİ - ESENLER - GAZİ MECLİSİ - NUSRAT YURDU"
                    ],
                    "notes": c5_notes or ["BLD: 07:00 Karacaören Caddesi - Nusrat Yurdu ek hareketi vardır."],
                    "directions": [{
                        "title": "Nusrat Yurdu Kalkış → Nusrat Yurdu Varış (Ring)",
                        "shortTitle": "Nusrat Yurdu (Ring)",
                        "columns": ["Nusrat Yurdu Kalkış", "Eğitim Fak.", "Nusrat Yurdu Varış"],
                        "trips": c5_trips,
                    }],
                })

            elif key == "Ç7":
                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Park 17 Kalkış", "M.A.E. Hst.", "Eski Hst.", "Gazi Meclisi Varış"],
                    ["Gazi Meclisi Kalkış", "Eski Hst.", "Park 17 Varış"],
                    [2, 3, 4, 5], [6, 7, 8],
                    "Ç7", "Ç-7 ESENLER", "Park 17 Evleri ↔ Esenler (Gazi Meclisi)",
                    paths,
                    "Park 17 Kalkış → Gazi Meclisi Varış", "→ Gazi Meclisi",
                    "Gazi Meclisi Kalkış → Park 17 Varış", "→ Park 17",
                ))

            elif key == "Ç8":
                def c8_handler(row, lt, rt, notes):
                    cells = row["cells"]
                    if not cells[2] and norm_time(cells[3]) and "DOSYA" not in norm_tr_upper(row["dosya_raw"]):
                        lt.append(make_trip(
                            ["", norm_time(cells[3]), norm_time(cells[4])],
                            row["dosya"], row["bld"], "Araştırma Hst. kalkışlı"
                        ))
                        if norm_time(cells[5]):
                            rt.append(make_trip(
                                [norm_time(cells[5]), norm_time(cells[6]), norm_time(cells[7])],
                                row["dosya"], row["bld"], ""
                            ))
                        return True
                    return False

                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Hüseyin Elbi Kalkış", "Araştırma Hst.", "Nusrat Yurdu Varış"],
                    ["Nusrat Yurdu Kalkış", "İskele", "Hüseyin Elbi Varış"],
                    [2, 3, 4], [5, 6, 7],
                    "Ç8", "Ç-8 NUSRAT YURDU", "Terzioğlu Kampüs ↔ Araştırma Hst. ↔ Nusrat Yurdu",
                    paths,
                    "Hüseyin Elbi Kalkış → Nusrat Yurdu Varış", "→ Nusrat Yurdu",
                    "Nusrat Yurdu Kalkış → Hüseyin Elbi Varış", "→ Hüseyin Elbi",
                    row_handler=c8_handler,
                ))

            elif key == "Ç9":
                c9_l, c9_r = [], []
                for row in rows[start:]:
                    cells = row["cells"]
                    t_oto = norm_time(cells[2]) if len(cells) > 2 else ""
                    t_osb = norm_time(cells[3]) if len(cells) > 3 else ""
                    t_eh = norm_time(cells[4]) if len(cells) > 4 else ""
                    t_var = norm_time(cells[5]) if len(cells) > 5 else ""
                    if t_oto:
                        note = "Organize Sanayi uğramalı" if t_osb else ("Gece seferi" if int(t_oto[:2]) < 7 else "")
                        c9_l.append(make_trip([t_oto, t_osb or "—", t_eh or "—"], row["dosya"], row["bld"], note))
                    if t_eh:
                        note = "Gece seferi" if int(t_eh[:2]) < 7 else ""
                        c9_r.append(make_trip([t_eh, t_var or "—"], row["dosya"], row["bld"], note))
                routes.append({
                    "code": "Ç9",
                    "name": "Ç-9 OTOGAR",
                    "color": ROUTE_COLORS["Ç9"],
                    "routeSummary": "Otogar ↔ Eski Hastane / Belediye (Gece Seferli)",
                    "routePaths": paths,
                    "notes": ["00:00 – 06:30 arası gece seferleri düzenlenmektedir. İşaretli seferler Organize Sanayi'ye uğrar."],
                    "directions": [
                        {
                            "title": "Otogar Kalkış → Eski Hastane Varış",
                            "shortTitle": "→ Eski Hastane",
                            "columns": ["Otogar Kalkış", "Org. Sanayi", "Eski Hst. Varış"],
                            "trips": c9_l,
                        },
                        {
                            "title": "Eski Hastane Kalkış → Otogar Varış",
                            "shortTitle": "→ Otogar",
                            "columns": ["Eski Hst. Kalkış", "Otogar Varış"],
                            "trips": c9_r,
                        },
                    ],
                })

            elif key == "Ç10":
                c10_morning, c10_a2n, c10_n2a, c10_notes = [], [], [], []
                mode = "morning"
                for row in rows[start:]:
                    cells = row["cells"]
                    if not any(cells):
                        continue
                    joined_u = norm_tr_upper(" ".join(cells))
                    if "ARDES YURDU KALKIŞ" in joined_u:
                        mode = "midday"
                        continue
                    if "DOSYA" in norm_tr_upper(row["dosya_raw"]):
                        c10_notes.append(format_dosya_note("", row["bld"] or "BLD", row["dosya_raw"]))
                        continue

                    if mode == "morning":
                        if "ÇT3E" in norm_tr_upper(cells[2]) or "DEVAM" in norm_tr_upper(cells[2]):
                            c10_notes.append(format_dosya_note(row["dosya_raw"], row["bld"], cells[2]))
                            continue
                        t0 = norm_time(cells[2])
                        t1 = norm_time(cells[5])
                        if t0:
                            c10_morning.append(make_trip([t0, t1], row["dosya"], row["bld"], ""))
                    else:
                        c2, c4, c5, c6 = cells[2], cells[4], cells[5], cells[6]
                        if "DEVAM" in norm_tr_upper(c2):
                            full_txt = " / ".join(x for x in (c2, c5) if x)
                            c10_notes.append(format_dosya_note(row["dosya_raw"], row["bld"], full_txt))
                        elif norm_time(c2):
                            nt = c5 if "DEVAM" in norm_tr_upper(c5) else ""
                            c10_a2n.append(make_trip([norm_time(c2), norm_time(c4) or "—"], row["dosya"], row["bld"], nt))
                        if norm_time(c5) and "DEVAM" not in norm_tr_upper(c5):
                            c10_n2a.append(make_trip([norm_time(c5), norm_time(c6) or "—"], row["dosya"], row["bld"], ""))
                        elif "DEVAM" in norm_tr_upper(c5) and not norm_time(c2) and "DEVAM" not in norm_tr_upper(c2):
                            c10_notes.append(format_dosya_note(row["dosya_raw"], row["bld"], c5))

                routes.append({
                    "code": "Ç10",
                    "name": "Ç-10 NUSRAT YURDU",
                    "color": ROUTE_COLORS["Ç10"],
                    "routeSummary": "Nusrat Yurdu ↔ Terzioğlu Kampüs (Çevre Yolu)",
                    "routePaths": paths,
                    "notes": list(dict.fromkeys(c10_notes)),
                    "directions": [
                        {
                            "title": "Nusrat Yurdu Kalkış → Mühendislik Varış (Sabah)",
                            "shortTitle": "Sabah → Kampüs",
                            "columns": ["Nusrat Yurdu Kalkış", "Mühendislik Varış"],
                            "trips": c10_morning,
                        },
                        {
                            "title": "Ardes Yurdu Kalkış → Nusrat Yurdu Varış",
                            "shortTitle": "→ Nusrat Yurdu",
                            "columns": ["Ardes Yurdu Kalkış", "Nusrat Yurdu Varış"],
                            "trips": c10_a2n,
                        },
                        {
                            "title": "Nusrat Yurdu Kalkış → Ardes Yurdu Varış",
                            "shortTitle": "→ Ardes Yurdu",
                            "columns": ["Nusrat Yurdu Kalkış", "Ardes Yurdu Varış"],
                            "trips": c10_n2a,
                        },
                    ],
                })

            elif key == "960":
                hdr_u = norm_tr_upper(" ".join(rows[h_idx]["cells"]))
                if len(rows[h_idx]["cells"]) >= 10 and "ARAŞTIRMA" in hdr_u:
                    # Hafta sonu düzeni: col 2..4 = Nusrat->Park17, col 5..9 = Park17->Nusrat
                    def r960_we_handler(row, lt, rt, notes):
                        cells = row["cells"]
                        if "ARAŞTIRMA HASTANESİNDEN" in norm_tr_upper(cells[2]):
                            lt.append(make_trip(
                                ["", "", norm_time(cells[7]), norm_time(cells[8]), norm_time(cells[9])],
                                row["dosya"], row["bld"], "Araştırma Hst. kalkışlı"
                            ))
                            return True
                        return False

                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Park 17 Kalkış", "Devlet Hst.", "Araştırma Hst.", "Cuma Pazarı", "Nusrat Yurdu Varış"],
                        ["Nusrat Yurdu Kalkış", "Cuma Pazarı", "Park 17 Varış"],
                        [5, 6, 7, 8, 9], [2, 3, 4],
                        "960", "Ç-960 TOKİ", "Park 17 Evleri ↔ Araştırma Hst. ↔ Nusrat Yurdu",
                        paths,
                        "Park 17 Kalkış → Nusrat Yurdu Varış", "→ Nusrat Yurdu",
                        "Nusrat Yurdu Kalkış → Park 17 Varış", "→ Park 17",
                        row_handler=r960_we_handler,
                    ))
                else:
                    def r960_wd_handler(row, lt, rt, notes):
                        cells = row["cells"]
                        if "SSK-HÜSEYİN ELBİ" in norm_tr_upper(cells[6]):
                            lt.append(make_trip(
                                [norm_time(cells[2]), norm_time(cells[3]), norm_time(cells[4]), norm_time(cells[5])],
                                row["dosya"], row["bld"], ""
                            ))
                            notes.append(format_dosya_note(
                                row["dosya_raw"], row["bld"], f"{cells[6]} olarak devam eder."
                            ))
                            return True
                        return False

                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Park 17 Kalkış", "Devlet Hst.", "Cuma Pazarı", "Nusrat Yurdu Varış"],
                        ["Nusrat Yurdu Kalkış", "Cuma Pazarı", "Park 17 Varış"],
                        [2, 3, 4, 5], [6, 7, 8],
                        "960", "Ç-960 TOKİ", "Park 17 Evleri ↔ Devlet Hst. ↔ Nusrat Yurdu",
                        paths,
                        "Park 17 Kalkış → Nusrat Yurdu Varış", "→ Nusrat Yurdu",
                        "Nusrat Yurdu Kalkış → Park 17 Varış", "→ Park 17",
                        row_handler=r960_wd_handler,
                    ))

            elif key == "ÇT3":
                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Devlet Hst. Kalkış", "Araştırma Hst.", "İskele", "Gazi Meclisi Varış"],
                    ["Gazi Meclisi Kalkış", "İskele", "Devlet Hst. Varış"],
                    [2, 3, 4, 5], [6, 7, 8],
                    "ÇT3", "ÇT-3 ESENLER", "M.A.E. Devlet Hst. ↔ Araştırma Hst. ↔ Gazi Meclisi",
                    paths,
                    "Devlet Hst. Kalkış → Gazi Meclisi Varış", "→ Gazi Meclisi",
                    "Gazi Meclisi Kalkış → Devlet Hst. Varış", "→ Devlet Hst.",
                ))

            elif key == "ÇT3E":
                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Devlet Hst. Kalkış", "Araştırma Hst.", "Eski Hst. Varış"],
                    ["Eski Hst. Kalkış", "Cuma Pazarı", "Devlet Hst. Varış"],
                    [2, 3, 4], [5, 6, 7],
                    "ÇT3E", "ÇT-3 EKSPRES", "M.A.E. Devlet Hst. ↔ Araştırma Hst. ↔ Eski Hastane",
                    paths,
                    "Devlet Hst. Kalkış → Eski Hastane Varış", "→ Eski Hastane",
                    "Eski Hastane Kalkış → Devlet Hst. Varış", "→ Devlet Hst.",
                ))

            elif key == "11K":
                if len(rows[h_idx]["cells"]) >= 10:
                    # Hafta İçi (Dardanos + 144 TOKİ)
                    k11_ev = {"flag": False}

                    def k11_wd_handler(row, lt, rt, notes):
                        cells = row["cells"]
                        if "KEPEZ 144 TOKİ KALKIŞ" in norm_tr_upper(cells[2]):
                            k11_ev["flag"] = True
                            return True
                        if "16:50 ESKİ HASTANE" in norm_tr_upper(cells[6]):
                            notes.append(format_dosya_note(
                                row["dosya_raw"], row["bld"], "16:50 Eski Hastane kalkışlı ek sefer."
                            ))
                            return True
                        if k11_ev["flag"]:
                            t0, n0 = extract_time_and_note(cells[2])
                            if t0:
                                note_parts = [p for p in [n0, "144 TOKİ kalkışlı"] if p]
                                lt.append(make_trip(
                                    ["", t0, norm_time(cells[4]), norm_time(cells[5])],
                                    row["dosya"], row["bld"], " • ".join(note_parts)
                                ))
                            t6, n6 = extract_time_and_note(cells[6])
                            if t6:
                                note_parts = [p for p in [n6, "144 TOKİ varışlı"] if p]
                                rt.append(make_trip(
                                    [t6, norm_time(cells[7]), norm_time(cells[8]), ""],
                                    row["dosya"], row["bld"], " • ".join(note_parts)
                                ))
                            return True
                        if cells[2] == cells[3] and norm_time(cells[2]) == "06:50":
                            lt.append(make_trip(
                                ["", "06:50", norm_time(cells[4]), norm_time(cells[5])],
                                row["dosya"], row["bld"], "144 TOKİ kalkışlı"
                            ))
                            if norm_time(cells[6]):
                                rt.append(make_trip(
                                    [norm_time(cells[6]), norm_time(cells[7]), norm_time(cells[8]), norm_time(cells[9])],
                                    row["dosya"], row["bld"], ""
                                ))
                            return True
                        return False

                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Dardanos Kalkış", "144 TOKİ", "İskele", "SSK Varış"],
                        ["SSK Kalkış", "İskele", "144 TOKİ", "Dardanos Varış"],
                        [2, 3, 4, 5], [6, 7, 8, 9],
                        "11K", "Ç-11K KEPEZ ESENLER", "Dardanos / Kepez ↔ İskele ↔ Eski SSK",
                        paths,
                        "Dardanos / Kepez Kalkış → Eski SSK Varış", "→ Eski SSK",
                        "Eski SSK Kalkış → Kepez / Dardanos Varış", "→ Kepez / Dardanos",
                        extra_notes=[
                            "Çınarlı / Kalabaklı seferlerini gerçekleştiren araçlar Dardanos Yerleşkesi'ne uğramamaktadır.",
                            "20:25 itibarıyla seferler Kepez 144 TOKİ kalkış/varışlıdır." if is_friday
                            else "19:00 itibarıyla seferler Kepez 144 TOKİ kalkış/varışlıdır."
                        ],
                        row_handler=k11_wd_handler,
                    ))
                else:
                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Kepez TOKİ Kalkış", "Kepez Meydan", "İskele", "SSK Varış"],
                        ["SSK Kalkış", "İskele", "Kepez TOKİ Varış"],
                        [2, 3, 4, 5], [6, 7, 8],
                        "11K", "Ç-11K KEPEZ ESENLER", "Kepez TOKİ ↔ İskele ↔ Eski SSK",
                        paths,
                        "Kepez TOKİ Kalkış → Eski SSK Varış", "→ Eski SSK",
                        "Eski SSK Kalkış → Kepez TOKİ Varış", "→ Kepez TOKİ",
                    ))

            elif key == "11K-E":
                if len(rows[h_idx]["cells"]) >= 9:
                    k11e_ev = {"flag": False}

                    def k11e_wd_handler(row, lt, rt, notes):
                        cells = row["cells"]
                        c0u = norm_tr_upper(cells[0])
                        c2u = norm_tr_upper(cells[2])
                        c3u = norm_tr_upper(cells[3]) if len(cells) > 3 else ""
                        c4u = norm_tr_upper(cells[4]) if len(cells) > 4 else ""
                        c5u = norm_tr_upper(cells[5]) if len(cells) > 5 else ""
                        if "YERLEŞKEYE UĞRAMAMAKTADIR" in c0u:
                            return True
                        if c2u == "KEPEZ TOKİ":
                            k11e_ev["flag"] = True
                            return True
                        if (
                            "GÜZERGAHINDAN" in c3u
                            or "GÜZERGAHINDAN" in c4u
                            or "EKSPRES OLARAK" in c3u
                            or ("SSK" in c2u and "ÇINARLI" in c2u)
                        ):
                            desc = " ".join(c for c in cells[2:8] if c)
                            if desc:
                                notes.append(format_dosya_note(row["dosya_raw"], row["bld"], desc))
                            return True
                        if "Ç8 RİNG" in c5u:
                            lt.append(make_trip(
                                [norm_time(cells[2]), norm_time(cells[3]), norm_time(cells[4])],
                                row["dosya"], row["bld"], "Kepez TOKİ • Sonrası Ç8 Ring"
                            ))
                            return True
                        if k11e_ev["flag"]:
                            t2 = norm_time(cells[2])
                            if t2:
                                lt.append(make_trip(
                                    [t2, norm_time(cells[3]), norm_time(cells[4])],
                                    row["dosya"], row["bld"], "144 TOKİ kalkışlı" if is_friday else "Kepez TOKİ kalkışlı"
                                ))
                            t5 = norm_time(cells[5])
                            if t5:
                                if is_friday:
                                    t7 = norm_time(cells[7])
                                    t8 = norm_time(cells[8])
                                    rt.append(make_trip(
                                        [t5, norm_time(cells[6]), t7, t8],
                                        row["dosya"], row["bld"], "144 TOKİ varışlı" if t8 else "Kepez Meydan varışlı"
                                    ))
                                else:
                                    rt.append(make_trip(
                                        [t5, norm_time(cells[6]), norm_time(cells[8]), ""],
                                        row["dosya"], row["bld"], "Kepez TOKİ varışlı"
                                    ))
                            return True
                        return False

                    k11e_right_cols = (
                        ["Gazi Okulu Kalkış", "İskele", "Kepez Meydan", "Dardanos / TOKİ Varış"]
                        if is_friday else
                        ["Gazi Okulu Kalkış", "İskele", "Kepez TOKİ", "Dardanos Varış"]
                    )
                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Dardanos / TOKİ Kalkış", "Kepez Meydan", "Gazi Okulu Varış"],
                        k11e_right_cols,
                        [2, 3, 4], [5, 6, 7, 8],
                        "11K-E", "Ç-11K EKSPRES", "Dardanos / Kepez ↔ Gazi Okulu / İskele",
                        paths or [
                            "DARDANOS / KEPEZ - ATATÜRK CAD. - CUMA PAZARI - GAZİ OKULU",
                            "GAZİ OKULU - İSKELE - CUMA PAZARI - ATATÜRK CAD. - KEPEZ TOKİ - DARDANOS"
                        ],
                        "Dardanos / Kepez Kalkış → Gazi Okulu Varış", "→ Gazi Okulu",
                        "Gazi Okulu Kalkış → Kepez / Dardanos Varış", "→ Kepez / Dardanos",
                        extra_notes=[
                            "Çınarlı / Kalabaklı seferlerini gerçekleştiren araçlar Dardanos Yerleşkesi'ne uğramamaktadır.",
                            "18:12 itibarıyla seferler Kepez 144 TOKİ kalkış/varışlıdır." if is_friday
                            else "18:10 itibarıyla seferler Kepez TOKİ kalkış/varışlıdır."
                        ],
                        row_handler=k11e_wd_handler,
                    ))
                else:
                    routes.append(parse_standard_two_way(
                        rows, start,
                        ["Kepez TOKİ Kalkış", "Kepez Meydan", "Gazi Okulu Varış"],
                        ["Gazi Okulu Kalkış", "İskele", "Kepez TOKİ Varış"],
                        [2, 3, 4], [5, 6, 7],
                        "11K-E", "Ç-11K EKSPRES", "Kepez TOKİ ↔ Gazi Okulu / İskele",
                        paths,
                        "Kepez TOKİ Kalkış → Gazi Okulu Varış", "→ Gazi Okulu",
                        "Gazi Okulu Kalkış → Kepez TOKİ Varış", "→ Kepez TOKİ",
                    ))

            elif key == "11G":
                def g11_handler(row, lt, rt, notes):
                    cells = row["cells"]
                    if "Ç8 EKSPRES" in norm_tr_upper(cells[5]):
                        lt.append(make_trip(
                            [norm_time(cells[2]), norm_time(cells[3]), norm_time(cells[4])],
                            row["dosya"], row["bld"], ""
                        ))
                        notes.append(format_dosya_note(row["dosya_raw"], row["bld"], cells[5]))
                        return True
                    return False

                routes.append(parse_standard_two_way(
                    rows, start,
                    ["Güzelyalı Kalkış", "Kepez Meydan", "Eski Hst. Varış"],
                    ["Eski Hst. Kalkış", "Cuma Pazarı", "Güzelyalı Varış"],
                    [2, 3, 4], [5, 6, 7],
                    "11G", "Ç-11G GÜZELYALI", "Güzelyalı Plajı ↔ Kepez ↔ Eski Hastane",
                    paths,
                    "Güzelyalı Kalkış → Eski Hastane Varış", "→ Eski Hastane",
                    "Eski Hastane Kalkış → Güzelyalı Varış", "→ Güzelyalı",
                    row_handler=g11_handler,
                ))

            elif key == "11Ç":
                c11c_city, c11c_vill = [], []
                kal = False
                for row in rows[start:]:
                    cells = row["cells"]
                    if not any(cells):
                        continue
                    if "KALABAKLI" in norm_tr_upper(cells[0]):
                        kal = True
                        continue
                    if len(cells) > 1 and norm_time(cells[1]):
                        c11c_city.append(make_trip(
                            [norm_time(cells[1]), cells[0]],
                            "", "",
                            "Kalabaklı seferi" if kal else "Çınarlı seferi",
                        ))
                    if len(cells) > 4 and norm_time(cells[4]):
                        c11c_vill.append(make_trip(
                            [norm_time(cells[4]), cells[3]],
                            "", "",
                            "Kalabaklı kalkışlı" if kal else "Çınarlı kalkışlı",
                        ))
                    elif kal and len(cells) > 3 and norm_time(cells[3]):
                        c11c_vill.append(make_trip(
                            [norm_time(cells[3]), "11K-Ekspres 4. Dosya"],
                            "", "",
                            "Kalabaklı kalkışlı",
                        ))
                c11c_city.sort(key=trip_sort_key)
                c11c_vill.sort(key=trip_sort_key)
                routes.append({
                    "code": "11Ç",
                    "name": "Ç-11Ç ÇINARLI / KALABAKLI",
                    "color": ROUTE_COLORS["11Ç"],
                    "routeSummary": "Çanakkale ↔ Kepez ↔ Çınarlı / Kalabaklı Köyü",
                    "routePaths": paths,
                    "notes": ["Seferler belirtilen Ç-11K Esenler / Ekspres araçları ile gerçekleştirilmektedir."],
                    "directions": [
                        {
                            "title": "Çanakkale Kalkış → Çınarlı / Kalabaklı",
                            "shortTitle": "→ Çınarlı / Kalabaklı",
                            "columns": ["Çanakkale Kalkış", "Görevi Yapan Hat / Dosya"],
                            "trips": c11c_city,
                        },
                        {
                            "title": "Çınarlı / Kalabaklı Kalkış → Çanakkale",
                            "shortTitle": "→ Çanakkale",
                            "columns": ["Köy Kalkış", "Görevi Yapan Hat / Dosya"],
                            "trips": c11c_vill,
                        },
                    ],
                })

            elif key == "ÇT1":
                def ct1_handler(row, lt, rt, notes):
                    cells = row["cells"]
                    if norm_tr_upper(row["dosya_raw"]) == "İLAVE":
                        notes.append(format_dosya_note("İLAVE", row["bld"], f"{cells[2]} {cells[3]}"))
                        return True
                    if norm_tr_upper(cells[0]).startswith("İLAVE"):
                        notes.append(format_dosya_note("", row["bld"], cells[0]))
                        return True
                    return False

                routes.append(parse_standard_two_way(
                    rows, start,
                    ["144 TOKİ Kalkış", "Araştırma Hst.", "Kampüs", "Devlet Hst. Varış"],
                    ["Kale Center Kalkış", "Devlet Hst.", "Kampüs", "Araştırma Hst.", "144 TOKİ Varış"],
                    [2, 3, 4, 5], [6, 7, 8, 9, 10],
                    "ÇT1", "ÇT-1 144 TOKİ", "Kepez 144 TOKİ ↔ Kampüs ↔ Devlet Hst. ↔ Kale Center",
                    ["144 TOKİ - KEPEZ ATATÜRK CADDESİ - ARAŞTIRMA HASTANESİ - KAMPÜS - DEVLET HASTANESİ - KALE CENTER"],
                    "144 TOKİ Kalkış → Devlet Hst. / Kale Center", "→ Kale Center",
                    "Kale Center Kalkış → 144 TOKİ Varış", "→ 144 TOKİ",
                    row_handler=ct1_handler,
                ))

            elif key == "ÇT2":
                to_campus, to_kepez = [], []
                for row in rows[1:]:
                    cells = row["cells"]
                    if len(cells) >= 6 and norm_time(cells[4]) and norm_time(cells[5]):
                        to_campus.append(make_trip(
                            [norm_time(cells[4]), norm_time(cells[5])],
                            row["dosya"] or "1", row["bld"] or "KPZ BLD", ""
                        ))
                    if len(cells) >= 5 and norm_time(cells[2]):
                        to_kepez.append(make_trip(
                            [norm_time(cells[2]), norm_time(cells[3]), norm_time(cells[4])],
                            row["dosya"] or "1", row["bld"] or "KPZ BLD", ""
                        ))
                routes.append({
                    "code": "ÇT2",
                    "name": "ÇT-2 144 TOKİ",
                    "color": ROUTE_COLORS["ÇT2"],
                    "routeSummary": "Kepez 144 TOKİ ↔ Terzioğlu Kampüs",
                    "routePaths": ["144 TOKİ - KEPEZ ATATÜRK CADDESİ - ARAŞTIRMA HASTANESİ - KAMPÜS - DEVLET HASTANESİ - KALE CENTER"],
                    "notes": [],
                    "directions": [
                        {
                            "title": "Kepez 144 TOKİ Kalkış → Hüseyin Elbi Varış",
                            "shortTitle": "→ Kampüs",
                            "columns": ["144 TOKİ Kalkış", "Hüseyin Elbi Varış"],
                            "trips": to_campus,
                        },
                        {
                            "title": "Hüseyin Elbi Kalkış → 144 TOKİ Varış",
                            "shortTitle": "→ 144 TOKİ",
                            "columns": ["Hüseyin Elbi Kalkış", "Adliye", "144 TOKİ Varış"],
                            "trips": to_kepez,
                        },
                    ],
                })

    with open(pdf_path, "rb") as fh:
        pdf_hash = hashlib.sha256(fh.read()).hexdigest()[:16]

    return {
        "title": "Cuma Günü Sefer Saatleri" if is_friday else (
            "Hafta İçi Sefer Saatleri" if is_weekday else "Hafta Sonu Sefer Saatleri"
        ),
        "period": period,
        "sourceUrl": source_url,
        "pdfHash": pdf_hash,
        "routes": routes,
    }


def parse_friday_pdfs(pdf_pairs):
    """Birden fazla Cuma PDF'ini (Ç4 Cuma + Kepez Cuma vb.) tek Cuma sekmesinde birleştirir."""
    merged_routes = []
    seen_codes = set()
    hasher = hashlib.sha256()
    periods = []
    urls = []

    for pdf_path, src_url in pdf_pairs:
        res = parse_pdf(pdf_path, is_weekday=True, source_url=src_url, is_friday=True)
        hasher.update(res["pdfHash"].encode("utf-8"))
        urls.append(src_url)
        if res["period"] and res["period"] not in periods:
            periods.append(res["period"])
        for r in res["routes"]:
            if r["code"] in seen_codes:
                continue
            seen_codes.add(r["code"])
            merged_routes.append(r)

    period_label = periods[0] if periods else f"Güz Dönemi • {datetime.date.today().year}"
    return {
        "title": "Cuma Günü Sefer Saatleri",
        "period": f"Cuma Özel • {period_label}",
        "sourceUrl": urls[0] if urls else MUNICIPALITY_URL,
        "pdfHash": hasher.hexdigest()[:16],
        "routes": merged_routes,
    }


def fetch_municipality_content():
    """Belediyenin hatlar-otobus-saatleri içerik HTML'ini WP REST API (veya fallback HTML) ile çeker."""
    last_err = None
    for attempt in range(1, 4):
        try:
            req = urllib.request.Request(MUNICIPALITY_WP_API, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=35) as resp:
                data = json.loads(resp.read().decode("utf-8", "ignore"))
            if isinstance(data, list) and data and data[0].get("content", {}).get("rendered"):
                return data[0]["content"]["rendered"]
        except Exception as exc:
            last_err = exc
            print(f"WP API okuma deneme {attempt}/3 başarısız: {exc}", flush=True)

        try:
            req = urllib.request.Request(MUNICIPALITY_URL, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=45) as resp:
                return resp.read().decode("utf-8", "ignore")
        except Exception as exc:
            last_err = exc
            print(f"HTML okuma deneme {attempt}/3 başarısız: {exc}", flush=True)
            if attempt < 3:
                time.sleep(3)
    raise last_err


def _clean_html_text(raw_html):
    txt = re.sub(r"<br\s*/?>", " ", raw_html, flags=re.I)
    txt = re.sub(r"<[^>]+>", " ", txt)
    txt = html_mod.unescape(txt).replace("\xa0", " ")
    txt = " ".join(txt.split())
    # Tipografi düzeltmeleri: "14:45 'te" -> "14:45'te", "Sokağı,Mehmetçik" -> "Sokağı, Mehmetçik"
    txt = re.sub(r"\s+([‘’'])\s*(te|ta|de|da|ten|tan|den|dan|ye|ya|e|a|i|ı|u|ü|nin|nın|nun|nün)\b", r"'\2", txt, flags=re.I)
    txt = re.sub(r",(?=[A-Za-zÇĞİÖŞÜçğıöşü])", ", ", txt)
    txt = txt.replace("‘", "'").replace("’", "'")
    return txt.strip()


def extract_site_announcements(content_html):
    """
    hatlar-otobus-saatleri sayfasındaki büyük başlık / kırmızı uyarı duyurularını
    (PDF linkleri ve sabit alt bilgi hariç) temiz paragraflar halinde çıkarır.
    """
    # PDF linklerinin başladığı ilk konumu bul (duyurular PDF linklerinin üstünde yer alır)
    first_pdf = re.search(r"<a[^>]+href=[\"'][^\"']+\.pdf[\"']", content_html, re.I)
    region_html = content_html[: first_pdf.start()] if first_pdf else content_html

    skip_phrases = (
        "GÜNCEL SEFER SAATLERİ AŞAĞIDA",
        "OTOBÜSÜM NEREDE",
        "M.KENTKART.COM",
        "KENT KART UYGULAMASI İÇİN SEFER SAATLERİ DÜZENLEMESİ",
        "LÜTFEN TOPLU TAŞIMA SEFER SAATLERİNİ",
        "TOPLU TAŞIMA SEFER SAATLERİNDE İLK KALKIŞ",
        "BİLGİ İÇİN:",
    )

    blocks = []
    for m in re.finditer(r"<(h1|h2|h3|p)\b([^>]*)>(.*?)</\1>", region_html, re.I | re.S):
        tag = m.group(1).lower()
        inner = m.group(3)
        if ".pdf" in inner.lower():
            continue
        txt = _clean_html_text(inner)
        if not txt:
            blocks.append(None)  # boş ayraç
            continue
        u = norm_tr_upper(txt)
        if any(p in u for p in skip_phrases):
            blocks.append(None)
            continue
        is_red = bool(re.search(r"color\s*:\s*(?:#ff0000|#f00|red)", m.group(2) + " " + inner, re.I))
        blocks.append({"tag": tag, "text": txt, "red": is_red})

    # Ardışık ilgili blokları tek duyuru kartında grupla
    groups = []
    cur = None
    for blk in blocks:
        if blk is None:
            if cur:
                groups.append(cur)
                cur = None
            continue
        if cur is None:
            cur = {"tag": blk["tag"], "red": blk["red"], "lines": [blk["text"]]}
        elif cur["tag"] == blk["tag"] and cur["red"] == blk["red"]:
            cur["lines"].append(blk["text"])
        else:
            groups.append(cur)
            cur = {"tag": blk["tag"], "red": blk["red"], "lines": [blk["text"]]}
    if cur:
        groups.append(cur)

    announcements = []
    seen_texts = set()
    for g in groups:
        # Cümle ortasından bölünmüş başlık satırlarını tek boşlukla, tam cümleleri yeni satırla birleştir
        merged_parts = []
        for line in g["lines"]:
            if not merged_parts:
                merged_parts.append(line)
            else:
                prev = merged_parts[-1]
                ends_sentence = prev.endswith((".", "!", "?", ":"))
                starts_lower = bool(line) and line[0].islower()
                if not ends_sentence or starts_lower:
                    merged_parts[-1] = f"{prev} {line}"
                else:
                    merged_parts.append(line)

        full_text = "\n\n".join(merged_parts).strip()
        if len(full_text) < 15 or full_text in seen_texts:
            continue
        seen_texts.add(full_text)

        fu = norm_tr_upper(full_text)
        is_urgent = g["red"] or any(
            k in fu for k in ("KAPALI", "HİZMET VEREMEYECEK", "TATBİKAT", "GÜZERGÂH", "GÜZERGAH", "ÖNEMLE RİCA")
        )
        announcements.append({
            "id": hashlib.sha256(full_text.encode("utf-8")).hexdigest()[:12],
            "text": full_text,
            "urgent": is_urgent,
            "sourceUrl": MUNICIPALITY_URL,
        })

    return announcements


def discover_municipality_data():
    content_html = fetch_municipality_content()

    weekday_urls = []
    weekend_urls = []
    friday_urls = []
    for m in re.finditer(r"<a[^>]+href=[\"']([^\"']+\.pdf)[\"'][^>]*>(.*?)</a>", content_html, re.I | re.S):
        href = urllib.parse.urljoin(MUNICIPALITY_URL, m.group(1).strip())
        label = norm_tr_upper(" ".join(re.sub(r"<[^>]+>", " ", m.group(2)).split()))
        if "CUMA" in label:
            if href not in friday_urls:
                friday_urls.append(href)
            continue
        if "HAFTA İÇİ" in label or "HAFTA ICI" in label:
            if href not in weekday_urls:
                weekday_urls.append(href)
        elif "HAFTA SONU" in label:
            if href not in weekend_urls:
                weekend_urls.append(href)

    if not weekday_urls or not weekend_urls:
        raise RuntimeError(f"PDF linkleri bulunamadı: weekday={weekday_urls}, weekend={weekend_urls}")

    weekday_url = weekday_urls[-1]
    prev_weekday_url = weekday_urls[-2] if len(weekday_urls) >= 2 else None
    weekend_url = weekend_urls[-1]
    prev_weekend_url = weekend_urls[-2] if len(weekend_urls) >= 2 else None
    announcements = extract_site_announcements(content_html)
    return weekday_url, prev_weekday_url, friday_urls, weekend_url, prev_weekend_url, announcements


def _clock_to_mins(t):
    if not t or not TIME_RE.fullmatch(t):
        return None
    h, m = map(int, t.split(":"))
    if h < 5:
        h += 24
    return h * 60 + m


def _first_time_and_col(trip):
    for idx, t in enumerate(trip.get("times") or []):
        if t and TIME_RE.fullmatch(t):
            return t, idx
    return "", 0


def _clean_stop_label(col_name):
    s = (col_name or "").strip()
    for suf in (" Kalkış", " KALKIŞ", " Varış", " VARIŞ", " Hareket", " HAREKET"):
        if s.endswith(suf):
            s = s[: -len(suf)].strip()
    return s


def _diff_direction(old_dir, new_dir):
    old_cols = old_dir.get("columns") or []
    new_cols = new_dir.get("columns") or []
    old_trips = old_dir.get("trips") or []
    new_trips = new_dir.get("trips") or []

    def dep_prefix(cols, col_idx):
        if 0 <= col_idx < len(cols):
            lbl = _clean_stop_label(cols[col_idx])
            if lbl:
                return f"{lbl} kalkışlı "
        if cols:
            lbl = _clean_stop_label(cols[0])
            if lbl:
                return f"{lbl} kalkışlı "
        return ""

    used_old = set()
    used_new = set()

    # 1) Birebir aynı seferleri eşleştir
    for ni, nt in enumerate(new_trips):
        for oi, ot in enumerate(old_trips):
            if oi in used_old:
                continue
            if ot.get("times") == nt.get("times") and (ot.get("note") or "") == (nt.get("note") or ""):
                used_old.add(oi)
                used_new.add(ni)
                break

    changes = []

    # 2) Kalkış saati aynı kalıp kalkış durağı / ara-varış saati / notu değişenler
    for ni, nt in enumerate(new_trips):
        if ni in used_new:
            continue
        nft, n_col = _first_time_and_col(nt)
        if not nft:
            continue
        for oi, ot in enumerate(old_trips):
            if oi in used_old:
                continue
            oft, o_col = _first_time_and_col(ot)
            if oft == nft:
                used_old.add(oi)
                used_new.add(ni)
                o_stop = _clean_stop_label(old_cols[o_col]) if o_col < len(old_cols) else ""
                n_stop = _clean_stop_label(new_cols[n_col]) if n_col < len(new_cols) else ""
                if o_stop and n_stop and o_stop != n_stop:
                    changes.append((
                        _clock_to_mins(nft) or 9999,
                        f"{nft} seferi {o_stop} yerine {n_stop} kalkışlı yapılmıştır."
                    ))
                else:
                    col_diffs = []
                    for ci in range(min(len(ot["times"]), len(nt["times"]), len(new_cols))):
                        if ot["times"][ci] != nt["times"][ci]:
                            cname = _clean_stop_label(new_cols[ci])
                            ov = ot["times"][ci] or "—"
                            nv = nt["times"][ci] or "—"
                            col_diffs.append(f"{cname} {ov} → {nv}")
                    pref = dep_prefix(new_cols, n_col)
                    if col_diffs:
                        changes.append((
                            _clock_to_mins(nft) or 9999,
                            f"{pref}{nft} seferinde ara/varış saati güncellenmiştir ({', '.join(col_diffs)})."
                        ))
                    elif (ot.get("note") or "") != (nt.get("note") or ""):
                        onote = (ot.get("note") or "").strip()
                        nnote = (nt.get("note") or "").strip()
                        if nnote:
                            changes.append((_clock_to_mins(nft) or 9999, f"{pref}{nft} seferi '{nnote}' olarak güncellenmiştir."))
                        elif onote:
                            changes.append((_clock_to_mins(nft) or 9999, f"{pref}{nft} seferindeki '{onote}' notu kaldırılmıştır."))
                break

    rem_old = [(oi, old_trips[oi]) for oi in range(len(old_trips)) if oi not in used_old]
    rem_new = [(ni, new_trips[ni]) for ni in range(len(new_trips)) if ni not in used_new]

    # 3) Saati kaydırılan seferleri (örn. 17:20 -> 17:35) en yakın zaman + aynı dosya önceliğiyle eşleştir
    candidates = []
    for oi, ot in rem_old:
        oft, _ = _first_time_and_col(ot)
        om = _clock_to_mins(oft)
        if om is None:
            continue
        for ni, nt in rem_new:
            nft, _ = _first_time_and_col(nt)
            nm = _clock_to_mins(nft)
            if nm is None:
                continue
            delta = abs(nm - om)
            same_dosya = bool(ot.get("dosya") and ot.get("dosya") == nt.get("dosya"))
            max_d = 45 if same_dosya else 25
            if 0 < delta <= max_d:
                score = delta - (10 if same_dosya else 0)
                candidates.append((score, delta, oi, ni))
    candidates.sort()

    paired_old = set()
    paired_new = set()
    for _, _, oi, ni in candidates:
        if oi in paired_old or ni in paired_new:
            continue
        paired_old.add(oi)
        paired_new.add(ni)
        oft, _ = _first_time_and_col(old_trips[oi])
        nft, n_col = _first_time_and_col(new_trips[ni])
        pref = dep_prefix(new_cols, n_col)
        changes.append((_clock_to_mins(oft) or 9999, f"{pref}{oft} seferi {nft} yapılmıştır."))

    # 4) Kaldırılan ve yeni eklenen seferler
    removed_by_pref = {}
    for oi, ot in rem_old:
        if oi in paired_old:
            continue
        oft, o_col = _first_time_and_col(ot)
        if oft:
            removed_by_pref.setdefault(dep_prefix(old_cols, o_col), []).append(oft)

    for pref, times_list in removed_by_pref.items():
        if len(times_list) <= 3:
            for t in times_list:
                changes.append((_clock_to_mins(t) or 9999, f"{pref}{t} seferi kaldırılmıştır."))
        else:
            head = ", ".join(times_list[:6]) + ("..." if len(times_list) > 6 else "")
            changes.append((_clock_to_mins(times_list[0]) or 9999, f"{pref}{head} ({len(times_list)} sefer) kaldırılmıştır."))

    added_by_pref = {}
    for ni, nt in rem_new:
        if ni in paired_new:
            continue
        nft, n_col = _first_time_and_col(nt)
        if nft:
            added_by_pref.setdefault(dep_prefix(new_cols, n_col), []).append(nft)

    for pref, times_list in added_by_pref.items():
        if len(times_list) <= 3:
            for t in times_list:
                changes.append((_clock_to_mins(t) or 9999, f"{pref}{t} seferi eklenmiştir."))
        else:
            head = ", ".join(times_list[:6]) + ("..." if len(times_list) > 6 else "")
            changes.append((_clock_to_mins(times_list[0]) or 9999, f"{pref}{head} ({len(times_list)} sefer) eklenmiştir."))

    changes.sort(key=lambda x: x[0])
    return [c[1] for c in changes]


def compute_section_changes(old_sec, new_sec, day_key, day_label, detected_at):
    """İki tarife bölümü arasındaki sefer saat değişikliklerini insan okunur cümlelere çevirir."""
    if not old_sec or not new_sec:
        return None
    old_hash = old_sec.get("pdfHash") or ""
    new_hash = new_sec.get("pdfHash") or ""
    if old_hash and new_hash and old_hash == new_hash:
        return None

    old_map = {r["code"]: r for r in old_sec.get("routes") or []}
    new_map = {r["code"]: r for r in new_sec.get("routes") or []}

    route_changes = []
    for code, nr in new_map.items():
        or_ = old_map.get(code)
        if not or_:
            route_changes.append({
                "code": code,
                "name": nr["name"],
                "color": nr.get("color", ROUTE_COLORS.get(code, "#2563EB")),
                "items": [f"{nr['name']} hattı {day_label} tarifesine eklenmiştir."],
            })
            continue
        items = []
        for di, nd in enumerate(nr.get("directions") or []):
            od = (or_.get("directions") or [])[di] if di < len(or_.get("directions") or []) else None
            if not od:
                items.append(f"{nd['title']} yönü eklenmiştir.")
            else:
                items.extend(_diff_direction(od, nd))
        if items:
            route_changes.append({
                "code": code,
                "name": nr["name"],
                "color": nr.get("color", ROUTE_COLORS.get(code, "#2563EB")),
                "items": items,
            })

    for code, or_ in old_map.items():
        if code not in new_map:
            route_changes.append({
                "code": code,
                "name": or_["name"],
                "color": or_.get("color", ROUTE_COLORS.get(code, "#2563EB")),
                "items": [f"{or_['name']} hattı {day_label} tarifesinden kaldırılmıştır."],
            })

    if not route_changes:
        return None

    return {
        "id": f"{day_key}:{old_hash}->{new_hash}",
        "detectedAt": detected_at,
        "dayType": day_key,
        "dayLabel": day_label,
        "fromPeriod": old_sec.get("period", ""),
        "toPeriod": new_sec.get("period", ""),
        "routes": route_changes,
    }


def download_file(url, dest_path):
    last_err = None
    for attempt in range(1, 4):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=120) as resp, open(dest_path, "wb") as out:
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    out.write(chunk)
            return
        except Exception as exc:
            last_err = exc
            print(f"İndirme deneme {attempt}/3 başarısız ({url}): {exc}", flush=True)
            if attempt < 3:
                time.sleep(3)
    raise last_err


def validate_database(db):
    errors = []
    if len(db["weekday"]["routes"]) < 10:
        errors.append(f"Hafta içi hat sayısı beklenenden az: {len(db['weekday']['routes'])}")
    if len(db["weekend"]["routes"]) < 8:
        errors.append(f"Hafta sonu hat sayısı beklenenden az: {len(db['weekend']['routes'])}")
    if len(db.get("friday", {}).get("routes", [])) < 2:
        errors.append(f"Cuma hat sayısı beklenenden az: {len(db.get('friday', {}).get('routes', []))}")

    for sec_key in ("weekday", "friday", "weekend"):
        seen_codes = set()
        for r in db[sec_key]["routes"]:
            if r["code"] in seen_codes:
                errors.append(f"{sec_key}/{r['code']}: tekrarlayan hat kodu")
            seen_codes.add(r["code"])
            if not r["directions"]:
                errors.append(f"{sec_key}/{r['code']}: yön yok")
            for d in r["directions"]:
                if not d["trips"]:
                    errors.append(f"{sec_key}/{r['code']}/{d['shortTitle']}: sefer yok")
                for idx, tr in enumerate(d["trips"]):
                    if len(tr["times"]) != len(d["columns"]):
                        errors.append(
                            f"{sec_key}/{r['code']}/{d['shortTitle']} trip #{idx}: "
                            f"sütun={len(d['columns'])}, saat={len(tr['times'])}"
                        )
    if errors:
        raise ValueError("Doğrulama hataları:\n  " + "\n  ".join(errors[:20]))


def strip_timestamp(obj):
    copy = dict(obj)
    copy.pop("generatedAt", None)
    return copy


def main():
    parser = argparse.ArgumentParser(description="Çanakkale Belediyesi PDF sefer saatleri güncelleyici")
    parser.add_argument("--local-weekday", help="Yerel hafta içi PDF yolu (test için)")
    parser.add_argument("--local-prev-weekday", help="Karşılaştırma için önceki yerel hafta içi PDF yolu")
    parser.add_argument("--local-friday", nargs="*", help="Yerel Cuma PDF yolları (test için)")
    parser.add_argument("--local-weekend", help="Yerel hafta sonu PDF yolu (test için)")
    parser.add_argument(
        "--weekday-url",
        default="https://ulasim.canakkale.bel.tr/wp-content/uploads/2018/02/3-ARALIK-7.pdf",
    )
    parser.add_argument(
        "--prev-weekday-url",
        default="https://ulasim.canakkale.bel.tr/wp-content/uploads/2018/02/1-ARALIK.pdf",
    )
    parser.add_argument(
        "--friday-urls",
        nargs="*",
        default=[
            "https://ulasim.canakkale.bel.tr/wp-content/uploads/2018/02/C4-HATTI-CUMA-SEFERLERI.pdf",
            "https://ulasim.canakkale.bel.tr/wp-content/uploads/2018/02/CUMA-SAATLERI-1.pdf",
        ],
    )
    parser.add_argument(
        "--weekend-url",
        default="https://ulasim.canakkale.bel.tr/wp-content/uploads/2018/02/28-KASIM-5.pdf",
    )
    parser.add_argument(
        "--out",
        nargs="+",
        default=[
            os.path.join("app", "src", "main", "assets", "timetables.json"),
            os.path.join("data", "timetables.json"),
        ],
        help="Yazılacak JSON hedef yolları",
    )
    args = parser.parse_args()

    # Önceki timetables.json varsa oku (hem geçmiş değişiklikleri korumak hem yeni PDF ile kıyaslamak için)
    existing = None
    primary_out = args.out[0]
    for candidate in args.out:
        if os.path.exists(candidate):
            try:
                with open(candidate, "r", encoding="utf-8") as f:
                    existing = json.load(f)
                break
            except Exception:
                pass

    now_iso = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=3))).isoformat(timespec="seconds")
    announcements = []
    prev_wd_sec = None
    prev_we_sec = None

    with tempfile.TemporaryDirectory() as tmp:
        if args.local_weekday and args.local_weekend:
            wd_path, we_path = args.local_weekday, args.local_weekend
            wd_url, we_url = args.weekday_url, args.weekend_url
            local_fris = args.local_friday or []
            fri_pairs = [
                (p, args.friday_urls[i] if i < len(args.friday_urls) else p)
                for i, p in enumerate(local_fris)
            ]
            if args.local_prev_weekday and os.path.exists(args.local_prev_weekday):
                prev_wd_sec = parse_pdf(args.local_prev_weekday, is_weekday=True, source_url=args.prev_weekday_url)
            if existing:
                announcements = existing.get("announcements") or []
        else:
            wd_url, prev_wd_url, fri_urls, we_url, prev_we_url, announcements = discover_municipality_data()
            print(f"Bulunan Hafta İçi PDF : {wd_url}", flush=True)
            if prev_wd_url:
                print(f"Önceki Hafta İçi PDF  : {prev_wd_url}", flush=True)
            print(f"Bulunan Cuma PDF'leri : {fri_urls}", flush=True)
            print(f"Bulunan Hafta Sonu PDF: {we_url}", flush=True)
            print(f"Bulunan Ulaşım Duyurusu: {len(announcements)} adet", flush=True)

            wd_path = os.path.join(tmp, "hafta_ici.pdf")
            we_path = os.path.join(tmp, "hafta_sonu.pdf")
            download_file(wd_url, wd_path)
            print("Hafta içi PDF indirildi.", flush=True)

            fri_pairs = []
            for idx, furl in enumerate(fri_urls):
                fpath = os.path.join(tmp, f"cuma_{idx}.pdf")
                download_file(furl, fpath)
                fri_pairs.append((fpath, furl))
                print(f"Cuma PDF #{idx + 1} indirildi.", flush=True)

            download_file(we_url, we_path)
            print("Hafta sonu PDF indirildi.", flush=True)

            new_wd_preview_hash = hashlib.sha256(open(wd_path, "rb").read()).hexdigest()[:16]
            existing_changes_ids = {c.get("id", "") for c in (existing.get("scheduleChanges") or [])} if existing else set()
            has_diff_for_new_wd = any(cid.endswith(f"->{new_wd_preview_hash}") and cid.startswith("weekday:") for cid in existing_changes_ids)
            if prev_wd_url and not has_diff_for_new_wd and (
                not existing or (existing.get("weekday") or {}).get("pdfHash") == new_wd_preview_hash
            ):
                try:
                    prev_wd_path = os.path.join(tmp, "prev_hafta_ici.pdf")
                    download_file(prev_wd_url, prev_wd_path)
                    prev_wd_sec = parse_pdf(prev_wd_path, is_weekday=True, source_url=prev_wd_url)
                    print("Önceki hafta içi PDF karşılaştırma için indirildi.", flush=True)
                except Exception as exc:
                    print(f"Önceki hafta içi PDF kıyaslaması atlandı: {exc}", flush=True)

            new_we_preview_hash = hashlib.sha256(open(we_path, "rb").read()).hexdigest()[:16]
            has_diff_for_new_we = any(cid.endswith(f"->{new_we_preview_hash}") and cid.startswith("weekend:") for cid in existing_changes_ids)
            if prev_we_url and not has_diff_for_new_we and (
                not existing or (existing.get("weekend") or {}).get("pdfHash") == new_we_preview_hash
            ):
                try:
                    prev_we_path = os.path.join(tmp, "prev_hafta_sonu.pdf")
                    download_file(prev_we_url, prev_we_path)
                    prev_we_sec = parse_pdf(prev_we_path, is_weekday=False, source_url=prev_we_url)
                    print("Önceki hafta sonu PDF karşılaştırma için indirildi.", flush=True)
                except Exception as exc:
                    print(f"Önceki hafta sonu PDF kıyaslaması atlandı: {exc}", flush=True)

        new_weekday = parse_pdf(wd_path, is_weekday=True, source_url=wd_url)
        new_friday = parse_friday_pdfs(fri_pairs)
        new_weekend = parse_pdf(we_path, is_weekday=False, source_url=we_url)

        # Sefer saati değişiklik geçmişini güncelle
        schedule_changes = list((existing.get("scheduleChanges") or []) if existing else [])
        seen_batch_ids = {c.get("id") for c in schedule_changes}

        comparisons = [
            ("weekday", "Hafta İçi", prev_wd_sec or (existing.get("weekday") if existing else None), new_weekday),
            ("friday", "Cuma", existing.get("friday") if existing else None, new_friday),
            ("weekend", "Hafta Sonu", prev_we_sec or (existing.get("weekend") if existing else None), new_weekend),
        ]
        new_batches = []
        for day_key, day_label, old_sec, new_sec in comparisons:
            batch = compute_section_changes(old_sec, new_sec, day_key, day_label, now_iso)
            if batch and batch["id"] not in seen_batch_ids:
                seen_batch_ids.add(batch["id"])
                new_batches.append(batch)
                print(
                    f"Sefer değişikliği tespit edildi ({day_label}): "
                    f"{batch['fromPeriod']} -> {batch['toPeriod']} ({len(batch['routes'])} hat)",
                    flush=True,
                )

        if new_batches:
            schedule_changes = (new_batches + schedule_changes)[:15]

        output = {
            "schemaVersion": 4,
            "generatedAt": now_iso,
            "weekday": new_weekday,
            "friday": new_friday,
            "weekend": new_weekend,
            "scheduleChanges": schedule_changes,
            "announcements": announcements,
        }

    validate_database(output)

    # Eğer içerik değişmemişse boş commit atmamak için generatedAt'i koru
    if existing is not None:
        try:
            if strip_timestamp(existing) == strip_timestamp(output):
                print("Değişiklik yok — mevcut timetables.json zaten güncel.")
                for target in args.out:
                    if not os.path.exists(target):
                        os.makedirs(os.path.dirname(target), exist_ok=True)
                        with open(target, "w", encoding="utf-8") as wf:
                            json.dump(existing, wf, ensure_ascii=False, indent=2)
                return
        except Exception:
            pass

    for target in args.out:
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w", encoding="utf-8") as f:
            json.dump(output, f, ensure_ascii=False, indent=2)
        print(f"Yazıldı: {target}")

    for sec_key in ("weekday", "friday", "weekend"):
        sec = output[sec_key]
        print(f"\n=== {sec['title']} ({len(sec['routes'])} hat • {sec['period']}) ===")
        for r in sec["routes"]:
            bld_cnt = sum(1 for d in r["directions"] for tr in d["trips"] if tr["bld"])
            tot_cnt = sum(len(d["trips"]) for d in r["directions"])
            print(f"  {r['code']:6s} | {r['name']:26s} | {tot_cnt:3d} sefer (BLD: {bld_cnt:3d}) | not: {len(r['notes'])}")

    print(f"\n=== Sefer Saati Değişiklikleri: {len(output['scheduleChanges'])} kayıt ===")
    for b in output["scheduleChanges"]:
        print(f"  [{b['dayLabel']}] {b['fromPeriod']} -> {b['toPeriod']}: {[r['code'] for r in b['routes']]}")

    print(f"\n=== Ulaşım Duyuruları: {len(output['announcements'])} kayıt ===")
    for a in output["announcements"]:
        print(f"  [urgent={a['urgent']}] {a['text'][:120]}")


if __name__ == "__main__":
    main()
