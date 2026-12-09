import os
import re
import sys
import json
import time
import base64
import hashlib
import shutil
import tempfile
import subprocess
import zipfile

import requests
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.backends import default_backend

try:
    from mutagen.id3 import ID3, APIC, TIT2, TPE1, TALB, TRCK, ID3NoHeaderError
except ImportError:
    print("❌ CRITICAL ERROR: 'mutagen' library is missing. Please run: pip install mutagen")
    sys.exit(1)

# --- SECURE CONFIGURATION IMPORT ---
# Get parent directory (ResoNode) and append 'server' folder to path
current_dir = os.path.dirname(os.path.abspath(__file__))
parent_dir = os.path.dirname(current_dir)
server_dir = os.path.join(parent_dir, "server")
sys.path.append(server_dir)

try:
    import server_config
except ImportError:
    print("❌ CRITICAL ERROR: 'server_config.py' not found in the 'server' folder.")
    sys.exit(1)

API_SECRET_KEY = server_config.API_SECRET_KEY
ADMIN_SECRET_KEY = getattr(server_config, 'ADMIN_SECRET_KEY', "")
URL_CASA = getattr(server_config, 'URL_CASA', "http://192.168.1.100:8000")
GIST_ID = getattr(server_config, 'GIST_ID', "YOUR_GIST_ID_HERE")

COVER_SIZE = 1000
FOLDER_COVER_NAMES = ("cover", "folder", "front", "album", "albumart")
IMAGE_EXTS = (".jpg", ".jpeg", ".png", ".webp")

# -----------------------------------------------


def is_yes(answer):
    a = answer.strip().lower()
    return a.startswith('y') or a.startswith('s')


def decrypt_url_aes(ciphertext_base64, secret):
    try:
        key = hashlib.sha256(secret.encode('utf-8')).digest()
        decoded = base64.b64decode(ciphertext_base64)
        iv = decoded[:16]
        ciphertext = decoded[16:]

        cipher = Cipher(algorithms.AES(key), modes.CBC(iv), backend=default_backend())
        decryptor = cipher.decryptor()
        plaintext_padded = decryptor.update(ciphertext) + decryptor.finalize()

        pad_len = plaintext_padded[-1]
        return plaintext_padded[:-pad_len].decode('utf-8')
    except Exception as e:
        print(f"❌ Error decrypting link: {e}")
        return None


def get_url_from_gist():
    print("🌍 Fetching encrypted URL from GitHub Gist...")
    try:
        res = requests.get(f"https://api.github.com/gists/{GIST_ID}?nocache={int(time.time())}", timeout=10)
        if res.status_code == 200:
            data = res.json()
            content = data["files"]["resonode_url.json"]["content"]
            url_json = json.loads(content)
            clean_url = decrypt_url_aes(url_json["url"], API_SECRET_KEY)
            if clean_url:
                return clean_url
        print(f"⚠️ Failed to retrieve Gist data (HTTP {res.status_code}).")
        return None
    except Exception as e:
        print(f"❌ Connection error fetching Gist: {e}")
        return None


def get_server_folders(base_url):
    try:
        r = requests.get(f"{base_url}/system/folders", headers={"x-secret-key": API_SECRET_KEY}, timeout=5)
        if r.status_code == 200:
            return r.json().get("folders", [])
        return []
    except Exception as e:
        print(f"❌ Connection error fetching folders: {e}")
        return []


# --- AUDIO CHECKS ---

def tool_available(name):
    return shutil.which(name) is not None


