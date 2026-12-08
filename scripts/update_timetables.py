#!/usr/bin/env python3
"""
Çanakkale Belediyesi (ulasim.canakkale.bel.tr) yeni Next.js web sitesi üzerinden
Hafta İçi, Cuma ve Hafta Sonu otobüs sefer saatleri, hat notları ve duyuruları
otomatik güncelleyici.

- https://ulasim.canakkale.bel.tr/hatlar sayfasındaki tüm hatları otomatik keşfeder.
- Her hattın /hatlar/{slug} sayfasındaki Next.js RSC (self.__next_f) yapısal
  "Tüm durakların saat tablosu" verisinden (SeferTablosu: tablolar/tipler/renk)
  gün tipi, yön, durak sütunları, saatler, dosya no, BLD / KPZ BLD ve sefer
  notlarını sıfır dış bağımlılıkla (yalnızca Python standart kütüphanesi) çıkarır.
- Ana sayfadaki "Güncel hat uyarıları" ile /duyurular sayfasındaki şehir içi
  ulaşım duyurularını alır, önceki timetables.json ile kıyaslayarak insan okunur
  sefer saati değişiklik geçmişi (scheduleChanges) üretir.
- Çıktıyı hem Android gömülü asset'ine (app/src/main/assets/timetables.json)
  hem de GitHub Raw otomatik güncelleme dosyasına (data/timetables.json) yazar.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import gzip
import hashlib
import html as html_mod
import http.client
import json
import os
import re
import ssl
import sys
import threading
import time
import urllib.parse
import urllib.request
from typing import Any

BASE_URL = "https://ulasim.canakkale.bel.tr"
HATLAR_URL = f"{BASE_URL}/hatlar"
DUYURULAR_URL = f"{BASE_URL}/duyurular"
USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 CanakkaleNext-TimetableUpdater/3.0"
)

TRT = datetime.timezone(datetime.timedelta(hours=3))
TIME_RE = re.compile(r"\b(\d{1,2})[:.](\d{2})\b")

# Yeni sitedeki slug -> ÇanakkaleNext / Kentkart kanonik hat kodu eşlemesi.
# Böylece canlı harita, geçmiş sefer dosya eşleştirme ve arama %100 uyumlu kalır.
# Belediye yeni bir hat eklerse listede olmasa bile kendi koduyla otomatik eklenir.
SLUG_TO_CANONICAL_CODE: dict[str, str] = {
    "ogr1": "OGR1",
    "ogr2": "OGR2",
    "c1": "Ç1",
    "c3": "Ç3",
    "c3-ekspres": "Ç3EKS",
    "c4-ekspres": "Ç4",
    "c4": "Ç4",
    "c5": "Ç5",
    "c7": "Ç7",
    "c8": "Ç8",
    "c9": "Ç9",
    "c10": "Ç10",
    "c960": "960",
    "ct3": "ÇT3",
    "ct3-ekspres": "ÇT3E",
    "c11k": "11K",
    "c11k-ekspres": "11K-E",
    "c11g": "11G",
    "c11c": "11Ç",
    "ct1": "ÇT1",
    "ct2": "ÇT2",
}

# Uygulama içi yüksek kontrastlı hat renkleri (bilinmeyen yeni hatlarda sitenin rengi kullanılır)
ROUTE_COLORS: dict[str, str] = {
    "OGR1": "#7D0000",
    "OGR2": "#730000",
    "Ç1": "#1C1781",
    "Ç3": "#CD0B1C",
    "Ç3EKS": "#EF4444",
    "Ç4": "#DF4F37",
    "Ç5": "#156207",
    "Ç7": "#CA8A04",
    "Ç8": "#D99B00",
    "Ç8EKS": "#D99B00",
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

# Sitedeki gun kodları -> timetables.json bölüm anahtarı
GUN_TO_SECTION: dict[str, str] = {
    "hafta_ici": "weekday",
    "cuma": "friday",
    "hafta_sonu": "weekend",
}

SECTION_TITLES: dict[str, str] = {
    "weekday": "Hafta İçi Sefer Saatleri",
    "friday": "Cuma Günü Sefer Saatleri",
    "weekend": "Hafta Sonu Sefer Saatleri",
}


# =============================================================================
# Metin & Saat Yardımcıları
# =============================================================================

def clean(val: Any) -> str:
    if val is None:
        return ""
    s = html_mod.unescape(str(val)).replace("\xa0", " ").replace("\r", " ").replace("\n", " ")
    return " ".join(s.split()).strip()


def norm_tr_upper(text: str) -> str:
    return (text or "").replace("i", "İ").replace("ı", "I").upper()


def norm_tr_key(text: str) -> str:
    tr_map = str.maketrans({
        "ç": "C", "Ç": "C",
        "ğ": "G", "Ğ": "G",
        "ı": "I", "İ": "I", "i": "I",
        "ö": "O", "Ö": "O",
        "ş": "S", "Ş": "S",
        "ü": "U", "Ü": "U",
    })
    return re.sub(r"[^A-Z0-9]", "", (text or "").translate(tr_map).upper())


def norm_time(raw: Any) -> str:
    if raw is None:
        return ""
    s = clean(raw)
    if not s or s in ("—", "-", "–", "·"):
        return ""
    m = TIME_RE.search(s)
    if not m:
        return ""
    hh, mm = int(m.group(1)), int(m.group(2))
    if not (0 <= hh <= 23 and 0 <= mm <= 59):
        return ""
    return f"{hh:02d}:{mm:02d}"


def strip_html_tags(raw_html: str) -> str:
    txt = re.sub(r"<br\s*/?>", " ", raw_html, flags=re.IGNORECASE)
    txt = re.sub(r"<[^>]+>", " ", txt)
    txt = html_mod.unescape(txt).replace("\xa0", " ")
    txt = " ".join(txt.split())
    txt = re.sub(
        r"\s+([‘’'])\s*(te|ta|de|da|ten|tan|den|dan|ye|ya|e|a|i|ı|u|ü|nin|nın|nun|nün)\b",
        r"'\2",
        txt,
        flags=re.IGNORECASE,
    )
    txt = re.sub(r",(?=[A-Za-zÇĞİÖŞÜçğıöşü])", ", ", txt)
    txt = txt.replace("‘", "'").replace("’", "'")
    return txt.strip()


def clean_column_label(raw: str) -> str:
    s = clean(raw)
    if not s:
        return ""
    # Küçük harfle başlayan tekil durak adlarını düzelt (örn. "iskele" -> "İskele")
    if s.lower() == "iskele":
        return "İskele"
    s = re.sub(r"\bToki\b", "TOKİ", s)
    s = re.sub(r"\bM\.A\.E\s+Devlet", "M.A.E. Devlet", s)
    # Kısa, okunaklı tablo başlığı için gereksiz uzunlukları sadeleştirme (kalkış/varış rolünü koru)
    return s


def shorten_stop_for_tab(stop_label: str) -> str:
    s = clean(stop_label)
    for suf in (
        " Kalkış", " KALKIŞ", " Varış", " VARIŞ", " Hareket", " HAREKET",
        " Durağı", " DURAĞI", " İstasyonu", " İSTASYONU",
    ):
        if s.lower().endswith(suf.lower()):
            s = s[: -len(suf)].strip()
    replacements = [
        ("Hüseyin Elbi Yurdu", "Hüseyin Elbi"),
        ("Hüseyin Elbi Yurt", "Hüseyin Elbi"),
        ("Bahriye Üçok Caddesi", "Bahriye Üçok"),
        ("M.A.E. Devlet Hastanesi", "Devlet Hst."),
        ("M.A.E Devlet Hastanesi", "Devlet Hst."),
        ("Devlet Hastanesi", "Devlet Hst."),
        ("Araştırma Hastanesi", "Araştırma Hst."),
        ("Eski Hastane", "Eski Hst."),
        ("Dardanos Yerleşke", "Dardanos"),
        ("Kepez 144 TOKİ", "144 TOKİ"),
        ("Park-17 Evleri", "Park 17"),
        ("Park 17 Evleri", "Park 17"),
        ("Nusrat Yurdu", "Nusrat Yurdu"),
    ]
    for old, new in replacements:
        if s.lower() == old.lower():
            return new
    return s


def clean_stop_base(col_name: str) -> str:
    s = clean(col_name)
    for suf in (" Kalkış", " KALKIŞ", " Varış", " VARIŞ", " Hareket", " HAREKET"):
        if s.lower().endswith(suf.lower()):
            s = s[: -len(suf)].strip()
    return s


# =============================================================================
# HTTP İstemcisi (Standart Kütüphane, Keep-Alive + Gzip + Yeniden Denemeli)
# =============================================================================

_THREAD_LOCAL = threading.local()
_SSL_CTX = ssl.create_default_context()


def _get_host_conn(scheme: str, host: str, port: int | None, timeout: int) -> http.client.HTTPConnection:
    conns: dict[tuple[str, str, int | None], http.client.HTTPConnection] = getattr(_THREAD_LOCAL, "conns", None)
    if conns is None:
        conns = {}
        _THREAD_LOCAL.conns = conns
    key = (scheme, host, port)
    conn = conns.get(key)
    if conn is None:
        if scheme == "https":
            conn = http.client.HTTPSConnection(host, port or 443, timeout=timeout, context=_SSL_CTX)
        else:
            conn = http.client.HTTPConnection(host, port or 80, timeout=timeout)
        conns[key] = conn
    return conn


def _drop_host_conn(scheme: str, host: str, port: int | None) -> None:
    conns = getattr(_THREAD_LOCAL, "conns", None)
    if not conns:
        return
    conn = conns.pop((scheme, host, port), None)
    if conn is not None:
        try:
            conn.close()
        except Exception:
            pass


def fetch_text(url: str, timeout: int = 35, retries: int = 4) -> str:
    last_err: Exception | None = None
    cur_url = url
    for attempt in range(1, retries + 1):
        parsed = urllib.parse.urlsplit(cur_url)
        scheme = parsed.scheme or "https"
        host = parsed.hostname or ""
        port = parsed.port
        path = parsed.path or "/"
        if parsed.query:
            path = f"{path}?{parsed.query}"
        try:
            conn = _get_host_conn(scheme, host, port, timeout)
            conn.request(
                "GET",
                path,
                headers={
                    "Host": parsed.netloc,
                    "User-Agent": USER_AGENT,
                    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language": "tr-TR,tr;q=0.9,en;q=0.5",
                    "Accept-Encoding": "gzip",
                    "Connection": "keep-alive",
                },
            )
            resp = conn.getresponse()
            raw = resp.read()
            status = resp.status
            location = resp.getheader("Location")
            encoding = (resp.getheader("Content-Encoding") or "").lower()
            content_type = resp.getheader("Content-Type") or ""

            if status in (301, 302, 303, 307, 308) and location:
                cur_url = urllib.parse.urljoin(cur_url, location)
                continue
            if status != 200:
                raise RuntimeError(f"HTTP {status}")
            if "gzip" in encoding:
                raw = gzip.decompress(raw)

            m_cs = re.search(r"charset=([^\s;]+)", content_type, flags=re.IGNORECASE)
            charset = m_cs.group(1).strip('"\'') if m_cs else "utf-8"
            return raw.decode(charset, errors="replace")
        except http.client.RemoteDisconnected as exc:
            last_err = exc
            _drop_host_conn(scheme, host, port)
            if attempt < retries:
                time.sleep(0.25)
        except Exception as exc:
            last_err = exc
            _drop_host_conn(scheme, host, port)
            print(f"İstek deneme {attempt}/{retries} başarısız ({cur_url}): {exc}", flush=True)
            if attempt < retries:
                time.sleep(1.2 * attempt)
    assert last_err is not None
    raise last_err


# =============================================================================
# Next.js App Router RSC Flight Ayrıştırıcı (self.__next_f.push)
# =============================================================================

def extract_rsc_stream(page_html: str) -> str:
    """HTML içindeki tüm self.__next_f.push([1, "..."]) parçalarını güvenle birleştirir."""
    decoder = json.JSONDecoder()
    chunks: list[str] = []
    n = len(page_html)

    for m in re.finditer(r"(?:self|window)\.__next_f\.push\(", page_html):
        start = m.end()
        while start < n and page_html[start] in " \t\r\n":
            start += 1
        try:
            arr, _ = decoder.raw_decode(page_html, start)
            if isinstance(arr, list) and len(arr) >= 2 and arr[0] == 1 and isinstance(arr[1], str):
                chunks.append(arr[1])
        except ValueError:
            continue

    return "".join(chunks)


def parse_rsc_records(rsc_stream: str) -> dict[str, Any]:
    """
    Next.js Flight satır çerçevesini (<hex_id>:<json> ve <hex_id>:T<hex_byte_len>,<metin>)
    UTF-8 bayt uzunluklarına sadık kalarak ayrıştırır.
    """
    raw = rsc_stream.encode("utf-8")
    n = len(raw)
    pos = 0
    records: dict[str, Any] = {}
    id_re = re.compile(rb"([0-9a-fA-F]+):")
    text_hdr_re = re.compile(rb"T([0-9a-fA-F]+),")

    while pos < n:
        while pos < n and raw[pos : pos + 1] in (b"\n", b"\r"):
            pos += 1
        if pos >= n:
            break

        m = id_re.match(raw, pos)
        if not m:
            nl = raw.find(b"\n", pos)
            if nl < 0:
                break
            pos = nl + 1
            continue

        rec_id = m.group(1).decode("ascii").lower()
        payload_start = m.end()

        tm = text_hdr_re.match(raw, payload_start)
        if tm:
            byte_len = int(tm.group(1), 16)
            data_start = tm.end()
            data_end = min(n, data_start + byte_len)
            records[rec_id] = raw[data_start:data_end].decode("utf-8", errors="replace")
            pos = data_end
            continue

        nl = raw.find(b"\n", payload_start)
        if nl < 0:
            nl = n
        payload_bytes = raw[payload_start:nl]
        pos = nl + 1

        if not payload_bytes:
            continue
        first = payload_bytes[:1]
        if first in (b"{", b"[", b'"', b"-") or first.isdigit() or payload_bytes in (b"true", b"false", b"null"):
            try:
                records[rec_id] = json.loads(payload_bytes.decode("utf-8"))
            except Exception:
                pass

    return records


def resolve_rsc(val: Any, records: dict[str, Any], seen: frozenset[str] = frozenset()) -> Any:
    """RSC '$1a' / '$@1a' satır referanslarını ve '$undefined' değerlerini özyinelemeli çözer."""
    if isinstance(val, str):
        if val in ("$undefined", "$NaN", "$Infinity", "$-Infinity"):
            return None
        m = re.fullmatch(r"\$@?([0-9a-fA-F]+)", val)
        if m:
            ref_id = m.group(1).lower()
            if ref_id in records and ref_id not in seen:
                return resolve_rsc(records[ref_id], records, seen | {ref_id})
        if val.startswith("$$"):
            return val[1:]
        return val
    if isinstance(val, list):
        return [resolve_rsc(item, records, seen) for item in val]
    if isinstance(val, dict):
        return {k: resolve_rsc(v, records, seen) for k, v in val.items()}
    return val


def _find_matching_dict(obj: Any, predicate, records: dict[str, Any], depth: int = 0) -> dict[str, Any] | None:
    if depth > 25:
        return None
    if isinstance(obj, dict):
        if predicate(obj, records):
            return resolve_rsc(obj, records)
        for v in obj.values():
            found = _find_matching_dict(v, predicate, records, depth + 1)
            if found is not None:
                return found
    elif isinstance(obj, list):
        for item in obj:
            found = _find_matching_dict(item, predicate, records, depth + 1)
            if found is not None:
                return found
    return None


def _scan_rsc_for_key(rsc_stream: str, key_name: str, records: dict[str, Any]) -> list[dict[str, Any]]:
    """Satır çerçevesi yakalayamazsa ham RSC metninden '{"<key_name>":...}' nesnelerini kurtarır."""
    needle = f'"{key_name}":'
    decoder = json.JSONDecoder()
    results: list[dict[str, Any]] = []
    pos = 0
    while True:
        idx = rsc_stream.find(needle, pos)
        if idx < 0:
            break
        # '"tipler":[{...}]' gibi öncül iç içe nesneleri aşmak için geriye doğru tüm '{' adaylarını dene
        search_limit = max(0, idx - 6000)
        cursor = idx
        found_end = None
        while cursor > search_limit:
            brace = rsc_stream.rfind("{", search_limit, cursor)
            if brace < 0:
                break
            try:
                obj, end = decoder.raw_decode(rsc_stream, brace)
                if isinstance(obj, dict) and key_name in obj and end > idx:
                    results.append(resolve_rsc(obj, records))
                    found_end = end
                    break
            except ValueError:
                pass
            cursor = brace
        pos = max(found_end, idx + len(needle)) if found_end else idx + len(needle)
    return results


def extract_sefer_tablosu_props(page_html: str) -> dict[str, Any] | None:
    """
    /hatlar/{slug} sayfasından SeferTablosu bileşeni props'larını döndürür:
      {"tablolar": [...], "tipler": [...], "renk": "#..."}
    Sefer tablosu olmayan hatlarda (örn. OGR1/OGR2) None döner.
    """
    rsc_stream = extract_rsc_stream(page_html)
    if not rsc_stream:
        return None
    records = parse_rsc_records(rsc_stream)

    def is_timetable_props(d: dict[str, Any], recs: dict[str, Any]) -> bool:
        if "tablolar" not in d:
            return False
        tbls = resolve_rsc(d["tablolar"], recs)
        if not isinstance(tbls, list):
            return False
        if not tbls:
            return "tipler" in d
        return isinstance(tbls[0], dict) and "seferler" in tbls[0] and "duraklar" in tbls[0]

    for rec_val in records.values():
        found = _find_matching_dict(rec_val, is_timetable_props, records)
        if found is not None:
            return found

    for candidate in _scan_rsc_for_key(rsc_stream, "tablolar", records):
        if is_timetable_props(candidate, records):
            return candidate

    return None


def discover_routes_from_hatlar(hatlar_html: str) -> list[dict[str, str]]:
    """
    /hatlar sayfasından tüm hatları (slug, kod, ad, renk, summary) sıralı biçimde çıkarır.
    Hem Next.js RSC (DurakArama.hatlar) hem SSR HTML <a> kartlarını birleştirir.
    """
    summary_by_slug: dict[str, str] = {}
    html_routes: list[dict[str, str]] = []
    seen_html: set[str] = set()

    for m in re.finditer(
        r'<a\b[^>]*href=["\']/hatlar/([^/"\'#?]+)["\'][^>]*>(.*?)</a>',
        hatlar_html,
        flags=re.IGNORECASE | re.DOTALL,
    ):
        slug = m.group(1).strip()
        if not slug or slug in seen_html:
            continue
        inner = m.group(2)
        # Nav / alakasız linkleri atla; hat kartında renkli rozet <span> ve <p> başlık bulunur
        span_m = re.search(
            r'<span\b[^>]*background-color:\s*(#[0-9a-fA-F]{3,8})[^>]*>(.*?)</span>',
            inner,
            flags=re.IGNORECASE | re.DOTALL,
        )
        p_texts = [
            strip_html_tags(pm.group(1))
            for pm in re.finditer(r"<p\b[^>]*>(.*?)</p>", inner, flags=re.IGNORECASE | re.DOTALL)
        ]
        p_texts = [t for t in p_texts if t]
        if not span_m and not p_texts:
            continue

        kod = strip_html_tags(span_m.group(2)) if span_m else slug.upper()
        renk = span_m.group(1) if span_m else ""
        ad = p_texts[0] if p_texts else kod
        summary = p_texts[1] if len(p_texts) >= 2 else ""
        if summary:
            summary_by_slug[slug] = summary
        seen_html.add(slug)
        html_routes.append({"slug": slug, "kod": kod, "ad": ad, "renk": renk, "summary": summary})

    # RSC içindeki DurakArama.hatlar listesini oku (tam yapısal kaynak)
    rsc_stream = extract_rsc_stream(hatlar_html)
    rsc_routes: list[dict[str, str]] = []
    if rsc_stream:
        records = parse_rsc_records(rsc_stream)

        def is_hatlar_props(d: dict[str, Any], recs: dict[str, Any]) -> bool:
            if "hatlar" not in d:
                return False
            hl = resolve_rsc(d["hatlar"], recs)
            return (
                isinstance(hl, list)
                and len(hl) >= 5
                and isinstance(hl[0], dict)
                and "slug" in hl[0]
                and "kod" in hl[0]
            )

        found_props = None
        for rec_val in records.values():
            found_props = _find_matching_dict(rec_val, is_hatlar_props, records)
            if found_props is not None:
                break
        if found_props is None:
            for cand in _scan_rsc_for_key(rsc_stream, "hatlar", records):
                if is_hatlar_props(cand, records):
                    found_props = cand
                    break

        if found_props and isinstance(found_props.get("hatlar"), list):
            for item in found_props["hatlar"]:
                if not isinstance(item, dict):
                    continue
                slug = clean(item.get("slug"))
                if not slug:
                    continue
                rsc_routes.append({
                    "slug": slug,
                    "kod": clean(item.get("kod")),
                    "ad": clean(item.get("ad")),
                    "renk": clean(item.get("renk")),
                    "summary": summary_by_slug.get(slug, ""),
                })

    # SSR HTML sırası görsel sırayı korur; RSC alanlarıyla zenginleştir, eksik varsa ekle
    if html_routes:
        rsc_by_slug = {r["slug"]: r for r in rsc_routes}
        merged: list[dict[str, str]] = []
        seen: set[str] = set()
        for hr in html_routes:
            rr = rsc_by_slug.get(hr["slug"])
            merged.append({
                "slug": hr["slug"],
                "kod": (rr["kod"] if rr and rr["kod"] else hr["kod"]),
                "ad": (rr["ad"] if rr and rr["ad"] else hr["ad"]),
                "renk": (rr["renk"] if rr and rr["renk"] else hr["renk"]),
                "summary": hr["summary"],
            })
            seen.add(hr["slug"])
        for rr in rsc_routes:
            if rr["slug"] not in seen:
                merged.append(rr)
                seen.add(rr["slug"])
        return merged

    return rsc_routes


# =============================================================================
# Hat Sayfası SSR Meta Verileri (Hat bilgisi, Gidiş/Dönüş Durak Listesi)
# =============================================================================

def extract_hat_bilgisi(page_html: str) -> str:
    """/hatlar/{slug} sayfasındaki 'Hat bilgisi' bölümünün metnini çıkarır."""
    heading_pat = r"<h[23]\b[^>]*>\s*Hat\s+b[iİıI]lg[iİıI]s[iİıI]\s*</h[23]>"
    m = re.search(
        heading_pat + r"(.*?)</section>",
        page_html,
        flags=re.IGNORECASE | re.DOTALL,
    )
    if not m:
        m = re.search(
            heading_pat + r"(.*?)(?:<h[23]\b|</main>)",
            page_html,
            flags=re.IGNORECASE | re.DOTALL,
        )
    if not m:
        return ""
    body = m.group(1)
    paras = [
        strip_html_tags(pm.group(1))
        for pm in re.finditer(r"<p\b[^>]*>(.*?)</p>", body, flags=re.IGNORECASE | re.DOTALL)
    ]
    paras = [p for p in paras if p]
    if paras:
        return " ".join(paras)
    return strip_html_tags(body)


def extract_stop_list_paths(page_html: str) -> list[str]:
    """
    /hatlar/{slug} sayfasındaki Gidiş ve Dönüş durak listesi kartlarından
    tam durak dizilerini ('Durak A - Durak B - ...') çıkarır.
    """
    paths: list[str] = []
    for heading in ("Gidiş", "Dönüş"):
        pat = (
            rf"<h[234]\b[^>]*>\s*{heading}\b[^<]*</h[234]>"
            r"(?:(?!</section>).){0,600}?<(?:ol|ul)\b[^>]*>(.*?)</(?:ol|ul)>"
        )
        m = re.search(pat, page_html, flags=re.IGNORECASE | re.DOTALL)
        if not m:
            continue
        items = []
        for li in re.finditer(r"<li\b[^>]*>(.*?)</li>", m.group(1), flags=re.IGNORECASE | re.DOTALL):
            raw_li = li.group(1)
            # Başındaki sıra numarası span'ı varsa ayıkla
            txt = strip_html_tags(raw_li)
            txt = re.sub(r"^\d+\s+", "", txt).strip()
            if txt and (not items or items[-1] != txt):
                items.append(txt)
        if len(items) >= 2:
            paths.append(" - ".join(items))
    return paths


# =============================================================================
# Dosya No, BLD / KPZ BLD ve Sefer Satırı Dönüşümü
# =============================================================================

def parse_no_field(raw_no: Any) -> tuple[str, str, str]:
    """
    Sitedeki 'no' hücresini (dosya, bld, extra_note) üçlüsüne ayrıştırır.

    Örnekler:
      '1 BLD'          -> ('1', 'BLD', '')
      'BLD'            -> ('', 'BLD', '')
      'KPZ BLD'        -> ('', 'KPZ BLD', '')
      '2'              -> ('2', '', '')
      'Ç10 3'          -> ('Ç10-3', '', '')
      'Ç960 1'         -> ('Ç960-1', '', '')
      'Ç3E 2'          -> ('Ç3E-2', '', '')
      'Ç11K 2'/'Ç11K3' -> ('Ç11K-2'/'Ç11K-3', '', '')
      'Ç11KE 7'/'11KE 7' -> ('11KE-7', '', '')
      '2 ÇINARLI'      -> ('2', '', 'Çınarlı seferi')
      '11KE 7 ÇINARLI' -> ('11KE-7', '', 'Çınarlı seferi')
      '7 Kalabakl'     -> ('7', '', 'Kalabaklı seferi')
      'İlave'          -> ('İlave', '', '')
      'İlave 1'        -> ('İlave 1', '', '')
    """
    s = clean(raw_no)
    if not s or s in ("—", "-", "–"):
        return "", "", ""

    u = norm_tr_upper(s)
    bld = ""
    extra_notes: list[str] = []

    if re.search(r"\bKPZ\s*BLD\b", u):
        bld = "KPZ BLD"
        s = re.sub(r"\bKPZ\s*BLD\b", "", s, flags=re.IGNORECASE).strip(" -/")
    elif re.search(r"\bBLD\b", u):
        bld = "BLD"
        s = re.sub(r"\bBLD\b", "", s, flags=re.IGNORECASE).strip(" -/")

    # Çınarlı / Kalabaklı köy uzantılarını dosya numarasından ayırıp sefer notuna aktar
    # (Türkçe İ/ı case-fold farkı için açık karakter sınıfı kullanılır)
    cinarli_re = re.compile(r"\b[ÇCçc][Iİıi]NARL[Iİıi]\b", flags=re.IGNORECASE)
    kalabakli_re = re.compile(r"\bKALABAKL[Iİıi]?\b", flags=re.IGNORECASE)
    if cinarli_re.search(s):
        extra_notes.append("Çınarlı")
        s = cinarli_re.sub("", s).strip(" -/")
    if kalabakli_re.search(s):
        extra_notes.append("Kalabaklı")
        s = kalabakli_re.sub("", s).strip(" -/")

    s = " ".join(s.split()).strip()
    su = norm_tr_upper(s)
    extra_note = " • ".join(extra_notes)

    if not s:
        return "", bld, extra_note

    if re.fullmatch(r"\d{1,2}", s):
        return s, bld, extra_note

    if su == "İLAVE":
        return "İlave", bld, extra_note
    m_ilave = re.fullmatch(r"İLAVE\s*(\d+)", su)
    if m_ilave:
        return f"İlave {m_ilave.group(1)}", bld, extra_note

    # Ç11KE 7 / 11KE 7 / 11K-E 7 -> 11KE-7
    m = re.fullmatch(r"(?:Ç-?)?11-?K\s*-?\s*E(?:KSPRES)?\s*(\d{1,2})\s*\.?\s*(?:DOSYA)?", su)
    if m:
        return f"11KE-{m.group(1)}", bld, extra_note

    # Ç11K 2 / Ç11K3 / 11K 2 -> Ç11K-2
    m = re.fullmatch(r"(?:Ç-?)?11-?K\s*(\d{1,2})\s*\.?\s*(?:DOSYA)?", su)
    if m:
        return f"Ç11K-{m.group(1)}", bld, extra_note

    # Ç3E 1 / Ç3 EKSPRES 1 -> Ç3E-1
    m = re.fullmatch(r"Ç-?3\s*E(?:KSPRES)?\s*(\d{1,2})\s*\.?\s*(?:DOSYA)?", su)
    if m:
        return f"Ç3E-{m.group(1)}", bld, extra_note

    # Ç10 3 / Ç960 1 / ÇT3 2 / 960 1 -> Ç10-3 / Ç960-1
    m = re.fullmatch(r"(ÇT?\d+|960)\s*(\d{1,2})\s*\.?\s*(?:DOSYA)?", su)
    if m:
        return f"{m.group(1)}-{m.group(2)}", bld, extra_note

    return (s if len(s) <= 10 else s[:10]), bld, extra_note


def describe_11c_source(dosya: str, raw_no: str) -> str:
    """11Ç 2. sütunu için hem kullanıcıya okunaklı hem DosyaEstimator/collect_trips ile uyumlu metin üretir."""
    m = re.fullmatch(r"11KE-(\d+)", dosya)
    if m:
        return f"Ç-11K Ekspres - {m.group(1)}. dosya"
    m = re.fullmatch(r"Ç?11K-(\d+)", dosya)
    if m:
        return f"Ç-11K Esenler - {m.group(1)}. dosya"
    return clean(raw_no)


def format_dosya_note(dosya: str, bld: str, text: str) -> str:
    """Hat Notları için '1 nolu dosya (BLD): ...' biçiminde okunabilir not üretir."""
    body = clean(text).strip(" -:")
    if not body:
        return ""
    body = re.sub(r"(\d{1,2}:\d{2})\s*-\s*(?!\d)", r"\1 ", body)
    body = " ".join(body.split())

    m_lead = re.match(r"^(\d{1,2})\s*\.\s*DOSYA\b[\s:\-]*(.*)$", body, flags=re.IGNORECASE)
    if m_lead:
        num = m_lead.group(1)
        rest = m_lead.group(2).strip(" -:")
        bld_part = f" ({bld})" if bld else ""
        return f"{num} nolu dosya{bld_part}: {rest}" if rest else f"{num} nolu dosya{bld_part}"

    d = clean(dosya)
    du = norm_tr_upper(d)
    bld_part = f" ({bld})" if bld else ""

    if not d:
        return f"{bld}: {body}" if bld else body
    if re.fullmatch(r"\d{1,2}", d):
        return f"{d} nolu dosya{bld_part}: {body}"
    if du.startswith("İLAVE"):
        prefix = f"{bld} {d}" if bld else d
        return f"{prefix}: {body}"
    return f"{d}{bld_part}: {body}"


def merge_notes(primary: str, extra: str) -> str:
    p = clean(primary)
    e = clean(extra)
    if not p:
        return e
    if not e:
        return p
    if norm_tr_key(e) in norm_tr_key(p):
        return p
    return f"{e} • {p}"


def build_direction_from_tablo(
    tablo: dict[str, Any],
    code: str,
    route_notes_out: list[str],
) -> dict[str, Any] | None:
    """Tek bir (gun, yon) tablosunu timetables.json direction nesnesine dönüştürür."""
    raw_duraklar = [clean_column_label(d) for d in (tablo.get("duraklar") or []) if clean(d)]
    raw_seferler = tablo.get("seferler") or []
    if not raw_duraklar or not raw_seferler:
        return None

    # Özel tek-sütunlu 11Ç (Çınarlı / Kalabaklı) tablosunu 2 sütunlu okunaklı forma çevir
    if code == "11Ç" and len(raw_duraklar) == 1:
        col0 = raw_duraklar[0]
        is_from_village = norm_tr_key(col0).startswith(("CINARLI", "KALABAKLI", "KOY"))
        has_any_no = any(clean(s.get("no")) for s in raw_seferler if isinstance(s, dict))

        if is_from_village:
            title = "Çınarlı / Kalabaklı Kalkış → Çanakkale"
            short_title = "→ Çanakkale"
            col_time = "Köy Kalkış"
        else:
            title = "Çanakkale Kalkış → Çınarlı / Kalabaklı"
            short_title = "→ Çınarlı / Kalabaklı"
            col_time = "Çanakkale Kalkış"

        col_desc = "Görevi Yapan Hat / Dosya" if has_any_no else "Sefer Bilgisi"
        trips: list[dict[str, Any]] = []

        for row in raw_seferler:
            if not isinstance(row, dict):
                continue
            saatler = row.get("saatler") or []
            t0 = norm_time(saatler[0]) if saatler else ""
            raw_no = clean(row.get("no"))
            dosya, bld, extra_note = parse_no_field(raw_no)
            row_note = merge_notes(clean(row.get("not")), extra_note)
            if not t0:
                if row_note:
                    fn = format_dosya_note(dosya, bld, row_note)
                    if fn and fn not in route_notes_out:
                        route_notes_out.append(fn)
                continue

            if not row_note:
                row_note = "Çınarlı kalkışlı" if is_from_village else "Çınarlı seferi"

            if has_any_no:
                desc = describe_11c_source(dosya, raw_no) or row_note
                trips.append({
                    "dosya": "",
                    "bld": bld,
                    "times": [t0, desc],
                    "note": row_note,
                })
            else:
                trips.append({
                    "dosya": "",
                    "bld": bld,
                    "times": [t0, row_note],
                    "note": "",
                })

        if not trips:
            return None
        return {
            "title": title,
            "shortTitle": short_title,
            "columns": [col_time, col_desc],
            "trips": trips,
        }

    # Standart çok sütunlu hatlar (2..5 durak sütunu)
    first_stop = raw_duraklar[0]
    last_stop = raw_duraklar[-1]
    first_short = shorten_stop_for_tab(first_stop)
    last_short = shorten_stop_for_tab(last_stop)

    if norm_tr_key(first_short) == norm_tr_key(last_short) and len(raw_duraklar) >= 3:
        mid_short = shorten_stop_for_tab(raw_duraklar[1])
        title = f"{first_short} → {mid_short} → {last_short} (Ring)"
        short_title = "Ring"
    else:
        title = f"{first_stop} → {last_stop}"
        short_title = f"→ {last_short}"

    col_count = len(raw_duraklar)
    trips = []
    for row in raw_seferler:
        if not isinstance(row, dict):
            continue
        saatler = row.get("saatler") or []
        times = [norm_time(saatler[i]) if i < len(saatler) else "" for i in range(col_count)]
        dosya, bld, extra_note = parse_no_field(row.get("no"))
        note = merge_notes(clean(row.get("not")), extra_note)

        # Tüm saatleri '—' (boş) olan devam/aktarma satırlarını Hat Notları'na taşı
        if not any(times):
            if note:
                fn = format_dosya_note(dosya, bld, note)
                if fn and fn not in route_notes_out:
                    route_notes_out.append(fn)
            continue

        trips.append({
            "dosya": dosya,
            "bld": bld,
            "times": times,
            "note": note,
        })

    if not trips:
        return None

    return {
        "title": title,
        "shortTitle": short_title,
        "columns": raw_duraklar,
        "trips": trips,
    }


def build_ogr_fallback_route(
    code: str,
    site_name: str,
    color: str,
    hat_bilgisi: str,
    stop_paths: list[str],
) -> dict[str, Any] | None:
    """
    OGR1 / OGR2 gibi henüz tabloya geçirilmemiş öğrenci servis hatlarında
    'Hat bilgisi' metnindeki GİDİŞ / DÖNÜŞ saatlerinden geçerli sefer kartı üretir.
    Belediye tabloyu eklediğinde bu yedek hiç çalışmaz.
    """
    if not hat_bilgisi:
        return None
    m_go = re.search(r"G[İIıi]D[İIıi][ŞSşs]\s*[:\-]?\s*(\d{1,2}[:.]\d{2})", hat_bilgisi, flags=re.IGNORECASE)
    m_ret = re.search(r"D[ÖOöo]N[ÜUüu][ŞSşs]\s*[:\-]?\s*(\d{1,2}[:.]\d{2})", hat_bilgisi, flags=re.IGNORECASE)
    go_time = norm_time(m_go.group(1)) if m_go else ""
    ret_time = norm_time(m_ret.group(1)) if m_ret else ""
    if not go_time and not ret_time:
        return None

    quoted = re.search(r'"([^"]{15,})"', hat_bilgisi)
    path_txt = clean(quoted.group(1)) if quoted else ""
    route_paths = stop_paths or ([path_txt] if path_txt else [])

    trips = []
    if go_time:
        desc = (
            "Kepez → Esenler → Tacettin Aslan Lisesi"
            if code == "OGR1"
            else "Kepez → Piri Reis Cad. → Tacettin Aslan Lisesi"
        )
        trips.append({"dosya": "", "bld": "BLD", "times": [go_time, desc], "note": "Sabah Okul Gidişi"})
    if ret_time:
        desc = (
            "Tacettin Aslan Lisesi → Esenler → Kepez"
            if code == "OGR1"
            else "Tacettin Aslan Lisesi → Stadyum → Kepez"
        )
        trips.append({"dosya": "", "bld": "BLD", "times": [ret_time, desc], "note": "Akşam Okul Çıkışı"})

    return {
        "code": code,
        "name": f"BLD-{code} ÖĞRENCİ SERVİSİ",
        "color": color,
        "routeSummary": site_name or "Kepez TOKİ ↔ Tacettin Aslan Lisesi",
        "routePaths": route_paths,
        "notes": ["Sadece eğitim-öğretim dönemi hafta içi günlerde çalışır."],
        "directions": [
            {
                "title": "Okul Gidiş & Dönüş Seferleri",
                "shortTitle": "Öğrenci Seferleri",
                "columns": ["Kalkış", "Güzergâh"],
                "trips": trips,
            }
        ],
    }


def fetch_and_parse_route(meta: dict[str, str]) -> tuple[str, dict[str, dict[str, Any]]]:
    """
    Tek bir hattın /hatlar/{slug} sayfasını indirir ve
    {'weekday': route_obj, 'friday': route_obj, 'weekend': route_obj} sözlüğünü döndürür.
    """
    slug = meta["slug"]
    url = f"{BASE_URL}/hatlar/{slug}"
    page_html = fetch_text(url)

    code = SLUG_TO_CANONICAL_CODE.get(slug.lower(), meta["kod"] or slug.upper())
    props = extract_sefer_tablosu_props(page_html)
    hat_bilgisi = extract_hat_bilgisi(page_html)
    stop_paths = extract_stop_list_paths(page_html)

    site_color = (props.get("renk") if isinstance(props, dict) else "") or meta.get("renk") or ""
    color = ROUTE_COLORS.get(code, site_color if re.fullmatch(r"#[0-9a-fA-F]{6}", site_color) else "#2563EB")

    # Hat adı & kısa özet
    site_name = clean(meta.get("ad")) or code
    route_summary = clean(meta.get("summary")) or site_name

    per_section: dict[str, dict[str, Any]] = {}

    if not props or not props.get("tablolar"):
        # Tablosu henüz eklenmemiş öğrenci servisleri (OGR1 / OGR2)
        ogr = build_ogr_fallback_route(code, site_name, color, hat_bilgisi, stop_paths)
        if ogr is not None:
            per_section["weekday"] = ogr
        return slug, per_section

    tablolar = props.get("tablolar") or []
    by_section: dict[str, list[dict[str, Any]]] = {}
    for tbl in tablolar:
        if not isinstance(tbl, dict):
            continue
        gun = clean(tbl.get("gun")).lower()
        sec_key = GUN_TO_SECTION.get(gun)
        if not sec_key:
            continue
        by_section.setdefault(sec_key, []).append(tbl)

    yon_order = {"gidis": 0, "donus": 1}

    for sec_key, sec_tables in by_section.items():
        sec_tables.sort(key=lambda t: yon_order.get(clean(t.get("yon")).lower(), 99))
        route_notes: list[str] = []
        if hat_bilgisi:
            route_notes.append(hat_bilgisi)
        if code == "11Ç":
            note_11c = "Seferler belirtilen Ç-11K Esenler / Ekspres araçları ile gerçekleştirilmektedir."
            if note_11c not in route_notes:
                route_notes.append(note_11c)

        directions: list[dict[str, Any]] = []
        fallback_paths: list[str] = []
        for tbl in sec_tables:
            d_obj = build_direction_from_tablo(tbl, code, route_notes)
            if d_obj is not None:
                directions.append(d_obj)
            raw_d = [clean_stop_base(x) for x in (tbl.get("duraklar") or []) if clean(x)]
            if len(raw_d) >= 2:
                fp = " - ".join(raw_d)
                if fp not in fallback_paths:
                    fallback_paths.append(fp)

        if not directions:
            continue

        # Dedup notes sırayı koruyarak
        dedup_notes = list(dict.fromkeys(n for n in route_notes if n))

        per_section[sec_key] = {
            "code": code,
            "name": site_name,
            "color": color,
            "routeSummary": route_summary,
            "routePaths": stop_paths if stop_paths else fallback_paths,
            "notes": dedup_notes,
            "directions": directions,
        }

    return slug, per_section


# =============================================================================
# Duyurular & Güncel Hat Uyarıları (/ ve /duyurular)
# =============================================================================

def extract_homepage_alerts(home_html: str) -> list[dict[str, Any]]:
    """Ana sayfadaki 'Güncel hat uyarıları' bandındaki yaklaşan sefer değişikliklerini çıkarır."""
    alerts: list[dict[str, Any]] = []
    m = re.search(
        r"G[üuÜU]ncel\s+hat\s+uyar[ıiIİ]lar[ıiIİ].*?<ul\b[^>]*>(.*?)</ul>",
        home_html,
        flags=re.IGNORECASE | re.DOTALL,
    )
    if not m:
        return alerts

    seen_ids: set[str] = set()
    for li_m in re.finditer(r"<li\b[^>]*>(.*?)</li>", m.group(1), flags=re.IGNORECASE | re.DOTALL):
        li = li_m.group(1)
        badge_m = re.search(r"<span\b[^>]*>(.*?)</span>", li, flags=re.IGNORECASE | re.DOTALL)
        badge = strip_html_tags(badge_m.group(1)) if badge_m else ""

        # İlk /hatlar/{slug} (PDF olmayan) linki ana uyarı metnini taşır
        link_m = re.search(
            r'<a\b[^>]*href=["\'](/hatlar/[^/"\'#?]+)["\'][^>]*>(.*?)</a>',
            li,
            flags=re.IGNORECASE | re.DOTALL,
        )
        if not link_m:
            continue
        href = urllib.parse.urljoin(BASE_URL, link_m.group(1))
        msg = strip_html_tags(link_m.group(2))
        if not msg:
            continue

        full_text = f"{badge} — {msg}" if badge else msg
        aid = hashlib.sha256(f"alert:{full_text}".encode("utf-8")).hexdigest()[:12]
        if aid in seen_ids:
            continue
        seen_ids.add(aid)
        alerts.append({
            "id": aid,
            "text": full_text,
            "urgent": True,
            "sourceUrl": href,
        })

    return alerts


def extract_duyurular(duyurular_html: str, limit: int = 6) -> list[dict[str, Any]]:
    """
    /duyurular sayfasındaki şehir içi ulaşım duyurularını çıkarır.
    Şehirler arası rayiç bedel listelerini filtreler.
    """
    out: list[dict[str, Any]] = []
    seen_ids: set[str] = set()

    for m in re.finditer(
        r'<a\b[^>]*href=["\'](/duyurular/[^/"\'#?]+)["\'][^>]*>(.*?)</a>',
        duyurular_html,
        flags=re.IGNORECASE | re.DOTALL,
    ):
        slug = m.group(1)
        inner = m.group(2)
        h3_m = re.search(r"<h3\b[^>]*>(.*?)</h3>", inner, flags=re.IGNORECASE | re.DOTALL)
        if not h3_m:
            continue
        title = strip_html_tags(h3_m.group(1))
        if not title:
            continue

        before_h3 = inner[: h3_m.start()]
        after_h3 = inner[h3_m.end() :]
        date_m = re.search(r"<p\b[^>]*>(.*?)</p>", before_h3, flags=re.IGNORECASE | re.DOTALL)
        exc_m = re.search(r"<p\b[^>]*>(.*?)</p>", after_h3, flags=re.IGNORECASE | re.DOTALL)
        date_str = strip_html_tags(date_m.group(1)) if date_m else ""
        excerpt = strip_html_tags(exc_m.group(1)) if exc_m else ""

        check_u = norm_tr_upper(f"{slug} {title} {excerpt}")
        if "RAYİÇ" in check_u or "RAYIC" in check_u:
            continue

        header = f"{title} ({date_str})" if date_str else title
        full_text = f"{header}\n\n{excerpt}" if excerpt else header
        if len(full_text) < 15:
            continue

        aid = hashlib.sha256(f"duyuru:{slug}:{title}".encode("utf-8")).hexdigest()[:12]
        if aid in seen_ids:
            continue
        seen_ids.add(aid)

        is_urgent = any(
            k in check_u
            for k in (
                "GÜZERGAH", "GÜZERGÂH", "KAPALI", "İPTAL", "DEĞİŞİKLİĞİ",
                "DEGISIKLIGI", "SEFER SAAT", "HİZMET VEREMEYECEK", "TATBİKAT",
            )
        )
        out.append({
            "id": aid,
            "text": full_text,
            "urgent": is_urgent,
            "sourceUrl": urllib.parse.urljoin(BASE_URL, slug),
        })
        if len(out) >= limit:
            break

    return out


# =============================================================================
# Sefer Saati Değişiklik Karşılaştırması (scheduleChanges)
# =============================================================================

def _clock_to_mins(t: str) -> int | None:
    if not t or not re.fullmatch(r"\d{1,2}:\d{2}", t):
        return None
    h, m = map(int, t.split(":"))
    if h < 5:
        h += 24
    return h * 60 + m


def _first_time_and_col(trip: dict[str, Any]) -> tuple[str, int]:
    for idx, t in enumerate(trip.get("times") or []):
        if t and re.fullmatch(r"\d{1,2}:\d{2}", str(t)):
            return str(t), idx
    return "", 0


def _direction_stop_signature(d: dict[str, Any]) -> tuple[str, str]:
    cols = d.get("columns") or []
    if not cols:
        return "", ""
    first = norm_tr_key(shorten_stop_for_tab(str(cols[0])))
    last = norm_tr_key(shorten_stop_for_tab(str(cols[-1])))
    return first, last


def _match_old_direction(
    old_dirs: list[dict[str, Any]],
    new_dir: dict[str, Any],
    used_old_indices: set[int],
    fallback_idx: int,
) -> dict[str, Any] | None:
    """
    Yön sırası değişse bile (örn. eski PDF'te Dönüş önce, yeni sitede Gidiş önce)
    kalkış/varış durak adına göre doğru eski yönü eşleştirerek sahte farkları önler.
    """
    if not old_dirs:
        return None
    n_first, n_last = _direction_stop_signature(new_dir)
    best_idx = -1
    best_score = -1

    for idx, od in enumerate(old_dirs):
        if idx in used_old_indices:
            continue
        o_first, o_last = _direction_stop_signature(od)
        score = 0
        if n_first and o_first and (n_first in o_first or o_first in n_first):
            score += 2
        if n_last and o_last and (n_last in o_last or o_last in n_last):
            score += 2
        if score > best_score:
            best_score = score
            best_idx = idx

    if best_idx >= 0 and best_score >= 2:
        used_old_indices.add(best_idx)
        return old_dirs[best_idx]

    if 0 <= fallback_idx < len(old_dirs) and fallback_idx not in used_old_indices:
        used_old_indices.add(fallback_idx)
        return old_dirs[fallback_idx]

    return None


def _diff_direction(old_dir: dict[str, Any], new_dir: dict[str, Any]) -> list[str]:
    old_cols = old_dir.get("columns") or []
    new_cols = new_dir.get("columns") or []
    old_trips = old_dir.get("trips") or []
    new_trips = new_dir.get("trips") or []

    def dep_prefix(cols: list[str], col_idx: int) -> str:
        if 0 <= col_idx < len(cols):
            lbl = clean_stop_base(cols[col_idx])
            if lbl:
                return f"{lbl} kalkışlı "
        if cols:
            lbl = clean_stop_base(cols[0])
            if lbl:
                return f"{lbl} kalkışlı "
        return ""

    used_old: set[int] = set()
    used_new: set[int] = set()

    # 1) Birebir aynı seferleri eşleştir
    for ni, nt in enumerate(new_trips):
        for oi, ot in enumerate(old_trips):
            if oi in used_old:
                continue
            if ot.get("times") == nt.get("times") and (ot.get("note") or "") == (nt.get("note") or ""):
                used_old.add(oi)
                used_new.add(ni)
                break

    changes: list[tuple[int, str]] = []

    # 2) Kalkış saati aynı kalıp ara/varış saati veya notu değişenler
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
                pref = dep_prefix(new_cols, n_col)
                if len(ot.get("times") or []) == len(nt.get("times") or []):
                    col_diffs = []
                    for ci in range(min(len(ot["times"]), len(nt["times"]), len(new_cols))):
                        if ot["times"][ci] != nt["times"][ci]:
                            cname = clean_stop_base(new_cols[ci])
                            ov = ot["times"][ci] or "—"
                            nv = nt["times"][ci] or "—"
                            col_diffs.append(f"{cname} {ov} → {nv}")
                    if col_diffs:
                        changes.append((
                            _clock_to_mins(nft) or 9999,
                            f"{pref}{nft} seferinde ara/varış saati güncellenmiştir ({', '.join(col_diffs)}).",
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

    # 3) Saati kaydırılan seferleri eşleştir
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

    paired_old: set[int] = set()
    paired_new: set[int] = set()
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
    removed_by_pref: dict[str, list[str]] = {}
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

    added_by_pref: dict[str, list[str]] = {}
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


def compute_section_changes(
    old_sec: dict[str, Any] | None,
    new_sec: dict[str, Any] | None,
    day_key: str,
    day_label: str,
    detected_at: str,
) -> dict[str, Any] | None:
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
        items: list[str] = []
        used_old_dirs: set[int] = set()
        old_dirs = or_.get("directions") or []
        for di, nd in enumerate(nr.get("directions") or []):
            od = _match_old_direction(old_dirs, nd, used_old_dirs, di)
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


# =============================================================================
# Doğrulama & Ana Akış
# =============================================================================

def compute_routes_hash(routes: list[dict[str, Any]]) -> str:
    payload = json.dumps(routes, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()[:16]


def build_section(
    sec_key: str,
    routes: list[dict[str, Any]],
    existing_sec: dict[str, Any] | None,
    today_label: str,
) -> dict[str, Any]:
    content_hash = compute_routes_hash(routes)
    # İçerik değişmemişse önceki period etiketini koruyarak gereksiz günlük commit'i önle
    if (
        isinstance(existing_sec, dict)
        and existing_sec.get("pdfHash") == content_hash
        and existing_sec.get("period")
    ):
        period = existing_sec["period"]
    else:
        prefix = "Cuma Özel" if sec_key == "friday" else "Güncel Tarife"
        period = f"{prefix} • {today_label}"

    return {
        "title": SECTION_TITLES[sec_key],
        "period": period,
        "sourceUrl": HATLAR_URL,
        "pdfHash": content_hash,
        "routes": routes,
    }


def validate_database(db: dict[str, Any]) -> None:
    errors: list[str] = []
    if len(db["weekday"]["routes"]) < 10:
        errors.append(f"Hafta içi hat sayısı beklenenden az: {len(db['weekday']['routes'])}")
    if len(db["weekend"]["routes"]) < 8:
        errors.append(f"Hafta sonu hat sayısı beklenenden az: {len(db['weekend']['routes'])}")

    for sec_key in ("weekday", "friday", "weekend"):
        seen_codes: set[str] = set()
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


def strip_timestamp(obj: dict[str, Any]) -> dict[str, Any]:
    copy = dict(obj)
    copy.pop("generatedAt", None)
    return copy


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Çanakkale Belediyesi (ulasim.canakkale.bel.tr) sefer saatleri otomatik güncelleyici"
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
    parser.add_argument(
        "--workers",
        type=int,
        default=3,
        help="Eşzamanlı hat sayfası indirme iş parçacığı sayısı",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Dosyalara yazmadan yalnızca çekim ve doğrulama sonucunu raporlar",
    )
    args = parser.parse_args()

    existing: dict[str, Any] | None = None
    for candidate in args.out:
        if os.path.exists(candidate):
            try:
                with open(candidate, "r", encoding="utf-8") as f:
                    existing = json.load(f)
                break
            except Exception:
                pass

    now_dt = datetime.datetime.now(TRT)
    now_iso = now_dt.isoformat(timespec="seconds")
    today_label = now_dt.strftime("%d.%m.%Y")

    print(f"Hat listesi çekiliyor: {HATLAR_URL}", flush=True)
    hatlar_html = fetch_text(HATLAR_URL)
    route_metas = discover_routes_from_hatlar(hatlar_html)
    if len(route_metas) < 10:
        raise RuntimeError(f"/hatlar sayfasında beklenen sayıda hat bulunamadı: {len(route_metas)}")
    print(f"Tespit edilen hat sayısı: {len(route_metas)} ({', '.join(r['kod'] for r in route_metas)})", flush=True)

    # Tüm hat sayfalarını paralel indirip ayrıştır
    results_by_slug: dict[str, dict[str, dict[str, Any]]] = {}
    failed_slugs: list[tuple[str, str]] = []

    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool:
        future_map = {pool.submit(fetch_and_parse_route, meta): meta for meta in route_metas}
        for fut in concurrent.futures.as_completed(future_map):
            meta = future_map[fut]
            try:
                slug, per_sec = fut.result()
                results_by_slug[slug] = per_sec
            except Exception as exc:
                failed_slugs.append((meta["slug"], str(exc)))

    if failed_slugs:
        raise RuntimeError(f"Bazı hat sayfaları okunamadı: {failed_slugs}")

    # /hatlar görsel sırasını koruyarak gün bölümlerini oluştur
    section_routes: dict[str, list[dict[str, Any]]] = {"weekday": [], "friday": [], "weekend": []}
    seen_per_sec: dict[str, set[str]] = {"weekday": set(), "friday": set(), "weekend": set()}

    for meta in route_metas:
        per_sec = results_by_slug.get(meta["slug"], {})
        for sec_key, route_obj in per_sec.items():
            code = route_obj["code"]
            if code in seen_per_sec[sec_key]:
                continue
            seen_per_sec[sec_key].add(code)
            section_routes[sec_key].append(route_obj)

    new_weekday = build_section("weekday", section_routes["weekday"], existing.get("weekday") if existing else None, today_label)
    new_friday = build_section("friday", section_routes["friday"], existing.get("friday") if existing else None, today_label)
    new_weekend = build_section("weekend", section_routes["weekend"], existing.get("weekend") if existing else None, today_label)

    # Ana sayfa hat uyarıları + /duyurular (geçici hata olursa mevcut duyuruları koru)
    announcements: list[dict[str, Any]] = []
    try:
        home_html = fetch_text(BASE_URL)
        announcements.extend(extract_homepage_alerts(home_html))
    except Exception as exc:
        print(f"Ana sayfa hat uyarıları okunamadı (atlanıyor): {exc}", flush=True)

    try:
        duyurular_html = fetch_text(DUYURULAR_URL)
        existing_ids = {a["id"] for a in announcements}
        for item in extract_duyurular(duyurular_html, limit=6):
            if item["id"] not in existing_ids:
                announcements.append(item)
                existing_ids.add(item["id"])
    except Exception as exc:
        print(f"/duyurular sayfası okunamadı (atlanıyor): {exc}", flush=True)
        if not announcements and existing:
            announcements = list(existing.get("announcements") or [])

    # Sefer saati değişiklik geçmişini güncelle
    # Not: Eski WordPress PDF kaynağından yeni web kaynağına ilk geçişte toplu sahte fark
    # oluşturmamak için yalnızca aynı kaynaktan (ulasim.canakkale.bel.tr/hatlar) gelen
    # önceki bölümlerle kıyasla.
    schedule_changes = list((existing.get("scheduleChanges") or []) if existing else [])
    seen_batch_ids = {c.get("id") for c in schedule_changes}

    comparisons = [
        ("weekday", "Hafta İçi", existing.get("weekday") if existing else None, new_weekday),
        ("friday", "Cuma", existing.get("friday") if existing else None, new_friday),
        ("weekend", "Hafta Sonu", existing.get("weekend") if existing else None, new_weekend),
    ]
    new_batches = []
    for day_key, day_label, old_sec, new_sec in comparisons:
        if not old_sec or (old_sec.get("sourceUrl") or "") != HATLAR_URL:
            continue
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

    if args.dry_run:
        print("\n[DRY-RUN] Doğrulama başarıyla geçti, dosyalara yazılmadı.")
    else:
        # İçerik değişmemişse boş commit atmamak için mevcut dosyayı koru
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
            parent = os.path.dirname(target)
            if parent:
                os.makedirs(parent, exist_ok=True)
            with open(target, "w", encoding="utf-8") as f:
                json.dump(output, f, ensure_ascii=False, indent=2)
            print(f"Yazıldı: {target}")

    for sec_key in ("weekday", "friday", "weekend"):
        sec = output[sec_key]
        print(f"\n=== {sec['title']} ({len(sec['routes'])} hat • {sec['period']}) ===")
        for r in sec["routes"]:
            bld_cnt = sum(1 for d in r["directions"] for tr in d["trips"] if tr["bld"])
            tot_cnt = sum(len(d["trips"]) for d in r["directions"])
            print(
                f"  {r['code']:6s} | {r['name'][:34]:34s} | "
                f"{len(r['directions'])} yön | {tot_cnt:3d} sefer (BLD: {bld_cnt:3d}) | not: {len(r['notes'])}"
            )

    print(f"\n=== Ulaşım Duyuruları: {len(output['announcements'])} kayıt ===")
    for a in output["announcements"]:
        print(f"  [urgent={a['urgent']}] {a['text'].splitlines()[0][:110]}")


if __name__ == "__main__":
    main()
