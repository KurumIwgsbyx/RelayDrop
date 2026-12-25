#!/usr/bin/env python3
"""RelayDrop LAN relay server (lan-relay/1.2).

LAN-first design:
- HTTP server (default port 8787) stores text and files; clients upload,
  download, and subscribe to live SSE updates over HTTP.
- UDP broadcast (default port 8788) announces newly created, deleted, or
  cleared items across the local network so connected clients stay in sync.
- Deletes are soft and server-internal: client deletes and retention expiry
  move items into a local trash directory kept for trash_days (default 30)
  before permanent deletion.
- Pure Python standard library; Pillow is optionally used for thumbnails.

Environment variables:
- LAN_RELAY_HOST: Bind address (default: 0.0.0.0)
- LAN_RELAY_PORT: HTTP port (default: 8787)
- LAN_RELAY_UDP_PORT: UDP broadcast port (default: 8788)
- LAN_RELAY_HOME: Data directory (default: ~/lanrelay)
- LAN_RELAY_NAME: Display name reported by /api/v1/info
"""
import base64
import io
import json
import mimetypes
import os
import queue
import shutil
import socket
import threading
import time
import uuid
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs, unquote, quote

APP = "lan-relay"
VERSION = "lan-relay/1.2"
BIND_HOST = os.environ.get("LAN_RELAY_HOST", "0.0.0.0")
HTTP_PORT = int(os.environ.get("LAN_RELAY_PORT", "8787"))
UDP_PORT = int(os.environ.get("LAN_RELAY_UDP_PORT", "8788"))
HOME_DIR = os.environ.get("LAN_RELAY_HOME") or os.path.join(os.path.expanduser("~"), "lanrelay")
FILES_DIR = os.path.join(HOME_DIR, "files")
THUMBS_DIR = os.path.join(HOME_DIR, "thumbs")
TRASH_DIR = os.path.join(HOME_DIR, "trash")
TRASH_PATH = os.path.join(HOME_DIR, "trash.json")
INDEX_PATH = os.path.join(HOME_DIR, "index.json")
CONFIG_PATH = os.path.join(HOME_DIR, "config.json")
MAX_MULTIPART = 512 * 1024 * 1024
MAX_PUT = 8 * 1024 * 1024 * 1024
THUMB_B64_LIMIT = 24000
START_TS = time.time()

lock = threading.Lock()
items = {}  # id -> item dict
trash = {}  # id -> item dict (+ trashed_at, trash_reason); server-internal, no client API
sse_lock = threading.Lock()
sse_clients = set()


def load_config():
    cfg = {"max_age_days": 30, "max_items": 300, "trash_days": 30}
    try:
        with open(CONFIG_PATH, "r", encoding="utf-8") as f:
            cfg.update(json.load(f))
    except Exception:
        pass
    return cfg


def save_index():
    try:
        tmp = INDEX_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(sorted(items.values(), key=lambda x: x["ts"]), f, ensure_ascii=False)
        os.replace(tmp, INDEX_PATH)
    except Exception:
        pass


def load_index():
    try:
        with open(INDEX_PATH, "r", encoding="utf-8") as f:
            for it in json.load(f):
                items[it["id"]] = it
    except Exception:
        pass


def save_trash():
    try:
        tmp = TRASH_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(sorted(trash.values(), key=lambda x: x.get("trashed_at", 0)), f, ensure_ascii=False)
        os.replace(tmp, TRASH_PATH)
    except Exception:
        pass


def load_trash():
    try:
        with open(TRASH_PATH, "r", encoding="utf-8") as f:
            for it in json.load(f):
                trash[it["id"]] = it
    except Exception:
        pass


def iso(ts):
    return datetime.fromtimestamp(ts).astimezone().isoformat(timespec="seconds")


def is_image(it):
    return it.get("type") == "file" and (it.get("mime") or "").startswith("image/")


def _drop_thumbs(iid):
    try:
        for fn in os.listdir(THUMBS_DIR):
            if fn.startswith(iid + "_"):
                os.remove(os.path.join(THUMBS_DIR, fn))
    except Exception:
        pass


