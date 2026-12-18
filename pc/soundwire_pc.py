"""AirSound PC.

Host mode:   PC sound -> Mobile / TV (this PC shows a code, the other device enters it)
Listen mode: Mobile / TV sound -> this PC (the other device shows a code, enter it here)
Protocol: UDP 50505 discovery ("SWFIND" -> "SWHERE <TYPE>"),
          TCP 50506 "SW2 <code>\\n" -> "OK <rate> <channels>\\n" then raw PCM16 audio.
"""
import array
import collections
import random
import select
import socket
import sys
import threading
import time

import pyaudiowpatch as pyaudio

DISCOVERY_PORT = 50505
STREAM_PORT = 50506
NAMES = {"PHONE": "Mobile", "TV": "TV"}


def read_line(conn):
    line = b""
    while not line.endswith(b"\n") and len(line) < 200:
        c = conn.recv(1)
        if not c:
            break
        line += c
    return line.decode("utf-8", "replace").strip()


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        ips.update(socket.gethostbyname_ex(socket.gethostname())[2])
    except OSError:
        pass
    return sorted(i for i in ips if not i.startswith(("127.", "169.254.")))


def loopback_device(pa):
    wasapi = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
    speakers = pa.get_device_info_by_index(wasapi["defaultOutputDevice"])
    if speakers.get("isLoopbackDevice"):
        return speakers
    for dev in pa.get_loopback_device_info_generator():
        if speakers["name"] in dev["name"]:
            return dev
    raise RuntimeError("No speaker loopback device found")


