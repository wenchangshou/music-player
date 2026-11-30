#!/usr/bin/env python3
"""Lightweight streaming audio header & tag parser (reads <= 64 KB prefix).

Extracts lossless audio specifications (codec, sampleRate, bitDepth, duration)
and rich tags (including classical WORK, PART, COMPOSER, CONDUCTOR, ENSEMBLE)
from FLAC, MP3 (ID3v2), DSF (DSD), WAV, and M4A/MP4 headers without downloading
full multi-megabyte audio files.
"""
import io
import math
import os
import re
import shutil
import struct
import subprocess
import time

AUDIO_EXTENSIONS = {
    ".flac", ".wav", ".mp3", ".m4a", ".aac", ".alac",
    ".ogg", ".oga", ".opus", ".dsf", ".dff", ".ape", ".wv", ".aif", ".aiff", ".wma",
}

BROWSER_NATIVE_EXTENSIONS = {
    ".flac", ".wav", ".mp3", ".m4a", ".aac", ".ogg", ".oga", ".opus",
}

TRANSCODE_FLAC_EXTENSIONS = {
    ".dsf", ".dff", ".ape", ".wv", ".wma", ".aif", ".aiff", ".alac",
}

MIME_BY_EXT = {
    ".flac": "audio/flac",
    ".wav": "audio/wav",
    ".mp3": "audio/mpeg",
    ".m4a": "audio/mp4",
    ".aac": "audio/aac",
    ".ogg": "audio/ogg",
    ".oga": "audio/ogg",
    ".opus": "audio/ogg",
    ".dsf": "audio/dsf",
    ".dff": "audio/dff",
    ".ape": "audio/ape",
    ".wv": "audio/wavpack",
    ".aif": "audio/aiff",
    ".aiff": "audio/aiff",
    ".wma": "audio/x-ms-wma",
}

FORMAT_BY_EXT = {
    ".flac": ("FLAC", True),
    ".wav": ("WAV", True),
    ".alac": ("ALAC", True),
    ".m4a": ("AAC/ALAC", False),
    ".aac": ("AAC", False),
    ".mp3": ("MP3", False),
    ".ogg": ("OGG", False),
    ".oga": ("OGG", False),
    ".opus": ("OPUS", False),
    ".dsf": ("DSD", True),
    ".dff": ("DSD", True),
    ".ape": ("APE", True),
    ".wv": ("WavPack", True),
    ".aif": ("AIFF", True),
    ".aiff": ("AIFF", True),
    ".wma": ("WMA", False),
}

_FILENAME_NUM_RE = re.compile(
    r"^(?:(?:CD|Disc|Disk)?\s*(\d{1,2})\s*[-._]\s*)?(\d{1,3})\s*(?:[-._)\s]+)\s*(.+)$",
    re.IGNORECASE,
)
_DISC_FOLDER_RE = re.compile(
    r"^(?:CD|Disc|Disk)\s*0*(\d{1,2})(?:\b|\s*[-:：_]\s*(.*))?$|^第\s*(\d{1,2})\s*碟$",
    re.IGNORECASE,
)
_YEAR_RE = re.compile(r"\b((?:19|20)\d{2})\b")


def is_audio_filename(name: str) -> bool:
    if not name or name.startswith("."):
        return False
    ext = os.path.splitext(name)[1].lower()
    return ext in AUDIO_EXTENSIONS


def format_audio_spec(audio_format: str, sample_rate: int = 0, bit_depth: int = 0, bitrate: int = 0, lossless: bool = False):
    fmt = (audio_format or "").upper()
    if fmt in ("AUDIO/FLAC", "FLAC"):
        fmt = "FLAC"
    elif fmt in ("AUDIO/MPEG", "MP3"):
        fmt = "MP3"
    elif fmt in ("AUDIO/WAV", "AUDIO/X-WAV", "WAV"):
        fmt = "WAV"
    elif fmt in ("AUDIO/MP4", "AUDIO/MP4A-LATM"):
        fmt = "ALAC" if lossless else "M4A"

    if fmt == "DSD" or sample_rate >= 2_800_000:
        mult = round(sample_rate / 44100) if sample_rate >= 2_800_000 else 64
        dsd_label = f"DSD{mult}" if mult in (64, 128, 256, 512, 1024) else "DSD"
        return dsd_label, dsd_label, f"{dsd_label} · 无损转流 FLAC"

    rate_str = ""
    if sample_rate > 0:
        khz = sample_rate / 1000.0
        rate_str = f"{int(khz)}kHz" if khz == int(khz) else f"{khz:.1f}kHz"

    if bit_depth > 0 and rate_str:
        badge = f"{bit_depth}-bit/{rate_str}"
        summary = f"{fmt} · {bit_depth}-bit / {rate_str.replace('kHz', ' kHz')}" if fmt else badge
        return fmt, badge, summary
    if rate_str:
        badge = f"{fmt} {rate_str}".strip()
        summary = f"{fmt} · {rate_str.replace('kHz', ' kHz')}" if fmt else rate_str
        return fmt, badge, summary
    if bitrate >= 1000:
        kbps = round(bitrate / 1000)
        badge = f"{kbps}kbps"
        summary = f"{fmt} · {kbps} kbps" if fmt else badge
        return fmt, badge, summary
    return fmt, fmt, fmt


