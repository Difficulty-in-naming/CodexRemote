"""Local media referenced by a chat. Phones send an item key, never a path or a URL."""
import asyncio
import base64
import io
import json
import os
import re
from functools import lru_cache
from pathlib import Path
from urllib.parse import unquote

from PIL import Image, ImageOps


IMAGE_EXT = "png|jpe?g|webp|gif|bmp"
VIDEO_EXT = "mp4|mov|m4v|webm|mkv"
FILE_EXT = "apk|pdf|zip|docx|xlsx|pptx|csv"
MEDIA = re.compile(
    r"!?\[([^\]\n]{0,512})\]\(<?((?:[^()<>\r\n]|\([^()<>\r\n]*\)){1,2048}\.("
    + IMAGE_EXT + "|" + VIDEO_EXT + "|" + FILE_EXT + r"))>?\)", re.I)
KEY = re.compile(r"#(image|video|file)-(\d{1,18})-(\d{1,9}|g|v|u\d{1,5})")
IMAGE_LIMIT = 64 * 1024 * 1024
VIDEO_LIMIT = 1024 * 1024 * 1024


def local_path(link):
    raw = re.sub(r"^file://(?=/)", "", unquote(link), flags=re.I)
    if os.name == "nt":
        raw = re.sub(r"^/(?=[a-z]:/)", "", raw, flags=re.I)
    return raw


def safe_path(root, raw):
    root = Path(str(root).removeprefix("\\\\?\\"))
    file = Path(raw)
    if (not root.is_absolute() or root == Path(root.anchor) or root == Path.home()
            or raw.startswith(("//", "\\\\")) or file.drive and file.drive.lower() != root.drive.lower()
            or ":" in raw[len(file.drive):] or ".." in file.parts
            or os.name == "nt" and (not re.fullmatch("[a-zA-Z]:", root.drive) or os.path.isreserved(raw))):
        raise ValueError("只能查看当前聊天工作目录里的文件。")
    path = root / file
    if not path.is_relative_to(root) or any(p.startswith(".") for p in path.relative_to(root).parts):
        raise ValueError("只能查看当前聊天工作目录里的文件。")
    for part in path.relative_to(root).parts:
        root = root / part
        if root.is_symlink() or root.is_junction():
            raise ValueError("不支持预览快捷方式或链接目录。")
    return path


def kind(match):
    if re.fullmatch(FILE_EXT, match[3], re.I):
        return "file"
    return "video" if re.fullmatch(VIDEO_EXT, match[3], re.I) else "image"


def media_links(text, ordinal, *, inline_media=True):
    for m in MEDIA.finditer(text):
        if re.match(r"^(?:https?:|//|data:)", m[2], re.I):
            continue
        if kind(m) == "file":
            yield m.start(), m.end(), f"[{m[1] or '下载文件'}](#file-{ordinal}-{m.start()})"
            continue
        label = m[1] or ("视频" if kind(m) == "video" else "图片")
        link = f"[{label}](#{kind(m)}-{ordinal}-{m.start()})"
        # Plain links in a sentence or table must not split the surrounding text.
        before = text[text.rfind("\n", 0, m.start())+1:m.start()]
        end = text.find("\n", m.end())
        after = text[m.end():end if end >= 0 else None]
        inline = inline_media and ("|" in before or not m[0].startswith("!") and (before.strip() or after.strip()))
        yield m.start(), m.end(), link if inline else f"\n\n!{link}\n\n"


