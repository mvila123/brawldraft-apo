#!/usr/bin/env python3
"""Descarga los íconos de todos los brawlers a brawler_icons/{KEY}.png.

La clave (KEY) se normaliza igual que en la app:
  - sin tildes, MAYÚSCULAS
  - & -> _AND_
  - [^A-Z0-9]+ -> _
  - se quitan guiones bajos al inicio/final
"""
import json
import os
import re
import sys
import unicodedata
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

API = "https://api.brawlapi.com/v1"
OUT = "brawler_icons"
UA = "BrawlDraft/4.1 (+icons-downloader)"


def norm_key(s: str) -> str:
    s = unicodedata.normalize("NFD", str(s))
    s = "".join(ch for ch in s if not unicodedata.combining(ch))
    s = s.upper().replace("&", "_AND_")
    return re.sub(r"[^A-Z0-9]+", "_", s).strip("_")


def fetch(url: str, timeout: int = 30) -> bytes:
    req = Request(url, headers={"User-Agent": UA})
    with urlopen(req, timeout=timeout) as r:
        return r.read()


def main():
    print(f"Fetching roster from {API}/brawlers ...")
    try:
        data = json.loads(fetch(API + "/brawlers").decode("utf-8"))
    except (HTTPError, URLError) as e:
        print(f"ERROR: cannot fetch brawlers list: {e}", file=sys.stderr)
        sys.exit(1)

    arr = data if isinstance(data, list) else data.get("list", [])
    print(f"Roster: {len(arr)} brawlers")

    os.makedirs(OUT, exist_ok=True)
    ok = skipped = failed = 0

    for b in arr:
        name = b.get("name")
        # BrawlAPI puede usar imageUrl, image o portrait según la versión
        url = b.get("imageUrl") or b.get("image") or b.get("portrait")
        if not name or not url:
            skipped += 1
            continue

        fname = os.path.join(OUT, norm_key(name) + ".png")
        # Si ya existe y pesa más de 500 bytes, no se vuelve a descargar
        if os.path.exists(fname) and os.path.getsize(fname) > 500:
            skipped += 1
            continue

        try:
            blob = fetch(url)
            if len(blob) < 500:
                print(f"  skip {name}: tiny file ({len(blob)} bytes)")
                skipped += 1
                continue
            with open(fname, "wb") as f:
                f.write(blob)
            ok += 1
        except (HTTPError, URLError) as e:
            print(f"  fail {name}: {e}")
            failed += 1

    print(f"OK: {ok} nuevos, {skipped} ya existentes, {failed} fallaron -> {OUT}/")
    if ok == 0 and failed > 0 and skipped == 0:
        sys.exit(1)


if __name__ == "__main__":
    main()