def downmix(data, channels):
    """Keep only front left/right for 5.1 / 7.1 devices."""
    if channels <= 2:
        return data
    src = array.array("h", data)
    out = array.array("h", bytes(len(src) // channels * 4))
    out[0::2] = src[0::channels]
    out[1::2] = src[1::channels]
    return out.tobytes()


def open_output(pa, rate, channels, frames):
    """MME resamples automatically, so any phone/TV sample rate plays fine."""
    errors = []
    for host_api in (pyaudio.paMME, None):
        try:
            extra = {}
            if host_api is not None:
                dev = pa.get_host_api_info_by_type(host_api)["defaultOutputDevice"]
                if dev < 0:
                    continue
                extra["output_device_index"] = dev
            return pa.open(format=pyaudio.paInt16, channels=channels, rate=rate,
                           frames_per_buffer=frames, output=True, **extra)
        except Exception as e:
            errors.append(str(e))
    raise RuntimeError("Cannot open speakers: " + (errors[-1] if errors else "none found"))


def discover(kind):
    """Find devices of this kind (PHONE or TV) on the Wi-Fi."""
    found = []
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    udp.settimeout(0.3)
    targets = {"255.255.255.255"}
    for ip in local_ips():
        targets.add(ip.rsplit(".", 1)[0] + ".255")
    for _ in range(4):
        for t in targets:
            try:
                udp.sendto(b"SWFIND", (t, DISCOVERY_PORT))
            except OSError:
                pass
        end = time.time() + 0.8
        while time.time() < end:
            try:
                data, addr = udp.recvfrom(64)
            except socket.timeout:
                continue
            except ConnectionResetError:
                continue
            except OSError:
                break
            parts = data.decode("utf-8", "ignore").split()
            if len(parts) == 2 and parts[0] == "SWHERE" and parts[1] == kind and addr[0] not in found:
                found.append(addr[0])
        if found:
            break
    udp.close()
    return found


class Host:
    """PC sound -> other devices."""

    def __init__(self, on_status=print):
        self.code = f"{random.SystemRandom().randrange(1_000_000):06d}"
        self.on_status = on_status
        self.fails = collections.defaultdict(list)
        self.stopped = threading.Event()
        self.tcp = self.udp = None

    def start(self):
        self.tcp = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        if sys.platform != "win32":  # on Windows this would allow port hijacking
            self.tcp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.tcp.settimeout(0.5)
        self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.udp.settimeout(0.5)
        try:
            self.tcp.bind(("0.0.0.0", STREAM_PORT))
            self.tcp.listen(4)
            self.udp.bind(("0.0.0.0", DISCOVERY_PORT))
        except OSError:
            self.tcp.close()
            self.udp.close()
            raise
        threading.Thread(target=self._discovery, daemon=True).start()
        threading.Thread(target=self._accept, daemon=True).start()

    def stop(self):
        self.stopped.set()
        for s in (self.tcp, self.udp):
            try:
                s.close()
            except OSError:
                pass

    def _discovery(self):
        while not self.stopped.is_set():
            try:
                data, addr = self.udp.recvfrom(64)
                if data.strip() == b"SWFIND":
                    self.udp.sendto(b"SWHERE PC", addr)
            except socket.timeout:
                continue
            except ConnectionResetError:
                continue
            except OSError:
                break

    def _accept(self):
        while not self.stopped.is_set():
            try:
                conn, addr = self.tcp.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._client, args=(conn, addr[0]), daemon=True).start()

    def _client(self, conn, ip):
        pa = stream = None
        try:
            conn.settimeout(10)
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            parts = read_line(conn).split()
            if len(parts) != 2 or parts[0] != "SW2":
                return
            now = time.time()
            self.fails[ip] = [t for t in self.fails[ip] if now - t < 60]
            if len(self.fails[ip]) >= 5:
                conn.sendall(b"ERR Too many wrong codes, wait 1 minute\n")
                return
            if parts[1] != self.code:
                self.fails[ip].append(now)
                time.sleep(1)
                conn.sendall(b"ERR Wrong code\n")
                return
            pa = pyaudio.PyAudio()
            dev = loopback_device(pa)
            rate = int(dev["defaultSampleRate"])
            src_ch = int(dev["maxInputChannels"])
            out_ch = min(src_ch, 2)
            chunks = collections.deque(maxlen=60)  # drop old audio only if Wi-Fi lags a lot

            def capture(data, frames, info, status):
                chunks.append(data)
                return (None, pyaudio.paContinue)

            stream = pa.open(format=pyaudio.paInt16, channels=src_ch, rate=rate,
                             frames_per_buffer=rate // 100, input=True,
                             input_device_index=dev["index"], stream_callback=capture)
            conn.sendall(f"OK {rate} {out_ch}\n".encode())
            self.on_status(f"Connected: sending PC sound to {ip}")
            silence = bytes(rate // 100 * out_ch * 2)
            last = time.time()
            while not self.stopped.is_set():
                if chunks:
                    conn.sendall(downmix(chunks.popleft(), src_ch))
                    last = time.time()
                    continue
                # the listener never sends audio, so readable means it left
                if select.select([conn], [], [], 0.005)[0] and not conn.recv(64):
                    break
                if time.time() - last > 0.5:  # Windows sends nothing when silent
                    conn.sendall(silence)
                    last = time.time()
        except Exception as e:
            self.on_status(f"Error: {e}")
            try:
                conn.sendall(f"ERR {e}\n".encode())
            except OSError:
                pass
        finally:
            if stream:
                stream.stop_stream()
                stream.close()
            if pa:
                pa.terminate()
            conn.close()
            if not self.stopped.is_set():
                self.on_status("Disconnected. Waiting for device...")


class Listener:
    """Mobile / TV sound -> this PC."""

    def __init__(self, on_status=print):
        self.on_status = on_status
        self.stopped = threading.Event()
        self.sock = None
        self.thread = None

    @property
    def running(self):
        return self.thread is not None and self.thread.is_alive()

    def start(self, code, kind, ip=""):
        self.thread = threading.Thread(target=self._run, args=(code, kind, ip), daemon=True)
        self.thread.start()

    def stop(self):
        self.stopped.set()
        if self.sock:
            try:
                self.sock.close()
            except OSError:
                pass

    def _run(self, code, kind, ip):
        pa = stream = player = None
        done = threading.Event()
        message = "Disconnected"
        try:
            name = NAMES[kind]
            self.on_status(f"Searching for {name}...")
            hosts = [ip] if ip else discover(kind)
            if not hosts:
                raise RuntimeError(f"{name} not found. Same Wi-Fi? Is the app started? Or type its IP")
            reply = ""
            for host in hosts:
                if self.stopped.is_set():
                    return
                s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                s.settimeout(4)
                try:
                    s.connect((host, STREAM_PORT))
                    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    s.sendall(f"SW2 {code}\n".encode())
                    reply = read_line(s)
                except OSError:
                    reply = f"ERR Cannot reach {host}. Is the app started there?"
                if reply.startswith("OK "):
                    self.sock = s
                    break
                s.close()
            if not reply.startswith("OK "):
                raise RuntimeError(reply.removeprefix("ERR ") or "No answer")
            if self.stopped.is_set():
                return
            _, rate, channels = reply.split()
            rate, channels = int(rate), int(channels)
            size = rate // 100 * channels * 2
            pa = pyaudio.PyAudio()
            stream = open_output(pa, rate, channels, rate // 100)
            chunks = collections.deque(maxlen=100)

            def play():
                buffering = True  # wait for ~120ms of audio first, and again after any underrun
                while not done.is_set():
                    if buffering:
                        if len(chunks) >= 12:
                            buffering = False
                        else:
                            time.sleep(0.005)
                        continue
                    if chunks:
                        stream.write(chunks.popleft())
                    else:
                        buffering = True

            player = threading.Thread(target=play, daemon=True)
            player.start()
            self.on_status(f"Connected: hearing {name} sound here")
            self.sock.settimeout(15)
            buf = bytearray()
            while not self.stopped.is_set():
                data = self.sock.recv(8192)
                if not data:
                    break
                buf += data
                while len(buf) >= size:
                    chunks.append(bytes(buf[:size]))
                    del buf[:size]
                    if len(chunks) > 60:  # delay is building up: trim to ~300ms
                        while len(chunks) > 30:
                            chunks.popleft()
        except socket.timeout:
            message = "Connection lost"
        except Exception as e:
            message = "Stopped" if self.stopped.is_set() else str(e)
        finally:
            done.set()
            if player:
                player.join(2)
            if stream:
                stream.stop_stream()
                stream.close()
            if pa:
                pa.terminate()
            if self.sock:
                try:
                    self.sock.close()
                except OSError:
                    pass
            self.on_status("Stopped" if self.stopped.is_set() else message)


def main():
    if "--selftest" in sys.argv:
        import tkinter  # noqa: F401
        pyaudio.PyAudio().terminate()
        return
    import tkinter as tk
    from tkinter import messagebox

    BG, FG, DIM, GREEN, BLUE, FIELD = "#101418", "#c9d1d9", "#8b949e", "#4ade80", "#60a5fa", "#1f2933"
    root = tk.Tk()
    root.title("AirSound PC")
    root.configure(bg=BG)
    root.resizable(False, False)
    latest = collections.deque(maxlen=1)  # tkinter is updated only from its own thread
    status = tk.StringVar()
    mode = tk.StringVar(value="host")
    source = tk.StringVar(value="PHONE")
    code_text = tk.StringVar(value="--- ---")
    entry_code = tk.StringVar()
    entry_ip = tk.StringVar()
    state = {"host": None, "listener": None}

    def label(parent, text=None, size=11, color=FG, **kw):
        w = tk.Label(parent, text=text, font=("Segoe UI", size), fg=color, bg=BG, **kw)
        w.pack(padx=30, pady=4)
        return w

    def radio(parent, text, var, value, command=None):
        w = tk.Radiobutton(parent, text=text, variable=var, value=value, command=command,
                           font=("Segoe UI", 11), fg=FG, bg=BG, selectcolor=FIELD,
                           activebackground=BG, activeforeground=FG, anchor="w")
        w.pack(fill="x", padx=30)
        return w

    def entry(parent, var, width, size):
        w = tk.Entry(parent, textvariable=var, width=width, justify="center", font=("Segoe UI", size),
                     bg=FIELD, fg="white", insertbackground="white", relief="flat")
        w.pack(padx=30, pady=4, ipady=4)
        return w

    def button(parent, text, command):
        w = tk.Button(parent, text=text, command=command, font=("Segoe UI", 13, "bold"),
                      bg=GREEN, fg=BG, relief="flat", width=16, pady=6)
        w.pack(padx=30, pady=12)
        return w

    def stop_all():
        if state["host"]:
            state["host"].stop()
            state["host"] = None
        if state["listener"]:
            state["listener"].stop()
            state["listener"] = None
        code_text.set("--- ---")
        host_btn.config(text="START")
        listen_btn.config(text="CONNECT")

    def switch():
        stop_all()
        status.set("")
        host_frame.pack_forget()
        listen_frame.pack_forget()
        (host_frame if mode.get() == "host" else listen_frame).pack()

    def toggle_host():
        if state["host"]:
            stop_all()
            status.set("Stopped")
            return
        host = Host(on_status=latest.append)
        try:
            host.start()
        except OSError as e:
            messagebox.showerror("AirSound PC", f"Could not start (already running?)\n{e}")
            return
        state["host"] = host
        code_text.set(f"{host.code[:3]} {host.code[3:]}")
        host_btn.config(text="STOP")
        status.set("Waiting for Mobile / TV...")

    def toggle_listen():
        if state["listener"]:
            stop_all()
            status.set("Stopped")
            return
        code = entry_code.get().replace(" ", "")
        if len(code) != 6 or not code.isdigit():
            status.set("Enter the 6 digit code")
            return
        listener = Listener(on_status=latest.append)
        state["listener"] = listener
        listener.start(code, source.get(), entry_ip.get().strip())
        listen_btn.config(text="STOP")

    label(root, "AirSound", 22, GREEN)
    radio(root, "PC sound  →  hear on Mobile / TV", mode, "host", lambda: switch())
    radio(root, "Mobile / TV sound  →  hear on this PC", mode, "listen", lambda: switch())
    body = tk.Frame(root, bg=BG)
    body.pack()

    host_frame = tk.Frame(body, bg=BG)
    label(host_frame, "Enter this code in the Mobile / TV app")
    label(host_frame, textvariable=code_text, size=40, color=GREEN)
    label(host_frame, "PC IP (only if the code alone does not connect):", 9, DIM)
    label(host_frame, "\n".join(local_ips()) or "unknown", 12)
    host_btn = button(host_frame, "START", toggle_host)

    listen_frame = tk.Frame(body, bg=BG)
    label(listen_frame, "Hear sound from")
    radio(listen_frame, "Mobile", source, "PHONE")
    radio(listen_frame, "TV", source, "TV")
    label(listen_frame, "Code shown on that device")
    entry(listen_frame, entry_code, 10, 28)
    label(listen_frame, "Its IP (optional, if it is not found automatically)", 9, DIM)
    entry(listen_frame, entry_ip, 18, 12)
    listen_btn = button(listen_frame, "CONNECT", toggle_listen)

    label(root, textvariable=status, color=BLUE)
    host_frame.pack()

    def refresh():
        if latest:
            status.set(latest.pop())
        lst = state["listener"]
        if lst and not lst.running:
            state["listener"] = None
            listen_btn.config(text="CONNECT")
        root.after(200, refresh)

    def close():
        stop_all()
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", close)
    refresh()
    root.mainloop()


if __name__ == "__main__":
    main()