def parse_path_heuristics(rel_path: str, file_name: str, classical: bool = False) -> dict:
    """Derive clean initial metadata purely from folder hierarchy and filename."""
    ext = os.path.splitext(file_name)[1].lower()
    stem = os.path.splitext(file_name)[0].strip()
    fmt, lossless = FORMAT_BY_EXT.get(ext, (ext.lstrip(".").upper(), False))

    disc_num = 0
    track_num = 0
    title = stem

    m = _FILENAME_NUM_RE.match(stem)
    if m:
        if m.group(1):
            disc_num = int(m.group(1))
        track_num = int(m.group(2))
        title = m.group(3).strip()

    # Restore underscores often produced when colons were sanitized for FAT/exFAT/WebDAV filenames
    # e.g. "Schubert_ Piano Sonata No. 17 in D, D.850_ 1. Allegro vivace"
    if "_ " in title:
        title = title.replace("_ ", ": ")

    parts = [p.strip() for p in rel_path.replace("\\", "/").split("/") if p.strip()]
    # parts[-1] is file_name
    dirs = parts[:-1]
    disc_subtitle = ""
    if dirs:
        dm = _DISC_FOLDER_RE.match(dirs[-1])
        if dm:
            d_val = dm.group(1) or dm.group(3)
            if d_val and disc_num == 0:
                disc_num = int(d_val)
            if dm.group(2):
                disc_subtitle = dm.group(2).strip()
            dirs = dirs[:-1]

    album = dirs[-1] if dirs else "未分类专辑"
    artist = dirs[-2] if len(dirs) >= 2 else ""
    if "_ " in album:
        album = album.replace("_ ", ": ")

    # Handle "Artist - Album" folder naming when there's only 1 folder or redundant prefix
    if " - " in album:
        left, right = album.split(" - ", 1)
        if not artist:
            artist = left.strip()
            album = right.strip()
        elif left.strip().lower() == artist.lower():
            album = right.strip()

    year = ""
    ym = _YEAR_RE.search(album)
    if ym:
        year = ym.group(1)

    fmt_norm, badge, summary = format_audio_spec(fmt, 0, 0, 0, lossless)
    return {
        "title": title or stem,
        "artist": artist,
        "album": album,
        "albumArtist": artist,
        "genre": "Classical" if classical else "",
        "year": year,
        "duration": 0,
        "trackNumber": track_num,
        "discNumber": disc_num,
        "lossless": lossless,
        "audioFormat": fmt_norm,
        "audioBadge": badge,
        "audioSummary": summary,
        "bitDepth": 0,
        "sampleRate": 0,
        "bitrate": 0,
        "classical": 1 if classical else 0,
        "composer": "",
        "work": "",
        "part": "",
        "conductor": "",
        "ensemble": "",
        "discSubtitle": disc_subtitle,
    }


def _clean_year(val: str) -> str:
    if not val:
        return ""
    m = re.match(r"^\s*((?:19|20)\d{2})", str(val))
    return m.group(1) if m else ""


def _parse_int_slash(val: str) -> int:
    if not val:
        return 0
    head = str(val).split("/", 1)[0].strip()
    try:
        return max(0, int(head))
    except ValueError:
        return 0


