import json
import os
import re
import threading
import time
import traceback

_state_lock = threading.Lock()
_sessions = {}


def _get_session_ctrl(session_id: str = "default"):
    sid = str(session_id or "default")
    with _state_lock:
        ctrl = _sessions.get(sid)
        if ctrl is None:
            ev = threading.Event()
            ev.set()
            ctrl = {"stop": False, "pause": ev}
            _sessions[sid] = ctrl
        return ctrl


def request_stop(session_id: str = "default"):
    if session_id == "__ALL__":
        with _state_lock:
            for ctrl in _sessions.values():
                ctrl["stop"] = True
                ctrl["pause"].set()
        return
    ctrl = _get_session_ctrl(session_id)
    with _state_lock:
        ctrl["stop"] = True
    ctrl["pause"].set()


def set_paused(paused: bool, session_id: str = "default"):
    ctrl = _get_session_ctrl(session_id)
    if paused:
        ctrl["pause"].clear()
    else:
        ctrl["pause"].set()


def _reset_flags(session_id: str = "default"):
    ctrl = _get_session_ctrl(session_id)
    with _state_lock:
        ctrl["stop"] = False
    ctrl["pause"].set()


def _should_stop(session_id: str = "default") -> bool:
    ctrl = _get_session_ctrl(session_id)
    with _state_lock:
        return bool(ctrl["stop"])


def _is_paused(session_id: str = "default") -> bool:
    ctrl = _get_session_ctrl(session_id)
    return not ctrl["pause"].is_set()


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


def _norm_user(val: str) -> str:
    return (val or "").strip().lstrip("@").lower()


def _extract_expected_tiktok_user(url: str) -> str:
    m = re.search(r"tiktok\.com/@([^/?#]+)", url or "", re.IGNORECASE)
    return _norm_user(m.group(1)) if m else ""


def _is_tiktok_url(url: str) -> bool:
    return "tiktok.com" in (url or "").lower()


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


def _extract_room_id(info: dict, url: str) -> str:
    for key in ("room_id", "live_id", "id"):
        v = str(info.get(key) or "").strip()
        if v.isdigit() and len(v) >= 8:
            return v
    m = re.search(r"room_id=(\d+)", url or "")
    return m.group(1) if m else str(info.get("id") or "")