def remove_files(it):
    if it.get("type") == "file" and it.get("path"):
        try:
            os.remove(os.path.join(FILES_DIR, it["path"]))
        except Exception:
            pass
    _drop_thumbs(it["id"])


def trash_item(it, reason):
    """Soft delete: move an active item into the trash. The trash is purely
    server-internal (no client-facing endpoints); recovery is an operator
    action on the device. purge_trash() deletes for real after trash_days."""
    it["trashed_at"] = time.time()
    it["trash_reason"] = reason
    if it.get("type") == "file" and it.get("path"):
        try:
            os.replace(os.path.join(FILES_DIR, it["path"]),
                       os.path.join(TRASH_DIR, it["path"]))
        except Exception:
            pass
    _drop_thumbs(it["id"])
    trash[it["id"]] = it


def purge_entry(it):
    """Permanently delete one trash entry (file + record)."""
    if it.get("type") == "file" and it.get("path"):
        try:
            os.remove(os.path.join(TRASH_DIR, it["path"]))
        except Exception:
            pass
    _drop_thumbs(it["id"])
    trash.pop(it["id"], None)


def purge_trash():
    cfg = load_config()
    cutoff = time.time() - float(cfg.get("trash_days", 30)) * 86400
    dead = [v for v in trash.values() if v.get("trashed_at", 0) < cutoff]
    for it in dead:
        purge_entry(it)
    if dead:
        save_trash()


def prune():
    cfg = load_config()
    cutoff = time.time() - float(cfg.get("max_age_days", 30)) * 86400
    changed = False
    for iid in [k for k, v in items.items() if v["ts"] < cutoff]:
        trash_item(items.pop(iid), "expired")
        changed = True
    over = len(items) - int(cfg.get("max_items", 300))
    if over > 0:
        for it in sorted(items.values(), key=lambda x: x["ts"])[:over]:
            trash_item(items.pop(it["id"]), "overflow")
            changed = True
    if changed:
        save_index()
        save_trash()
    purge_trash()


def public_item(it):
    pub = dict(it)
    pub.pop("path", None)
    pub["content_url"] = "/api/v1/items/%s/content" % it["id"]
    if is_image(it):
        pub["thumbnail_url"] = "/api/v1/items/%s/thumbnail" % it["id"]
    return pub


# ---------------- thumbnails (Pillow when available) ----------------

def _open_image(src):
    """Open an image for thumbnailing.

    Some writers emit PNG chunks with a wrong CRC (seen in the wild: an eXIf
    chunk whose stored checksum does not match its data). Pillow validates
    header chunk CRCs and refuses such files outright, although the pixel
    data is intact. Retry once with every PNG chunk CRC recomputed in
    memory; the stored original is never modified.
    """
    from PIL import Image
    try:
        im = Image.open(src)
        im.load()
        return im
    except Exception:
        pass
    with open(src, "rb") as f:
        data = f.read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("unreadable image")
    import struct
    import zlib
    out = bytearray(data[:8])
    pos = 8
    while pos + 8 <= len(data):
        ln = struct.unpack(">I", data[pos:pos + 4])[0]
        typ = data[pos + 4:pos + 8]
        end = pos + 8 + ln + 4
        if end > len(data):
            out += data[pos:]
            break
        out += data[pos:pos + 8 + ln]
        out += struct.pack(">I", zlib.crc32(typ + data[pos + 8:pos + 8 + ln]) & 0xFFFFFFFF)
        pos = end
        if typ == b"IEND":
            out += data[pos:]
            break
    im = Image.open(io.BytesIO(bytes(out)))
    im.load()
    return im


def thumb_bytes(it, w):
    """JPEG thumbnail bytes for an image item, cached on disk. None if unavailable."""
    if not is_image(it):
        return None
    cache = os.path.join(THUMBS_DIR, "%s_%d.jpg" % (it["id"], w))
    if os.path.exists(cache):
        with open(cache, "rb") as f:
            return f.read()
    try:
        from PIL import Image, ImageOps
        src = os.path.join(FILES_DIR, it["path"])
        im = _open_image(src)
        try:
            im = ImageOps.exif_transpose(im)
            im.thumbnail((w, w))
            if im.mode not in ("RGB", "L"):
                im = im.convert("RGB")
            buf = io.BytesIO()
            im.save(buf, "JPEG", quality=72)
            data = buf.getvalue()
        finally:
            im.close()
        with open(cache, "wb") as f:
            f.write(data)
        return data
    except Exception:
        return None


