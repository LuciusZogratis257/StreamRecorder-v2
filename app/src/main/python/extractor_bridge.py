import json
import os
import threading
import time
import traceback

_state_lock = threading.Lock()
_stop_flag = False
_pause_event = threading.Event()
_pause_event.set()


def request_stop():
    global _stop_flag
    with _state_lock:
        _stop_flag = True
    _pause_event.set()


def set_paused(paused: bool):
    if paused:
        _pause_event.clear()
    else:
        _pause_event.set()


def _reset_flags():
    global _stop_flag
    with _state_lock:
        _stop_flag = False
    _pause_event.set()


def _should_stop() -> bool:
    with _state_lock:
        return _stop_flag


def get_versions() -> str:
    result = {}
    try:
        import yt_dlp
        result["yt_dlp"] = yt_dlp.version.__version__
    except Exception as e:
        result["yt_dlp_error"] = str(e)
    try:
        import streamlink
        result["streamlink"] = streamlink.__version__
    except Exception as e:
        result["streamlink_error"] = str(e)
    return json.dumps(result)


def _detect_format(url: str, ext: str = "", protocol: str = "") -> str:
    u = (url or "").lower()
    e = (ext or "").lower()
    p = (protocol or "").lower()
    if ".mpd" in u or "dash" in p or e == "mpd":
        return "DASH"
    if ".flv" in u or e == "flv":
        return "FLV"
    if ".m3u8" in u or "m3u8" in p or "hls" in p:
        return "HLS"
    return "HTTP"


def extract_with_ytdlp(url: str, headers_json: str, cookie_file: str = "", ffmpeg_path: str = "") -> str:
    try:
        import yt_dlp
        headers = json.loads(headers_json) if headers_json else {}
        opts = {
            "quiet": True,
            "no_warnings": True,
            "noplaylist": True,
            "skip_download": True,
            "no_color": True,
            "socket_timeout": 20,
            "retries": 3,
            "http_headers": headers,
        }
        if cookie_file and os.path.exists(cookie_file):
            opts["cookiefile"] = cookie_file
        if ffmpeg_path and os.path.exists(ffmpeg_path):
            opts["ffmpeg_location"] = ffmpeg_path

        with yt_dlp.YoutubeDL(opts) as ydl:
            info = ydl.extract_info(url, download=False)
            if info and "entries" in info and info["entries"]:
                info = next((x for x in info["entries"] if x), info)

        title = (info.get("title") or info.get("uploader") or info.get("channel") or "stream") if info else "stream"
        uploader = (info.get("uploader") or info.get("channel") or info.get("uploader_id") or "") if info else ""
        streams = []

        formats = (info.get("formats") or []) if info else []
        for f in formats:
            f_url = f.get("url")
            if not f_url:
                continue
            width = f.get("width") or 0
            height = f.get("height") or 0
            fps = f.get("fps") or 0
            tbr = f.get("tbr") or 0
            vcodec = f.get("vcodec") or ""
            acodec = f.get("acodec") or ""
            if height > 0:
                fps_txt = f"{int(round(fps))}" if fps and fps >= 45 else ""
                label = f"{height}p{fps_txt}"
            elif vcodec == "none" and acodec != "none":
                label = "Audio Only"
            else:
                label = f.get("format_note") or f.get("format_id") or "Best"

            res = f"{width}x{height}" if width > 0 and height > 0 else ("Audio" if label == "Audio Only" else "")
            f_headers = dict(headers)
            if f.get("http_headers"):
                f_headers.update(f["http_headers"])

            streams.append({
                "url": f_url,
                "label": label,
                "resolution": res,
                "bitrateKbps": int(tbr) if tbr else 0,
                "fps": int(round(fps)) if fps else 0,
                "format": _detect_format(f_url, f.get("ext", ""), f.get("protocol", "")),
                "source": "YT_DLP",
                "formatId": str(f.get("format_id") or ""),
                "codecs": f"{vcodec}/{acodec}".strip("/"),
                "headers": f_headers,
            })

        # Sort highest resolution and bitrate first
        streams.sort(key=lambda s: (
            1 if s["label"] != "Audio Only" else 0,
            s["fps"],
            int(s["resolution"].split("x")[1]) if "x" in s["resolution"] else 0,
            s["bitrateKbps"],
        ), reverse=True)

        return json.dumps({
            "ok": True,
            "title": title,
            "channel": uploader,
            "streams": streams,
        })
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e), "trace": traceback.format_exc()[-500:]})


def extract_with_streamlink(url: str, headers_json: str, cookies_json: str, ffmpeg_path: str = "") -> str:
    try:
        from streamlink import Streamlink
        headers = json.loads(headers_json) if headers_json else {}
        cookies = json.loads(cookies_json) if cookies_json else {}

        session = Streamlink()
        session.set_option("http-timeout", 20.0)
        session.set_option("stream-segment-attempts", 10)
        if headers:
            session.set_option("http-headers", headers)
        if cookies:
            session.set_option("http-cookies", cookies)
        if ffmpeg_path and os.path.exists(ffmpeg_path):
            session.set_option("ffmpeg-ffmpeg", ffmpeg_path)

        found = session.streams(url)
        streams = []
        for name, st in found.items():
            if name in ("best", "worst"):
                continue
            s_url = getattr(st, "url", None) or url
            s_type = st.shortname() if hasattr(st, "shortname") else "hls"
            fmt = "HLS"
            if "dash" in s_type:
                fmt = "DASH"
            elif "http" in s_type and ".flv" in str(s_url).lower():
                fmt = "FLV"
            elif "http" in s_type:
                fmt = "HTTP"

            # Attempt to derive resolution text from Streamlink stream name (e.g. 1080p60)
            res = ""
            fps = 0
            if name.endswith("p60"):
                res = name[:-3]
                fps = 60
            elif "audio" in name.lower():
                res = "Audio"
            elif name.endswith("p"):
                res = name[:-1]

            streams.append({
                "url": str(s_url),
                "label": name,
                "resolution": res,
                "bitrateKbps": 0,
                "fps": fps,
                "format": fmt,
                "source": "STREAMLINK",
                "formatId": name,
                "codecs": s_type,
                "headers": headers,
            })

        return json.dumps({"ok": True, "streams": streams})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e), "trace": traceback.format_exc()[-500:]})


