from fastapi import FastAPI, UploadFile, File, Form, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse, HTMLResponse
from fastapi.middleware.cors import CORSMiddleware
import os
import shutil
import zipfile
import re
from mutagen.easyid3 import EasyID3
from mutagen.id3 import ID3, APIC
from typing import List
from pydantic import BaseModel
from urllib.parse import unquote, quote
from typing import Optional
import time
from datetime import datetime, timedelta
import subprocess
import asyncio
import uuid
import json
import hmac
import ipaddress

# --- ⚙️ SERVER CONFIGURATION ---
try:
    import server_config
except ImportError:
    raise SystemExit("❌ server_config.py not found. Copy server_config_template.py to server_config.py and fill it in.")

API_SECRET_KEY = getattr(server_config, 'API_SECRET_KEY', "")
ADMIN_SECRET_KEY = getattr(server_config, 'ADMIN_SECRET_KEY', "")
SERVER_PORT = getattr(server_config, 'PORT', 5000)
ALLOWED_COUNTRIES = {c.upper() for c in getattr(server_config, 'ALLOWED_COUNTRIES', [])}

_PLACEHOLDERS = {"", "put_your_secret_key_here", "put_your_admin_key_here"}
if API_SECRET_KEY in _PLACEHOLDERS or ADMIN_SECRET_KEY in _PLACEHOLDERS:
    raise SystemExit("❌ API_SECRET_KEY and ADMIN_SECRET_KEY must be set in server_config.py.")
print("✅ Configuration loaded from server_config.py")


app = FastAPI()

@app.on_event("startup")
async def startup_event():
    async def run_updater():
        # Wait 5 seconds to allow Cloudflare to generate the new URL
        await asyncio.sleep(5) 
        
        try:
            # Get the ABSOLUTE path of the current folder using __file__
            current_dir = os.path.dirname(os.path.abspath(__file__))
            script_path = os.path.join(current_dir, "update_url.py")
            
            if os.path.exists(script_path):
                # Launch it in the background so it doesn't freeze the server
                subprocess.Popen(["python3", script_path])
                print("🚀 [INFO] update_url.py executed to update the GitHub Gist.")
            else:
                print(f"⚠️ [WARNING] File not found: {script_path}")
        except Exception as e:
            print(f"❌ [ERROR] Failed to execute update_url.py: {e}")

    # Launch the background task
    asyncio.create_task(run_updater())

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

BASE_DIR = os.path.abspath(".")
VAULT_DIR = os.path.join(BASE_DIR, "MusicVault") 
GENERAL_DIR = os.path.join(BASE_DIR, "General")  
UPDATE_DIR = os.path.join(BASE_DIR, "updates")
USERS_DB_PATH = os.path.join(BASE_DIR, "users_db")

# Create necessary folders
for d in [VAULT_DIR, GENERAL_DIR, UPDATE_DIR, USERS_DB_PATH]:
    if not os.path.exists(d): os.makedirs(d)

SHARES_DB_PATH = os.path.join(BASE_DIR, "shares_db.json")

def load_shares():
    if not os.path.exists(SHARES_DB_PATH): return {}
    with open(SHARES_DB_PATH, "r") as f: return json.load(f)

def save_shares(shares):
    with open(SHARES_DB_PATH, "w") as f: json.dump(shares, f)

AVATARS_DIR = os.path.join(USERS_DB_PATH, "avatars")
os.makedirs(AVATARS_DIR, exist_ok=True)
VALID_LANGUAGES = {"en", "es", "ca"}
MAX_AVATAR_BYTES = 5 * 1024 * 1024

def user_txt(safe_user):
    return os.path.join(USERS_DB_PATH, f"{safe_user}.txt")

def settings_path(safe_user):
    return os.path.join(USERS_DB_PATH, f"{safe_user}_settings.json")

def avatar_path(safe_user):
    return os.path.join(AVATARS_DIR, f"{safe_user}.jpg")

def avatar_version(safe_user):
    """Marca de versión de la foto (milisegundos de la última modificación). 0 = sin foto."""
    p = avatar_path(safe_user)
    return int(os.path.getmtime(p) * 1000) if os.path.isfile(p) else 0

def load_user_settings(safe_user):
    p = settings_path(safe_user)
    if not os.path.exists(p): return {}
    try:
        with open(p, "r") as f: return json.load(f)
    except Exception:
        return {}

def save_user_settings(safe_user, data):
    p = settings_path(safe_user)
    tmp = p + ".tmp"
    with open(tmp, "w") as f: json.dump(data, f)
    os.replace(tmp, p)  # escritura atómica: nunca queda un JSON a medias

def read_wrapped_mode(safe_user):
    """'PUBLIC', 'PRIVATE', 'DISABLED', o None si el usuario nunca lo ha configurado."""
    path = user_txt(safe_user)
    if not os.path.exists(path): return None
    mode = None
    with open(path, "r") as f:
        for line in f.read().splitlines():
            if line.startswith("Wrapped:"):
                mode = line.split(":", 1)[1].strip()
    return mode

def account_active(safe_user):
    """La cuenta existe si tiene su carpeta en el servidor y su archivo en users_db."""
    return bool(safe_user) and os.path.isdir(os.path.join(BASE_DIR, safe_user)) \
        and os.path.exists(user_txt(safe_user))

ORDER_FILE = ".order.json"

def load_playlist_order(folder):
    """Lista de claves en el orden elegido por el usuario. [] si no hay orden guardado."""
    p = os.path.join(folder, ORDER_FILE)
    if not os.path.isfile(p): return []
    try:
        with open(p, "r") as f: data = json.load(f)
        return [x for x in data if isinstance(x, str)] if isinstance(data, list) else []
    except Exception:
        return []

def save_playlist_order(folder, order):
    p = os.path.join(folder, ORDER_FILE)
    tmp = p + ".tmp"
    with open(tmp, "w") as f: json.dump(order, f)
    os.replace(tmp, p)

# --- 🛡️ MIDDLEWARE ---

def country_allowed(request: Request):
    """Empty ALLOWED_COUNTRIES = no filter. The local network is always allowed."""
    if not ALLOWED_COUNTRIES: return True
    if "cf-ray" in request.headers:
        return request.headers.get("cf-ipcountry", "").upper() in ALLOWED_COUNTRIES
    try:
        return not ipaddress.ip_address(request.client.host).is_global
    except (ValueError, AttributeError):
        return False