def parse_flac_header(data: bytes, file_size: int = 0) -> dict:
    """Parse FLAC STREAMINFO and VORBIS_COMMENT blocks from prefix bytes."""
    if len(data) < 42 or data[:4] != b"fLaC":
        return {}
    out = {"audioFormat": "FLAC", "lossless": True}
    pos = 4
    total_samples = 0
    sample_rate = 0
    bit_depth = 0

    while pos + 4 <= len(data):
        header = data[pos]
        is_last = (header & 0x80) != 0
        block_type = header & 0x7F
        length = (data[pos + 1] << 16) | (data[pos + 2] << 8) | data[pos + 3]
        pos += 4
        if pos + length > len(data):
            # Partial block at the end of our 64KB window
            if block_type == 4:
                body = data[pos:]
                _parse_vorbis_comment_partial(body, out)
            break
        body = data[pos:pos + length]
        pos += length

        if block_type == 0 and len(body) >= 18:
            # STREAMINFO: bytes 10..17 (64 bits):
            # [20 bits sample rate][3 bits channels-1][5 bits bps-1][36 bits total samples]
            packed = struct.unpack(">Q", body[10:18])[0]
            sample_rate = (packed >> 44) & 0xFFFFF
            bit_depth = ((packed >> 36) & 0x1F) + 1
            total_samples = packed & 0xFFFFFFFFF
            if sample_rate > 0:
                out["sampleRate"] = sample_rate
            if bit_depth > 0:
                out["bitDepth"] = bit_depth
            if sample_rate > 0 and total_samples > 0:
                duration_sec = round(total_samples / float(sample_rate))
                out["duration"] = duration_sec
                if file_size > 0 and duration_sec > 0:
                    out["bitrate"] = int((file_size * 8) / duration_sec)
        elif block_type == 4:
            _parse_vorbis_comment(body, out)
            if "sampleRate" in out:
                break

        if is_last:
            break

    fmt, badge, summary = format_audio_spec(
        "FLAC", out.get("sampleRate", 0), out.get("bitDepth", 0), out.get("bitrate", 0), True
    )
    out["audioFormat"] = fmt
    out["audioBadge"] = badge
    out["audioSummary"] = summary
    return out


def _parse_db_float(val: str) -> float | None:
    if not val:
        return None
    m = re.search(r"([+-]?\d+(?:\.\d+)?)", str(val))
    if not m:
        return None
    try:
        return round(float(m.group(1)), 2)
    except Exception:
        return None


def _parse_r128_q78(val: str) -> float | None:
    if not val:
        return None
    try:
        # R128_*_GAIN is stored in 1/256 dB relative to -23 LUFS; shift +5 dB to align with ReplayGain (-18 LUFS)
        return round(int(str(val).strip()) / 256.0 + 5.0, 2)
    except Exception:
        return None


def _apply_tag_map(tags: dict, out: dict):
    def first(*keys):
        for k in keys:
            vals = tags.get(k)
            if vals:
                joined = "、".join(v.strip() for v in vals if v.strip())
                if joined:
                    return joined
        return ""

    if first("title"):
        out["title"] = first("title")
    if first("artist"):
        out["artist"] = first("artist")
    if first("album"):
        out["album"] = first("album")
    if first("albumartist", "album artist", "album_artist"):
        out["albumArtist"] = first("albumartist", "album artist", "album_artist")
    if first("genre"):
        out["genre"] = first("genre")
    yr = _clean_year(first("date", "year", "originaldate"))
    if yr:
        out["year"] = yr
    tn = _parse_int_slash(first("tracknumber", "track"))
    if tn > 0:
        out["trackNumber"] = tn
    dn = _parse_int_slash(first("discnumber", "disc"))
    if dn > 0:
        out["discNumber"] = dn
    for dst, keys in (
        ("composer", ("composer",)),
        ("work", ("work", "contentgroup", "grouping")),
        ("part", ("part", "movementname", "movement")),
        ("conductor", ("conductor",)),
        ("ensemble", ("ensemble", "orchestra", "band")),
        ("discSubtitle", ("discsubtitle", "setsubtitle")),
    ):
        val = first(*keys)
        if val:
            out[dst] = val

    # ReplayGain / R128 loudness tags
    rg_tg = _parse_db_float(first("replaygain_track_gain"))
    if rg_tg is None:
        rg_tg = _parse_r128_q78(first("r128_track_gain"))
    if rg_tg is not None:
        out["rgTrackGain"] = rg_tg
    rg_ag = _parse_db_float(first("replaygain_album_gain"))
    if rg_ag is None:
        rg_ag = _parse_r128_q78(first("r128_album_gain"))
    if rg_ag is not None:
        out["rgAlbumGain"] = rg_ag
    rg_tp = _parse_db_float(first("replaygain_track_peak"))
    if rg_tp is not None and rg_tp > 0:
        out["rgTrackPeak"] = rg_tp
    rg_ap = _parse_db_float(first("replaygain_album_peak"))
    if rg_ap is not None and rg_ap > 0:
        out["rgAlbumPeak"] = rg_ap