def validate_audio_file(path, min_seconds=1.0):
    """(ok, duration, error). Without ffprobe every file is accepted."""
    if not tool_available("ffprobe"):
        return True, None, None
    try:
        result = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "a:0",
             "-show_entries", "stream=codec_type,duration",
             "-show_entries", "format=duration",
             "-of", "json", path],
            capture_output=True, text=True, timeout=20
        )
        if result.returncode != 0:
            return False, None, result.stderr.strip() or "ffprobe returned an error."

        info = json.loads(result.stdout or "{}")
        duration = None
        fmt = info.get("format", {})
        if "duration" in fmt:
            duration = float(fmt["duration"])
        elif info.get("streams"):
            stream_dur = info["streams"][0].get("duration")
            if stream_dur:
                duration = float(stream_dur)

        if not info.get("streams"):
            return False, duration, "No audio stream found in the file."
        if duration is None or duration < min_seconds:
            return False, duration, f"Suspiciously short or empty audio ({duration})."
        return True, duration, None
    except Exception as e:
        return False, None, str(e)


# --- COVERS ---

def make_square_cover(image_bytes, work_dir):
    """Crops to a centred square and resizes to 1000x1000 JPEG (avoids huge covers that make Android struggle)."""
    src = os.path.join(work_dir, "_cover_src")
    dst = os.path.join(work_dir, "_cover_out.jpg")
    try:
        with open(src, "wb") as f:
            f.write(image_bytes)
        subprocess.run(
            ["ffmpeg", "-y", "-loglevel", "error", "-i", src,
             "-vf", f"crop='min(iw,ih)':'min(iw,ih)',scale={COVER_SIZE}:{COVER_SIZE}:flags=lanczos",
             "-frames:v", "1", "-q:v", "2", dst],
            capture_output=True, timeout=60
        )
        if os.path.exists(dst) and os.path.getsize(dst) > 0:
            with open(dst, "rb") as f:
                return f.read()
        return None
    except Exception:
        return None
    finally:
        for p in (src, dst):
            if os.path.exists(p):
                os.remove(p)


def find_folder_cover(folder):
    """cover.jpg / folder.png / front.jpg... in the song's original folder."""
    try:
        for name in sorted(os.listdir(folder)):
            stem, ext = os.path.splitext(name.lower())
            if ext in IMAGE_EXTS and stem in FOLDER_COVER_NAMES:
                return os.path.join(folder, name)
    except OSError:
        pass
    return None


def embedded_cover(tags):
    pics = tags.getall("APIC")
    if not pics:
        return None
    front = [p for p in pics if p.type == 3]
    return (front or pics)[0].data


# --- TAGS AND NAMES ---

def first_text(tags, frame):
    if frame in tags:
        value = str(tags[frame]).strip()
        return value or None
    return None


def parse_track(value):
    if not value:
        return None
    m = re.match(r"\s*(\d+)", value)
    return int(m.group(1)) if m and int(m.group(1)) > 0 else None


def safe_filename(text):
    clean = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "-", text).strip().rstrip(".")
    return clean or "Untitled"