@app.middleware("http")
async def verify_secret_key(request: Request, call_next):
    if not country_allowed(request):
        print(f"⛔ Country blocked: {request.headers.get('cf-ipcountry', 'unknown')}", flush=True)
        return JSONResponse(status_code=403, content={"error": "country_not_allowed"})

    # Public routes
    allowed_paths = ["/", "/update/check", "/cover"]
    
    if request.url.path in allowed_paths:
        return await call_next(request)
    
    # Key verification
    client_key = request.headers.get("x-secret-key", "")
    if not hmac.compare_digest(client_key.encode("utf-8"), API_SECRET_KEY.encode("utf-8")):
        return JSONResponse(status_code=403, content={"error": "⛔ Acceso Denegado: Clave Incorrecta"})
    
    response = await call_next(request)
    return response


# --- UTILITIES ---

def secure_path(path_str):
    if not path_str: return ""
    clean = path_str.replace("\\", "/").replace("~", "")
    if os.path.isabs(clean):
        return os.path.basename(clean)
    # Quita solo los componentes ".." (no los puntos dentro de un nombre, como "Webs..mp3")
    return "/".join(p for p in clean.split("/") if p != "..")

def has_traversal(p):
    """True si la ruta intenta salir de su carpeta: es absoluta o algún componente es '..'."""
    if not p: return False
    p = p.replace("\\", "/")
    if p.startswith("/"): return True
    return any(part == ".." for part in p.split("/"))

def natural_sort_key(s):
    return [int(text) if text.isdigit() else text.lower() for text in re.split('([0-9]+)', os.path.basename(s))]

def get_next_prefix(folder_path):
    if not os.path.exists(folder_path): return "0001"
    files = os.listdir(folder_path)
    max_num = 0
    for f in files:
        try:
            prefix = f.split("_")[0]
            if prefix.isdigit() and len(prefix) == 4:
                num = int(prefix)
                if num > max_num: max_num = num
        except: pass
    return f"{max_num + 1:04d}"

def organize_file(temp_path):
    try:
        audio = EasyID3(temp_path)
        artist = audio.get('artist', ['Desconocido'])[0].replace("/", "-")
        album = audio.get('album', ['Sencillos'])[0].replace("/", "-")
        
        # 🚀 IMPROVEMENT: Prioritize the filename cleaned by the client
        base_name = os.path.basename(temp_path)
        match = re.match(r"^(\d+)\s*-\s*(.*)\.mp3$", base_name, re.IGNORECASE)
        
        if match:
            # If the client named it "01 - Title.mp3", we trust this.
            track = match.group(1)
            title = match.group(2).replace("/", "-")
        else:
            # Fallback to ID3 metadata if the name has no format
            title = audio.get('title', [base_name])[0].replace("/", "-")
            track = audio.get('tracknumber', ['0'])[0].split('/')[0]
            
        filename = f"{int(track):02d} - {title}.mp3"
        save_dir = os.path.join(VAULT_DIR, artist, album)
        
        if not os.path.exists(save_dir): os.makedirs(save_dir)
        
        final_path = os.path.join(save_dir, filename)

        # --- EXTRACT COVER ---
        cover_path = os.path.join(save_dir, "cover.jpg")
        if not os.path.exists(cover_path):
            try:
                tags = ID3(temp_path)
                for tag in tags.values():
                    if isinstance(tag, APIC):
                        with open(cover_path, 'wb') as img:
                            img.write(tag.data)
                        break
            except: pass
        
        if os.path.exists(final_path):
            os.remove(temp_path); return final_path
        shutil.move(temp_path, final_path)
        return final_path
    except Exception as e:
        fallback = os.path.join(VAULT_DIR, "Unknown", "Unknown")
        if not os.path.exists(fallback): os.makedirs(fallback)
        final = os.path.join(fallback, os.path.basename(temp_path))
        if not os.path.exists(final): shutil.move(temp_path, final)
        return final

# --- MODELS ---

class PlaylistCreate(BaseModel):
    username: str; playlist_name: str

class AddSongs(BaseModel):
    username: str; playlist_name: str; songs: List[str]

class RenamePlaylist(BaseModel):
    username: str; old_name: str; new_name: str

class DeleteItem(BaseModel):
    username: str; path: str 

class SearchQuery(BaseModel):
    query: str

class AddFromVault(BaseModel):
    username: str; playlist_name: str; items: List[str]

class SyncStats(BaseModel):
    username: str
    plays: List[dict] # List of {timestamp, duration, song, artist}

class WrappedConfig(BaseModel):
    username: str
    enabled: bool
    is_public: bool

class UserSettingsUpdate(BaseModel):
    username: str
    language: Optional[str] = None

class ShareCreate(BaseModel):
    username: str
    path: str

class ShareImport(BaseModel):
    token: str
    target_username: str

class ReorderPlaylist(BaseModel):
    username: str
    playlist_path: str
    order: List[str]

# --- AUTHENTICATION ENDPOINTS ---

@app.post("/auth/register")
def register(username: str = Form(...), password: str = Form(...)):
    # 1. Clean name
    safe_user = secure_path(username)
    if not safe_user or not password:
        return JSONResponse({"error": "Faltan datos"}, 400)

    # 2. 🔥 SECURITY: Verify that the user's folder ALREADY EXISTS 🔥
    # If there is no folder, we do not allow registering a password.
    user_music_path = os.path.join(BASE_DIR, safe_user)
    if not os.path.exists(user_music_path) or not os.path.isdir(user_music_path):
        return JSONResponse({"error": "⛔ ACCESO DENEGADO: No tienes carpeta asignada en el servidor."}, 403)

    # 3. Check if a password is already assigned
    user_file = os.path.join(USERS_DB_PATH, f"{safe_user}.txt")
    if os.path.exists(user_file):
        return JSONResponse({"error": "El usuario ya está registrado"}, 409)

    # 4. Save password
    try:
        with open(user_file, 'w') as f:
            f.write(password)
            
        return {"message": "Registro completado con éxito"}
    except Exception as e:
        return JSONResponse({"error": str(e)}, 500)

