import base64, json, re, struct, tempfile, uuid, zlib
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

APP_BUILD, BUILD_CODE, RTC_ID = "5.25.55", "1588-2996016-prod", "4821937560"
UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"
API = {"superlivechat.tv": "https://api.superlivechat.tv", "superlive.chat": "https://api.spl-live.com"}
GUID_FILE = Path(tempfile.gettempdir()) / ".guid.json"


def post(base, host, path, body, device_id):
    h = {
        "content-type": "application/json", "accept": "application/json",
        "origin": f"https://{host}", "referer": f"https://{host}/",
        "sec-ch-ua": '"Brave";v="159", "Not/A)Brand";v="8", "Chromium";v="159"',
        "sec-ch-ua-mobile": "?1", "sec-ch-ua-platform": '"Android"',
        "sec-fetch-site": "same-site" if host in base else "cross-site",
        "sec-fetch-mode": "cors", "sec-fetch-dest": "empty",
        "user-agent": UA, "accept-language": "es-US,es;q=0.5", "device-id": device_id,
    }
    req = urllib.request.Request(base + path, json.dumps(body).encode(), h, method="POST")
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read())


def get_guid(base, host):
    cache = json.loads(GUID_FILE.read_text()) if GUID_FILE.exists() else {}
    if host not in cache:
        g = post(base, host, "/api/web/device/register", {}, uuid.uuid4().hex).get("guid")
        if not g:
            raise RuntimeError("device/register no devolvió guid")
        cache[host] = g
        GUID_FILE.write_text(json.dumps(cache))
    return cache[host]


def app_id(tok):
    d = zlib.decompress(base64.b64decode(tok[3:] + "=" * (-len(tok[3:]) % 4)))
    p = 2 + struct.unpack_from("<H", d, 0)[0]
    n = struct.unpack_from("<H", d, p)[0]
    return d[p + 2:p + 2 + n].decode()


def resolve(url):
    u = urlparse(url.strip())
    m = re.search(r"/livestream/(\d+)", u.path)
    if not m:
        raise ValueError("No encontré /livestream/<id> en la URL")
    lid, host = m.group(1), u.netloc.removeprefix("www.")
    if host == "livespr.com":
        host = "superlive.chat"
    base = API.get(host, "https://api." + host)
    cp = {
        "os_type": "web", "app_build": APP_BUILD, "app": "superlive", "build_code": BUILD_CODE,
        "app_language": "es", "device_language": "es", "device_preferred_languages": ["es-US"],
        "source_url": f"https://{host}/es/livestream/{lid}",
        "session_source_url": f"https://{host}/es/discover", "referrer": "",
        "incognito": False, "rtc_id": RTC_ID, "web_type": 1, "display_density": "3",
        "display_resolution_width": 360, "display_resolution_height": 780,
    }
    d = post(base, host, "/api/web/livestream/retrieve",
             {"client_params": cp, "livestream_id": lid}, get_guid(base, host))
    sd = d.get("stream_details") or {}
    if not sd.get("agora_channel_token") or sd.get("type") != 1 or not sd.get("is_accepted"):
        raise ValueError("Sin credenciales de canal. Respuesta: " + str(d)[:200])
    return {
        "appId": app_id(sd["agora_channel_token"]),
        "channel": sd["channel_id"],
        "token": sd["agora_channel_token"],
        "uid": sd["agora_id"],
        "mirrored": bool(sd.get("is_mirrored")),
    }