def collect_mp3s(source_folder):
    """[(original_path, relative_folder, position_in_folder)] sorted naturally inside each folder."""
    natural = lambda s: [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", s)]
    found = []
    for root, dirs, files in os.walk(source_folder):
        dirs.sort(key=natural)
        mp3s = sorted((f for f in files if f.lower().endswith(".mp3")), key=natural)
        rel = os.path.relpath(root, source_folder)
        for i, f in enumerate(mp3s, start=1):
            found.append((os.path.join(root, f), "" if rel == "." else rel, i))
    return found


def prepare_track(original, rel_folder, position, work_dir, force_artist, force_album, cover_cache, can_resize):
    """Copies the song to the work folder, writes clean ID3v2.3 tags and a 1000x1000 cover.
    The original file is never modified. Returns the path inside the work folder."""
    dest_dir = os.path.join(work_dir, rel_folder)
    os.makedirs(dest_dir, exist_ok=True)
    temp_path = os.path.join(dest_dir, "_processing.mp3")
    shutil.copy2(original, temp_path)

    try:
        tags = ID3(temp_path)
    except ID3NoHeaderError:
        tags = ID3()

    stem = os.path.splitext(os.path.basename(original))[0]
    title = first_text(tags, "TIT2") or re.sub(r"^\d+\s*[-._]?\s*", "", stem).strip() or stem
    artist = force_artist or first_text(tags, "TPE1") or "Desconocido"
    album = force_album or first_text(tags, "TALB") or "Sencillos"
    name_num = re.match(r"^(\d{1,3})(?!\d)", stem)
    track = parse_track(first_text(tags, "TRCK")) or (int(name_num.group(1)) if name_num and int(name_num.group(1)) > 0 else None) or position

    tags.setall("TIT2", [TIT2(encoding=1, text=title)])
    tags.setall("TPE1", [TPE1(encoding=1, text=artist)])
    tags.setall("TALB", [TALB(encoding=1, text=album)])
    tags.setall("TRCK", [TRCK(encoding=1, text=str(track))])

    if can_resize:
        source = embedded_cover(tags)
        cache_key = None
        if source is None:
            folder_img = find_folder_cover(os.path.dirname(original))
            if folder_img:
                cache_key = "file:" + folder_img
                if cache_key not in cover_cache:
                    with open(folder_img, "rb") as f:
                        source = f.read()
        if source is not None and cache_key is None:
            cache_key = "hash:" + hashlib.md5(source).hexdigest()

        if cache_key:
            if cache_key not in cover_cache:
                cover_cache[cache_key] = make_square_cover(source, work_dir)
            cover = cover_cache[cache_key]
            if cover:
                tags.delall("APIC")
                tags.add(APIC(encoding=0, mime="image/jpeg", type=3, desc="Cover", data=cover))

    tags.save(temp_path, v2_version=3)

    base = f"{track:03d} - {safe_filename(title)}"
    final_path = os.path.join(dest_dir, base + ".mp3")
    n = 2
    while os.path.exists(final_path):
        final_path = os.path.join(dest_dir, f"{base} ({n}).mp3")
        n += 1
    os.rename(temp_path, final_path)
    return final_path, title


def create_zip(work_dir, zip_path):
    count = 0
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as zipf:
        for root, dirs, files in os.walk(work_dir):
            for f in sorted(files):
                if f.lower().endswith(".mp3"):
                    full = os.path.join(root, f)
                    zipf.write(full, arcname=os.path.relpath(full, work_dir).replace(os.sep, "/"))
                    count += 1
    return count


def main():
    print("\n🎵 --- RESONODE MUSIC UPLOADER --- 🎵\n")

    local_folder = input("📂 Drag and drop your music folder here: ").strip()
    local_folder = local_folder.replace('"', '').replace("'", "")
    if not os.path.isdir(local_folder):
        print("❌ Invalid directory path.")
        return

    songs = collect_mp3s(local_folder)
    if not songs:
        print("❌ No .mp3 files found in the specified folder.")
        return
    print(f"🎶 {len(songs)} songs found.")

    # --- 1. TARGET SERVER ---
    print("\n🌍 Select target environment:")
    print("  [1] 🏠 Local Network (Direct IP)")
    print("  [2] 🌐 Remote Network (GitHub Gist + Cloudflare)")
    mode = input(" > ").strip()

    if mode == "1":
        server_url = URL_CASA if "192" in URL_CASA else \
            input("Enter Local Server URL (e.g., http://192.168.1.100:8000): ").strip()
    else:
        server_url = get_url_from_gist() or input("Manual URL (leave blank to cancel): ").strip()
    if not server_url:
        print("⚠️ No server URL. Aborting.")
        return
    server_url = server_url.rstrip("/")
    print(f"✅ Target Server: {server_url}")

    # --- 2. DESTINATION ---
    target_path = ""
    print("\nAdd uploaded music directly to an existing Playlist?")
    print("  [y] YES")
    print("  [n] NO (Upload to Music Vault only)")
    if is_yes(input(" > ")):
        folders = get_server_folders(server_url)
        if folders:
            print("\n--- AVAILABLE SERVER FOLDERS ---")
            for c in folders:
                print(f" 📂 {c}")
        print("\nDefine destination:")
        user_dir = input("   User Folder (e.g., Adri): ").strip()
        pl_name = input("   Playlist Name (e.g., Favorites): ").strip()
        if user_dir and pl_name:
            target_path = f"{user_dir}/{pl_name}"
            print(f"✅ Target Path set to: [{target_path}]")
        else:
            print("⚠️ Incomplete details. Uploading to Vault only.")

    # --- 3. OPTIONAL METADATA ---
    print("\n💿 --- METADATA (Optional) ---")
    print("Leave blank to keep the artist/album already stored in each file.")
    force_artist = input("🎤 Artist: ").strip()
    force_album = input("💽 Album: ").strip()

    can_resize = tool_available("ffmpeg")
    if not can_resize:
        print("\n⚠️ ffmpeg not found: covers will be uploaded as they are (not resized to 1000x1000).")
    if not tool_available("ffprobe"):
        print("⚠️ ffprobe not found: audio files will not be checked before uploading.")

    work_dir = tempfile.mkdtemp(prefix="resonode_upload_")
    zip_path = os.path.join(tempfile.gettempdir(), f"resonode_upload_{int(time.time())}.zip")
    try:
        # --- 4. VALIDATE AUDIO ---
        print("\n🔍 Checking audio files...")
        bad = []
        for original, rel, pos in songs:
            ok, duration, err = validate_audio_file(original)
            if not ok:
                print(f"   ❌ {os.path.basename(original)} — POSSIBLY CORRUPTED: {err}")
                bad.append(original)
        if bad:
            print(f"\n⚠️ {len(bad)} file(s) did not pass the audio check.")
            if is_yes(input("Skip them and upload only the valid ones? (y/n): ")):
                songs = [s for s in songs if s[0] not in bad]
            if not songs:
                print("❌ No valid files left to upload.")
                return
        else:
            print("   ✅ All files OK.")

        # --- 5. CLEAN TAGS + 1000x1000 COVERS (on copies) ---
        print("\n🔧 Writing clean ID3v2.3 tags and optimized covers (your original files are not modified)...")
        cover_cache = {}
        for original, rel, pos in songs:
            try:
                _, title = prepare_track(original, rel, pos, work_dir, force_artist, force_album, cover_cache, can_resize)
                print(f"   -> {title}")
            except Exception as e:
                print(f"   ⚠️ Could not process {os.path.basename(original)}: {e}")

        # --- 6. COMPRESS ---
        count = create_zip(work_dir, zip_path)
        if count == 0:
            print("❌ Nothing to upload.")
            return
        print(f"\n📦 ZIP package created with {count} songs.")

        # --- 7. UPLOAD ---
        upload_endpoint = f"{server_url}/upload_zip"
        print(f"\n🚀 Uploading data to {upload_endpoint}...")
        headers = {"x-secret-key": API_SECRET_KEY, "x-admin-key": ADMIN_SECRET_KEY}
        with open(zip_path, "rb") as f:
            r = requests.post(
                upload_endpoint,
                files={"file": ("music_upload.zip", f, "application/zip")},
                data={"target_playlist": target_path},
                headers=headers,
            )

        if r.status_code == 200:
            print(f"\n✨ SUCCESS! {r.json().get('processed')} files uploaded and processed.")
        elif r.status_code == 403:
            print(f"\n⛔ ACCESS DENIED: {r.json().get('error', 'Incorrect credentials')}")
        else:
            print(f"\n❌ Server Error ({r.status_code}): {r.text}")

    except Exception as e:
        print(f"\n❌ Error: {e}")
    finally:
        # --- 8. CLEANUP ---
        shutil.rmtree(work_dir, ignore_errors=True)
        if os.path.exists(zip_path):
            os.remove(zip_path)


if __name__ == "__main__":
    main()