def _probe_tiktok_webcast_api(expected: str, headers: dict, steps: list) -> dict:
    """Consulta de respaldo room_id/is_live usando las mismas cookies y User-Agent del WebView."""
    api_url = f"https://www.tiktok.com/api-live/user/room/?aid=1988&sourceType=54&uniqueId={expected}"
    try:
        import requests
        req_headers = dict(headers)
        req_headers.setdefault("Accept", "application/json, text/plain, */*")
        req_headers.setdefault("Referer", f"https://www.tiktok.com/@{expected}/live")
        req_headers.setdefault("Origin", "https://www.tiktok.com")
        resp = requests.get(api_url, headers=req_headers, timeout=15)
        raw_text = (resp.text or "")[:1000]
        steps.append(f"API room/info HTTP {resp.status_code} ({len(resp.text or '')} chars)")
        if resp.status_code != 200 or not resp.text.strip():
            return {"ok": False, "status": "UNVERIFIED", "raw": f"HTTP {resp.status_code}: {raw_text}"}
        data = resp.json()
        payload = data.get("data") or {}
        user_obj = payload.get("user") or {}
        live_room = payload.get("liveRoom") or {}
        room_id = str(user_obj.get("roomId") or live_room.get("roomId") or "").strip()
        resolved = _norm_user(user_obj.get("uniqueId") or "")
        room_status = live_room.get("status")
        title = str(live_room.get("title") or "").strip()

        pull_url = ""
        quality_label = "Best"
        resolution = ""
        bitrate_kbps = 0
        stream_data_str = ((live_room.get("streamData") or {}).get("pull_data") or {}).get("stream_data") or ""
        if stream_data_str:
            try:
                sd = json.loads(stream_data_str)
                d_map = sd.get("data") or {}
                for pref in ("origin", "uhd", "hd", "sd", "ld"):
                    entry = (d_map.get(pref) or {}).get("main") or {}
                    cand = entry.get("hls") or entry.get("flv") or ""
                    if cand:
                        pull_url = cand
                        quality_label = pref.upper()
                        sdk_raw = entry.get("sdk_params")
                        if sdk_raw:
                            try:
                                sdk = json.loads(sdk_raw) if isinstance(sdk_raw, str) else sdk_raw
                                res_val = str(sdk.get("resolution") or "").strip()
                                if re.match(r"^\d+x\d+$", res_val):
                                    resolution = res_val
                                vbr = int(sdk.get("vbitrate") or 0)
                                if vbr > 0:
                                    bitrate_kbps = vbr // 1000 if vbr > 20000 else vbr
                            except Exception:
                                pass
                        break
            except Exception:
                pass
        if not pull_url:
            pull_url = str(live_room.get("hls_pull_url") or live_room.get("flv_pull_url") or "").strip()

        steps.append(f"API room/info → @{resolved or '?'} room_id={room_id or '-'} status={room_status} url={'sí' if pull_url else 'no'}")

        if not resolved and not room_id:
            return {"ok": False, "status": "UNVERIFIED", "raw": raw_text}

        if room_status == 2:
            return {
                "ok": bool(pull_url),
                "status": "VERIFIED" if pull_url else "UNVERIFIED",
                "resolvedUser": resolved or expected,
                "roomId": room_id,
                "title": title,
                "isLive": True,
                "m3u8Url": pull_url,
                "qualityLabel": quality_label,
                "resolution": resolution,
                "bitrateKbps": bitrate_kbps,
                "raw": raw_text,
            }
        if room_status == 4:
            return {
                "ok": False,
                "status": "OFFLINE",
                "resolvedUser": resolved or expected,
                "roomId": room_id,
                "title": title,
                "isLive": False,
                "raw": raw_text,
            }
        return {
            "ok": False,
            "status": "UNVERIFIED",
            "resolvedUser": resolved,
            "roomId": room_id,
            "title": title,
            "isLive": False,
            "raw": raw_text,
        }
    except Exception as e:
        msg = f"API room/info error: {e}"
        steps.append(msg[:300])
        return {"ok": False, "status": "UNVERIFIED", "raw": msg[:1000]}