@app.post("/auth/login")
def login(username: str = Form(...), password: str = Form(...), device_model: Optional[str] = Form(None)):
    safe_user = secure_path(username)
    user_file = os.path.join(USERS_DB_PATH, f"{safe_user}.txt")
    
    # If password file does not exist, user is not registered
    if not os.path.exists(user_file):
        return JSONResponse({"error": "Usuario no registrado"}, 404)

    try:
        # Read all lines
        with open(user_file, 'r') as f:
            lines = f.read().splitlines()
        
        if not lines:
            return JSONResponse({"error": "Archivo corrupto"}, 500)

        # The 1st line is ALWAYS the password
        stored_password = lines[0].strip()
        
        # --- COMPARISON DONE HERE ---
        if stored_password == password:
            
            # If everything is correct and a model was sent, save it
            if device_model:
                device_entry = f"Device: {device_model}"
                # Check if it already exists to avoid duplicates
                if device_entry not in lines:
                    with open(user_file, "a") as f:
                        f.write(f"\n{device_entry}")
                        
            return {"message": "Login correcto"}
        else:
            return JSONResponse({"error": "Contraseña incorrecta"}, 401)
    except Exception as e:
        return JSONResponse({"error": str(e)}, 500)

@app.get("/auth/check_user")
def check_user(username: str):
    safe_user = secure_path(username)
    blacklist = ["MusicVault", "__pycache__", "updates", "api_musica.py", "General", "temp_extract", "venv", "env", ".git", ".config", "nohup.out", "users_db"]
    if safe_user in blacklist: return {"exists": False}
    
    full_path = os.path.join(BASE_DIR, safe_user)
    # We only say it "exists" if it has a physical folder
    exists = os.path.exists(full_path) and os.path.isdir(full_path)
    return {"exists": exists}

# --- OTHER ENDPOINTS ---

@app.get("/")
def home(): return {"status": "Vault Online - Secured"}

@app.get("/system/folders")
def get_root_folders():
    ignored = ["api_musica.py", "__pycache__", "MusicVault", "temp.zip", "temp_extract", ".config", ".git", "venv", "env", "nohup.out", "updates", "users_db"]
    folders = []
    try:
        if not os.path.exists(BASE_DIR): return {"folders": []}
        for name in os.listdir(BASE_DIR):
            full_path = os.path.join(BASE_DIR, name)
            if name not in ignored and os.path.isdir(full_path): folders.append(name)
        return {"folders": sorted(folders)}
    except Exception as e: return {"error": str(e)}

@app.post("/upload_zip")
async def upload_zip(request: Request, file: UploadFile = File(...), target_playlist: str = Form(...)):
    admin_key = request.headers.get("x-admin-key")
    if admin_key != ADMIN_SECRET_KEY:
        return JSONResponse(status_code=403, content={"error": "Sols l'administrador pot pujar música nova."})
    temp_zip = "temp.zip"; temp_extract = "temp_extract"

    with open(temp_zip, "wb") as buffer: shutil.copyfileobj(file.file, buffer)

    if os.path.exists(temp_extract): shutil.rmtree(temp_extract)

    with zipfile.ZipFile(temp_zip, 'r') as zip_ref: zip_ref.extractall(temp_extract)

    extracted_files = []

    for root, dirs, files in os.walk(temp_extract):
        for name in files:
            if name.lower().endswith(".mp3"): extracted_files.append(os.path.join(root, name))

    extracted_files.sort(key=natural_sort_key); processed_count = 0

    for full_path in extracted_files:
        vault_path = organize_file(full_path)
        if target_playlist and target_playlist != "null" and target_playlist != "":
            safe_target = secure_path(target_playlist)
            if safe_target.startswith("General"): dest_dir = os.path.join(BASE_DIR, safe_target)
            else: dest_dir = os.path.join(BASE_DIR, safe_target)
            if not os.path.exists(dest_dir):
                parent_dir = os.path.dirname(dest_dir)
                if not os.path.exists(parent_dir) and parent_dir != BASE_DIR: continue 
                os.makedirs(dest_dir)
            prefix = get_next_prefix(dest_dir); final_filename = os.path.basename(vault_path)
            dst = os.path.join(dest_dir, f"{prefix}_{final_filename}")
            if not os.path.exists(dst): os.symlink(vault_path, dst); processed_count += 1

    os.remove(temp_zip)
    if os.path.exists(temp_extract): shutil.rmtree(temp_extract)
    return {"status": "ok", "processed": processed_count}

@app.post("/search")
def search_vault(data: SearchQuery):
    query = data.query.lower(); results = []
    if not os.path.exists(VAULT_DIR): return {"results": []}
    
    for artist in os.listdir(VAULT_DIR):
        artist_path = os.path.join(VAULT_DIR, artist)
        if not os.path.isdir(artist_path): continue
        
        if query in artist.lower():
            results.append({"type": "artist", "title": artist, "artist": "Artista", "path_id": artist})

        for album in os.listdir(artist_path):
            album_path = os.path.join(artist_path, album)
            if not os.path.isdir(album_path): continue
            
            is_match = query in album.lower()
            files = [f for f in os.listdir(album_path) if f.endswith(".mp3")]
            
            if is_match: 
                results.append({"type": "album", "title": album, "artist": artist, "count": len(files), "path_id": os.path.join(artist, album)})
            
            for f in files:
                if query in f.lower() and not is_match: 
                    results.append({"type": "song", "title": f, "artist": artist, "album": album, "path_id": os.path.join(artist, album, f)})
                    
    return {"results": results}