def _parse_vorbis_comment(body: bytes, out: dict):
    if len(body) < 8:
        return
    offset = 0
    vendor_len = struct.unpack_from("<I", body, offset)[0]
    offset += 4 + vendor_len
    if offset + 4 > len(body):
        return
    count = struct.unpack_from("<I", body, offset)[0]
    offset += 4
    tags = {}
    for _ in range(min(count, 256)):
        if offset + 4 > len(body):
            break
        length = struct.unpack_from("<I", body, offset)[0]
        offset += 4
        if offset + length > len(body):
            break
        raw = body[offset:offset + length].decode("utf-8", errors="replace")
        offset += length
        if "=" in raw:
            k, v = raw.split("=", 1)
            tags.setdefault(k.strip().lower(), []).append(v.strip())
    _apply_tag_map(tags, out)


def _parse_vorbis_comment_partial(body: bytes, out: dict):
    try:
        _parse_vorbis_comment(body, out)
    except Exception:
        pass


def extract_flac_picture(data: bytes) -> bytes | None:
    """Extract embedded JPEG/PNG front cover from FLAC bytes (if present)."""
    if len(data) < 42 or data[:4] != b"fLaC":
        return None
    pos = 4
    while pos + 4 <= len(data):
        header = data[pos]
        is_last = (header & 0x80) != 0
        block_type = header & 0x7F
        length = (data[pos + 1] << 16) | (data[pos + 2] << 8) | data[pos + 3]
        pos += 4
        if pos + length > len(data):
            break
        if block_type == 6 and length > 32:
            pic = data[pos:pos + length]
            off = 4  # picture type
            mime_len = struct.unpack_from(">I", pic, off)[0]
            off += 4 + mime_len
            if off + 4 > len(pic):
                return None
            desc_len = struct.unpack_from(">I", pic, off)[0]
            off += 4 + desc_len + 16  # width, height, depth, colors
            if off + 4 <= len(pic):
                img_len = struct.unpack_from(">I", pic, off)[0]
                off += 4
                if 0 < img_len <= len(pic) - off:
                    return pic[off:off + img_len]
        pos += length
        if is_last:
            break
    return None


def _decode_id3_text(payload: bytes) -> str:
    if not payload:
        return ""
    enc = payload[0]
    raw = payload[1:]
    if enc == 0:
        text = raw.decode("latin-1", errors="replace")
    elif enc == 1:
        text = raw.decode("utf-16", errors="replace")
    elif enc == 2:
        text = raw.decode("utf-16-be", errors="replace")
    else:
        text = raw.decode("utf-8", errors="replace")
    return text.strip("\x00").replace("\x00", " / ").strip()