def resolve_tiktok_live(url: str, headers_json: str, cookie_file: str = "", ffmpeg_path: str = "") -> str:
    steps = [f"Entrada TikTok: {url}"]
    expected = _extract_expected_tiktok_user(url)
    if not expected:
        msg = "URL de TikTok sin @usuario (prohibido usar pestaña LIVE o recomendados)"
        steps.append(f"ABORTADO: {msg}")
        return json.dumps({
            "ok": False, "inputUrl": url, "status": "OFFLINE",
            "rejectReason": msg, "rawResponse": url, "steps": steps,
        })

    steps.append(f"Usuario esperado: @{expected}")
    import yt_dlp
    base_headers = json.loads(headers_json) if headers_json else {}
    base_headers.setdefault("Referer", "https://www.tiktok.com/")
    base_headers.setdefault("Origin", "https://www.tiktok.com")

    # 2 intentos yt-dlp: el segundo fuerza explícitamente cookies/UA del WebView
    last_raw = ""
    last_err = ""
    info = None
    for attempt in (1, 2):
        opts = {
            "quiet": True,
            "no_warnings": True,
            "noplaylist": True,
            "skip_download": True,
            "extract_flat": False,
            "no_color": True,
            "socket_timeout": 20,
            "retries": 2,
            "http_headers": dict(base_headers),
        }
        if cookie_file and os.path.exists(cookie_file):
            opts["cookiefile"] = cookie_file

        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                info = ydl.extract_info(url, download=False)
            if info:
                has_core = bool(info.get("uploader") or info.get("uploader_id") or info.get("room_id") or info.get("formats"))
                steps.append(f"yt-dlp intento {attempt}: respuesta obtenida (datos={'completos' if has_core else 'vacíos'})")
                if has_core or attempt == 2:
                    break
                info = None
            else:
                last_raw = "extract_info devolvió None/vacío"
                steps.append(f"yt-dlp intento {attempt}: vacío")
        except Exception as e:
            last_err = str(e)
            last_raw = last_err[:1000]
            steps.append(f"yt-dlp intento {attempt} error: {last_err[:300]}")
        if attempt == 1:
            time.sleep(1.2)

    def _try_api_fallback(prev_raw: str):
        api_res = _probe_tiktok_webcast_api(expected, base_headers, steps)
        if api_res.get("ok") and api_res.get("m3u8Url"):
            steps.append(f"VERIFIED (API WebView): {api_res.get('qualityLabel', 'Best')} room_id={api_res.get('roomId', '')}")
            return json.dumps({
                "ok": True, "inputUrl": url, "expectedUser": expected,
                "resolvedUser": api_res.get("resolvedUser", expected),
                "title": api_res.get("title", ""), "isLive": True,
                "roomId": api_res.get("roomId", ""), "m3u8Url": api_res["m3u8Url"],
                "qualityLabel": api_res.get("qualityLabel", "Best"),
                "resolution": api_res.get("resolution", ""),
                "bitrateKbps": int(api_res.get("bitrateKbps") or 0),
                "headers": base_headers,
                "status": "VERIFIED", "rawResponse": "", "steps": steps,
            })
        if api_res.get("status") == "OFFLINE":
            msg = "TikTok confirmó vía API que este usuario está offline"
            steps.append(f"OFFLINE: {msg}")
            return json.dumps({
                "ok": False, "inputUrl": url, "expectedUser": expected,
                "resolvedUser": api_res.get("resolvedUser", expected),
                "title": api_res.get("title", ""), "isLive": False,
                "roomId": api_res.get("roomId", ""), "status": "OFFLINE",
                "rejectReason": msg,
                "rawResponse": (api_res.get("raw") or prev_raw)[:1000],
                "steps": steps,
            })
        return None

    if not info:
        err_low = last_err.lower()
        clearly_offline = any(k in err_low for k in (
            "is not currently live", "not currently live", "room has ended",
            "user is offline", "is offline", "live has ended",
        ))
        api_override = _try_api_fallback(last_raw)
        if api_override:
            return api_override

        status = "OFFLINE" if clearly_offline else "UNVERIFIED"
        reason = (
            "TikTok indicó que este usuario está offline"
            if clearly_offline
            else "No pude verificar con yt-dlp (respuesta vacía o error). Puedes grabar desde el WebView."
        )
        steps.append(f"{status}: {reason} | raw={last_raw[:300]}")
        return json.dumps({
            "ok": False, "inputUrl": url, "expectedUser": expected,
            "status": status, "rejectReason": reason,
            "rawResponse": last_raw, "steps": steps,
        })

    if "entries" in info and info["entries"]:
        last_raw = json.dumps({"entries_count": len(info["entries"]), "webpage_url": info.get("webpage_url")})
        msg = "TikTok devolvió una lista/recomendados en vez de un live directo"
        steps.append(f"REDIRECT_MISMATCH: {msg} | raw={last_raw}")
        return json.dumps({
            "ok": False, "inputUrl": url, "expectedUser": expected,
            "status": "REDIRECT_MISMATCH", "rejectReason": msg,
            "rawResponse": last_raw, "steps": steps,
        })

    formats = info.get("formats") or []
    webpage_url = str(info.get("webpage_url") or "")
    redirected_user = _extract_expected_tiktok_user(webpage_url)
    candidates_raw = [
        redirected_user,
        info.get("uploader_id") or "",
        info.get("uploader") or "",
        info.get("channel") or "",
        info.get("channel_id") or "",
    ]
    norm_candidates = [_norm_user(c) for c in candidates_raw if _norm_user(c)]
    resolved_user = redirected_user or _norm_user(
        info.get("uploader") or info.get("uploader_id") or info.get("channel") or ""
    )
    raw_is_live = info.get("is_live")
    live_status = str(info.get("live_status") or "").lower()
    is_live = bool(raw_is_live is True or live_status == "is_live")
    title = str(info.get("title") or "").strip()
    room_id = _extract_room_id(info, webpage_url)

    raw_snapshot = json.dumps({
        "webpage_url": webpage_url,
        "uploader": info.get("uploader"),
        "uploader_id": info.get("uploader_id"),
        "channel": info.get("channel"),
        "is_live": raw_is_live,
        "live_status": live_status,
        "room_id": room_id,
        "title": title,
        "formats_count": len(formats),
    }, ensure_ascii=False)[:1000]

    steps.append(f"yt-dlp → @{resolved_user or '?'} is_live={is_live} status='{live_status}' room_id={room_id or '-'} formats={len(formats)}")

    # Datos vacíos = NO pude verificar (reintentar API con cookies/UA WebView antes de rendirse)
    if not resolved_user and not room_id and live_status not in ("not_live", "was_live", "is_upcoming"):
        api_override = _try_api_fallback(raw_snapshot)
        if api_override:
            return api_override
        msg = "No pude verificar (TikTok devolvió datos vacíos: @?, room_id -)"
        steps.append(f"UNVERIFIED: {msg} | raw={raw_snapshot}")
        return json.dumps({
            "ok": False, "inputUrl": url, "expectedUser": expected,
            "resolvedUser": "", "title": title, "isLive": False, "roomId": "",
            "status": "UNVERIFIED", "rejectReason": msg,
            "rawResponse": raw_snapshot, "steps": steps,
        })

    # Redirección clara a otro usuario distinto
    if resolved_user and ((redirected_user and redirected_user != expected) or (expected not in norm_candidates)):
        msg = f"TikTok redirigió a otro live (@{resolved_user} ≠ @{expected})"
        steps.append(f"REDIRECT_MISMATCH: {msg} | raw={raw_snapshot}")
        return json.dumps({
            "ok": False, "inputUrl": url, "expectedUser": expected,
            "resolvedUser": resolved_user, "title": title, "isLive": is_live, "roomId": room_id,
            "status": "REDIRECT_MISMATCH", "rejectReason": msg,
            "rawResponse": raw_snapshot, "steps": steps,
        })

    # Respuesta explícita de offline (si room_id está vacío y live_status vacío, NO bloquear como offline)
    if not is_live:
        explicit_status_offline = live_status in ("not_live", "was_live", "is_upcoming")
        explicit_bool_offline = (raw_is_live is False and bool(room_id) and bool(resolved_user))
        if not explicit_status_offline and not explicit_bool_offline:
            api_override = _try_api_fallback(raw_snapshot)
            if api_override:
                return api_override
        st = "OFFLINE" if ((explicit_status_offline or explicit_bool_offline) and resolved_user) else "UNVERIFIED"
        msg = (
            "TikTok confirmó que este usuario está offline"
            if st == "OFFLINE"
            else "No pude verificar si está en vivo (datos incompletos de TikTok)"
        )
        steps.append(f"{st}: {msg} | raw={raw_snapshot}")
        return json.dumps({
            "ok": False, "inputUrl": url, "expectedUser": expected,
            "resolvedUser": resolved_user, "title": title, "isLive": False, "roomId": room_id,
            "status": st, "rejectReason": msg,
            "rawResponse": raw_snapshot, "steps": steps,
        })

    playable = [
        f for f in formats
        if f.get("url") and (
            ".m3u8" in str(f.get("url")).lower()
            or "m3u8" in str(f.get("protocol") or "").lower()
            or ".flv" in str(f.get("url")).lower()
            or str(f.get("ext") or "").lower() == "flv"
        )
    ]
    if not playable:
        api_override = _try_api_fallback(raw_snapshot)
        if api_override:
            return api_override
        msg = "Live confirmado, pero yt-dlp no devolvió .m3u8 ni .flv (usa WebView)"
        steps.append(f"UNVERIFIED: {msg} | raw={raw_snapshot}")
        return json.dumps({
            "ok": False, "inputUrl": url, "expectedUser": expected,
            "resolvedUser": resolved_user, "title": title, "isLive": True, "roomId": room_id,
            "status": "UNVERIFIED", "rejectReason": msg,
            "rawResponse": raw_snapshot, "steps": steps,
        })

    def _parse_wh(fmt: dict):
        w = int(fmt.get("width") or 0)
        h = int(fmt.get("height") or 0)
        if (w <= 0 or h <= 0) and fmt.get("resolution"):
            m = re.match(r"^\s*(\d+)\s*x\s*(\d+)\s*$", str(fmt.get("resolution")))
            if m:
                w, h = int(m.group(1)), int(m.group(2))
        return w, h

    def _parse_tbr(fmt: dict) -> float:
        tbr = fmt.get("tbr")
        if tbr:
            return float(tbr)
        return float((fmt.get("vbr") or 0) + (fmt.get("abr") or 0))

    def _tiktok_tier_rank(fmt: dict) -> int:
        hint = " ".join([
            str(fmt.get("format_id") or ""),
            str(fmt.get("format_note") or ""),
            str(fmt.get("url") or "").split("?")[0],
        ]).lower()
        if "origin" in hint:
            return 5
        if any(k in hint for k in ("uhd", "fhd", "full_hd", "fullhd", "1080")):
            return 4
        if re.search(r"(^|[-_/])hd($|[-_/])", hint) or "720" in hint:
            return 3
        if re.search(r"(^|[-_/])sd($|[-_/])", hint) or "540" in hint or "480" in hint:
            return 2
        if re.search(r"(^|[-_/])ld($|[-_/])", hint) or "360" in hint:
            return 1
        return 0

    def _format_sort_key(f: dict):
        is_hls = 1 if ".m3u8" in str(f.get("url") or "").lower() else 0
        _, h = _parse_wh(f)
        fps_val = float(f.get("fps") or 0)
        tbr_val = _parse_tbr(f)
        tier = _tiktok_tier_rank(f)
        return (
            is_hls,
            h,
            tier if h == 0 else 0,
            fps_val,
            tbr_val,
            tier,
        )

    playable.sort(key=_format_sort_key, reverse=True)
    best = playable[0]
    w, h = _parse_wh(best)
    fps = int(round(best.get("fps") or 0))
    tbr_kbps = int(round(_parse_tbr(best)))
    label = f"{h}p{fps if fps >= 45 else ''}" if h > 0 else (best.get("format_note") or best.get("format_id") or "Best")
    out_headers = dict(base_headers)
    if best.get("http_headers"):
        out_headers.update(best["http_headers"])

    steps.append(
        f"VERIFIED: {label} res={f'{w}x{h}' if w > 0 and h > 0 else '-'} tbr={tbr_kbps}kbps "
        f"({len(playable)} formatos) room_id={room_id}"
    )
    return json.dumps({
        "ok": True, "inputUrl": url, "expectedUser": expected,
        "resolvedUser": resolved_user, "title": title, "isLive": True,
        "roomId": room_id, "m3u8Url": best["url"], "qualityLabel": label,
        "resolution": f"{w}x{h}" if w > 0 and h > 0 else "",
        "bitrateKbps": tbr_kbps, "headers": out_headers,
        "status": "VERIFIED", "rawResponse": "", "steps": steps,
    })