@app.post("/playlist/add_from_vault")
def add_from_vault(data: AddFromVault):
    safe_user = secure_path(data.username); safe_pl = secure_path(data.playlist_name)
    if safe_pl == "General" or safe_pl.startswith("General/"): dest_dir = os.path.join(BASE_DIR, safe_pl)
    else: dest_dir = os.path.join(BASE_DIR, safe_user, safe_pl)
    if not os.path.exists(dest_dir): os.makedirs(dest_dir)
    count = 0
    for item_path in data.items:
        if has_traversal(item_path): continue
        
        # 🔥 SMART PATH (Searches where it belongs) 🔥
        full_src = ""
        if item_path.startswith("General"): full_src = os.path.join(BASE_DIR, item_path)
        elif os.path.exists(os.path.join(BASE_DIR, safe_user, item_path)): full_src = os.path.join(BASE_DIR, safe_user, item_path)
        else: full_src = os.path.join(VAULT_DIR, item_path)

        if os.path.isdir(full_src):
            files = [f for f in os.listdir(full_src) if f.endswith(".mp3")]
            files.sort(key=natural_sort_key)
            for f in files:
                src = os.path.join(full_src, f)
                dst = os.path.join(dest_dir, f"{get_next_prefix(dest_dir)}_{f}")
                if not os.path.exists(dst): 
                    try: os.symlink(os.path.realpath(src), dst); count += 1
                    except: pass
        else:
            if os.path.exists(full_src):
                dst = os.path.join(dest_dir, f"{get_next_prefix(dest_dir)}_{os.path.basename(full_src)}")
                if not os.path.exists(dst): 
                    try: os.symlink(os.path.realpath(full_src), dst); count += 1
                    except: pass
    return {"success": True, "added": count}

@app.get("/browse")
def browse(username: str, folder: str = ""):
    safe_user = secure_path(username)
    if not account_active(safe_user):
        return JSONResponse({"error": "account_deleted"}, 410)
    folder = folder.replace("\\", "/") 
    if has_traversal(folder): return JSONResponse({"error": "Ruta inválida"}, 403)
    
    is_vault = False
    target = ""
    current_rel = folder

    if folder == "General" or folder.startswith("General/"): 
        target = os.path.join(BASE_DIR, folder)
    else:
        user_target = os.path.join(BASE_DIR, safe_user, folder)
        vault_target = os.path.join(VAULT_DIR, folder)

        if os.path.exists(user_target):
            target = user_target
        elif os.path.exists(vault_target):
            target = vault_target
            is_vault = True
        else:
            return JSONResponse({"error": "No existe"}, 404)
    
    items = []
    try:
        for name in os.listdir(target):
            path_rel = name if current_rel == "" else os.path.join(current_rel, name)
            path_rel = path_rel.replace("\\", "/") 
            full_path = os.path.join(target, name)
            
            if os.path.isdir(full_path):
                items.append({"name": name, "type": "folder", "path": path_rel, "artist": ""})
            
            elif name.lower().endswith(".mp3"):
                detected_artist = "SpotiFly"
                try:
                    real_path = os.path.realpath(full_path)
                    if "MusicVault" in real_path:
                        parts = real_path.split(os.sep)
                        if "MusicVault" in parts:
                            idx = parts.index("MusicVault")
                            if idx + 1 < len(parts):
                                detected_artist = parts[idx + 1] 
                except:
                    pass
                items.append({"name": name, "type": "file", "path": path_rel, "artist": detected_artist})

                items.sort(key=lambda x: (x["type"] != "folder", x["name"].lower()))
        order = [] if is_vault else load_playlist_order(target)
        if order:
            pos = {k: i for i, k in enumerate(order)}
            # sort() es estable: lo que no esté en el orden (canciones nuevas) queda al final, por nombre
            items.sort(key=lambda x: (x["type"] != "folder", pos.get(x["name"], len(pos))))
        return {"current_path": current_rel, "items": items, "is_vault": is_vault, "order": order}
    except Exception as e: return JSONResponse({"error": str(e)}, 500)

@app.post("/playlist/create")
def create_pl(data: PlaylistCreate):
    safe_user = secure_path(data.username); safe_pl = secure_path(data.playlist_name)
    path = os.path.join(BASE_DIR, safe_user, safe_pl)
    if os.path.exists(path): return {"error": "Ya existe"}
    os.makedirs(path); return {"success": True}

@app.post("/playlist/add")
def add_s(data: AddSongs):
    safe_user = secure_path(data.username); safe_pl = secure_path(data.playlist_name)
    pl_path = os.path.join(BASE_DIR, safe_user, safe_pl)
    if not os.path.exists(pl_path): os.makedirs(pl_path) # Create for prevention
    c = 0
    def link_file(src_path):
        nonlocal c
        if os.path.isfile(src_path) and src_path.lower().endswith(".mp3"):
            prefix = get_next_prefix(pl_path); dst = os.path.join(pl_path, f"{prefix}_{os.path.basename(src_path)}")
            if not os.path.exists(dst): 
                try: os.symlink(os.path.realpath(src_path), dst); c += 1
                except: pass
    for s in data.songs:
        if has_traversal(s): continue
        
        # 🔥 SMART PATH (Searches where it belongs) 🔥
        full_src = ""
        if s.startswith("General"): full_src = os.path.join(BASE_DIR, s)
        elif os.path.exists(os.path.join(BASE_DIR, safe_user, s)): full_src = os.path.join(BASE_DIR, safe_user, s)
        else: full_src = os.path.join(VAULT_DIR, s)

        if os.path.isdir(full_src):
            for root, dirs, files in os.walk(full_src):
                files.sort(key=natural_sort_key)
                for file in files: link_file(os.path.join(root, file))
        else: link_file(full_src)
    return {"success": True, "added": c}

