"""
Generates the invitation code that users enter in the ResoNode app.

Two types of code:
  [1] GitHub Gist  -> Base64("GIST_ID|API_SECRET_KEY")
      For servers whose address changes (e.g. Cloudflare quick tunnels).
      The app reads the current address from your encrypted Gist.
  [2] Fixed address -> Base64("https://your-server|API_SECRET_KEY")
      For servers with a stable address (own domain, named tunnel, fixed IP,
      local network). The app connects directly; GitHub is not used at all.

Anyone with this code can reach your server: share it only with trusted users.
"""
import base64
import getpass
import os
import sys

# --- SECURE CONFIGURATION IMPORT ---
current_dir = os.path.dirname(os.path.abspath(__file__))
server_dir = os.path.join(os.path.dirname(current_dir), "server")
sys.path.append(server_dir)

try:
    import server_config
except ImportError:
    server_config = None
    print("⚠️  'server_config.py' not found in the 'server' folder. Values will be asked manually.")

PLACEHOLDERS = {"", "put_your_gist_id_here", "put_your_secret_key_here", "YOUR_GIST_ID_HERE"}


def config_value(name):
    value = str(getattr(server_config, name, "") if server_config else "").strip()
    return "" if value in PLACEHOLDERS else value


def encode(first, secret):
    if "|" in first or "|" in secret:
        print("❌ The address/Gist ID and the secret key cannot contain the '|' character.")
        sys.exit(1)
    return base64.b64encode(f"{first}|{secret}".encode("utf-8")).decode("ascii")


def main():
    print("\n🔑 --- RESONODE INVITATION CODE --- 🔑\n")
    print("Invitation code type:")
    print("  [1] GitHub Gist (server address changes, e.g. Cloudflare quick tunnel)")
    print("  [2] Fixed server address (no GitHub needed)")
    mode = input(" > ").strip()

    secret = config_value("API_SECRET_KEY") or getpass.getpass("API_SECRET_KEY (hidden): ").strip()
    if not secret:
        print("❌ API_SECRET_KEY is required.")
        sys.exit(1)

    if mode == "2":
        default_url = config_value("PUBLIC_URL").rstrip("/")
        prompt = f"Server address [{default_url}]: " if default_url else "Server address (e.g. https://music.example.com): "
        url = (input(prompt).strip() or default_url).rstrip("/")
        if not (url.startswith("http://") or url.startswith("https://")):
            print("❌ The address must start with http:// or https://")
            sys.exit(1)
        code = encode(url, secret)
    else:
        gist_id = config_value("GIST_ID") or input("GIST_ID: ").strip()
        if not gist_id:
            print("❌ GIST_ID is required for this type of code.")
            sys.exit(1)
        code = encode(gist_id, secret)

    print("\n✅ Invitation code:\n")
    print(code)
    print("\n⚠️  Anyone with this code can access your server. Share it only with trusted users.")


if __name__ == "__main__":
    main()