@lru_cache(maxsize=32)
def view_offsets(path, first, offset, turn, views):
    # Match only images actually shown by ImageView. Keep offsets, not the image data.
    expected = dict(views)
    offsets = {}
    batch = []
    call = None
    with open(path, "rb") as log:
        log.seek(offset)
        for ordinal, raw in enumerate(log, first):
            header = raw[:256]
            if ordinal > first and b'"type":"task_started"' in header:
                break
            if b'"type":"custom_tool_call"' in header:
                payload = json.loads(raw)["payload"]
                call = payload.get("call_id") if payload.get("name") == "exec" else None
                batch = []
            elif ordinal in expected and call:
                payload = json.loads(raw)["payload"]
                item = payload.get("item", {})
                if (payload.get("turn_id") == turn and item.get("type") == "ImageView"
                        and item.get("id") == expected[ordinal]):
                    batch.append(ordinal)
            elif batch and b'"type":"custom_tool_call_output"' in header:
                payload = json.loads(raw)["payload"]
                if payload.get("call_id") == call:
                    for index, number in enumerate(batch):
                        offsets[number] = (offset, call, index, len(batch))
                    batch = []
            if ordinal >= views[-1][0] and not batch:
                break
            offset += len(raw)
    return offsets


def inspected_image(path, first, offset, turn, views, ordinal):
    position = view_offsets(path, first, offset, turn, views).get(ordinal)
    if not position:
        raise ValueError("聊天中没有保存这张图片。")
    start, call, index, count = position
    with open(path, "rb") as log:
        log.seek(start)
        payload = json.loads(log.readline())["payload"]
    output = payload.get("output")
    if (payload.get("type") == "custom_tool_call_output" and payload.get("call_id") == call
            and isinstance(output, list)):
        images = [part.get("image_url") for part in output if isinstance(part, dict) and part.get("type") == "input_image"]
        if len(images) == count and isinstance(images[index], str) and images[index].startswith("data:image/"):
            data = images[index].partition(",")[2]
            if len(data) <= 4*((IMAGE_LIMIT+2)//3):
                return io.BytesIO(base64.b64decode(data, validate=True))
    raise ValueError("聊天图片已失效。")


def resolve(home, tid, cwd, key, item):
    media, _, pos = KEY.fullmatch(key).groups()
    generated = home / "generated_images" / tid
    if item["type"] == "agentMessage" and pos.isdigit():
        match = MEDIA.match(item["text"], int(pos))
        if not match or kind(match) != media:
            raise ValueError("媒体链接已失效。")
        raw = local_path(match[2])
        if media == "image" and Path(raw).is_relative_to(generated):
            return safe_path(generated, raw)
        return safe_path(cwd, raw)
    if media == "image" and pos == "g" and item["type"] == "imageGeneration":
        saved = item.get("savedPath")
        if saved and Path(saved).is_relative_to(generated):
            file = safe_path(generated, saved)
            if file.is_file():
                return file
        if item.get("result"):
            return io.BytesIO(base64.b64decode(item["result"], validate=True))
    if media == "image" and pos == "v" and item["type"] == "imageView":
        if item.get("projection"):
            return inspected_image(*item["projection"])
        return safe_path(cwd, item["path"])
    if media == "image" and pos.startswith("u") and item["type"] == "userMessage":
        index = int(pos[1:])
        if index < len(item["content"]):
            part = item["content"][index]
            if part["type"] == "image" and part.get("url", "").startswith("data:image/"):
                return io.BytesIO(base64.b64decode(part["url"].partition(",")[2], validate=True))
            if part["type"] == "localImage":
                path = Path(part["path"])
                # A clipboard image is explicitly stored on the user message, not taken from assistant text.
                if re.fullmatch(r"codex-clipboard-[a-fA-F0-9-]{36}\.(?:png|jpg|webp)", path.name):
                    import tempfile
                    temp = Path(tempfile.gettempdir()).resolve()
                    if path.parent.resolve() == temp:
                        return safe_path(temp, path.name)
                return safe_path(cwd, str(path))
    raise ValueError("找不到附件，请在电脑上确认文件是否仍在。")


def prepare(home, tid, cwd, key, item, preview):
    source = resolve(home, tid, cwd, key, item)
    video = key.startswith("#video-")
    download = key.startswith("#file-")
    if isinstance(source, Path):
        if not source.is_file():
            raise ValueError("文件已移动或删除，请在电脑上确认。")
        stream = source.open("rb")
    else:
        stream = source
    try:
        length = stream.seek(0, io.SEEK_END)
        stream.seek(0)
        if download:
            if preview or not 0 < length <= 128*1024*1024 or not re.fullmatch(FILE_EXT, source.suffix[1:], re.I):
                raise ValueError("文件为空、超过 128 MB 或类型不支持。")
            return stream, length, source.suffix[1:].lower()
        if not 0 < length <= (VIDEO_LIMIT if video else IMAGE_LIMIT):
            raise ValueError("视频为空或超过 1 GB。" if video else "图片为空或超过 64 MB。")
        if video:
            header = stream.read(32)
            if header[4:8] != b"ftyp" and not header.startswith(b"\x1aE\xdf\xa3"):
                raise ValueError("无法识别视频格式。")
            ext = source.suffix[1:].lower()
        else:
            with Image.open(stream, formats=["PNG","JPEG","GIF","WEBP","BMP"]) as img:
                ext = img.format.lower()
                if img.width * img.height > 64_000_000:
                    raise ValueError("图片尺寸过大，请在电脑上查看。")
                if preview:
                    img.thumbnail((720,720))
                    thumb = ImageOps.exif_transpose(img)
                    alpha = "A" in thumb.getbands() or "transparency" in thumb.info
                    ext = "webp" if alpha else "jpeg"
                    stream.close()
                    stream = io.BytesIO()
                    thumb.convert("RGBA" if alpha else "RGB").save(stream, ext, quality=82)
                    length = stream.tell()
        stream.seek(0)
        return stream, length, ext
    except Exception:
        stream.close()
        raise


async def serve(db, request, writer):
    tid, key = request.get("id"), request.get("key")
    try:
        if not isinstance(key, str) or not (match := KEY.fullmatch(key)):
            raise ValueError("无效的媒体链接。")
        ordinal = int(match[2])
        record = db.history.execute("""
            SELECT item_json,turn_id FROM thread_items WHERE thread_id=? AND rollout_ordinal=?
            AND item_type IN ('agentMessage','userMessage','imageGeneration','imageView')""",
            (tid, ordinal)).fetchone()
        cwd = db.state.execute("SELECT cwd,rollout_path FROM threads WHERE id=? AND archived=0", (tid,)).fetchone()
        if not record or not cwd:
            raise ValueError("聊天或附件已失效。")
        item = json.loads(record[0])
        if item["type"] == "imageView":
            item = dict(type="imageView", path=item["path"])
            start = db.history.execute("""
                SELECT rollout_ordinal,rollout_byte_offset FROM thread_turns
                WHERE thread_id=? AND turn_id=?""", (tid, record[1])).fetchone()
            if start and cwd[1] and start[1] is not None:
                views = tuple(map(tuple, db.history.execute("""
                    SELECT rollout_ordinal,item_id FROM thread_items
                    WHERE thread_id=? AND turn_id=? AND item_type='imageView' ORDER BY rollout_ordinal""",
                    (tid, record[1]))))
                item["projection"] = (cwd[1], *start, record[1], views, ordinal)
        stream, size, ext = await asyncio.to_thread(prepare, db.home, tid, cwd[0], key, item, request.get("preview") is True)
        header = dict(type="media", size=size, ext=ext)
        if key.startswith("#file-"):
            header["name"] = Path(stream.name).name
    except (OSError, ValueError, KeyError, Image.DecompressionBombError) as exc:
        message = str(exc) if type(exc) is ValueError else "无法读取媒体，请检查电脑上的文件。"
        writer.write((json.dumps(dict(type="error", message=message))+"\n").encode())
        await writer.drain()
        return
    # A separate pinned TLS stream lets controls and receipts pass while a video downloads.
    with stream:
        writer.write((json.dumps(header)+"\n").encode())
        while size:
            chunk = await asyncio.to_thread(stream.read, min(size, 256*1024))
            if not chunk:
                break
            writer.write(chunk)
            size -= len(chunk)
            await asyncio.wait_for(writer.drain(), 20)
