<img src="./assets/icon.png" align="right" width="70" alt="Logo">

# ResoNode

**Self-hosted music streaming without barriers.**

ResoNode is a self-hosted music streaming platform designed to provide full control over a personal music library. It serves as an alternative to commercial streaming services, allowing users to host their own server and access their music remotely without subscriptions, ads, or data tracking.

## User Interface

<p align="center">
  <img src="./assets/inici.png" width="22%" alt="Home Library">
  <img src="./assets/playlist.png" width="22%" alt="Playlist">
  <img src="./assets/player.png" width="22%" alt="Music Player">
  <img src="./assets/side_pannel.png" width="22%" alt="Navigation Menu">
</p>

## Overview

Unlike other media servers like Plex or Jellyfin, ResoNode is built with a specific focus on resilience and connection simplicity for users with dynamic IPs.

* **Data Sovereignty:** You host the MP3 files. The library is not subject to licensing agreements or removals.
* **Connection Mechanism:** Removes the need for static IPs, dynamic DNS (DDNS), or complex VPN configurations (like WireGuard/Tailscale). It uses a secure discovery system based on **Cloudflare Tunnels and AES-Encrypted GitHub Gists** to locate the server automatically.
* **Hybrid Playback:**
    * **Streaming:** Plays directly from the server when an internet connection is available, using chunked streaming for fast loading.
    * **Offline Mode:** Downloads playlists to local storage. The app manages the local database transparently, switching modes automatically when network connectivity is lost.
* **The Vault:** An automated file system that organizes uploads by Artist, Album, and Track based on metadata.
* **Legacy Support:** Designed with a lightweight interface and a custom TLS 1.2 implementation, ensuring smooth performance even on older hardware (Android 4.4+) used as dedicated media players.

## System Architecture

<p align="center">
<img src="./assets/architecture.png" width="570" alt="System Architecture">
</p>

The project is structured into three main directories:

1.  **`/server` (Python/FastAPI):** Runs on the host machine. Manages the file system, user authentication, URL updating, and streaming logic.
2.  **`/user` (Python Tools):** Helper scripts (`deploy.py` and `music_uploader.py`) to manage your server remotely.
3.  **`/app` (Android Client):** A native application optimized for low-latency streaming and offline synchronization.

### The Connection Logic

To bypass carrier-grade NAT (CGNAT) and dynamic IPs without user intervention:

1.  **Tunneling:** A secure Cloudflare Tunnel (`cloudflared`) assigns a temporary, random public URL to the server.
2.  **Broadcasting:** Upon startup, the backend (`api_musica.py`) triggers a background script (`update_url.py`) that encrypts the new URL using AES-256 and patches a private GitHub Gist.
3.  **Discovery:** When the Android app launches (or loses connection), it fetches the GitHub Gist, decrypts the payload locally using the shared secret key, and updates its target URL.
4.  **Handshake:** The app establishes a direct, secure connection to the server seamlessly.

## ResoNode Wrapped

<p align="center">
<img src="./assets/wrapped.png" width="220" alt="Wrapped Statistics">
<img src="./assets/wrapped_ranking.png" width="220" alt="Wrapped Ranking">
</p>

An integrated, privacy-focused analytics engine designed to track listening habits without third-party data mining. Built with a **local-first** philosophy.

* **Offline-Persistent Tracking:** Playback history (duration and track counts) is recorded into an internal SQLite database.
* **Smart Synchronization:** The app detects when internet connectivity is restored and automatically pushes unsynced local logs to the server. 
* **Privacy & Community:** Strictly opt-in via Settings:
    * **OFF (Default):** The app does not record any data.
    * **Private Mode:** Statistics are strictly for personal viewing.
    * **Public Mode:** Opt-in to a server-wide leaderboard to compare listening times with other instance members.

## Server Installation

### Prerequisites
* Python 3.8 or higher.
* **Cloudflared:** The Cloudflare tunnel daemon must be installed and running.
* **GitHub Account:** A Personal Access Token (Classic) with `gist` permissions to update the dynamic URL.

### Setup Steps

1.  **Install Dependencies:**
    ```bash
    pip install fastapi uvicorn python-multipart mutagen requests cryptography
    ```

