import json, urllib.request, urllib.parse, os, traceback
os.makedirs("out", exist_ok=True)
rep = open("out/sources.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s); rep.write(s + "\n")
def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "nikamp/1.0 (Android music player)"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.status, r.headers.get("Content-Type"), r.read()
for name, url in [
    ("ccmixter", "https://ccmixter.org/api/query?" + urllib.parse.urlencode({"f": "json", "search": "piano", "limit": 3, "search_type": "any"})),
    ("ccmixter_http", "http://ccmixter.org/api/query?" + urllib.parse.urlencode({"f": "json", "search": "guitar", "limit": 2})),
    ("commons", "https://commons.wikimedia.org/w/api.php?" + urllib.parse.urlencode({
        "action": "query", "format": "json", "generator": "search", "gsrsearch": "filetype:audio beethoven",
        "gsrnamespace": 6, "gsrlimit": 5, "prop": "imageinfo", "iiprop": "url|mime|size|extmetadata",
        "iiextmetadatafilter": "Artist|LicenseShortName|ObjectName"})),
]:
    try:
        st, ct, body = get(url)
        log("=====", name, st, ct, len(body))
        try:
            j = json.loads(body)
            log(json.dumps(j, ensure_ascii=False, indent=1)[:3500])
        except Exception:
            log(body[:1500])
    except Exception:
        log("=====", name, "GREŠKA", traceback.format_exc()[-600:])
# a download test from each
try:
    st, ct, body = get("https://ccmixter.org/api/query?f=json&search=jazz&limit=1")
    j = json.loads(body); f = j[0]["files"][0]["download_url"]
    log("ccmixter download url", f)
    req = urllib.request.Request(f, headers={"User-Agent": "nikamp/1.0"}, method="GET")
    with urllib.request.urlopen(req, timeout=60) as r: log("ccmixter download", r.status, r.headers.get("Content-Type"), len(r.read(200000)))
except Exception:
    log("ccmixter download GREŠKA", traceback.format_exc()[-500:])
rep.close()