# ---------------- LAN address + UDP broadcast ----------------

def lan_ip():
    gw = None
    try:
        with open("/proc/net/route") as f:
            next(f)
            for line in f:
                parts = line.split()
                if len(parts) > 2 and parts[1] == "00000000":
                    gw = socket.inet_ntoa(bytes.fromhex(parts[2])[::-1])
                    break
    except Exception:
        pass
    for target in (gw, "192.168.0.1", "10.0.0.1"):
        if not target:
            continue
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect((target, 80))
            ip = s.getsockname()[0]
            s.close()
            if ip and not ip.startswith("127."):
                return ip
        except Exception:
            pass
    try:
        return socket.gethostbyname(socket.gethostname())
    except Exception:
        return "0.0.0.0"


def server_name():
    n = os.environ.get("LAN_RELAY_NAME")
    if n:
        return n
    try:
        cfg_name = load_config().get("name")
        if cfg_name:
            return cfg_name
    except Exception:
        pass
    h = socket.gethostname()
    return h if h and h != "localhost" else "relaydrop-server"


udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
udp_sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)


def push_sse(payload):
    data = ("data: " + json.dumps(payload, ensure_ascii=False) + "\n\n").encode("utf-8")
    with sse_lock:
        dead = []
        for q in sse_clients:
            try:
                q.put_nowait(data)
            except Exception:
                dead.append(q)
        for q in dead:
            sse_clients.discard(q)


def _udp_fit_bytes(payload, limit=1400):
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    if len(data) <= limit:
        return data
    if isinstance(payload.get("item"), dict):
        udp_payload = dict(payload)
        udp_item = dict(payload["item"])
        udp_item.pop("thumbnail_b64", None)
        udp_item.pop("content_b64", None)
        udp_payload["item"] = udp_item
        data = json.dumps(udp_payload, ensure_ascii=False).encode("utf-8")
        if len(data) <= limit:
            return data
        if isinstance(udp_item.get("text"), str):
            raw_text = udp_item["text"]
            lo, hi = 0, min(len(raw_text), 800)
            best = ""
            while lo <= hi:
                mid = (lo + hi) // 2
                udp_item["text"] = raw_text[:mid]
                cand = json.dumps(udp_payload, ensure_ascii=False).encode("utf-8")
                if len(cand) <= limit:
                    best = raw_text[:mid]
                    lo = mid + 1
                else:
                    hi = mid - 1
            udp_item["text"] = best
            return json.dumps(udp_payload, ensure_ascii=False).encode("utf-8")
    return data


def broadcast(payload, repeat=1):
    data = _udp_fit_bytes(payload)
    ip = lan_ip()
    targets = sorted({"255.255.255.255"} | ({ip.rsplit(".", 1)[0] + ".255"} if ip.count(".") == 3 else set()))
    for i in range(repeat):
        for idx, t in enumerate(targets):
            try:
                udp_sock.sendto(data, (t, UDP_PORT))
            except Exception:
                pass
            if idx + 1 < len(targets):
                time.sleep(0.03)
        if i + 1 < repeat:
            time.sleep(0.2)


def announce(event, extra=None):
    payload = {"app": APP, "kind": "event", "event": event, "ts": time.time(),
               "ip": lan_ip(), "http_port": HTTP_PORT}
    if extra:
        payload.update(extra)
    push_sse(payload)
    threading.Thread(target=broadcast, args=(payload, 2), daemon=True).start()


def announce_created(it):
    pub = public_item(it)
    if is_image(it):
        data = thumb_bytes(it, 160)
        if data:
            b64 = base64.b64encode(data).decode("ascii")
            if len(b64) <= THUMB_B64_LIMIT:
                pub["thumbnail_b64"] = b64
    elif it.get("type") == "file" and it.get("size", 0) <= 32768:
        # small files ride along whole in the broadcast; bigger ones are fetched via HTTP
        try:
            with open(os.path.join(FILES_DIR, it["path"]), "rb") as f:
                pub["content_b64"] = base64.b64encode(f.read()).decode("ascii")
        except Exception:
            pass
    announce("item_created", {"item": pub, "from": it.get("from")})


