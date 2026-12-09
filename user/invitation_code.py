"""
Generates the invitation code that users enter in the ResoNode app.

The code is Base64("GIST_ID|API_SECRET_KEY"). The app uses the Gist ID to find
your server's current URL and the secret key to decrypt it and talk to the API.
Anyone with this code can reach your server: share it only with trusted users.
"""
import base64
import os
import sys

# --- SECURE CONFIGURATION IMPORT ---
current_dir = os.path.dirname(os.path.abspath(__file__))
server_dir = os.path.join(os.path.dirname(current_dir), "server")
sys.path.append(server_dir)

try:
    import server_config
except ImportError:
    print("❌ CRITICAL ERROR: 'server_config.py' not found in the 'server' folder.")
    sys.exit(1)

gist_id = str(getattr(server_config, "GIST_ID", "")).strip()
secret = str(getattr(server_config, "API_SECRET_KEY", "")).strip()

PLACEHOLDERS = {"", "put_your_gist_id_here", "put_your_secret_key_here", "YOUR_GIST_ID_HERE"}
if gist_id in PLACEHOLDERS or secret in PLACEHOLDERS:
    print("❌ Fill in GIST_ID and API_SECRET_KEY in server/server_config.py first.")
    sys.exit(1)

if "|" in gist_id or "|" in secret:
    print("❌ GIST_ID and API_SECRET_KEY cannot contain the '|' character.")
    sys.exit(1)

code = base64.b64encode(f"{gist_id}|{secret}".encode("utf-8")).decode("ascii")

print("✅ Invitation code:\n")
print(code)
print("\n⚠️  Anyone with this code can access your server. Share it only with trusted users.")