def extract_with_ytdlp(url: str, headers_json: str, cookie_file: str = "", ffmpeg_path: str = "") -> str:
    if _is_tiktok_url(url):
        r = json.loads(resolve_tiktok_live(url, headers_json, cookie_file, ffmpeg_path))
        if not r.get("ok"):
            return json.dumps({"ok": False, "error": r.get("rejectReason", ""), "steps": r.get("steps", [])})
        return json.dumps({
            "ok": True,
            "title": r.get("title", ""),
            "channel": r.get("resolvedUser", ""),
            "is_live": True,
            "room_id": r.get("roomId", ""),
            "streams": [{
                "url": r["m3u8Url"],
                "label": r.get("qualityLabel", "Best"),
                "resolution": r.get("resolution", ""),
                "bitrateKbps": r.get("bitrateKbps", 0),
                "fps": 0,
                "format": "HLS",
                "source": "YT_DLP",
                "formatId": "best_hls",
                "codecs": "",
                "headers": r.get("headers", {}),
                "isLive": True,
                "roomId": r.get("roomId", ""),
                "expectedUser": r.get("expectedUser", ""),
                "resolvedUser": r.get("resolvedUser", ""),
            }],
        })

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

        with yt_dlp.YoutubeDL(opts) as ydl:
            info = ydl.extract_info(url, download=False)
            if info and "entries" in info and info["entries"]:
                info = next((x for x in info["entries"] if x), info)

        title = (info.get("title") or info.get("uploader") or "stream") if info else "stream"
        uploader = (info.get("uploader") or info.get("channel") or info.get("uploader_id") or "") if info else ""
        is_live = bool(info and (info.get("is_live") is True or info.get("live_status") == "is_live"))
        streams = []
        raw_formats = (info.get("formats") or []) if info else []
        for f in raw_formats:
            f_url = f.get("url")
            if not f_url:
                continue
            w = f.get("width") or 0
            h = f.get("height") or 0
            fps = f.get("fps") or 0
            tbr = f.get("tbr") or 0
            vcodec = f.get("vcodec") or ""
            acodec = f.get("acodec") or ""
            if h > 0:
                label = f"{h}p{int(round(fps)) if fps and fps >= 45 else ''}"
            elif vcodec == "none" and acodec != "none":
                label = "Audio Only"
            else:
                label = f.get("format_note") or f.get("format_id") or "Best"
            f_headers = dict(headers)
            if f.get("http_headers"):
                f_headers.update(f["http_headers"])
            streams.append({
                "url": f_url,
                "label": label,
                "resolution": f"{w}x{h}" if w > 0 and h > 0 else ("Audio" if label == "Audio Only" else ""),
                "bitrateKbps": int(tbr) if tbr else 0,
                "fps": int(round(fps)) if fps else 0,
                "format": _detect_format(f_url, f.get("ext", ""), f.get("protocol", "")),
                "source": "YT_DLP",
                "formatId": str(f.get("format_id") or ""),
                "codecs": f"{vcodec}/{acodec}".strip("/"),
                "headers": f_headers,
                "isLive": is_live,
                "roomId": _extract_room_id(info, url),
            })

        if not streams and info and info.get("url"):
            direct_url = str(info.get("url"))
            f_headers = dict(headers)
            if info.get("http_headers"):
                f_headers.update(info["http_headers"])
            w = info.get("width") or 0
            h = info.get("height") or 0
            fps = info.get("fps") or 0
            streams.append({
                "url": direct_url,
                "label": f"{h}p" if h > 0 else "Best",
                "resolution": f"{w}x{h}" if w > 0 and h > 0 else "",
                "bitrateKbps": int(info.get("tbr") or 0),
                "fps": int(round(fps)) if fps else 0,
                "format": _detect_format(direct_url, info.get("ext", ""), info.get("protocol", "")),
                "source": "YT_DLP",
                "formatId": str(info.get("format_id") or "best"),
                "codecs": f"{info.get('vcodec') or ''}/{info.get('acodec') or ''}".strip("/"),
                "headers": f_headers,
                "isLive": is_live,
                "roomId": _extract_room_id(info, url),
            })

        streams.sort(key=lambda s: (
            1 if s["label"] != "Audio Only" else 0,
            s["fps"],
            int(s["resolution"].split("x")[1]) if "x" in s["resolution"] else 0,
            s["bitrateKbps"],
        ), reverse=True)
        return json.dumps({"ok": True, "title": title, "channel": uploader, "is_live": is_live, "streams": streams})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e)})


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
        found = session.streams(url)
        streams = []
        for name, st in found.items():
            if name in ("best", "worst"):
                continue
            s_url = getattr(st, "url", None) or url
            s_type = st.shortname() if hasattr(st, "shortname") else "hls"
            fmt = "DASH" if "dash" in s_type else ("FLV" if ".flv" in str(s_url).lower() else "HLS")
            streams.append({
                "url": str(s_url),
                "label": name,
                "resolution": "Audio" if "audio" in name.lower() else name.replace("p60", "").replace("p", ""),
                "bitrateKbps": 0,
                "fps": 60 if name.endswith("p60") else 0,
                "format": fmt,
                "source": "STREAMLINK",
                "formatId": name,
                "codecs": s_type,
                "headers": headers,
            })
        return json.dumps({"ok": True, "streams": streams})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e)})