# --- 🔥 HERE WE APPLY THE STREAMING CHUNKS IMPROVEMENT 🔥 ---
@app.get("/stream")
def stream(request: Request, username: str, path: str):
    if has_traversal(path): return JSONResponse({"error": "Hack detected"}, 403)
    safe_user = secure_path(username)
    if not account_active(safe_user):
        return JSONResponse({"error": "account_deleted"}, 410)
    p_general = os.path.join(BASE_DIR, path)
    p_user = os.path.join(BASE_DIR, safe_user, path)
    p_vault = os.path.join(VAULT_DIR, path)

    # Find the correct file following your original logic
    file_path = None
    if path.startswith("General") and os.path.isfile(p_general):
        file_path = p_general
    elif os.path.isfile(p_user):
        file_path = p_user
    elif os.path.isfile(p_vault):
        file_path = p_vault

    if not file_path:
        return JSONResponse({"error": "404"}, 404)

    file_size = os.path.getsize(file_path)
    CHUNK_SIZE = 1024 * 256  # 256 KB per chunk

    range_header = request.headers.get("Range")

    def iter_file(start: int, end: int):
        with open(file_path, "rb") as f:
            f.seek(start)
            remaining = end - start + 1
            while remaining > 0:
                chunk = f.read(min(CHUNK_SIZE, remaining))
                if not chunk:
                    break
                remaining -= len(chunk)
                yield chunk

    if range_header:
        # Parse "Range: bytes=start-end" or "bytes=start-"
        match = re.match(r"bytes=(\d+)-(\d*)", range_header)
        if match:
            start = int(match.group(1))
            end = int(match.group(2)) if match.group(2) else file_size - 1
            end = min(end, file_size - 1)

            if start > end or start >= file_size:
                return Response(
                    status_code=416,
                    headers={"Content-Range": f"bytes */{file_size}"}
                )

            content_length = end - start + 1
            return StreamingResponse(
                iter_file(start, end),
                status_code=206,
                media_type="audio/mpeg",
                headers={
                    "Content-Range": f"bytes {start}-{end}/{file_size}",
                    "Accept-Ranges": "bytes",
                    "Content-Length": str(content_length),
                    "Cache-Control": "no-cache",
                }
            )

    # Without Range: send the complete file also in streaming
    return StreamingResponse(
        iter_file(0, file_size - 1),
        status_code=200,
        media_type="audio/mpeg",
        headers={
            "Accept-Ranges": "bytes",
            "Content-Length": str(file_size),
            "Cache-Control": "no-cache",
        }
    )
# --------------------------------------------------------

@app.post("/playlist/delete_item")
def delete_item(data: DeleteItem):
    safe_user = secure_path(data.username)
    if has_traversal(data.path): return {"error": "Hack detected"}
    blacklist = ["MusicVault", "General", "updates", "users_db", "__pycache__"]
    if safe_user in blacklist:
        return {"error": "Hack Detected: No tens permís per a tocar carpetes del sistema."}

    target = os.path.join(BASE_DIR, safe_user, data.path)

    if "General" in data.path and has_traversal(data.path): return {"error": "No permitido"}

    try:
        if os.path.isdir(target): shutil.rmtree(target)
        elif os.path.isfile(target): os.remove(target)
        else: return {"error": "No encontrado"}
        return {"success": True}
    except Exception as e: return {"error": str(e)}

@app.post("/playlist/rename")
def rename_playlist(data: RenamePlaylist):
    safe_user = secure_path(data.username); safe_old = secure_path(data.old_name); safe_new = secure_path(data.new_name)
    old_p = os.path.join(BASE_DIR, safe_user, safe_old); new_p = os.path.join(BASE_DIR, safe_user, safe_new)
    try: os.rename(old_p, new_p); return {"success": True}
    except Exception as e: return {"error": str(e)}

@app.get("/update/check")
def check_update():
    json_path = os.path.join(UPDATE_DIR, "version.json")
    if os.path.exists(json_path): return FileResponse(json_path)
    return {"version": 0}

@app.get("/update/download")
def download_update():
    if not os.path.exists(UPDATE_DIR): return JSONResponse({"error": "No updates folder"}, 404)
    files = [f for f in os.listdir(UPDATE_DIR) if f.endswith(".apk")]
    if files: return FileResponse(os.path.join(UPDATE_DIR, files[0]), media_type='application/vnd.android.package-archive', filename="spotifly_update.apk")
    return JSONResponse({"error": "No .apk found"}, 404)

@app.post("/system/upload_update")
async def upload_update_remoto(request: Request, apk_file: UploadFile = File(...), json_file: UploadFile = File(...)):
    admin_key = request.headers.get("x-admin-key")
    if admin_key != ADMIN_SECRET_KEY:
        return JSONResponse(status_code=403, content={"error": "Hack Detected: Només l'administrador pot pujar APKs."})
    try:
        if os.path.exists(UPDATE_DIR):
            for f in os.listdir(UPDATE_DIR): os.remove(os.path.join(UPDATE_DIR, f))
        else: os.makedirs(UPDATE_DIR)
        apk_path = os.path.join(UPDATE_DIR, apk_file.filename)
        with open(apk_path, "wb") as buffer: shutil.copyfileobj(apk_file.file, buffer)
        json_path = os.path.join(UPDATE_DIR, "version.json")
        with open(json_path, "wb") as buffer: shutil.copyfileobj(json_file.file, buffer)
        return {"status": "ok", "msg": "Update desplegado correctamente"}
    except Exception as e: return JSONResponse(status_code=500, content={"error": str(e)})

@app.get("/cover")
def get_cover(username: str, path: str):
    path = unquote(path).lstrip('/')
    if "../" in path: return JSONResponse({"error": "Hack detected"}, 403)
    safe_user = secure_path(username)
    if not account_active(safe_user):
        return JSONResponse({"error": "account_deleted"}, 410)
    if path.startswith("General"): target = os.path.join(BASE_DIR, path)
    elif os.path.exists(os.path.join(BASE_DIR, safe_user, path)): target = os.path.join(BASE_DIR, safe_user, path)
    else: target = os.path.join(VAULT_DIR, path)

    if os.path.isfile(target) and target.lower().endswith(".mp3"):
        try:
            tags = ID3(target)
            for tag in tags.values():
                if isinstance(tag, APIC): return Response(content=tag.data, media_type="image/jpeg")
        except: pass
        target = os.path.dirname(target)
    elif os.path.isfile(target):
        target = os.path.dirname(target)

    for img_name in ["cover.jpg", "cover.png", "folder.jpg", "folder.png", "artwork.jpg"]:
        img_path = os.path.join(target, img_name)
        if os.path.exists(img_path): return FileResponse(img_path)

    if os.path.isdir(target):
        for f in os.listdir(target):
            if f.lower().endswith(".mp3"):
                try:
                    tags = ID3(os.path.join(target, f))
                    for tag in tags.values():
                        if isinstance(tag, APIC): return Response(content=tag.data, media_type="image/jpeg")
                except: continue
    return JSONResponse({"error": "No cover"}, 404)