# ---------------- web board ----------------

BOARD_HTML = r"""<!DOCTYPE html>
<html lang="zh"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>局域网中转站</title>
<style>
body{font-family:system-ui,sans-serif;margin:16px auto;max-width:760px;padding:0 12px;background:#fafafa;color:#222}
h1{font-size:20px} .sub{color:#666;font-size:13px;margin-bottom:12px}
textarea{width:100%;box-sizing:border-box;height:72px;padding:8px;font-size:15px}
button{padding:7px 14px;font-size:14px;cursor:pointer}
.row{display:flex;gap:8px;margin:8px 0;align-items:center;flex-wrap:wrap}
.item{background:#fff;border:1px solid #ddd;border-radius:8px;padding:10px;margin:8px 0}
.item .t{color:#888;font-size:12px}
.item img{max-width:180px;max-height:180px;border-radius:6px;display:block;margin:6px 0}
.txt{white-space:pre-wrap;word-break:break-all;font-size:15px}
a{color:#06c;word-break:break-all}
#drop{border:2px dashed #bbb;border-radius:8px;padding:14px;text-align:center;color:#777}
</style></head><body>
<h1>局域网中转站</h1>
<div class="sub" id="info">加载中…</div>
<textarea id="text" placeholder="输入文字或网址，点发送；也可以 Ctrl+V 粘贴图片"></textarea>
<div class="row"><button onclick="postText()">发送文字</button>
<input type="file" id="file" multiple><button onclick="uploadFiles()">上传文件</button>
<button onclick="clearAll()" style="margin-left:auto">清空全部</button></div>
<div id="drop">把文件拖到这里也能上传</div>
<div id="list"></div>
<script>
const $=id=>document.getElementById(id);
function esc(s){return s.replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
async function refresh(){
  try{
    const info=await (await fetch('/api/v1/info')).json();
    $('info').textContent='服务器 '+info.name+' · '+info.ip+':'+info.http_port+' · 共 '+info.items+' 条 · 新内容事件广播 UDP '+info.udp_port;
    const data=await (await fetch('/api/v1/items')).json();
    $('list').innerHTML=data.items.map(it=>{
      const t=new Date(it.ts*1000).toLocaleString();
      let body='';
      if(it.type==='text'){
        body=it.is_url?'<div class="txt"><a href="'+esc(it.text)+'" target="_blank">'+esc(it.text)+'</a></div>'
                      :'<div class="txt">'+esc(it.text)+'</div>';
      }else{
        body='<div class="txt">'+esc(it.name)+' ('+it.size+' 字节)</div>';
        if(it.thumbnail_url)body+='<img src="'+it.thumbnail_url+'?w=320">';
        body+='<div class="row"><a href="'+it.content_url+'">下载</a><a href="'+it.content_url+'?inline=1" target="_blank">打开</a></div>';
      }
      return '<div class="item"><div class="t">'+t+'</div>'+body+
        '<div class="row">'+(it.type==='text'?'<button onclick="copyText(\''+it.id+'\')">复制</button>':'')+
        '<button onclick="delItem(\''+it.id+'\')">删除</button></div></div>';
    }).join('')||'<p style="color:#888">板子是空的</p>';
    window._items=data.items;
  }catch(e){ $('info').textContent='连不上服务器：'+e; }
}
async function postText(){
  const v=$('text').value; if(!v.trim())return;
  await fetch('/api/v1/items',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({text:v})});
  $('text').value=''; refresh();
}
async function uploadFiles(files){
  files=files||$('file').files;
  for(const f of files){
    const fd=new FormData(); fd.append('file',f);
    await fetch('/api/v1/files',{method:'POST',body:fd});
  }
  $('file').value=''; refresh();
}
function copyText(id){ const it=(window._items||[]).find(x=>x.id===id); if(it)navigator.clipboard.writeText(it.text); }
async function delItem(id){ await fetch('/api/v1/items/'+id,{method:'DELETE'}); refresh(); }
async function clearAll(){ if(confirm('清空全部？')){ await fetch('/api/v1/items',{method:'DELETE'}); refresh(); } }
document.addEventListener('paste',e=>{
  const files=[...(e.clipboardData||[]).files?[...e.clipboardData.files]:[]];
  const img=[...((e.clipboardData||{}).items||[])].filter(i=>i.type.startsWith('image/')).map(i=>i.getAsFile()).filter(Boolean);
  if(img.length){ uploadFiles(img); }
});
const drop=$('drop');
drop.ondragover=e=>{e.preventDefault();drop.style.borderColor='#06c'};
drop.ondragleave=()=>drop.style.borderColor='#bbb';
drop.ondrop=e=>{e.preventDefault();drop.style.borderColor='#bbb';uploadFiles(e.dataTransfer.files)};
refresh(); setInterval(()=>{ if(!$('text').value) refresh(); },10000);
</script></body></html>
"""