2.  **Configuration:**
    * Create a **secret** Gist at [gist.github.com](https://gist.github.com) with a single file named `resonode_url.json` (content: `{}`). The Gist ID is the last part of its URL.
    * Navigate to the `server/` directory.
    * Rename `server_config_template.py` to `server_config.py` (this file is git-ignored to prevent credential leakage).
    * Edit the file with your credentials:
        ```python
        API_SECRET_KEY = "YOUR_SECURE_KEY" # Used for app access and URL AES encryption
        ADMIN_SECRET_KEY = "YOUR_ADMIN_KEY" # Used for remote APK/Music uploads
        GITHUB_TOKEN = "ghp_your_personal_access_token"
        GIST_ID = "your_gist_id"
        PORT = 5000
        ```

3.  **Run the Server:**
    Start the Cloudflare tunnel first, saving its output to `cf_music.log` (the URL updater reads the tunnel address from that file). Use the same port as `PORT` in `server_config.py`. Then start the API, which will automatically update your Gist with the new URL.
    ```bash
    cd server
    cloudflared tunnel --url http://localhost:5000 > cf_music.log 2>&1 &
    python api_musica.py
    ```
    The tunnel address changes every time `cloudflared` restarts; the app finds the new one automatically through the Gist.

### User Management
For security reasons, user registration is strictly tied to server-side directory allocation. Before a user can create an account and log in via the Android app, the administrator must manually create a dedicated folder for them in the server's root directory (e.g., `mkdir Alemany`). 

If this physical folder does not exist, the API will automatically reject any registration attempt to prevent unauthorized access.

### Invitation Code

The Android app connects to your server using an **invitation code**, which bundles your `API_SECRET_KEY` with one of these:

* **Your Gist ID** (default): for servers whose address changes, such as Cloudflare quick tunnels. The app reads the current address from your encrypted Gist.
* **A fixed server address** (e.g. `https://music.example.com` or `http://192.168.1.10:5000`): for servers with a stable address (own domain, named tunnel, fixed IP or local network). The app connects directly and **GitHub is not used at all**. You can set it as `PUBLIC_URL` in `server_config.py` so the script offers it by default.

To generate it, fill in `GIST_ID` and `API_SECRET_KEY` in `server/server_config.py` and run:

```bash
cd user
python invitation_code.py
```

Share the resulting code with your users. They enter it on the login screen together with their username and password.

> ⚠️ Anyone with the invitation code can reach your server's API. Share it only with people you trust. If it leaks, change `API_SECRET_KEY`, restart the server and send the new code to your users.

## Client Installation (Android)

You can install the ResoNode client either by downloading the pre-compiled application or by building it manually from the source code.

### Option A: Install via Release (Recommended)
1. Navigate to the [Releases page](https://github.com/adrialemany/ResoNode/releases) of this repository.
2. Download the latest `.apk` file to your Android device.
3. Open the file and install it (you may need to enable "Install from Unknown Sources" in your device settings).
4. Upon launching the app, enter your username, password and the **invitation code** provided by your server administrator. You can also tap **Local mode** to use ResoNode as an offline player for music stored on your device, without a server.

### Option B: Build from Source (Advanced)
1. Open the project in **Android Studio**.
2. **Build:** Compile the APK (`Build > Generate Signed Bundle / APK`) and install it on the target device.

## Remote Management Tools (`/user`)

ResoNode includes user-friendly helper scripts in the `/user` folder to manage your server without SSH access.

### Uploading Music (`music_uploader.py`)

1.  Navigate to the `user/` directory.
2.  Run the uploader script:
    ```bash
    python music_uploader.py
    ```
3.  **Follow the interactive wizard:**
    * Drag and drop your local music folder containing `.mp3` files.
    * Choose whether you are at home (Local IP) or away (fetches URL via Gist).
    * Select a target playlist or send it directly to the Vault.

The script filters for MP3s, zips them, and uses your `ADMIN_SECRET_KEY` to securely push them to the server for automatic ID3 extraction and sorting.

### OTA Updates (`deploy.py`)

ResoNode includes a built-in Over-The-Air update mechanism. You can deploy new code to your server remotely, and client apps will prompt users to download the update automatically.

1.  **Build:** Generate a Signed/Debug APK in Android Studio.
2.  Navigate to the `user/` directory and run:
    ```bash
    python deploy.py
    ```
3.  **Follow the wizard:**
    * It detects the latest compiled APK from the `app/build/` folder.
    * Enter the new Version Code and a Changelog.
    * Deploy via Local Network (SSH/SCP) or Remote Network (HTTP POST via Cloudflare using your `ADMIN_SECRET_KEY`).
    
## License

ResoNode is free software, released under the [GNU General Public License v3.0 or later](LICENSE).