def parse_id3_header(data: bytes, file_size: int = 0) -> dict:
    """Parse ID3v2.3 / ID3v2.4 text tags from MP3 / DSF prefix."""
    if len(data) < 14 or data[:3] != b"ID3":
        return {}
    ver_major = data[3]
    tag_size = (
        ((data[6] & 0x7F) << 21)
        | ((data[7] & 0x7F) << 14)
        | ((data[8] & 0x7F) << 7)
        | (data[9] & 0x7F)
    )
    end = min(len(data), 10 + tag_size)
    pos = 10
    tags = {}
    frame_map = {
        "TIT2": "title",
        "TPE1": "artist",
        "TALB": "album",
        "TPE2": "albumartist",
        "TCON": "genre",
        "TYER": "year",
        "TDRC": "date",
        "TRCK": "tracknumber",
        "TPOS": "discnumber",
        "TCOM": "composer",
        "TIT1": "work",
        "GRP1": "work",
        "MVNM": "part",
        "TPE3": "conductor",
        "TPUB": "label",
        "TSST": "discsubtitle",
    }
    while pos + 10 <= end:
        fid = data[pos:pos + 4].decode("ascii", errors="ignore")
        if not fid or not fid.isalnum():
            break
        if ver_major == 4:
            fsize = (
                ((data[pos + 4] & 0x7F) << 21)
                | ((data[pos + 5] & 0x7F) << 14)
                | ((data[pos + 6] & 0x7F) << 7)
                | (data[pos + 7] & 0x7F)
            )
        else:
            fsize = struct.unpack_from(">I", data, pos + 4)[0]
        pos += 10
        if fsize <= 0 or pos + fsize > len(data):
            break
        fbody = data[pos:pos + fsize]
        pos += fsize
        if fid == "TXXX" and len(fbody) >= 3:
            enc = fbody[0]
            raw_t = fbody[1:]
            try:
                if enc == 0:
                    parts = raw_t.split(b"\x00", 1)
                    if len(parts) == 2:
                        k = parts[0].decode("latin-1", errors="ignore").strip().lower()
                        v = parts[1].rstrip(b"\x00").decode("latin-1", errors="ignore").strip()
                        if k and v:
                            tags.setdefault(k, []).append(v)
                elif enc == 3:
                    parts = raw_t.split(b"\x00", 1)
                    if len(parts) == 2:
                        k = parts[0].decode("utf-8", errors="replace").strip().lower()
                        v = parts[1].rstrip(b"\x00").decode("utf-8", errors="replace").strip()
                        if k and v:
                            tags.setdefault(k, []).append(v)
                elif enc in (1, 2):
                    codec = "utf-16" if enc == 1 else "utf-16-be"
                    text_full = raw_t.decode(codec, errors="replace")
                    if "\x00" in text_full:
                        k, v = text_full.split("\x00", 1)
                        k = k.strip().lower()
                        v = v.strip("\x00 ").strip()
                        if k and v:
                            tags.setdefault(k, []).append(v)
            except Exception:
                pass
            continue
        mapped = frame_map.get(fid)
        if mapped:
            val = _decode_id3_text(fbody)
            if val:
                tags.setdefault(mapped, []).append(val)
    out = {}
    _apply_tag_map(tags, out)
    return out


def parse_dsf_header(data: bytes) -> dict:
    """Parse Sony DSF ('DSD ' + 'fmt ') header."""
    if len(data) < 80 or data[:4] != b"DSD ":
        return {}
    if data[28:32] != b"fmt ":
        return {}
    sample_rate = struct.unpack_from("<I", data, 56)[0]
    sample_count = struct.unpack_from("<Q", data, 64)[0]
    duration = round(sample_count / float(sample_rate)) if sample_rate > 0 and sample_count > 0 else 0
    fmt, badge, summary = format_audio_spec("DSD", sample_rate, 1, 0, True)
    return {
        "audioFormat": fmt,
        "audioBadge": badge,
        "audioSummary": summary,
        "sampleRate": sample_rate,
        "bitDepth": 1,
        "duration": duration,
        "lossless": True,
    }


def parse_wav_header(data: bytes, file_size: int = 0) -> dict:
    if len(data) < 44 or data[:4] != b"RIFF" or data[8:12] != b"WAVE":
        return {}
    pos = 12
    sample_rate = 0
    bit_depth = 0
    byte_rate = 0
    while pos + 8 <= len(data):
        cid = data[pos:pos + 4]
        csize = struct.unpack_from("<I", data, pos + 4)[0]
        pos += 8
        if cid == b"fmt " and pos + 16 <= len(data):
            sample_rate = struct.unpack_from("<I", data, pos + 4)[0]
            byte_rate = struct.unpack_from("<I", data, pos + 8)[0]
            bit_depth = struct.unpack_from("<H", data, pos + 14)[0]
            break
        pos += csize + (csize & 1)
    duration = round(max(0, file_size - 44) / float(byte_rate)) if byte_rate > 0 and file_size > 44 else 0
    fmt, badge, summary = format_audio_spec("WAV", sample_rate, bit_depth, byte_rate * 8, True)
    return {
        "audioFormat": fmt,
        "audioBadge": badge,
        "audioSummary": summary,
        "sampleRate": sample_rate,
        "bitDepth": bit_depth,
        "bitrate": byte_rate * 8,
        "duration": duration,
        "lossless": True,
    }