# ---------------- HTTP API ----------------


def err(handler, code, msg):
    body = json.dumps({"error": msg}, ensure_ascii=False).encode("utf-8")
    handler.send_response(code)
    handler.send_header("Content-Type", "application/json; charset=utf-8")
    handler.send_header("Access-Control-Allow-Origin", "*")
    handler.send_header("Content-Length", str(len(body)))
    handler.end_headers()
    handler.wfile.write(body)


def send_json(handler, code, obj):
    body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    handler.send_response(code)
    handler.send_header("Content-Type", "application/json; charset=utf-8")
    handler.send_header("Access-Control-Allow-Origin", "*")
    handler.send_header("Content-Length", str(len(body)))
    handler.end_headers()
    handler.wfile.write(body)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = VERSION

    def log_message(self, fmt, *args):
        pass

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET,POST,PUT,DELETE,OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        u = urlparse(self.path)
        p = u.path
        q = parse_qs(u.query)
        if p == "/":
            body = BOARD_HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if p == "/api/v1/info":
            cfg = load_config()
            send_json(self, 200, {
                "app": APP, "version": VERSION, "name": server_name(),
                "ip": lan_ip(), "http_port": HTTP_PORT, "udp_port": UDP_PORT,
                "items": len(items),
                "retention": {"max_age_days": cfg.get("max_age_days"), "max_items": cfg.get("max_items")},
                "endpoints": ["GET /api/v1/info", "GET /api/v1/health", "GET /api/v1/events", "GET /api/v1/items",
                              "POST /api/v1/items", "POST /api/v1/files", "PUT /api/v1/files/<name>",
                              "GET /api/v1/items/<id>", "GET /api/v1/items/<id>/content",
                              "GET /api/v1/items/<id>/thumbnail", "DELETE /api/v1/items/<id>",
                              "DELETE /api/v1/items"],
            })
            return
        if p == "/api/v1/events":
            self.close_connection = True
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            q_client = queue.Queue(maxsize=64)
            with sse_lock:
                sse_clients.add(q_client)
            try:
                self.wfile.write(b": connected\n\n")
                self.wfile.flush()
                while True:
                    try:
                        msg = q_client.get(timeout=20.0)
                        self.wfile.write(msg)
                        self.wfile.flush()
                    except queue.Empty:
                        self.wfile.write(b": ping\n\n")
                        self.wfile.flush()
            except Exception:
                pass
            finally:
                with sse_lock:
                    sse_clients.discard(q_client)
            return
        if p == "/api/v1/health":
            try:
                free = shutil.disk_usage(HOME_DIR).free
                used = sum(it.get("size", 0) for it in items.values() if it.get("type") == "file")
            except Exception:
                free, used = None, None
            send_json(self, 200, {"ok": True, "uptime_s": int(time.time() - START_TS),
                                  "items": len(items), "storage_used_bytes": used,
                                  "storage_free_bytes": free})
            return
        if p == "/api/v1/items":
            with lock:
                prune()
                lst = sorted(items.values(), key=lambda x: x["ts"], reverse=True)
            total_count = len(lst)
            all_ids = [it["id"] for it in lst]
            typ = (q.get("type") or [None])[0]
            since = q.get("since")
            before = q.get("before")
            limit = (q.get("limit") or [None])[0]
            if typ:
                lst = [it for it in lst if it.get("type") == typ]
            if since:
                try:
                    s = float(since[0]); lst = [it for it in lst if it["ts"] >= s]
                except Exception:
                    pass
            if before:
                try:
                    b = float(before[0]); lst = [it for it in lst if it["ts"] < b]
                except Exception:
                    pass
            if limit is not None:
                try:
                    lim = int(limit)
                    if lim > 0:
                        lst = lst[:lim]
                except Exception:
                    pass
            send_json(self, 200, {
                "items": [public_item(it) for it in lst],
                "count": len(lst),
                "total": total_count,
                "active_ids": all_ids,
            })
            return
        m = p.startswith("/api/v1/items/")
        if m:
            rest = p[len("/api/v1/items/"):]
            parts = rest.split("/")
            iid = unquote(parts[0])
            with lock:
                it = items.get(iid)
            if not it:
                err(self, 404, "item not found")
                return
            if len(parts) == 1:
                send_json(self, 200, public_item(it))
                return
            if parts[1] == "content":
                self.serve_content(it, inline=(q.get("inline") or [""])[0] == "1")
                return
            if parts[1] == "thumbnail":
                try:
                    w = int((q.get("w") or ["320"])[0])
                except Exception:
                    w = 320
                w = max(96, min(1024, w))
                data = thumb_bytes(it, w)
                if data is None:
                    err(self, 404, "no thumbnail")
                    return
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return
        err(self, 404, "not found")

    def serve_content(self, it, inline=False):
        if it.get("type") == "text":
            data = it.get("text", "").encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        path = os.path.join(FILES_DIR, it["path"])
        if not os.path.exists(path):
            err(self, 404, "file missing")
            return
        size = os.path.getsize(path)
        mime = it.get("mime") or "application/octet-stream"
        disp = "inline" if inline else "attachment"
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Disposition",
                         "%s; filename*=UTF-8''%s" % (disp, quote(it.get("name", "file"))))
        self.send_header("Content-Length", str(size))
        self.end_headers()
        with open(path, "rb") as f:
            while True:
                chunk = f.read(262144)
                if not chunk:
                    break
                self.wfile.write(chunk)


    # ---- writes ----

    def sender(self):
        """Who is making this request: self-declared client id (header) + source IP.
        Broadcasts carry this as 'from' so the sender's own client can ignore the echo."""
        cid = (self.headers.get("X-Relay-Client") or "").strip()[:64] or None
        return {"client": cid, "ip": self.client_address[0]}

    def add_text(self, text, frm):
        ts = time.time()
        it = {"id": uuid.uuid4().hex[:8], "type": "text", "ts": ts,
              "created_at": iso(ts), "text": text, "from": frm,
              "is_url": bool(text.startswith(("http://", "https://")) and " " not in text.strip())}
        with lock:
            items[it["id"]] = it
            prune()
            save_index()
        announce_created(it)
        return it

    def add_file(self, name, store_fn, frm):
        """store_fn(path) writes the file body to the given path; returns size."""
        ts = time.time()
        iid = uuid.uuid4().hex[:8]
        safe = re_name(name)
        stored = "%s_%s" % (iid, safe)
        path = os.path.join(FILES_DIR, stored)
        size = store_fn(path)
        mime = mimetypes.guess_type(name)[0] or "application/octet-stream"
        it = {"id": iid, "type": "file", "ts": ts, "created_at": iso(ts),
              "name": name, "size": size, "mime": mime, "path": stored, "from": frm}
        with lock:
            items[iid] = it
            prune()
            save_index()
        announce_created(it)
        return it

    def do_POST(self):
        u = urlparse(self.path)
        p = u.path
        if p == "/api/v1/items":
            try:
                n = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(n) if n > 0 else b"{}"
                obj = json.loads(raw.decode("utf-8"))
                text = obj.get("text")
                if not isinstance(text, str) or not text.strip():
                    err(self, 400, "text required")
                    return
            except Exception as e:
                err(self, 400, "bad json: %s" % e)
                return
            send_json(self, 201, public_item(self.add_text(text, self.sender())))
            return
        if p == "/api/v1/files":
            ctype = self.headers.get("Content-Type") or ""
            if "multipart/form-data" not in ctype or "boundary=" not in ctype:
                err(self, 400, "multipart/form-data required")
                return
            try:
                n = int(self.headers.get("Content-Length") or 0)
            except Exception:
                n = 0
            if n <= 0 or n > MAX_MULTIPART:
                err(self, 413, "empty or too large (max 512MB via multipart; use PUT for bigger)")
                return
            body = self.rfile.read(n)
            boundary = ctype.split("boundary=", 1)[1].strip().strip('"')
            parsed = parse_multipart(body, boundary)
            if parsed is None:
                err(self, 400, "could not parse multipart body")
                return
            name, data = parsed
            it = self.add_file(name, lambda path: write_bytes(path, data), self.sender())
            send_json(self, 201, public_item(it))
            return
        err(self, 404, "not found")

    def do_PUT(self):
        u = urlparse(self.path)
        p = u.path
        if p.startswith("/api/v1/files/"):
            name = unquote(p[len("/api/v1/files/"):]) or "file"
            try:
                n = int(self.headers.get("Content-Length") or 0)
            except Exception:
                n = 0
            if n > MAX_PUT:
                err(self, 413, "too large (max 8GB)")
                return
            rfile = self.rfile
            remaining = [n]

            def store(path):
                written = 0
                with open(path, "wb") as f:
                    while remaining[0] > 0:
                        chunk = rfile.read(min(262144, remaining[0]))
                        if not chunk:
                            break
                        f.write(chunk)
                        written += len(chunk)
                        remaining[0] -= len(chunk)
                return written

            it = self.add_file(name, store, self.sender())
            send_json(self, 201, public_item(it))
            return
        err(self, 404, "not found")

    def do_DELETE(self):
        u = urlparse(self.path)
        p = u.path
        if p == "/api/v1/items":
            with lock:
                old = list(items.values())
                items.clear()
                for it in old:
                    trash_item(it, "deleted")
                save_index()
                save_trash()
            announce("cleared", {"from": self.sender()})
            send_json(self, 200, {"cleared": len(old)})
            return
        if p.startswith("/api/v1/items/"):
            iid = unquote(p[len("/api/v1/items/"):])
            with lock:
                it = items.pop(iid, None)
                if it:
                    trash_item(it, "deleted")
                    save_index()
                    save_trash()
            if not it:
                err(self, 404, "item not found")
                return
            announce("item_deleted", {"id": iid, "from": self.sender()})
            send_json(self, 200, {"deleted": iid})
            return
        err(self, 404, "not found")