def record_with_streamlink(page_url, quality_name, output_path, headers_json, cookies_json, ffmpeg_path, listener, session_id="default") -> str:
    _reset_flags(session_id)
    try:
        from streamlink import Streamlink
        headers = json.loads(headers_json) if headers_json else {}
        cookies = json.loads(cookies_json) if cookies_json else {}
        session = Streamlink()
        session.set_option("http-timeout", 25.0)
        session.set_option("stream-segment-attempts", 10)
        session.set_option("hls-live-edge", 3)
        if headers:
            session.set_option("http-headers", headers)
        if cookies:
            session.set_option("http-cookies", cookies)
        streams = session.streams(page_url)
        if not streams:
            return json.dumps({"ok": False, "error": "Streamlink no encontró streams"})
        chosen = streams.get(quality_name) or streams.get("best") or next(iter(streams.values()))
        os.makedirs(os.path.dirname(output_path), exist_ok=True)
        total_bytes, last_bytes, retries = 0, 0, 0
        start_ts = last_report = time.time()
        with open(output_path, "wb") as out:
            while not _should_stop(session_id):
                fd = None
                try:
                    fd = chosen.open()
                    retries = 0
                    while not _should_stop(session_id):
                        if _is_paused(session_id):
                            time.sleep(0.25)
                            continue
                        chunk = fd.read(65536)
                        if not chunk:
                            break
                        out.write(chunk)
                        total_bytes += len(chunk)
                        now = time.time()
                        if now - last_report >= 0.8:
                            listener.onProgress(total_bytes, int((total_bytes - last_bytes) / max(now - last_report, 0.001)), int(now - start_ts), retries)
                            last_report, last_bytes = now, total_bytes
                    break
                except Exception as err:
                    retries += 1
                    listener.onLog(f"Streamlink reintento {retries}/10: {err}")
                    if retries >= 10:
                        if total_bytes > 0:
                            break
                        raise
                    time.sleep(min(2 * retries, 10))
                finally:
                    if fd:
                        try:
                            fd.close()
                        except Exception:
                            pass
        return json.dumps({"ok": total_bytes > 0, "bytes": total_bytes, "path": output_path})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e)})