def probe_header_bytes(header: bytes, file_name: str, file_size: int = 0) -> dict:
    """Inspect up to 64-128 KB of audio prefix bytes and return extracted tag/spec fields."""
    if not header:
        return {}
    ext = os.path.splitext(file_name or "")[1].lower()
    if header[:4] == b"fLaC" or ext == ".flac":
        return parse_flac_header(header, file_size)
    if header[:4] == b"DSD " or ext == ".dsf":
        return parse_dsf_header(header)
    if header[:4] == b"RIFF" and header[8:12] == b"WAVE":
        return parse_wav_header(header, file_size)
    if header[:3] == b"ID3" or ext == ".mp3":
        out = parse_id3_header(header, file_size)
        out.setdefault("audioFormat", "MP3")
        out.setdefault("lossless", False)
        fmt, badge, summary = format_audio_spec("MP3", out.get("sampleRate", 0), 0, out.get("bitrate", 0), False)
        out.setdefault("audioBadge", badge)
        out.setdefault("audioSummary", summary)
        return out
    # Try mutagen on in-memory prefix for M4A / OGG / Opus when available
    try:
        import mutagen
        mf = mutagen.File(io.BytesIO(header), filename=file_name)
        if mf is not None:
            out = {}
            info = getattr(mf, "info", None)
            if info is not None:
                sr = int(getattr(info, "sample_rate", 0) or 0)
                bd = int(getattr(info, "bits_per_sample", 0) or 0)
                br = int(getattr(info, "bitrate", 0) or 0)
                dur = round(float(getattr(info, "length", 0) or 0))
                codec = str(getattr(info, "codec", "") or "")
                is_alac = "alac" in codec.lower()
                fmt_name = "ALAC" if is_alac else FORMAT_BY_EXT.get(ext, (ext.lstrip(".").upper(), False))[0]
                lossless = is_alac or FORMAT_BY_EXT.get(ext, ("", False))[1]
                fmt, badge, summary = format_audio_spec(fmt_name, sr, bd, br, lossless)
                out.update({
                    "audioFormat": fmt,
                    "audioBadge": badge,
                    "audioSummary": summary,
                    "sampleRate": sr,
                    "bitDepth": bd,
                    "bitrate": br,
                    "duration": dur,
                    "lossless": lossless,
                })
            if mf.tags:
                tmap = {}
                for k, v in mf.tags.items():
                    kl = str(k).lower()
                    vals = [str(x) for x in (v if isinstance(v, (list, tuple)) else [v])]
                    if kl in ("\xa9nam", "title"):
                        tmap["title"] = vals
                    elif kl in ("\xa9art", "artist"):
                        tmap["artist"] = vals
                    elif kl in ("\xa9alb", "album"):
                        tmap["album"] = vals
                    elif kl in ("aart", "albumartist"):
                        tmap["albumartist"] = vals
                    elif kl in ("\xa9gen", "genre"):
                        tmap["genre"] = vals
                    elif kl in ("\xa9day", "date"):
                        tmap["date"] = vals
                    elif kl in ("\xa9wrt", "composer"):
                        tmap["composer"] = vals
                    elif kl in ("\xa9grp", "\xa9wrk", "work"):
                        tmap["work"] = vals
                    elif kl in ("\xa9mvn", "movementname", "part"):
                        tmap["part"] = vals
                    elif "replaygain_track_gain" in kl:
                        tmap["replaygain_track_gain"] = vals
                    elif "replaygain_album_gain" in kl:
                        tmap["replaygain_album_gain"] = vals
                    elif "replaygain_track_peak" in kl:
                        tmap["replaygain_track_peak"] = vals
                    elif "replaygain_album_peak" in kl:
                        tmap["replaygain_album_peak"] = vals
                _apply_tag_map(tmap, out)
            return out
    except Exception:
        pass
    return {}


def _extract_ffmpeg_rms(stderr_text: str) -> float | None:
    """Parse Overall RMS level dB from FFmpeg astats filter output."""
    matches = re.findall(r"RMS level dB:\s*([+-]?\d+(?:\.\d+)?|-inf)", stderr_text)
    if not matches:
        return None
    raw = matches[-1]
    if raw == "-inf":
        return -120.0
    try:
        return round(float(raw), 1)
    except Exception:
        return None


def _run_band_rms(ffmpeg_bin: str, file_path: str, ss: float, dur: float, afilter: str) -> float | None:
    cmd = [ffmpeg_bin, "-hide_banner", "-nostats"]
    if ss > 0:
        cmd += ["-ss", f"{ss:.2f}"]
    cmd += ["-t", f"{dur:.2f}", "-i", file_path, "-vn", "-af", f"{afilter},astats=metadata=0:reset=0", "-f", "null", "-"]
    proc = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True, timeout=18)
    return _extract_ffmpeg_rms(proc.stderr or "")