@app.post("/playlist/upload_cover")
async def upload_playlist_cover(file: UploadFile = File(...), username: str = Form(...), playlist_path: str = Form(...)):
    safe_user = secure_path(username)
    if playlist_path.startswith("General"): dest_dir = os.path.join(BASE_DIR, playlist_path)
    else: dest_dir = os.path.join(BASE_DIR, safe_user, playlist_path)
    if not os.path.exists(dest_dir): return JSONResponse({"error": "Playlist no existe"}, 404)
    save_path = os.path.join(dest_dir, "cover.jpg")
    with open(save_path, "wb") as buffer: shutil.copyfileobj(file.file, buffer)
    return {"status": "ok", "msg": "Portada actualizada"}

@app.post("/auth/get_devices")
def get_devices(username: str = Form(...)):
    safe_user = secure_path(username)
    user_file = os.path.join(USERS_DB_PATH, f"{safe_user}.txt")
    
    if not os.path.exists(user_file):
        return JSONResponse({"devices": []})

    try:
        with open(user_file, 'r') as f:
            lines = f.read().splitlines()
        
        # The first line is the password, skip it
        devices = []
        if len(lines) > 1:
            for line in lines[1:]:
                if line.startswith("Device: "):
                    # Remove the "Device: " prefix to send only the name
                    devices.append(line.replace("Device: ", "").strip())
                    
        return {"devices": devices}
    except Exception as e:
        return JSONResponse({"error": str(e)}, 500)
        
@app.post("/stats/config")
def update_stats_config(data: WrappedConfig):
    safe_user = secure_path(data.username)
    user_file = os.path.join(USERS_DB_PATH, f"{safe_user}.txt")
    if not os.path.exists(user_file): return JSONResponse({"error": "User not found"}, 404)

    try:
        with open(user_file, 'r') as f:
            lines = f.read().splitlines()
        
        # Filter old configurations
        new_lines = [l for l in lines if not l.startswith("Wrapped:")]
        
        if data.enabled:
            mode = "PUBLIC" if data.is_public else "PRIVATE"
            new_lines.append(f"Wrapped: {mode}")
        else:
            new_lines.append("Wrapped: DISABLED")
            # Optional: If disabled, we could delete the logs, 
            # but for now we only mark it to stop logging.

        with open(user_file, 'w') as f:
            f.write("\n".join(new_lines))
            
        return {"status": "updated"}
    except Exception as e: return JSONResponse({"error": str(e)}, 500)

@app.post("/stats/sync")
def sync_stats(data: SyncStats):
    safe_user = secure_path(data.username)
    user_file = os.path.join(USERS_DB_PATH, f"{safe_user}.txt")
    
    is_enabled = read_wrapped_mode(safe_user) in ("PUBLIC", "PRIVATE")
    
    if not is_enabled:
        return {"status": "ignored", "msg": "Wrapped is disabled"}

    try:
        with open(user_file, "a") as f:
            for p in data.plays:
                # Format: LOG|timestamp|seconds|SongName|Artist
                line = f"LOG|{p['timestamp']}|{p['duration']}|{p['song']}|{p['artist']}"
                f.write(f"\n{line}")
        return {"status": "synced"}
    except Exception as e: return JSONResponse({"error": str(e)}, 500)

@app.get("/stats/get")
def get_stats(username: str, period: str = "week"): # period: week, month, year
    safe_user = secure_path(username)
    user_file = os.path.join(USERS_DB_PATH, f"{safe_user}.txt")
    if not os.path.exists(user_file): return JSONResponse({"error": "User not found"}, 404)

    # Calculate time limits
    now = time.time()
    limit = 0
    if period == "week": limit = now - (7 * 24 * 3600)
    elif period == "month": limit = now - (30 * 24 * 3600)
    elif period == "year": limit = now - (365 * 24 * 3600)

    total_seconds = 0
    song_counts = {} # { "SongName": count }
    
    try:
        with open(user_file, 'r') as f:
            lines = f.read().splitlines()

        # Check config
        config = "DISABLED"
        for l in lines:
            if l.startswith("Wrapped:"): config = l.split(":")[1].strip()
        
        if config == "DISABLED":
            return {"enabled": False}

        for line in lines:
            if line.startswith("LOG|"):
                parts = line.split("|")
                # LOG|timestamp|duration|song|artist
                if len(parts) >= 4:
                    ts = float(parts[1])
                    if ts > limit:
                        dur = int(parts[2])
                        song = parts[3]
                        artist = parts[4] if len(parts) > 4 else "Unknown"
                        
                        total_seconds += dur
                        if dur >= 30:
                            full_name = f"{song} - {artist}"
                            song_counts[full_name] = song_counts.get(full_name, 0) + 1
        
        # Sort Top 5
        sorted_songs = sorted(song_counts.items(), key=lambda item: item[1], reverse=True)[:5]
        top_5 = [{"name": k, "plays": v} for k, v in sorted_songs]

        return {
            "enabled": True,
            "period": period,
            "total_minutes": int(total_seconds / 60),
            "total_hours": round(total_seconds / 3600, 1),
            "top_5": top_5,
            "config": config
        }
    except Exception as e: return JSONResponse({"error": str(e)}, 500)
    
@app.get("/stats/community")
def get_community_stats(period: str = "week"):
    community = []
    
    # Calculate time limit
    now = time.time()
    limit = 0
    if period == "week": limit = now - (604800)
    elif period == "month": limit = now - (2592000)
    elif period == "year": limit = now - (31536000)

    try:
        if not os.path.exists(USERS_DB_PATH): return {"users": []}
        
        for filename in os.listdir(USERS_DB_PATH):
            if not filename.endswith(".txt"): continue
            
            username = filename.replace(".txt", "")
            filepath = os.path.join(USERS_DB_PATH, filename)
            
            with open(filepath, 'r') as f:
                lines = f.read().splitlines()
            
            # 1. Check if it's PUBLIC
            is_public = False
            for l in lines:
                if l == "Wrapped: PUBLIC":
                    is_public = True
                    break
            
            if is_public:
                # 2. Calculate their minutes for the ranking
                total_sec = 0
                for l in lines:
                    if l.startswith("LOG|"):
                        parts = l.split("|")
                        if len(parts) >= 3:
                            ts = float(parts[1])
                            if ts > limit:
                                total_sec += int(parts[2])
                
                community.append({
                    "username": username,
                    "minutes": int(total_sec / 60),
                    "avatar_v": avatar_version(username)
                })
        # Sort by who has listened to the most music
        community.sort(key=lambda x: x["minutes"], reverse=True)
        return {"users": community}
        
    except Exception as e: return JSONResponse({"error": str(e)}, 500)
    
