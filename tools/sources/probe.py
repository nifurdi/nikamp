import urllib.request, os, traceback
os.makedirs("out", exist_ok=True)
rep = open("out/sources.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s); rep.write(s + "\n")
tests = [
 ("cc nikamp UA", "https://ccmixter.org/content/airtone/airtone_-_reFramedAgain.mp3", {"User-Agent": "nikamp/1.0"}),
 ("cc browser UA", "https://ccmixter.org/content/airtone/airtone_-_reFramedAgain.mp3", {"User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36"}),
 ("cc browser+referer", "https://ccmixter.org/content/airtone/airtone_-_reFramedAgain.mp3", {"User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36", "Referer": "https://ccmixter.org/files/airtone/"}),
 ("cc http", "http://ccmixter.org/content/airtone/airtone_-_reFramedAgain.mp3", {"User-Agent": "Mozilla/5.0"}),
 ("commons nikamp UA", "https://upload.wikimedia.org/wikipedia/commons/6/63/Beethoven%2C_Sonata_No._8_in_C_Minor_Pathetique%2C_Op._13_-_II._Adagio_cantabile.ogg", {"User-Agent": "nikamp/1.0 (Android music player; github.com/nifurdi/nikamp)"}),
]
for name, url, h in tests:
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=h), timeout=60) as r:
            log(name, r.status, r.headers.get("Content-Type"), r.headers.get("Content-Length"), len(r.read(300000)), r.geturl())
    except urllib.error.HTTPError as e:
        log(name, "HTTP", e.code, dict(list(e.headers.items())[:8]), e.read(300))
    except Exception:
        log(name, "GREŠKA", traceback.format_exc()[-300:])
rep.close()
