#!/usr/bin/env python3
"""通过 orpheus:// URL Scheme 与免登录搜索接口控制 Windows 网易云音乐桌面端。"""

import argparse
import base64
import ctypes
import json
import os
import re
import sys
import urllib.parse
import urllib.request

MEDIA_KEY_MAP = {
    "next": (0xB0, "下一首"),
    "prev": (0xB1, "上一首"),
}
KEYEVENTF_KEYUP = 0x0002

SEARCH_TYPE_MAP = {
    "song": 1,
    "album": 10,
    "playlist": 1000,
}

VALID_PLAY_TYPES = {"song", "playlist", "album", "program"}

HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
    "Referer": "https://music.163.com/",
}


def search_netease(keyword: str, item_type: str = "song", limit: int = 5) -> list[dict]:
    if item_type not in SEARCH_TYPE_MAP:
        raise ValueError(f"不支持的搜索类型: {item_type}，可选: {', '.join(SEARCH_TYPE_MAP)}")

    stype = SEARCH_TYPE_MAP[item_type]
    query = urllib.parse.urlencode({"s": keyword, "type": stype, "limit": limit})
    url = f"https://music.163.com/api/search/get?{query}"
    req = urllib.request.Request(url, headers=HEADERS)

    with urllib.request.urlopen(req, timeout=10) as resp:
        data = json.loads(resp.read().decode("utf-8"))

    if data.get("code") != 200:
        raise RuntimeError(f"网易云搜索接口返回异常: code={data.get('code')}")

    result = data.get("result") or {}
    items = []

    if item_type == "song":
        for song in result.get("songs") or []:
            artists = ", ".join(a.get("name", "") for a in (song.get("artists") or []) if a.get("name"))
            album = (song.get("album") or {}).get("name", "")
            items.append({
                "type": "song",
                "id": str(song["id"]),
                "name": song.get("name", ""),
                "artist": artists or "未知歌手",
                "album": album,
            })
    elif item_type == "album":
        for alb in result.get("albums") or []:
            artist = (alb.get("artist") or {}).get("name", "") or "未知歌手"
            items.append({
                "type": "album",
                "id": str(alb["id"]),
                "name": alb.get("name", ""),
                "artist": artist,
                "size": alb.get("size", 0),
            })
    elif item_type == "playlist":
        for pl in result.get("playlists") or []:
            items.append({
                "type": "playlist",
                "id": str(pl["id"]),
                "name": pl.get("name", ""),
                "trackCount": pl.get("trackCount", 0),
            })

    return items


def build_orpheus_url(item_type: str, item_id: str) -> str:
    if item_type not in VALID_PLAY_TYPES:
        raise ValueError(f"不支持的播放类型: {item_type}，可选: {', '.join(sorted(VALID_PLAY_TYPES))}")
    payload = {"type": item_type, "id": str(item_id), "cmd": "play"}
    json_str = json.dumps(payload, separators=(",", ":"))
    encoded = base64.b64encode(json_str.encode("utf-8")).decode("utf-8")
    return f"orpheus://{encoded}"


def parse_input_target(raw: str, default_type: str) -> tuple[str, str]:
    text = raw.strip()
    if text.isdigit():
        return default_type, text

    m = re.search(r"/(song|playlist|album|program)(?:/|\?id=)(\d+)", text)
    if m:
        return m.group(1), m.group(2)

    m_qs = re.search(r"[?&]id=(\d+)", text)
    if m_qs:
        return default_type, m_qs.group(1)

    raise ValueError(f"无法从 '{text}' 解析出网易云资源 ID")


def launch_url(url: str, dry_run: bool = False) -> None:
    if dry_run:
        print(f"[DRY-RUN] 将唤起: {url}")
        return
    if sys.platform != "win32":
        raise RuntimeError("当前脚本仅支持在 Windows 上唤起 orpheus://")
    os.startfile(url)


def send_media_key(action: str, dry_run: bool = False) -> str:
    vk, label = MEDIA_KEY_MAP[action]
    if dry_run:
        print(f"[DRY-RUN] 将发送媒体键: {label} (VK=0x{vk:02X})")
        return label
    if sys.platform != "win32":
        raise RuntimeError("当前脚本仅支持在 Windows 上发送媒体控制键")
    user32 = ctypes.windll.user32
    user32.keybd_event.argtypes = [ctypes.c_ubyte, ctypes.c_ubyte, ctypes.c_uint32, ctypes.c_size_t]
    user32.keybd_event.restype = None
    user32.keybd_event(vk, 0, 0, 0)
    user32.keybd_event(vk, 0, KEYEVENTF_KEYUP, 0)
    return label