@app.get("/vault/artists")
def get_vault_artists():
    try:
        if not os.path.exists(VAULT_DIR): return {"results": []}
        artists = [d for d in os.listdir(VAULT_DIR) if os.path.isdir(os.path.join(VAULT_DIR, d))]
        artists.sort(key=lambda s: s.lower())
        results = [{"type": "artist", "title": a, "artist": "Artista", "path_id": a} for a in artists]
        return {"results": results}
    except Exception as e: return JSONResponse({"error": str(e)}, 500)

@app.post("/share/create")
def create_share(data: ShareCreate):
    safe_user = secure_path(data.username)
    # Smart paths
    if data.path.startswith("General"):
        source_path = os.path.join(BASE_DIR, data.path)
    else:
        source_path = os.path.join(BASE_DIR, safe_user, data.path)
        
    if not os.path.exists(source_path):
        return JSONResponse({"error": "Playlist no trobada"}, 404)

    token = str(uuid.uuid4())
    shares = load_shares()
    # Save the owner and the shared path
    shares[token] = {"owner": safe_user, "path": data.path}
    save_shares(shares)

    return {"token": token}

@app.post("/share/import")
def import_share(data: ShareImport):
    shares = load_shares()
    if data.token not in shares:
        return JSONResponse({"error": "Enllaç invàlid o caducat"}, 404)

    share_info = shares[data.token]
    owner = share_info["owner"]
    original_path = share_info["path"]
    safe_new_user = secure_path(data.target_username)

    if original_path.startswith("General"):
        src_dir = os.path.join(BASE_DIR, original_path)
    else:
        src_dir = os.path.join(BASE_DIR, owner, original_path)

    if not os.path.exists(src_dir):
        return JSONResponse({"error": "La playlist original ja no existeix"}, 404)

    # Create folder for the new user
    playlist_name = os.path.basename(original_path)
    dest_dir = os.path.join(BASE_DIR, safe_new_user, f"{playlist_name}")

    # If one with that name already exists, add a number
    counter = 1
    while os.path.exists(dest_dir):
        dest_dir = os.path.join(BASE_DIR, safe_new_user, f"{playlist_name} (Compartida {counter})")
        counter += 1

    os.makedirs(dest_dir)

    # Copy cover and symlinks of the songs (avoiding broken symlinks)
    count = 0
    for item in os.listdir(src_dir):
        src_item = os.path.join(src_dir, item)
        if os.path.isfile(src_item):
            dst_item = os.path.join(dest_dir, item)
            try:
                if src_item.lower().endswith(".mp3"):
                    real_src = os.path.realpath(src_item) # Find the real file in the Vault
                    os.symlink(real_src, dst_item)
                    count += 1
                elif item in ["cover.jpg", "cover.png"]:
                    shutil.copy2(src_item, dst_item)
            except: pass

    return {"success": True, "added": count, "new_playlist": os.path.basename(dest_dir)}

@app.get("/share/link", response_class=HTMLResponse)
def share_redirect(request: Request, token: str):
    shares = load_shares()
    if token not in shares:
        return HTMLResponse(content="<h1>Enllaç invàlid o caducat</h1>", status_code=404)

    share_info = shares[token]
    owner = share_info["owner"]
    path = share_info["path"]

    item_name = os.path.basename(path)
    is_song = item_name.lower().endswith(".mp3")
    if is_song:
        item_name = re.sub(r"(?i)\.mp3$", "", item_name)
        item_name = re.sub(r"^(\d+[\s_\-]*)+", "", item_name).strip()
    if not item_name:
        item_name = "Playlist Compartida"
    share_desc = "T'han compartit esta cançó" if is_song else "T'han compartit esta llista de reproducció"
    # Build the base public URL (detecting Cloudflare or proxies)
    scheme = request.headers.get("x-forwarded-proto", "http")
    host = request.headers.get("x-forwarded-host", request.headers.get("host", "localhost:5000"))
    base_url = f"{scheme}://{host}"

    # Build the cover URL. Telegram NEEDS an absolute URL.
    encoded_path = quote(path)
    cover_url = f"{base_url}/cover?username={owner}&path={encoded_path}"
    share_url = f"{base_url}/share/link?token={token}"

    # Generate the web with meta-tags for Telegram/WhatsApp
    html_content = f"""
    <!DOCTYPE html>
    <html lang="ca">
    <head>
        <meta charset="UTF-8">
        <meta name="viewport" content="width=device-width, initial-scale=1.0">
        <title>{item_name} - ResoNode</title>

        <!-- Open Graph tags for Telegram, WhatsApp, Discord... -->
        <meta property="og:title" content="{item_name}">
        <meta property="og:description" content="{share_desc}. Fes clic per obrir-la a ResoNode!">
        <meta property="og:image" content="{cover_url}">
        <meta property="og:url" content="{share_url}">
        <meta property="og:type" content="music.playlist">

        <!-- Tags for Twitter/X -->
        <meta name="twitter:card" content="summary_large_image">
        <meta name="twitter:title" content="{item_name}">
        <meta name="twitter:description" content="Obre-ho a ResoNode!">
        <meta name="twitter:image" content="{cover_url}">

        <!-- Automatic redirection to the Android App -->
        <meta http-equiv="refresh" content="0; url=resonode://share?token={token}">
        <script>
            window.onload = function() {{
                window.location.href = "resonode://share?token={token}";
            }};
        </script>
    </head>
    <body style="background-color: #121212; color: #1DB954; font-family: Arial, sans-serif; text-align: center; padding-top: 20%;">
        <h1>ResoNode</h1>
        <h2 style="color: white;">Obrint "{item_name}"...</h2>
        <p style="color: gray;">Si l'aplicació no s'obri automàticament, comprova que la tens instal·lada.</p>
    </body>
    </html>
    """
    
    return HTMLResponse(content=html_content)

