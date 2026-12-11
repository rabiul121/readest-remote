import argparse
import ctypes
from ctypes import wintypes
import ipaddress
import json
import os
import secrets
import socket
import shutil
import subprocess
import sys
import tempfile
import winreg
import time
import threading
import hashlib
import ssl
import webbrowser
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from cryptography import x509
from cryptography.x509.oid import NameOID
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa

if sys.stdout is None:
    sys.stdout = open(os.devnull, "w", encoding="utf-8")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w", encoding="utf-8")

HOST = "0.0.0.0"
PORT = 18765
HTTP_PORT = 18766
PASSCODE_SETUP_PAGE = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="theme-color" content="#f4f6fb">
  <title>Set phone connection passcode - Readest Remote</title>
  <style>
    :root { color-scheme: light dark; font-family: system-ui, sans-serif; background: #f4f6fb; color: #1a1c20; }
    body { margin: 0; min-height: 100vh; display: grid; place-items: center; padding: 20px; box-sizing: border-box; }
    main { width: min(100%, 380px); padding: 24px; border-radius: 18px; background: #fff; box-shadow: 0 8px 32px #0002; }
    h1 { margin: 0 0 8px; font-size: 22px; }
    p { color: #5d6572; line-height: 1.5; }
    label { display: block; margin-top: 16px; font-weight: 600; }
    input { box-sizing: border-box; width: 100%; height: 48px; margin-top: 6px; padding: 0 12px; border: 1px solid #747b87; border-radius: 10px; font: inherit; font-size: 20px; letter-spacing: .2em; }
    button { width: 100%; height: 48px; margin-top: 22px; border: 0; border-radius: 12px; background: #365eaa; color: #fff; font: inherit; font-weight: 600; cursor: pointer; }
    button:disabled { opacity: .6; cursor: wait; }
    #status { min-height: 24px; margin-bottom: 0; }
    @media (prefers-color-scheme: dark) { :root { background: #111318; color: #e3e2e9; } main { background: #1b1b20; } p { color: #c3c6d0; } input { background: #24262d; color: inherit; border-color: #747b87; } button { background: #b1c5ff; color: #1b305e; } }
  </style>
</head>
<body>
  <main>
    <h1>Set phone passcode</h1>
    <p>Choose a passcode between 4 and 8 digits, then enter the same code in the Readest Remote app on your phone.</p>
    <form id="passcode-form">
      <label for="passcode">4-8 digit passcode</label>
      <input id="passcode" type="password" inputmode="numeric" pattern="[0-9]{4,8}" minlength="4" maxlength="8" autocomplete="new-password" required>
      <label for="confirmation">Confirm passcode</label>
      <input id="confirmation" type="password" inputmode="numeric" pattern="[0-9]{4,8}" minlength="4" maxlength="8" autocomplete="new-password" required>
      <button id="save" type="submit">Save passcode</button>
    </form>
    <p id="status" role="status" aria-live="polite"></p>
  </main>
  <script>
    const form = document.getElementById('passcode-form');
    const passcode = document.getElementById('passcode');
    const confirmation = document.getElementById('confirmation');
    const save = document.getElementById('save');
    const status = document.getElementById('status');
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      if (passcode.value !== confirmation.value) {
        status.textContent = 'The passcodes do not match.';
        confirmation.focus();
        return;
      }
      save.disabled = true;
      status.textContent = 'Saving passcode...';
      try {
        const response = await fetch('/local/passcode', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ passcode: passcode.value, confirmation: confirmation.value })
        });
        const result = await response.json();
        if (!response.ok) throw new Error(result.error || 'Could not save passcode.');
        status.textContent = 'Passcode saved. Enter it in the Android app.';
        form.reset();
      } catch (error) {
        status.textContent = error.message || 'Could not save passcode.';
      } finally {
        save.disabled = false;
      }
    });
  </script>
</body>
</html>"""
DATA_DIR = os.path.join(os.environ.get("LOCALAPPDATA", tempfile.gettempdir()), "ReadestRemote")
CERT_FILE = os.path.join(DATA_DIR, "receiver-cert.pem")
KEY_FILE = os.path.join(DATA_DIR, "receiver-key.pem")
DEVICES_FILE = os.path.join(DATA_DIR, "paired_devices.json")
PASSCODE_FILE = os.path.join(DATA_DIR, "connection_passcode.json")
DISCOVERY_PORT = 18767
APP_DIR = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
REMOTE_UI_FILE = os.path.join(APP_DIR, "remote_ui.html")
PASSCODE_LOCK = threading.Lock()
PASSCODE_STATE = {"salt": None, "digest": None, "failed_attempts": 0, "locked_until": 0.0}
PASSCODE_ITERATIONS = 310000

def ensure_identity():
    os.makedirs(DATA_DIR, exist_ok=True)
    if not os.path.exists(CERT_FILE) or not os.path.exists(KEY_FILE):
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Readest Remote receiver")])
        now = datetime.now(timezone.utc)
        cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now - timedelta(minutes=1)).not_valid_after(now + timedelta(days=3650))
                .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost"), x509.IPAddress(ipaddress.IPv4Address("127.0.0.1"))]), critical=False)
                .sign(key, hashes.SHA256()))
        with open(KEY_FILE, "wb") as f:
            f.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        with open(CERT_FILE, "wb") as f:
            f.write(cert.public_bytes(serialization.Encoding.PEM))
        try:
            os.chmod(KEY_FILE, 0o600)
        except OSError:
            pass
    with open(CERT_FILE, "rb") as f:
        cert = x509.load_pem_x509_certificate(f.read())
    load_connection_passcode()
    fingerprint = cert.fingerprint(hashes.SHA256()).hex()
    return fingerprint

def load_connection_passcode():
    try:
        with open(PASSCODE_FILE, "r", encoding="utf-8") as f:
            config = json.load(f)
    except FileNotFoundError:
        with PASSCODE_LOCK:
            PASSCODE_STATE.update(salt=None, digest=None, failed_attempts=0, locked_until=0.0)
        return
    try:
        salt = bytes.fromhex(config["salt"])
        digest = bytes.fromhex(config["digest"])
    except (KeyError, TypeError, ValueError) as error:
        raise ValueError("The saved connection passcode is invalid. Set it again from the receiver tray.") from error
    if len(salt) != 16 or len(digest) != 32:
        raise ValueError("The saved connection passcode is invalid. Set it again from the receiver tray.")
    with PASSCODE_LOCK:
        PASSCODE_STATE.update(salt=salt, digest=digest, failed_attempts=0, locked_until=0.0)

def set_connection_passcode(passcode):
    if not 4 <= len(passcode) <= 8 or not passcode.isascii() or not passcode.isdigit():
        raise ValueError("Passcode must contain 4 to 8 digits.")
    salt = secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", passcode.encode("ascii"), salt, PASSCODE_ITERATIONS)
    os.makedirs(DATA_DIR, exist_ok=True)
    temporary = PASSCODE_FILE + ".tmp"
    with open(temporary, "w", encoding="utf-8") as f:
        json.dump({"salt": salt.hex(), "digest": digest.hex()}, f)
    os.replace(temporary, PASSCODE_FILE)
    try:
        os.chmod(PASSCODE_FILE, 0o600)
    except OSError:
        pass
    with PASSCODE_LOCK:
        PASSCODE_STATE.update(salt=salt, digest=digest, failed_attempts=0, locked_until=0.0)

def verify_connection_passcode(passcode):
    with PASSCODE_LOCK:
        if PASSCODE_STATE["salt"] is None:
            return False, "Set a 4-8 digit connection passcode from the receiver tray first."
        remaining = PASSCODE_STATE["locked_until"] - time.time()
        if remaining > 0:
            return False, f"Too many incorrect attempts. Try again in {int(remaining) + 1} seconds."
        valid = False
        if 4 <= len(passcode) <= 8 and passcode.isascii() and passcode.isdigit():
            candidate = hashlib.pbkdf2_hmac(
                "sha256", passcode.encode("ascii"), PASSCODE_STATE["salt"], PASSCODE_ITERATIONS
            )
            valid = secrets.compare_digest(candidate, PASSCODE_STATE["digest"])
        if valid:
            PASSCODE_STATE.update(failed_attempts=0, locked_until=0.0)
            return True, ""
        PASSCODE_STATE["failed_attempts"] += 1
        if PASSCODE_STATE["failed_attempts"] >= 5:
            PASSCODE_STATE.update(failed_attempts=0, locked_until=time.time() + 60)
            return False, "Too many incorrect attempts. Try again in 60 seconds."
        return False, "Incorrect 4-8 digit connection passcode."

def serve_discovery(discovery_socket, stop_event):
    request = b"readest-remote-discovery-v1"
    while not stop_event.is_set():
        try:
            message, address = discovery_socket.recvfrom(128)
        except socket.timeout:
            continue
        except OSError as error:
            if stop_event.is_set():
                return
            print(f"Listener discovery stopped unexpectedly: {error}")
            return
        try:
            if message != request or not ipaddress.ip_address(address[0]).is_private:
                continue
            response = json.dumps({
                "type": "readest-remote-discovery",
                "version": 1,
                "port": PORT,
                "fingerprint": certificate_fingerprint(),
                "hosts": local_ipv4_addresses()[:16],
            }, separators=(",", ":")).encode("utf-8")
            discovery_socket.sendto(response, address)
        except OSError as error:
            print(f"Could not reply to a listener discovery request: {error}")

def certificate_fingerprint():
    with open(CERT_FILE, "rb") as f:
        return x509.load_pem_x509_certificate(f.read()).fingerprint(hashes.SHA256()).hex()

def load_devices():
    try:
        with open(DEVICES_FILE, "r", encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}

def save_devices(devices):
    os.makedirs(DATA_DIR, exist_ok=True)
    temporary = DEVICES_FILE + ".tmp"
    with open(temporary, "w", encoding="utf-8") as f:
        json.dump(devices, f)
    os.replace(temporary, DEVICES_FILE)

def make_server():
    ensure_identity()
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(CERT_FILE, KEY_FILE)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    return server

def make_http_server():
    return ThreadingHTTPServer(("127.0.0.1", HTTP_PORT), Handler)

def local_ipv4_addresses():
    """Return LAN IPv4s, preferring the address Windows routes through."""
    addresses = []

    # UDP connect selects the active route without sending a packet. On a
    # phone hotspot this normally picks the laptop's hotspot-side address.
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as route_probe:
            route_probe.connect(("192.0.2.1", 9))
            addresses.append(route_probe.getsockname()[0])
    except OSError:
        pass

    try:
        for result in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET, socket.SOCK_DGRAM):
            addresses.append(result[4][0])
    except OSError:
        pass

    unique = []
    for address in addresses:
        try:
            parsed = ipaddress.IPv4Address(address)
        except ipaddress.AddressValueError:
            continue
        if parsed.is_loopback or parsed.is_link_local or parsed.is_unspecified or parsed.is_multicast:
            continue
        value = str(parsed)
        if value not in unique:
            unique.append(value)
    return unique

# Windows virtual-key codes
VK_LEFT = 0x25
VK_RIGHT = 0x27
VK_MENU = 0x12
VK_CONTROL = 0x11
VK_SHIFT = 0x10
VK_ESCAPE = 0x1B
VK_J = 0x4A
VK_A = 0x41
VK_V = 0x56
VK_UP = 0x26
VK_DOWN = 0x28
VK_OEM_PLUS = 0xBB
VK_OEM_MINUS = 0xBD
VK_OEM_COMMA = 0xBC
VK_OEM_PERIOD = 0xBE
VK_P = 0x50
VK_T = 0x54
VK_Q = 0x51
VK_F11 = 0x7A
VK_OEM_4 = 0xDB
VK_OEM_6 = 0xDD
VK_RETURN = 0x0D
KEYEVENTF_EXTENDEDKEY = 0x0001
KEYEVENTF_KEYUP = 0x0002
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_WHEEL = 0x0800
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
SW_RESTORE = 9

user32 = ctypes.WinDLL("user32", use_last_error=True)
user32.keybd_event.argtypes = [ctypes.c_ubyte, ctypes.c_ubyte, ctypes.c_ulong, ctypes.c_size_t]
user32.keybd_event.restype = None
user32.VkKeyScanW.argtypes = [ctypes.c_wchar]
user32.VkKeyScanW.restype = ctypes.c_short
user32.GetForegroundWindow.restype = wintypes.HWND
user32.SetForegroundWindow.argtypes = [wintypes.HWND]
user32.SetForegroundWindow.restype = wintypes.BOOL
user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
user32.ShowWindow.restype = wintypes.BOOL
user32.IsWindowVisible.argtypes = [wintypes.HWND]
user32.IsWindowVisible.restype = wintypes.BOOL
user32.EnumWindows.argtypes = [ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM), wintypes.LPARAM]
user32.EnumWindows.restype = wintypes.BOOL
user32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
user32.PostMessageW.restype = wintypes.BOOL
user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
user32.GetWindowThreadProcessId.restype = wintypes.DWORD
user32.GetClientRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
user32.GetClientRect.restype = wintypes.BOOL
user32.ClientToScreen.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.POINT)]
user32.ClientToScreen.restype = wintypes.BOOL
user32.SetCursorPos.argtypes = [ctypes.c_int, ctypes.c_int]
user32.SetCursorPos.restype = wintypes.BOOL
user32.GetDpiForWindow.argtypes = [wintypes.HWND]
user32.GetDpiForWindow.restype = wintypes.UINT
user32.GetAncestor.argtypes = [wintypes.HWND, wintypes.UINT]
user32.GetAncestor.restype = wintypes.HWND
user32.SetThreadDpiAwarenessContext.argtypes = [ctypes.c_void_p]
user32.SetThreadDpiAwarenessContext.restype = ctypes.c_void_p

def physical_pixels(func):
    """Run func with per-monitor DPI awareness on this thread.

    The receiver process is DPI-unaware, so Windows hands it already-scaled
    window sizes. The RSVP helpers divide by the DPI scale themselves, which
    only works when they see real pixels (e.g. 1920x1080 at 125%, not 1536x864).
    """
    def wrapper(*args, **kwargs):
        previous = None
        try:
            previous = user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(-4))  # PER_MONITOR_AWARE_V2
        except (AttributeError, OSError):
            pass
        try:
            return func(*args, **kwargs)
        finally:
            if previous:
                user32.SetThreadDpiAwarenessContext(ctypes.c_void_p(previous))
    wrapper.__name__ = func.__name__
    return wrapper

user32.mouse_event.argtypes = [wintypes.DWORD, wintypes.DWORD, wintypes.DWORD, wintypes.DWORD, ctypes.c_size_t]
user32.mouse_event.restype = None

kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
kernel32.OpenProcess.restype = wintypes.HANDLE
kernel32.QueryFullProcessImageNameW.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)]
kernel32.QueryFullProcessImageNameW.restype = wintypes.BOOL
kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
kernel32.CloseHandle.restype = wintypes.BOOL

def press_key(vk_code):
    # Send a normal key press to the currently focused Windows application.
    user32.keybd_event(vk_code, 0, 0, 0)
    user32.keybd_event(vk_code, 0, KEYEVENTF_KEYUP, 0)

def press_chord(*vk_codes):
    for vk_code in vk_codes:
        user32.keybd_event(vk_code, 0, 0, 0)
    for vk_code in reversed(vk_codes):
        user32.keybd_event(vk_code, 0, KEYEVENTF_KEYUP, 0)

def press_shift_arrow(vk_arrow):
    # Arrow keys are "extended" keys; flag them so the browser sees a real
    # ArrowLeft/ArrowRight (not Numpad4/6) while Shift is held.
    user32.keybd_event(VK_SHIFT, 0, 0, 0)
    user32.keybd_event(vk_arrow, 0, KEYEVENTF_EXTENDEDKEY, 0)
    user32.keybd_event(vk_arrow, 0, KEYEVENTF_EXTENDEDKEY | KEYEVENTF_KEYUP, 0)
    user32.keybd_event(VK_SHIFT, 0, KEYEVENTF_KEYUP, 0)

def type_text(text):
    for char in text:
        mapped = user32.VkKeyScanW(char)
        if mapped == -1:
            raise ValueError(f"Cannot type character {char!r} using the active keyboard layout")
        mapped &= 0xFFFF
        vk_code = mapped & 0xFF
        modifiers = mapped >> 8
        if modifiers & 1:
            user32.keybd_event(VK_SHIFT, 0, 0, 0)
        user32.keybd_event(vk_code, 0, 0, 0)
        user32.keybd_event(vk_code, 0, KEYEVENTF_KEYUP, 0)
        if modifiers & 1:
            user32.keybd_event(VK_SHIFT, 0, KEYEVENTF_KEYUP, 0)
        time.sleep(0.012)

def is_pid_readest(pid):
    if not pid:
        return False
    process = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not process:
        return False
    try:
        path = ctypes.create_unicode_buffer(32768)
        path_length = wintypes.DWORD(len(path))
        if not kernel32.QueryFullProcessImageNameW(process, 0, path, ctypes.byref(path_length)):
            return False
        return os.path.basename(path.value).casefold() == "readest.exe"
    finally:
        kernel32.CloseHandle(process)

def foreground_is_readest(hwnd):
    if not hwnd:
        return False
    process_id = wintypes.DWORD()
    user32.GetWindowThreadProcessId(hwnd, ctypes.byref(process_id))
    if is_pid_readest(process_id.value):
        return True
    root = user32.GetAncestor(hwnd, 3)  # GA_ROOTOWNER
    if root and root != hwnd:
        user32.GetWindowThreadProcessId(root, ctypes.byref(process_id))
        if is_pid_readest(process_id.value):
            return True
    root2 = user32.GetAncestor(hwnd, 2)  # GA_ROOT
    if root2 and root2 != hwnd and root2 != root:
        user32.GetWindowThreadProcessId(root2, ctypes.byref(process_id))
        if is_pid_readest(process_id.value):
            return True
    return False

def readest_executable():
    candidates = [
        os.path.join(os.environ.get("LOCALAPPDATA", ""), "Programs", "Readest", "readest.exe"),
        os.path.join(os.environ.get("ProgramFiles", r"C:\Program Files"), "Readest", "readest.exe"),
        os.path.join(os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)"), "Readest", "readest.exe"),
    ]
    located = shutil.which("readest.exe")
    if located:
        candidates.insert(0, located)
    for hive in (winreg.HKEY_CURRENT_USER, winreg.HKEY_LOCAL_MACHINE):
        try:
            with winreg.OpenKey(hive, r"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\readest.exe") as key:
                registered, _ = winreg.QueryValueEx(key, None)
                candidates.insert(0, registered.strip('"'))
        except OSError:
            pass
    for path in candidates:
        if path and os.path.isfile(path):
            return os.path.abspath(path)
    return None

def ensure_interactive_desktop():
    try:
        hwinsta = user32.OpenWindowStationW("WinSta0", False, 0x037F)
        if hwinsta:
            user32.SetProcessWindowStation(hwinsta)
            hdesk = user32.OpenDesktopW("Default", 0, False, 0x01FF)
            if hdesk:
                user32.SetThreadDesktop(hdesk)
                return True
    except Exception:
        pass
    return False

def readest_windows():
    ensure_interactive_desktop()
    found = []
    callback_type = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)

    @callback_type
    def collect(hwnd, _):
        if user32.IsWindowVisible(hwnd) and foreground_is_readest(hwnd):
            rect = wintypes.RECT()
            user32.GetClientRect(hwnd, ctypes.byref(rect))
            has_area = (rect.right - rect.left > 100) and (rect.bottom - rect.top > 100)
            has_title = user32.GetWindowTextLengthW(hwnd) > 0
            found.append((has_area, has_title, hwnd))
        return True

    user32.EnumWindows(collect, 0)
    found.sort(key=lambda item: (item[0], item[1]), reverse=True)
    return [item[2] for item in found]

def ensure_readest_focus():
    ensure_interactive_desktop()
    hwnd = user32.GetForegroundWindow()
    if foreground_is_readest(hwnd):
        return hwnd
    windows = readest_windows()
    if not windows:
        return None
    user32.ShowWindow(windows[0], SW_RESTORE)
    user32.SetForegroundWindow(windows[0])
    time.sleep(0.06)
    return windows[0]

def launch_readest():
    """Focus Readest if running, otherwise open it in the current user session."""
    windows = readest_windows()
    if windows:
        user32.ShowWindow(windows[0], SW_RESTORE)
        user32.SetForegroundWindow(windows[0])
        return True
    executable = readest_executable()
    if not executable:
        return False
    try:
        os.startfile(executable)
    except OSError as error:
        print(f"Could not launch Readest at {executable}: {error}")
        raise
    return True

def close_readest():
    windows = readest_windows()
    if not windows:
        return False
    # Use Readest's own Quit shortcut, as requested, instead of posting a
    # window-close message directly.
    user32.ShowWindow(windows[0], SW_RESTORE)
    user32.SetForegroundWindow(windows[0])
    time.sleep(0.08)
    press_chord(VK_CONTROL, VK_Q)
    return True

def refocus_reading_view():
    hwnd = ensure_readest_focus()
    if not hwnd:
        return False

    # The command palette leaves focus on its last toolbar selection. A click
    # in the reader viewport restores keyboard page-turn focus for later keys.
    rect = wintypes.RECT()
    if not user32.GetClientRect(hwnd, ctypes.byref(rect)):
        return False
    point = wintypes.POINT((rect.right - rect.left) // 2, (rect.bottom - rect.top) // 2)
    if not user32.ClientToScreen(hwnd, ctypes.byref(point)):
        return False
    user32.SetForegroundWindow(hwnd)
    user32.SetCursorPos(point.x, point.y)
    time.sleep(0.04)
    user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
    user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
    return True

def move_readest_cursor(x_fraction, y_fraction):
    """Move the pointer to a point relative to the foreground Readest client."""
    hwnd = ensure_readest_focus()
    if not hwnd:
        return False
    rect = wintypes.RECT()
    if not user32.GetClientRect(hwnd, ctypes.byref(rect)):
        return False
    point = wintypes.POINT(
        int((rect.right - rect.left) * x_fraction),
        int((rect.bottom - rect.top) * y_fraction),
    )
    if not user32.ClientToScreen(hwnd, ctypes.byref(point)):
        return False
    return bool(user32.SetCursorPos(point.x, point.y))

def click_readest_client(x_fraction, y_fraction):
    """Click a point relative to the foreground Readest client area."""
    if not move_readest_cursor(x_fraction, y_fraction):
        return False
    time.sleep(0.12)
    user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
    user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
    return True

@physical_pixels
def click_rsvp_audio():
    hwnd = ensure_readest_focus()
    if not hwnd:
        return False
    rect = wintypes.RECT()
    if not user32.GetClientRect(hwnd, ctypes.byref(rect)):
        return False
    width = rect.right - rect.left
    height = rect.bottom - rect.top
    if width <= 0 or height <= 0:
        return False
    scale = max(1.0, user32.GetDpiForWindow(hwnd) / 96.0)
    width_css = width / scale
    height_css = height / scale
    # Readest's Speed Reading footer (RSVPOverlay.tsx):
    #  - mobile (<768px): row has pb-6 (24px) and a 56px play button, so the
    #    row's vertical centre is 52px above the bottom; the audio button is
    #    the first item, 12px (px-3) + 16px in from the left edge.
    #  - md+ (>=768px): pb-8 (32px) and a 64px play button -> centre is 64px
    #    above the bottom; the control cluster is centred and the audio button
    #    is its first item, about 209px left of centre (measured).
    if width_css < 768:
        audio_x = 28
        audio_y = height_css - 52
    else:
        audio_x = width_css / 2 - 209
        audio_y = height_css - 64
    audio_x = min(max(audio_x, 20), width_css - 20)
    audio_y = min(max(audio_y, 20), height_css - 20)
    return click_readest_client(audio_x / width_css, audio_y / height_css)

@physical_pixels
def click_rsvp_settings():
    hwnd = ensure_readest_focus()
    if not hwnd:
        return False
    rect = wintypes.RECT()
    if not user32.GetClientRect(hwnd, ctypes.byref(rect)):
        return False
    width = rect.right - rect.left
    height = rect.bottom - rect.top
    if width <= 0 or height <= 0:
        return False
    scale = max(1.0, user32.GetDpiForWindow(hwnd) / 96.0)
    width_css = width / scale
    height_css = height / scale
    # The RSVP transport row is centered; its gear is about 255 CSS px after center.
    # Measured on a real window: gear centre is 207 CSS px right of centre and
    # 64 CSS px above the bottom edge (same row as the audio button).
    gear_x = min(width_css - 22, width_css * 0.5 + 207)
    gear_y = max(20, height_css - 64)
    return click_readest_client(gear_x / width_css, gear_y / height_css)

@physical_pixels
def click_rsvp_font(smaller):
    hwnd = ensure_readest_focus()
    if not hwnd:
        return False
    rect = wintypes.RECT()
    if not user32.GetClientRect(hwnd, ctypes.byref(rect)):
        return False
    width = rect.right - rect.left
    height = rect.bottom - rect.top
    if width <= 0 or height <= 0:
        return False
    scale = max(1.0, user32.GetDpiForWindow(hwnd) / 96.0)
    width_css = width / scale
    height_css = height / scale
    # Font stepper is centered in RSVP's settings row, below the transport bar.
    x_fraction = 0.445 if smaller else 0.492
    y_fraction = max(20, height_css - 42) / height_css
    return click_readest_client(x_fraction, y_fraction)

def press_modified_key(modifier, key):
    user32.keybd_event(modifier, 0, 0, 0)
    time.sleep(0.03)
    press_key(key)
    time.sleep(0.03)
    user32.keybd_event(modifier, 0, KEYEVENTF_KEYUP, 0)
    user32.keybd_event(modifier, 0, KEYEVENTF_KEYUP, 0)

@physical_pixels
def set_rsvp_audio_rate(rate):
    rates = (0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.25, 2.5, 2.75, 3.0)
    try:
        rate = float(rate)
    except (TypeError, ValueError):
        return False
    if not any(abs(rate - supported) < 0.001 for supported in rates):
        return False

    hwnd = ensure_readest_focus()
    if not hwnd:
        return False
    rect = wintypes.RECT()
    if not user32.GetClientRect(hwnd, ctypes.byref(rect)):
        return False
    width = rect.right - rect.left
    height = rect.bottom - rect.top
    if width <= 0 or height <= 0:
        return False
    scale = max(1.0, user32.GetDpiForWindow(hwnd) / 96.0)
    width_css = width / scale
    height_css = height / scale

    # While audio plays, Readest's Speed Reading header shows an "Audio pace"
    # button at the RIGHT end of the header (RSVPOverlay.tsx). Its dropdown
    # opens below it, right-aligned, with 11 rows of 32 CSS px and a 256 px
    # max height (8 rows visible; the rest scroll).
    if width_css < 768:   # px-3 / py-2 header
        pad_right, button_y, first_row_y = 12, 26, 66
    else:                 # md: px-5 / py-3 header
        pad_right, button_y, first_row_y = 20, 30, 70
    row_height = 32
    button_x = width_css - pad_right - 70
    menu_x = width_css - pad_right - 50

    if not click_readest_client(button_x / width_css, button_y / height_css):
        return False
    time.sleep(0.3)
    index = min(range(len(rates)), key=lambda candidate: abs(rates[candidate] - rate))
    scrolled = 0
    if index > 7:
        # Scroll the list to its end (a fixed, known position), then pick.
        if not move_readest_cursor(menu_x / width_css, (first_row_y + 3 * row_height) / height_css):
            return False
        user32.mouse_event(MOUSEEVENTF_WHEEL, 0, 0, (-1200) & 0xFFFFFFFF, 0)
        time.sleep(0.5)
        scrolled = 98  # 11 rows (352px) minus the 254px visible area
    option_y = first_row_y + index * row_height - scrolled
    return click_readest_client(menu_x / width_css, option_y / height_css)

def click_autoscroll_control(offset_from_center):
    # Readest's pill sits 24 CSS px above the reader area's bottom. Its center
    # is about 45 CSS px above that edge. Move away first so Windows generates
    # a fresh mouse-move event even when the pointer was already on the button;
    # that event reveals a faded pill. Then move to the target and click once.
    hwnd = ensure_readest_focus()
    if not hwnd:
        return False
    rect = wintypes.RECT()
    if not user32.GetClientRect(hwnd, ctypes.byref(rect)):
        return False
    width = rect.right - rect.left
    height = rect.bottom - rect.top
    if width <= 0 or height <= 0:
        return False
    y_fraction = 1.0 - 45 / height
    target_x = 0.5 + offset_from_center / width
    if not move_readest_cursor(0.5, 0.5):
        return False
    time.sleep(0.25)
    if not move_readest_cursor(target_x, y_fraction):
        return False
    time.sleep(0.12)
    user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
    user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
    # Let the bar's normal hide timer run after the remote click. If the pointer
    # stays over the pill, Readest intentionally keeps it visible while hovered.
    move_readest_cursor(0.5, 0.5)
    return True

def speed_reading_navigation(key, chapter=False):
    # RSVP captures Left/Right for WPM changes. Close the overlay before the
    # reader handles a page or chapter navigation key.
    press_key(VK_ESCAPE)
    time.sleep(0.18)
    if chapter:
        press_chord(VK_MENU, key)
    else:
        press_key(key)

def set_reading_mode(previous_mode, target_mode):
    valid_modes = {"normal", "autoscroll", "paragraph", "speed", "tts"}
    if previous_mode not in valid_modes or target_mode not in valid_modes:
        return False
    if not ensure_readest_focus():
        return False

    # Always leave the current mode explicitly before entering another one.
    if previous_mode == "autoscroll":
        press_chord(VK_SHIFT, VK_A)
        time.sleep(0.15)
        press_chord(VK_SHIFT, VK_J)
        time.sleep(0.2)
    elif previous_mode == "paragraph":
        press_chord(VK_SHIFT, VK_P)
        time.sleep(0.2)
    elif previous_mode == "speed":
        press_key(VK_ESCAPE)
        time.sleep(0.25)
    elif previous_mode == "tts":
        press_key(VK_T)  # T toggles Readest TTS; leaving the mode stops it.
        time.sleep(0.25)

    if target_mode == "autoscroll":
        # Auto Scroll is only active in scrolled layout.
        press_chord(VK_SHIFT, VK_J)
        time.sleep(0.25)
        press_chord(VK_SHIFT, VK_A)
    elif target_mode == "paragraph":
        press_chord(VK_SHIFT, VK_P)
    elif target_mode == "speed":
        press_chord(VK_SHIFT, VK_V)
        # If Readest offers its start-position dialog, choose option 3,
        # "From Current Page". With no dialog, this lands harmlessly in the
        # reader body after RSVP has started.
        time.sleep(0.5)
        click_readest_client(0.5, 0.61)
    elif target_mode == "tts":
        press_key(VK_T)
    return True

def cycle_readest_theme():
    # Readest exposes a Theme Mode action in its Ctrl+Shift+P command palette.
    press_chord(VK_CONTROL, VK_SHIFT, VK_P)
    time.sleep(0.25)
    type_text("Theme Mode")
    time.sleep(0.12)
    press_key(VK_RETURN)
    time.sleep(0.2)
    refocus_reading_view()

class Handler(BaseHTTPRequestHandler):
    def end_headers(self):
        if self.path.split("?", 1)[0] not in ("/passcode", "/local/passcode"):
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Device-Id, X-Device-Token")
        super().end_headers()

    def do_OPTIONS(self):
        self.send_response(204)
        self.end_headers()

    def send_json(self, status, data):
        body = json.dumps(data).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def is_local_browser_request(self):
        return (
            self.server.server_address[0] == "127.0.0.1"
            and self.client_address[0] == "127.0.0.1"
            and self.headers.get("Host", "").lower() == f"127.0.0.1:{HTTP_PORT}"
        )

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path == "/passcode":
            if not self.is_local_browser_request():
                self.send_json(403, {"ok": False, "error": "Passcode setup is available only on this laptop."})
                return
            body = PASSCODE_SETUP_PAGE.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Frame-Options", "DENY")
            self.send_header(
                "Content-Security-Policy",
                "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; "
                "connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'",
            )
            self.end_headers()
            self.wfile.write(body)
        elif path == "/health":
            self.send_json(200, {"ok": True, "service": "Readest Remote"})
        elif path in ("/", "/remote-ui"):
            if not self.authorized():
                self.send_json(401, {"ok": False, "error": "Unauthorized"})
                return
            try:
                body = Path(REMOTE_UI_FILE).read_bytes()
            except OSError:
                self.send_json(404, {"ok": False, "error": "Receiver control page is missing"})
                return
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_json(404, {"ok": False, "error": "Not found"})

    def read_body(self):
        length = int(self.headers.get("Content-Length", "0"))
        if length < 1 or length > 2048:
            raise ValueError("Invalid body size")
        data = json.loads(self.rfile.read(length).decode("utf-8"))
        if not isinstance(data, dict):
            raise ValueError("Expected JSON object")
        return data

    def authorized(self):
        if getattr(self, "client_address", None) and self.client_address[0] in ("127.0.0.1", "::1"):
            return True
        device_id = self.headers.get("X-Device-Id", "")
        token = self.headers.get("X-Device-Token", "")
        record = load_devices().get(device_id, {})
        return bool(device_id and token and record.get("token_hash") and
                    secrets.compare_digest(hashlib.sha256(token.encode()).hexdigest(), record["token_hash"]))

    def do_POST(self):
        if self.path == "/local/passcode":
            if (not self.is_local_browser_request()
                    or self.headers.get("Origin") != f"http://127.0.0.1:{HTTP_PORT}"):
                self.send_json(403, {"ok": False, "error": "Passcode setup is available only on this laptop."})
                return
            if self.headers.get_content_type() != "application/json":
                self.send_json(415, {"ok": False, "error": "Expected a JSON request."})
                return
            try:
                data = self.read_body()
                passcode = data.get("passcode")
                confirmation = data.get("confirmation")
                if not isinstance(passcode, str) or not isinstance(confirmation, str):
                    raise ValueError("Enter and confirm a passcode between 4 and 8 digits.")
                if not 4 <= len(passcode) <= 8 or not passcode.isascii() or not passcode.isdigit():
                    raise ValueError("Passcode must contain 4 to 8 digits.")
                if not secrets.compare_digest(passcode, confirmation):
                    raise ValueError("The passcodes do not match.")
                set_connection_passcode(passcode)
            except (ValueError, UnicodeDecodeError) as error:
                self.send_json(400, {"ok": False, "error": str(error)})
                return
            except OSError as error:
                print(f"Could not save the connection passcode: {error}")
                self.send_json(500, {"ok": False, "error": "Could not save the passcode. Check receiver permissions."})
                return
            self.send_json(200, {"ok": True})
            return
        if self.path == "/pair":
            try:
                data = self.read_body()
                device_id = str(data.get("device_id", ""))[:100]
                passcode = str(data.get("passcode", ""))
                if not device_id or "passcode" not in data:
                    raise ValueError("Missing device id or passcode")
            except (ValueError, UnicodeDecodeError, json.JSONDecodeError):
                self.send_json(400, {"ok": False, "error": "Invalid pairing request"})
                return
            valid, error = verify_connection_passcode(passcode)
            if not valid:
                status = 429 if error.startswith("Too many incorrect attempts") else 401
                self.send_json(status, {"ok": False, "error": error})
                return
            token = secrets.token_urlsafe(32)
            devices = load_devices()
            devices[device_id] = {"token_hash": hashlib.sha256(token.encode()).hexdigest(),
                                  "name": str(data.get("device_name", "Android device"))[:80]}
            save_devices(devices)
            self.send_json(200, {"ok": True, "device_id": device_id, "device_token": token})
            return
        if self.path != "/turn":
            self.send_json(404, {"ok": False, "error": "Not found"})
            return

        if not self.authorized():
            self.send_json(401, {"ok": False, "error": "Unauthorized"})
            return

        try:
            data = self.read_body()
            action = data.get("action")
        except (ValueError, UnicodeDecodeError, json.JSONDecodeError):
            self.send_json(400, {"ok": False, "error": "Invalid JSON"})
            return

        if action == "launch_readest":
            try:
                launched = launch_readest()
            except OSError as error:
                self.send_json(500, {"ok": False, "error": f"Could not launch Readest: {error}"})
                return
            if not launched:
                self.send_json(404, {"ok": False, "error": "Readest.exe was not found. Install Readest and try again."})
                return
        elif action == "close_readest":
            if not close_readest():
                self.send_json(409, {"ok": False, "error": "Readest is not running or has no open window"})
                return
        else:
            if not ensure_readest_focus():
                self.send_json(409, {"ok": False, "error": "Readest must be open and running"})
                return

        if action in ("launch_readest", "close_readest"):
            pass
        elif action == "set_mode":
            if not set_reading_mode(data.get("from_mode"), data.get("mode")):
                self.send_json(409, {"ok": False, "error": "Readest must be focused and mode names must be valid"})
                return
        elif action == "previous":
            press_key(VK_LEFT)
        elif action == "next":
            press_key(VK_RIGHT)
        elif action == "previous_chapter":
            press_chord(VK_MENU, VK_LEFT)
        elif action == "next_chapter":
            press_chord(VK_MENU, VK_RIGHT)
        elif action == "paragraph_previous":
            press_key(VK_LEFT)
        elif action == "paragraph_next":
            press_key(VK_RIGHT)
        elif action == "key_up":
            press_key(VK_UP)
        elif action == "key_down":
            press_key(VK_DOWN)
        elif action == "key_enter":
            press_key(VK_RETURN)
        elif action == "key_escape":
            press_key(VK_ESCAPE)
        elif action == "theme":
            cycle_readest_theme()
        elif action == "font_larger":
            press_chord(VK_CONTROL, VK_OEM_PLUS)
        elif action == "font_smaller":
            press_chord(VK_CONTROL, VK_OEM_MINUS)
        elif action == "rsvp_settings_toggle":
            if not click_rsvp_settings():
                self.send_json(409, {"ok": False, "error": "Readest Speed Reading must be open and focused"})
                return
        elif action == "rsvp_font_smaller":
            if not click_rsvp_font(smaller=True):
                self.send_json(409, {"ok": False, "error": "Open Speed Reading settings on Readest before changing RSVP font size"})
                return
        elif action == "rsvp_font_larger":
            if not click_rsvp_font(smaller=False):
                self.send_json(409, {"ok": False, "error": "Open Speed Reading settings on Readest before changing RSVP font size"})
                return
        elif action == "font_reset":
            press_chord(VK_CONTROL, 0x30)  # Ctrl+0 resets Readest zoom.
        elif action == "fullscreen":
            press_key(VK_F11)
        elif action == "enter_autoscroll":
            # Readest's Auto Scroll only runs in scrolled layout.
            press_chord(VK_SHIFT, VK_J)
            time.sleep(0.2)
            press_chord(VK_SHIFT, VK_A)
        elif action == "autoscroll_to_paragraph":
            press_chord(VK_SHIFT, VK_A)
            time.sleep(0.15)
            press_chord(VK_SHIFT, VK_J)
            time.sleep(0.15)
            press_chord(VK_SHIFT, VK_P)
        elif action == "paragraph_to_speed":
            press_chord(VK_SHIFT, VK_P)
            time.sleep(0.15)
            press_chord(VK_SHIFT, VK_V)
        elif action == "speed_to_normal":
            press_chord(VK_SHIFT, VK_P)  # Exit paragraph mode if active
            time.sleep(0.15)
            press_key(VK_ESCAPE)         # Exit speed reading if active
        elif action == "autoscroll_pause":
            # A click in the reader pauses or resumes an active Auto Scroll session.
            click_readest_client(0.5, 0.5)
        elif action == "autoscroll_slower":
            if not click_autoscroll_control(-94):
                self.send_json(409, {"ok": False, "error": "Readest must be focused to adjust Auto Scroll speed"})
                return
        elif action == "autoscroll_faster":
            if not click_autoscroll_control(0):
                self.send_json(409, {"ok": False, "error": "Readest must be focused to adjust Auto Scroll speed"})
                return
        elif action == "speed_pause":
            press_key(0x20)  # Space toggles RSVP playback.
        elif action == "speed_slower":
            press_key(VK_LEFT)
        elif action == "speed_faster":
            press_key(VK_RIGHT)
        elif action == "rsvp_audio_toggle":
            if not click_rsvp_audio():
                self.send_json(409, {"ok": False, "error": "Readest must be focused with Speed Reading open"})
                return
        elif action == "rsvp_audio_rate":
            if not set_rsvp_audio_rate(data.get("rate")):
                self.send_json(409, {"ok": False, "error": "Unsupported audio rate or Readest Speed Reading is not focused"})
                return
        elif action == "rsvp_previous_word":
            press_key(VK_OEM_COMMA)
        elif action == "rsvp_next_word":
            press_key(VK_OEM_PERIOD)
        elif action == "rsvp_back_15":
            # Speed Reading handles Shift+Left itself (skip back 15 words).
            # Do NOT press Escape first: that closes the overlay.
            press_shift_arrow(VK_LEFT)
        elif action == "rsvp_forward_15":
            press_shift_arrow(VK_RIGHT)
        elif action == "rsvp_previous":
            speed_reading_navigation(VK_LEFT)
        elif action == "rsvp_next":
            speed_reading_navigation(VK_RIGHT)
        elif action == "rsvp_previous_chapter":
            speed_reading_navigation(VK_LEFT, chapter=True)
        elif action == "rsvp_next_chapter":
            speed_reading_navigation(VK_RIGHT, chapter=True)
        elif action == "tts_toggle" or action == "tts_close":
            press_key(VK_T)
        elif action == "tts_pause":
            press_key(0x20)  # Space toggles TTS playback.
        elif action == "tts_previous":
            press_chord(VK_CONTROL, VK_OEM_4)
        elif action == "tts_next":
            press_chord(VK_CONTROL, VK_OEM_6)
        else:
            self.send_json(400, {"ok": False, "error": "Unknown action"})
            return

        self.send_json(200, {"ok": True, "action": action})

    def log_message(self, fmt, *args):
        try:
            print("%s - %s" % (self.address_string(), fmt % args))
        except Exception:
            pass

class ServerController:
    def __init__(self):
        self.server = None
        self.http_server = None
        self.thread = None
        self.http_thread = None
        self.discovery_socket = None
        self.discovery_thread = None
        self.discovery_stop = threading.Event()
        self.lock = threading.Lock()

    @property
    def running(self):
        return self.server is not None

    def start(self):
        with self.lock:
            if self.server is not None:
                return
            self.server = make_server()
            try:
                self.discovery_socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                self.discovery_socket.settimeout(0.5)
                self.discovery_socket.bind((HOST, DISCOVERY_PORT))
            except OSError:
                self.server.server_close()
                self.server = None
                if self.discovery_socket is not None:
                    self.discovery_socket.close()
                    self.discovery_socket = None
                raise
            self.discovery_stop.clear()
            self.discovery_thread = threading.Thread(
                target=serve_discovery,
                args=(self.discovery_socket, self.discovery_stop),
                daemon=True,
            )
            self.discovery_thread.start()
            self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
            self.thread.start()
            try:
                self.http_server = make_http_server()
                self.http_thread = threading.Thread(target=self.http_server.serve_forever, daemon=True)
                self.http_thread.start()
            except OSError as e:
                print(f"Could not start local HTTP browser bridge on port {HTTP_PORT}: {e}")
        print(f"Readest Remote receiver listening on port {PORT} (HTTPS), {DISCOVERY_PORT} (discovery), and {HTTP_PORT} (HTTP browser)")
        addresses = local_ipv4_addresses()
        print(f"Use {addresses[0]} in the Android app." if addresses else "Could not detect a laptop IPv4 address.")

    def stop(self):
        with self.lock:
            server = self.server
            http_server = self.http_server
            thread = self.thread
            http_thread = self.http_thread
            discovery_socket = self.discovery_socket
            discovery_thread = self.discovery_thread
            self.server = None
            self.http_server = None
            self.thread = None
            self.http_thread = None
            self.discovery_socket = None
            self.discovery_thread = None
            self.discovery_stop.set()
        if discovery_socket is not None:
            discovery_socket.close()
            if discovery_thread is not None:
                discovery_thread.join(timeout=2)
        if http_server is not None:
            http_server.shutdown()
            http_server.server_close()
            if http_thread is not None:
                http_thread.join(timeout=2)
        if server is not None:
            server.shutdown()
            server.server_close()
            if thread is not None:
                thread.join(timeout=2)
            print("Readest Remote receiver stopped.")


def startup_script_path():
    startup_dir = os.path.join(
        os.environ.get("APPDATA", os.path.expanduser("~")),
        "Microsoft", "Windows", "Start Menu", "Programs", "Startup",
    )
    return os.path.join(startup_dir, "Readest Remote.vbs")


def install_user_shortcuts():
    """Create Desktop and Start menu shortcuts without an extra dependency."""
    if getattr(sys, "frozen", False):
        target = sys.executable
        arguments = "--tray"
        working_dir = os.path.dirname(sys.executable)
        icon = sys.executable
    else:
        target = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
        arguments = subprocess.list2cmdline([os.path.abspath(__file__), "--tray"])
        working_dir = os.path.dirname(os.path.abspath(__file__))
        icon = target

    template = r'''Set shell = CreateObject("WScript.Shell")
Set files = CreateObject("Scripting.FileSystemObject")
desktop = shell.SpecialFolders("Desktop")
programs = shell.SpecialFolders("Programs")
group = programs & "\Readest Remote"
If Not files.FolderExists(group) Then files.CreateFolder(group)
CreateLink desktop & "\Readest Remote.lnk"
CreateLink group & "\Readest Remote.lnk"
Sub CreateLink(path)
  Set link = shell.CreateShortcut(path)
  link.TargetPath = "__TARGET__"
  link.Arguments = "__ARGUMENTS__"
  link.WorkingDirectory = "__WORKING_DIR__"
  link.IconLocation = "__ICON__,0"
  link.Description = "Open Readest Remote in the notification area"
  link.Save
End Sub
'''
    def quote_vbs(value):
        return str(value).replace('"', '""')
    script = (template.replace("__TARGET__", quote_vbs(target))
              .replace("__ARGUMENTS__", quote_vbs(arguments))
              .replace("__WORKING_DIR__", quote_vbs(working_dir))
              .replace("__ICON__", quote_vbs(icon)))
    script_path = None
    try:
        with tempfile.NamedTemporaryFile("w", suffix=".vbs", encoding="utf-16", delete=False) as f:
            f.write(script)
            script_path = f.name
        subprocess.run(["cscript.exe", "//B", "//NoLogo", script_path], check=True,
                       timeout=10, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    finally:
        if script_path and os.path.exists(script_path):
            os.remove(script_path)
    print("Created Readest Remote shortcuts on the Desktop and Start menu.")


def remove_user_shortcuts():
    desktop = os.path.join(os.path.expanduser("~"), "Desktop", "Readest Remote.lnk")
    programs = os.path.join(os.environ.get("APPDATA", os.path.expanduser("~")),
                            "Microsoft", "Windows", "Start Menu", "Programs", "Readest Remote")
    for path in (desktop, os.path.join(programs, "Readest Remote.lnk")):
        if os.path.isfile(path):
            os.remove(path)
    if os.path.isdir(programs) and not os.listdir(programs):
        os.rmdir(programs)


def install_startup():
    if os.name != "nt":
        raise SystemExit("Automatic startup is supported on Windows only.")
    if getattr(sys, "frozen", False):
        command = subprocess.list2cmdline([sys.executable, "--tray"])
    else:
        pythonw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
        if not os.path.isfile(pythonw):
            raise SystemExit(f"Could not find pythonw.exe beside {sys.executable}")
        try:
            import pystray  # noqa: F401
            from PIL import Image  # noqa: F401
            import cryptography  # noqa: F401
        except ImportError:
            raise SystemExit("Receiver dependencies are missing. Run setup_receiver.bat.")
        command = subprocess.list2cmdline([pythonw, os.path.abspath(__file__), "--tray"])
    vbs_command = command.replace('"', '""')
    script = (
        'Set shell = CreateObject("WScript.Shell")\r\n'
        f'shell.Run "{vbs_command}", 0, False\r\n'
    )
    path = startup_script_path()
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as file:
        file.write(script)
    install_user_shortcuts()
    print(f"Installed per-user auto-start shortcut: {path}")
    print("The receiver will start in the notification area after your next sign-in.")


def remove_startup():
    path = startup_script_path()
    if os.path.exists(path):
        os.remove(path)
        print("Removed Readest Remote from Windows auto-start.")
    else:
        print("Readest Remote auto-start is not installed.")
    remove_user_shortcuts()


def configure_connection_passcode(icon, _item):
    try:
        opened = webbrowser.open(f"http://127.0.0.1:{HTTP_PORT}/passcode", new=2)
    except (webbrowser.Error, OSError) as error:
        message = f"Could not open passcode setup in a browser: {error}"
        print(message)
        try:
            icon.notify(message, "Readest Remote")
        except (AttributeError, OSError):
            pass
        return
    if not opened:
        message = "Could not open a browser. Visit http://127.0.0.1:18766/passcode on this laptop."
        print(message)
        try:
            icon.notify(message, "Readest Remote")
        except (AttributeError, OSError):
            pass


def tray_image():
    from PIL import Image, ImageDraw

    image = Image.new("RGBA", (64, 64), (24, 54, 95, 255))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((7, 9, 57, 55), radius=8, fill=(248, 250, 255, 255))
    draw.polygon([(12, 17), (31, 21), (31, 48), (12, 44)], fill=(36, 74, 124, 255))
    draw.polygon([(34, 21), (52, 17), (52, 44), (34, 48)], fill=(36, 74, 124, 255))
    draw.line((32, 21, 32, 49), fill=(248, 250, 255, 255), width=2)
    draw.polygon([(25, 27), (18, 34), (25, 41), (25, 37), (34, 37), (34, 32), (25, 32)], fill=(255, 200, 87, 255))
    return image


def run_tray():
    if os.name != "nt":
        raise SystemExit("Tray mode is supported on Windows only.")
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel32.CreateMutexW.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
    kernel32.CreateMutexW.restype = wintypes.HANDLE
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    mutex = kernel32.CreateMutexW(None, False, "Local\\ReadestRemoteReceiverTray")
    if ctypes.get_last_error() == 183:
        ctypes.windll.user32.MessageBoxW(None, "Readest Remote is already running in the notification area.",
                                         "Readest Remote", 0x40)
        kernel32.CloseHandle(mutex)
        return
    try:
        import pystray
    except ImportError:
        kernel32.CloseHandle(mutex)
        raise SystemExit("Tray mode needs dependencies. Run: py -m pip install -r requirements.txt")

    controller = ServerController()
    try:
        controller.start()
    except (OSError, ValueError) as error:
        ctypes.windll.user32.MessageBoxW(
            None,
            f"Could not start the Readest Remote listener: {error}",
            "Readest Remote",
            0x10,
        )
        kernel32.CloseHandle(mutex)
        return
    def exit_app(icon, _item):
        controller.stop()
        icon.stop()

    def revoke_all_devices(icon, _item):
        answer = ctypes.windll.user32.MessageBoxW(
            None, "This will disconnect every paired phone. Continue?", "Revoke paired phones", 0x52024
        )
        if answer == 6:
            save_devices({})
            try:
                icon.notify("All paired phone credentials have been revoked.", "Readest Remote")
            except (AttributeError, OSError):
                pass

    menu = pystray.Menu(
        pystray.MenuItem(lambda _item: "Receiver running" if controller.running else "Receiver stopped", None, enabled=False),
        pystray.MenuItem(
            "Set or change 4-8 digit connection passcode",
            configure_connection_passcode,
        ),
        pystray.MenuItem("Revoke all paired phones", revoke_all_devices),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("Start receiver", lambda _icon, _item: controller.start(), enabled=lambda _item: not controller.running),
        pystray.MenuItem("Stop receiver", lambda _icon, _item: controller.stop(), enabled=lambda _item: controller.running),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("Exit", exit_app),
    )
    icon = pystray.Icon("Readest Remote", tray_image(), "Readest Remote", menu)
    try:
        icon.run()
    finally:
        controller.stop()
        kernel32.CloseHandle(mutex)


def run_console():
    controller = ServerController()
    controller.start()
    print(f"Readest Remote receiver listening on port {PORT} (HTTPS), {DISCOVERY_PORT} (discovery), and {HTTP_PORT} (HTTP)")
    print("HTTPS receiver ready. Run with --tray to set a phone connection passcode.")
    print(f"Browser controller available at: http://127.0.0.1:{HTTP_PORT}/")
    print("Press Ctrl+C to stop.")
    try:
        controller.server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping receiver...")
    finally:
        controller.stop()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Readest Remote Windows receiver")
    parser.add_argument("--tray", action="store_true", help="run with a Windows notification-area icon")
    parser.add_argument("--install-startup", action="store_true", help="start in the tray at Windows sign-in")
    parser.add_argument("--remove-startup", action="store_true", help="remove the per-user auto-start shortcut")
    args = parser.parse_args()

    if args.install_startup:
        install_startup()
    elif args.remove_startup:
        remove_startup()
    elif args.tray:
        run_tray()
    else:
        run_console()