def record_with_streamlink(
    page_url: str,
    quality_name: str,
    output_path: str,
    headers_json: str,
    cookies_json: str,
    ffmpeg_path: str,
    listener,
) -> str:
    _reset_flags()
    try:
        from streamlink import Streamlink
        headers = json.loads(headers_json) if headers_json else {}
        cookies = json.loads(cookies_json) if cookies_json else {}

        session = Streamlink()
        session.set_option("http-timeout", 25.0)
        session.set_option("stream-segment-attempts", 10)
        session.set_option("stream-segment-timeout", 20.0)
        session.set_option("hls-live-edge", 3)
        if headers:
            session.set_option("http-headers", headers)
        if cookies:
            session.set_option("http-cookies", cookies)
        if ffmpeg_path and os.path.exists(ffmpeg_path):
            session.set_option("ffmpeg-ffmpeg", ffmpeg_path)

        streams = session.streams(page_url)
        if not streams:
            return json.dumps({"ok": False, "error": "Streamlink no encontro streams"})

        chosen = streams.get(quality_name) or streams.get("best") or next(iter(streams.values()))
        listener.onLog(f"Streamlink usando calidad: {quality_name if quality_name in streams else 'best'}")

        os.makedirs(os.path.dirname(output_path), exist_ok=True)
        total_bytes = 0
        start_ts = time.time()
        last_report = start_ts
        last_bytes = 0
        retries = 0
        max_retries = 10

        with open(output_path, "wb") as out:
            while not _should_stop():
                fd = None
                try:
                    fd = chosen.open()
                    retries = 0
                    while not _should_stop():
                        if not _pause_event.is_set():
                            time.sleep(0.25)
                            continue
                        chunk = fd.read(65536)
                        if not chunk:
                            break
                        out.write(chunk)
                        total_bytes += len(chunk)
                        now = time.time()
                        if now - last_report >= 0.8:
                            dt = max(now - last_report, 0.001)
                            speed = int((total_bytes - last_bytes) / dt)
                            elapsed = int(now - start_ts)
                            listener.onProgress(total_bytes, speed, elapsed, retries)
                            last_report = now
                            last_bytes = total_bytes
                    break
                except Exception as inner_err:
                    retries += 1
                    listener.onLog(f"Streamlink reintento {retries}/{max_retries}: {inner_err}")
                    if retries >= max_retries:
                        if total_bytes > 0:
                            break
                        raise
                    time.sleep(min(2 * retries, 10))
                finally:
                    if fd is not None:
                        try:
                            fd.close()
                        except Exception:
                            pass

        return json.dumps({"ok": total_bytes > 0, "bytes": total_bytes, "path": output_path})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e), "trace": traceback.format_exc()[-500:]})


def record_with_ytdlp(
    target_url: str,
    format_id: str,
    output_path: str,
    headers_json: str,
    cookie_file: str,
    ffmpeg_path: str,
    listener,
) -> str:
    _reset_flags()
    try:
        import yt_dlp
        headers = json.loads(headers_json) if headers_json else {}
        os.makedirs(os.path.dirname(output_path), exist_ok=True)
        start_ts = time.time()

        class StopError(Exception):
            pass

        def hook(d):
            if _should_stop():
                raise StopError("Detenido por usuario")
            while not _pause_event.is_set() and not _should_stop():
                time.sleep(0.25)
            downloaded = int(d.get("downloaded_bytes") or 0)
            speed = int(d.get("speed") or 0)
            elapsed = int(time.time() - start_ts)
            listener.onProgress(downloaded, speed, elapsed, 0)

        opts = {
            "outtmpl": output_path,
            "format": format_id if format_id else "best",
            "noplaylist": True,
            "no_color": True,
            "quiet": True,
            "retries": 10,
            "fragment_retries": 10,
            "hls_use_mpegts": True,
            "overwrites": True,
            "http_headers": headers,
            "progress_hooks": [hook],
        }
        if cookie_file and os.path.exists(cookie_file):
            opts["cookiefile"] = cookie_file
        if ffmpeg_path and os.path.exists(ffmpeg_path):
            opts["ffmpeg_location"] = ffmpeg_path

        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                ydl.download([target_url])
        except StopError:
            listener.onLog("yt-dlp detenido por el usuario")

        final_path = output_path
        if not os.path.exists(final_path) and os.path.exists(output_path + ".part"):
            final_path = output_path + ".part"

        size = os.path.getsize(final_path) if os.path.exists(final_path) else 0
        return json.dumps({"ok": size > 0, "bytes": size, "path": final_path})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e), "trace": traceback.format_exc()[-500:]})