def analyze_audio_integrity(
    file_path: str,
    sample_rate: int = 0,
    bit_depth: int = 0,
    duration: float = 0.0,
    audio_format: str = "",
) -> dict:
    """Fast FFmpeg true-lossless spectral bandwidth + EBU R128 loudness / DR analyzer.

    Returns a dict with `losslessCheck`, `lufs`, `truePeakDb`, `dr`, `rgTrackGain`, `rgTrackPeak`.
    """
    ffmpeg_bin = shutil.which("ffmpeg")
    if not ffmpeg_bin or not file_path or not os.path.isfile(file_path):
        return {}

    # 1. Probe exact stream sample_rate / duration via ffprobe if missing
    sr = int(sample_rate or 0)
    bd = int(bit_depth or 0)
    dur_total = float(duration or 0.0)
    fmt = str(audio_format or os.path.splitext(file_path)[1].lstrip(".")).upper()
    ffprobe_bin = shutil.which("ffprobe")
    if ffprobe_bin and (sr <= 0 or dur_total <= 0):
        try:
            p = subprocess.run(
                [ffprobe_bin, "-v", "error", "-select_streams", "a:0",
                 "-show_entries", "stream=sample_rate,bits_per_raw_sample,duration,codec_name",
                 "-of", "default=noprint_wrappers=1", file_path],
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=10,
            )
            for line in (p.stdout or "").splitlines():
                if "=" not in line:
                    continue
                k, v = line.split("=", 1)
                v = v.strip()
                if k == "sample_rate" and v.isdigit() and sr <= 0:
                    sr = int(v)
                elif k == "bits_per_raw_sample" and v.isdigit() and bd <= 0:
                    bd = int(v)
                elif k == "duration" and dur_total <= 0:
                    try:
                        dur_total = float(v)
                    except Exception:
                        pass
                elif k == "codec_name" and v and not audio_format:
                    fmt = v.upper()
        except Exception:
            pass

    slice_dur = min(14.0, dur_total) if dur_total > 0 else 14.0
    if slice_dur < 1.0:
        slice_dur = 14.0
    ss = max(0.0, min(dur_total * 0.30, dur_total - slice_dur - 1.0)) if dur_total > 20.0 else 0.0

    # 2. EBU R128 loudness (LUFS), loudness range (LRA), True Peak, and mid-band RMS
    lufs = None
    lra = None
    true_peak_db = None
    try:
        cmd = [ffmpeg_bin, "-hide_banner", "-nostats"]
        if ss > 0:
            cmd += ["-ss", f"{ss:.2f}"]
        cmd += ["-t", f"{slice_dur:.2f}", "-i", file_path, "-vn",
                "-af", "ebur128=peak=true", "-f", "null", "-"]
        proc = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True, timeout=20)
        err = proc.stderr or ""
        m_i = re.search(r"Integrated loudness:\s*\n\s*I:\s*([+-]?\d+(?:\.\d+)?)\s*LUFS", err)
        if m_i:
            lufs = round(float(m_i.group(1)), 1)
        m_lra = re.search(r"Loudness range:\s*\n\s*LRA:\s*([+-]?\d+(?:\.\d+)?)\s*LU", err)
        if m_lra:
            lra = round(float(m_lra.group(1)), 1)
        m_tp = re.search(r"True peak:\s*\n\s*Peak:\s*([+-]?\d+(?:\.\d+)?)\s*dBFS", err)
        if m_tp:
            true_peak_db = round(float(m_tp.group(1)), 1)
    except Exception:
        pass

    # 3. Sharp FIR brickwall spectral band RMS check (fast narrow slices via firequalizer)
    mid_db = _run_band_rms(
        ffmpeg_bin, file_path, ss, slice_dur,
        "firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(900,-120);entry(1000,0);entry(8000,0);entry(8200,-120)'",
    )
    hi16_db = _run_band_rms(
        ffmpeg_bin, file_path, ss, slice_dur,
        "firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(16000,-120);entry(16600,0);entry(20500,0);entry(21000,-120)'",
    ) if sr >= 44100 else None
    hi19_db = _run_band_rms(
        ffmpeg_bin, file_path, ss, slice_dur,
        "firequalizer=delay=0.05:gain_entry='entry(0,-120);entry(19700,-120);entry(20200,0);entry(21700,0);entry(21950,-120)'",
    ) if sr >= 44100 else None
    ultra_db = _run_band_rms(
        ffmpeg_bin, file_path, ss, slice_dur,
        "firequalizer=delay=0.04:gain_entry='entry(0,-120);entry(22600,-120);entry(23400,0);entry(46000,0)'",
    ) if sr >= 88200 else None

    # 4. Classify true-lossless vs upsampled Hi-Res vs lossy transcode
    is_lossless_fmt = fmt in ("FLAC", "ALAC", "WAV", "DSD", "DSF", "DFF", "APE", "WV", "AIFF", "PCM") or "FLAC" in fmt or "ALAC" in fmt or "DSD" in fmt
    cutoff_khz = 0.0
    verdict = "unknown"
    label = "未判定"

    if not is_lossless_fmt:
        verdict = "lossy"
        label = f"有损格式 ({fmt})"
        cutoff_khz = 16.0 if (hi16_db is not None and hi16_db > -78) else 15.0
    elif mid_db is None or mid_db < -48.0:
        verdict = "soft_natural"
        label = "柔音自然滚降"
        cutoff_khz = round(min(sr / 2000.0, 20.0), 1) if sr > 0 else 16.0
    elif sr >= 88200:
        # True Hi-Res retains real ultrasonic content above 23 kHz; CD-upsampled files show a >20 dB cliff vs 16-20 kHz
        ultra_drop_vs_cd = (hi16_db - ultra_db) if (hi16_db is not None and ultra_db is not None) else 0.0
        has_ultra = (
            ultra_db is not None
            and ultra_db > -76.0
            and (ultra_db - mid_db) > -42.0
            and ultra_drop_vs_cd < 20.0
        )
        has_cd = hi16_db is not None and hi16_db > -74.0 and (hi16_db - mid_db) > -46.0
        if has_ultra:
            verdict = "hires_verified"
            label = "Hi-Res 真母带"
            cutoff_khz = round(min(sr / 2000.0, 44.0), 1)
        elif has_cd:
            verdict = "upsampled_hires"
            label = "疑似 CD 升频"
            cutoff_khz = 21.0 if (hi19_db is not None and hi19_db > -78.0) else 19.0
        else:
            verdict = "suspect_lossy"
            label = "疑似有损转制"
            cutoff_khz = 15.5
    else:
        # True 44.1/48 kHz lossless preserves 16-21.5 kHz without a steep brickwall cliff above 16-20 kHz
        hi19_drop_vs_16 = (hi16_db - hi19_db) if (hi16_db is not None and hi19_db is not None) else 0.0
        has_hi19 = hi19_db is not None and hi19_db > -74.0 and (hi19_db - mid_db) > -42.0 and hi19_drop_vs_16 < 14.0
        has_hi16 = hi16_db is not None and hi16_db > -72.0 and (hi16_db - mid_db) > -42.0
        if has_hi19:
            verdict = "cd_verified"
            label = "CD 真无损"
            cutoff_khz = 21.5
        elif mid_db > -38.0 and ((hi16_db is not None and hi16_db < -76.0) or (hi19_db is not None and hi19_drop_vs_16 >= 14.0)):
            verdict = "suspect_lossy"
            label = "疑似有损转制"
            cutoff_khz = 16.5 if (hi16_db is not None and hi16_db > -68.0) else 15.0
        elif has_hi16:
            verdict = "cd_verified"
            label = "CD 真无损"
            cutoff_khz = 19.0
        else:
            verdict = "soft_natural"
            label = "柔音自然滚降"
            cutoff_khz = 16.5

    # Estimate ReplayGain track gain (-18 LUFS target) & DR estimate
    out: dict = {}
    if lufs is not None and lufs > -60.0:
        out["lufs"] = lufs
        out["rgTrackGain"] = round(max(-18.0, min(12.0, -18.0 - lufs)), 2)
    if true_peak_db is not None:
        out["truePeakDb"] = true_peak_db
        out["rgTrackPeak"] = round(min(2.0, math.pow(10.0, true_peak_db / 20.0)), 4)
    # Crest / DR approximation when LRA + peak + LUFS available
    dr_est = None
    if true_peak_db is not None and lufs is not None and lufs > -60.0:
        dr_est = round(max(1.0, min(25.0, (true_peak_db - lufs) * 0.85)), 1)
        out["dr"] = dr_est
    elif lra is not None:
        dr_est = lra
        out["dr"] = dr_est

    out["losslessCheck"] = {
        "verdict": verdict,
        "label": label,
        "cutoffKhz": cutoff_khz,
        "midDb": mid_db,
        "hi16Db": hi16_db,
        "hi19Db": hi19_db,
        "ultraDb": ultra_db,
        "lufs": lufs,
        "lra": lra,
        "truePeakDb": true_peak_db,
        "dr": dr_est,
        "sampleRate": sr,
        "bitDepth": bd,
        "checkedAt": int(time.time()),
    }
    return out