def write_bytes(path, data):
    with open(path, "wb") as f:
        f.write(data)
    return len(data)


def re_name(name):
    name = os.path.basename(name or "file")
    keep = []
    for ch in name:
        keep.append(ch if (ch.isalnum() or ch in "._-() ") else "_")
    return "".join(keep)[:120] or "file"


def parse_multipart(body, boundary):
    """Minimal multipart parser: returns (filename, bytes) of the 'file' part."""
    delim = b"--" + boundary.encode("utf-8", "replace")
    parts = body.split(delim)
    for part in parts:
        head, sep, data = part.partition(b"\r\n\r\n")
        if not sep:
            continue
        disp = None
        for line in head.split(b"\r\n"):
            if line.lower().startswith(b"content-disposition:"):
                disp = line.decode("utf-8", "replace")
        if not disp or 'name="file"' not in disp:
            continue
        fname = "file"
        for token in disp.split(";"):
            token = token.strip()
            if token.startswith("filename="):
                fname = token[len("filename="):].strip().strip('"') or "file"
        if data.endswith(b"\r\n"):
            data = data[:-2]
        return fname, data
    return None


def main():
    os.makedirs(FILES_DIR, exist_ok=True)
    os.makedirs(THUMBS_DIR, exist_ok=True)
    os.makedirs(TRASH_DIR, exist_ok=True)
    load_index()
    load_trash()
    with lock:
        prune()
    srv = ThreadingHTTPServer((BIND_HOST, HTTP_PORT), Handler)
    srv.daemon_threads = True
    print("%s listening on %s:%d (udp %d), home=%s, ip=%s, items=%d"
          % (VERSION, BIND_HOST, HTTP_PORT, UDP_PORT, HOME_DIR, lan_ip(), len(items)), flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