@app.get("/share/resolve")
def share_resolve(token: str):
    shares = load_shares()
    if token not in shares: return JSONResponse({"error": "Enllaç invàlid"}, 404)
    info = shares[token]
    owner = info["owner"]
    path = info["path"]
    
    if path.startswith("General"):
        full_path = os.path.join(BASE_DIR, path)
    else:
        full_path = os.path.join(BASE_DIR, owner, path)
        
    is_file = os.path.isfile(full_path)
    
    # Extract the artist if it's a single song
    artist = "Desconegut"
    if is_file and path.lower().endswith(".mp3"):
        try:
            audio = EasyID3(full_path)
            artist = audio.get('artist', ['Desconegut'])[0]
        except: pass
        
    return {
        "type": "file" if is_file else "folder",
        "owner": owner,
        "path": path,
        "name": os.path.basename(path),
        "artist": artist
    }

class ShareImportItems(BaseModel):
    token: str
    target_username: str
    target_playlist: str
    items: List[str]

@app.post("/share/import_items")
def share_import_items(data: ShareImportItems):
    shares = load_shares()
    if data.token not in shares: return JSONResponse({"error": "Enllaç invàlid"}, 404)
    info = shares[data.token]
    owner = info["owner"]
    src_path = info["path"]

    safe_new_user = secure_path(data.target_username)
    safe_target_pl = secure_path(data.target_playlist)

    dest_dir = os.path.join(BASE_DIR, safe_new_user, safe_target_pl)
    if not os.path.exists(dest_dir): os.makedirs(dest_dir)

    if src_path.startswith("General"):
        full_src_path = os.path.join(BASE_DIR, src_path)
    else:
        full_src_path = os.path.join(BASE_DIR, owner, src_path)

    is_file = os.path.isfile(full_src_path)

    count = 0
    skipped = []
    for filename in data.items:
        safe_file = secure_path(filename)
        item_src = full_src_path if is_file else os.path.join(full_src_path, safe_file)

        if not (os.path.isfile(item_src) and item_src.lower().endswith(".mp3")):
            print(f"[import_items] NO ENCONTRADO: {filename!r} -> {item_src}", flush=True)
            skipped.append(filename)
            continue

        dst_item = os.path.join(dest_dir, f"{get_next_prefix(dest_dir)}_{os.path.basename(item_src)}")
        try:
            os.symlink(os.path.realpath(item_src), dst_item)
            count += 1
        except Exception as e:
            print(f"[import_items] ERROR symlink {dst_item}: {e}", flush=True)
            skipped.append(filename)

    # Portada de la playlist compartida (si la tiene y aún no hay una)
    if not is_file:
        for cover in ("cover.jpg", "cover.png"):
            src_cover = os.path.join(full_src_path, cover)
            dst_cover = os.path.join(dest_dir, cover)
            if os.path.isfile(src_cover) and not os.path.exists(dst_cover):
                try: shutil.copy2(src_cover, dst_cover)
                except Exception as e: print(f"[import_items] ERROR portada: {e}", flush=True)
                break

    return {"success": count > 0, "added": count, "skipped": len(skipped)}

@app.get("/user/settings")
def get_user_settings(username: str):
    safe_user = secure_path(username)
    if not safe_user or not os.path.exists(user_txt(safe_user)):
        return JSONResponse({"error": "User not found"}, 404)
    settings = load_user_settings(safe_user)
    mode = read_wrapped_mode(safe_user)
    return {
        "language": settings.get("language"),
        "wrapped_configured": mode is not None,
        "wrapped_enabled": mode in ("PUBLIC", "PRIVATE"),
        "wrapped_public": mode == "PUBLIC",
        "avatar_v": avatar_version(safe_user),
    }

@app.post("/user/settings")
def update_user_settings(data: UserSettingsUpdate):
    safe_user = secure_path(data.username)
    if not safe_user or not os.path.exists(user_txt(safe_user)):
        return JSONResponse({"error": "User not found"}, 404)
    settings = load_user_settings(safe_user)
    if data.language is not None:
        if data.language not in VALID_LANGUAGES:
            return JSONResponse({"error": "Idioma no válido"}, 400)
        settings["language"] = data.language
    save_user_settings(safe_user, settings)
    return {"status": "updated"}

@app.post("/user/avatar")
async def upload_avatar(username: str = Form(...), file: UploadFile = File(...)):
    safe_user = secure_path(username)
    if not safe_user or not os.path.exists(user_txt(safe_user)):
        return JSONResponse({"error": "User not found"}, 404)
    data = await file.read()
    if not data or len(data) > MAX_AVATAR_BYTES:
        return JSONResponse({"error": "Imagen vacía o demasiado grande"}, 400)
    final_path = avatar_path(safe_user)
    tmp_path = final_path + ".tmp"
    with open(tmp_path, "wb") as f: f.write(data)
    os.replace(tmp_path, final_path)
    return {"status": "ok", "avatar_v": avatar_version(safe_user)}

@app.get("/user/avatar")
def get_avatar(username: str, viewer: str = ""):
    owner = secure_path(username)
    who = secure_path(viewer)
    # La foto de otro usuario solo se ve si su Wrapped es público
    if who != owner and read_wrapped_mode(owner) != "PUBLIC":
        return JSONResponse({"error": "Perfil privado"}, 403)
    p = avatar_path(owner)
    if not os.path.isfile(p):
        return JSONResponse({"error": "Sin foto"}, 404)
    return FileResponse(p, media_type="image/jpeg", headers={"Cache-Control": "no-cache"})

@app.post("/playlist/reorder")
def reorder_playlist(data: ReorderPlaylist):
    safe_user = secure_path(data.username)
    # Solo playlists propias: nada de General ni rutas raras
    if not safe_user or has_traversal(data.playlist_path) or data.playlist_path.startswith("General"):
        return JSONResponse({"error": "No permitido"}, 403)
    target = os.path.join(BASE_DIR, safe_user, data.playlist_path)
    if not os.path.isdir(target):
        return JSONResponse({"error": "Playlist no existe"}, 404)
    order = [k for k in data.order if isinstance(k, str) and len(k) < 2048][:5000]
    save_playlist_order(target, order)
    return {"success": True}

if __name__ == "__main__":
    import uvicorn
    # 🔥 LISTEN ON ALL IPS 🔥
    print(f"🔥 INICIANDO SERVIDOR EN PUERTO {SERVER_PORT} 🔥")
    uvicorn.run(app, host="0.0.0.0", port=SERVER_PORT)