def record_with_ytdlp(target_url, format_id, output_path, headers_json, cookie_file, ffmpeg_path, listener, session_id="default") -> str:
    _reset_flags(session_id)
    try:
        import yt_dlp
        headers = json.loads(headers_json) if headers_json else {}
        os.makedirs(os.path.dirname(output_path), exist_ok=True)
        start_ts = time.time()

        class StopError(Exception):
            pass

        def hook(d):
            if _should_stop(session_id):
                raise StopError("Detenido por usuario")
            while _is_paused(session_id) and not _should_stop(session_id):
                time.sleep(0.25)
            listener.onProgress(int(d.get("downloaded_bytes") or 0), int(d.get("speed") or 0), int(time.time() - start_ts), 0)

        clean_format = (format_id or "").strip()
        if not clean_format or clean_format == "best_hls" or "+" in clean_format:
            clean_format = "best[protocol^=m3u8]/best[ext=mp4]/best[ext=flv]/best"

        opts = {
            "outtmpl": output_path,
            "format": clean_format,
            "noplaylist": True,
            "no_color": True,
            "quiet": True,
            "retries": 10,
            "fragment_retries": 10,
            "hls_prefer_native": True,
            "hls_use_mpegts": False,
            "prefer_ffmpeg": False,
            "allow_multiple_video_streams": False,
            "allow_multiple_audio_streams": False,
            "fixup": "never",
            "nopostoverwrites": True,
            "overwrites": True,
            "http_headers": headers,
            "progress_hooks": [hook],
        }
        if cookie_file and os.path.exists(cookie_file):
            opts["cookiefile"] = cookie_file
        try:
            with yt_dlp.YoutubeDL(opts) as ydl:
                ydl.download([target_url])
        except StopError:
            listener.onLog("yt-dlp detenido por usuario")
        final_path = output_path if os.path.exists(output_path) else (output_path + ".part")
        size = os.path.getsize(final_path) if os.path.exists(final_path) else 0
        return json.dumps({"ok": size > 0, "bytes": size, "path": final_path})
    except Exception as e:
        return json.dumps({"ok": False, "error": str(e)})