def format_items(items: list[dict]) -> str:
    lines = []
    for idx, item in enumerate(items, 1):
        t = item["type"]
        if t == "song":
            album = f" | 专辑: {item['album']}" if item.get("album") else ""
            lines.append(f"{idx}. {item['name']} - {item['artist']} (ID: {item['id']}{album})")
        elif t == "album":
            lines.append(f"{idx}. {item['name']} - {item['artist']} (ID: {item['id']}, 共 {item.get('size', 0)} 首)")
        elif t == "playlist":
            lines.append(f"{idx}. {item['name']} (ID: {item['id']}, 共 {item.get('trackCount', 0)} 首)")
    return "\n".join(lines)


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8")

    parser = argparse.ArgumentParser(description="网易云音乐 orpheus:// 控制脚本")
    parser.add_argument("--action", required=True, choices=["search", "play", "open", "next", "prev"], help="操作类型")
    parser.add_argument("--query", default="", help="搜索关键词")
    parser.add_argument("--id", dest="item_id", default="", help="资源 ID、网易云网页链接或 orpheus:// 链接")
    parser.add_argument("--type", dest="item_type", default="song", help="资源类型: song/playlist/album/program")
    parser.add_argument("--limit", type=int, default=5, help="搜索返回条数")
    parser.add_argument("--dry-run", action="store_true", help="仅打印指令，不实际唤起播放")
    args = parser.parse_args()

    item_type = (args.item_type or "song").strip().lower()
    limit = max(1, min(args.limit, 20))

    try:
        if args.action in MEDIA_KEY_MAP:
            label = send_media_key(args.action, dry_run=args.dry_run)
            print(f"已发送媒体键指令: {label}")
            return 0

        if args.action == "search":
            if not args.query.strip():
                print("错误: search 操作必须提供 query 参数", file=sys.stderr)
                return 1
            items = search_netease(args.query.strip(), item_type=item_type, limit=limit)
            if not items:
                print(f"未找到与 '{args.query.strip()}' 相关的 {item_type}")
                return 0
            print(f"搜索结果 ({item_type}, 共 {len(items)} 条):")
            print(format_items(items))
            return 0

        if args.action == "open":
            raw = args.item_id.strip() or args.query.strip()
            if not raw:
                print("错误: open 操作必须提供 id 或 query（orpheus:// 或网易云链接）", file=sys.stderr)
                return 1
            if raw.lower().startswith("orpheus://"):
                launch_url(raw, dry_run=args.dry_run)
                print(f"已发送协议指令: {raw}")
                return 0
            resolved_type, resolved_id = parse_input_target(raw, item_type)
            url = build_orpheus_url(resolved_type, resolved_id)
            launch_url(url, dry_run=args.dry_run)
            print(f"已发送播放指令: {resolved_type} {resolved_id}\n协议: {url}")
            return 0

        if args.action == "play":
            if args.item_id.strip():
                raw = args.item_id.strip()
                if raw.lower().startswith("orpheus://"):
                    launch_url(raw, dry_run=args.dry_run)
                    print(f"已发送协议指令: {raw}")
                    return 0
                resolved_type, resolved_id = parse_input_target(raw, item_type)
                url = build_orpheus_url(resolved_type, resolved_id)
                launch_url(url, dry_run=args.dry_run)
                print(f"已发送播放指令: {resolved_type} {resolved_id}\n协议: {url}")
                return 0

            if not args.query.strip():
                print("错误: play 操作需要提供 id 或 query 参数", file=sys.stderr)
                return 1

            search_type = item_type if item_type in SEARCH_TYPE_MAP else "song"
            items = search_netease(args.query.strip(), item_type=search_type, limit=1)
            if not items:
                print(f"未找到与 '{args.query.strip()}' 相关的 {search_type}", file=sys.stderr)
                return 1
            hit = items[0]
            url = build_orpheus_url(hit["type"], hit["id"])
            launch_url(url, dry_run=args.dry_run)
            extra = f" - {hit['artist']}" if hit.get("artist") else (f" (共 {hit['trackCount']} 首)" if "trackCount" in hit else "")
            print(f"已命中并发送播放指令: {hit['name']}{extra} (ID: {hit['id']})\n协议: {url}")
            return 0

    except Exception as exc:
        print(f"执行失败: {exc}", file=sys.stderr)
        return 1

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
