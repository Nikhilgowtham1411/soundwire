"""SoundWire PC: streams PC audio to the phone, or plays phone audio on the PC."""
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


class Server:
    def __init__(self, on_status=print):
        self.code = f"{random.SystemRandom().randrange(1_000_000):06d}"
        self.on_status = on_status
        self.fails = collections.defaultdict(list)

    def start(self):
        self.tcp = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.tcp.bind(("0.0.0.0", STREAM_PORT))
        self.tcp.listen(4)
        self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.udp.bind(("0.0.0.0", DISCOVERY_PORT))
        threading.Thread(target=self._discovery, daemon=True).start()
        threading.Thread(target=self._accept, daemon=True).start()

    def _discovery(self):
        while True:
            try:
                data, addr = self.udp.recvfrom(64)
                if data == b"SWFIND":
                    self.udp.sendto(b"SWHERE", addr)
            except OSError:
                time.sleep(0.5)

    def _accept(self):
        while True:
            conn, addr = self.tcp.accept()
            threading.Thread(target=self._client, args=(conn, addr[0]), daemon=True).start()

    def _client(self, conn, ip):
        try:
            conn.settimeout(10)
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            # hello: SW1 <code> <PLAY|SEND> <rate> <channels>
            parts = read_line(conn).split()
            if len(parts) != 5 or parts[0] != "SW1":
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
            mode, rate, channels = parts[2], int(parts[3]), int(parts[4])
            if mode == "PLAY":
                self._pc_to_phone(conn, ip)
            elif mode == "SEND" and 8000 <= rate <= 96000 and channels in (1, 2):
                self._phone_to_pc(conn, ip, rate, channels)
        except Exception as e:
            self.on_status(f"Error: {e}")
            try:
                conn.sendall(f"ERR {e}\n".encode())
            except OSError:
                pass
        finally:
            conn.close()

    def _pc_to_phone(self, conn, ip):
        pa = pyaudio.PyAudio()
        stream = None
        try:
            dev = loopback_device(pa)
            rate = int(dev["defaultSampleRate"])
            src_ch = int(dev["maxInputChannels"])
            out_ch = min(src_ch, 2)
            chunks = collections.deque(maxlen=20)  # drop old audio if Wi-Fi lags

            def capture(data, frames, info, status):
                chunks.append(data)
                return (None, pyaudio.paContinue)

            stream = pa.open(format=pyaudio.paInt16, channels=src_ch, rate=rate,
                             frames_per_buffer=rate // 100, input=True,
                             input_device_index=dev["index"], stream_callback=capture)
            conn.sendall(f"OK {rate} {out_ch}\n".encode())
            self.on_status(f"PC sound -> phone ({ip})")
            silence = bytes(rate // 100 * out_ch * 2)
            last = time.time()
            while True:
                if chunks:
                    conn.sendall(downmix(chunks.popleft(), src_ch))
                    last = time.time()
                    continue
                # phone never sends in this mode, so readable means it left
                if select.select([conn], [], [], 0.005)[0] and not conn.recv(64):
                    break
                if time.time() - last > 0.5:  # Windows sends nothing when silent
                    conn.sendall(silence)
                    last = time.time()
        except OSError:
            pass
        finally:
            if stream:
                stream.stop_stream()
                stream.close()
            pa.terminate()
            self.on_status("Disconnected. Waiting for phone...")

    def _phone_to_pc(self, conn, ip, rate, channels):
        pa = pyaudio.PyAudio()
        stream = None
        done = threading.Event()
        try:
            frames = rate // 100
            size = frames * channels * 2
            stream = pa.open(format=pyaudio.paInt16, channels=channels, rate=rate,
                             frames_per_buffer=frames, output=True)
            conn.sendall(f"OK {rate} {channels}\n".encode())
            self.on_status(f"Phone sound -> PC ({ip})")
            chunks = collections.deque(maxlen=20)

            def play():
                while not done.is_set():
                    if chunks:
                        stream.write(chunks.popleft())
                    else:
                        time.sleep(0.003)

            player = threading.Thread(target=play, daemon=True)
            player.start()
            conn.settimeout(15)
            try:
                buf = b""
                while True:
                    data = conn.recv(4096)
                    if not data:
                        break
                    buf += data
                    while len(buf) >= size:
                        chunks.append(buf[:size])
                        buf = buf[size:]
            except OSError:
                pass
            finally:
                done.set()
                player.join(2)
        finally:
            if stream:
                stream.stop_stream()
                stream.close()
            pa.terminate()
            self.on_status("Disconnected. Waiting for phone...")


def read_line(conn):
    line = b""
    while not line.endswith(b"\n") and len(line) < 200:
        c = conn.recv(1)
        if not c:
            break
        line += c
    return line.decode("utf-8", "replace").strip()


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


def local_ips():
    ips = set()
    try:
        ips.update(socket.gethostbyname_ex(socket.gethostname())[2])
    except OSError:
        pass
    return sorted(i for i in ips if not i.startswith("127.")) or ["unknown"]


def main():
    if "--selftest" in sys.argv:
        pyaudio.PyAudio().terminate()
        return
    import tkinter as tk
    from tkinter import messagebox

    root = tk.Tk()
    root.title("SoundWire PC")
    root.configure(bg="#101418")
    root.resizable(False, False)
    status = tk.StringVar(value="Waiting for phone...")
    latest = collections.deque(maxlen=1)  # tkinter is updated only from its own thread
    server = Server(on_status=latest.append)
    try:
        server.start()
    except OSError as e:
        root.withdraw()
        messagebox.showerror("SoundWire PC", f"Could not start (already running?)\n{e}")
        return

    def label(text=None, size=11, color="#c9d1d9", **kw):
        tk.Label(root, text=text, font=("Segoe UI", size), fg=color, bg="#101418",
                 **kw).pack(padx=40, pady=4)

    label("Enter this code in the phone app")
    label(f"{server.code[:3]} {server.code[3:]}", 40, "#4ade80")
    label("PC IP (only if the code alone does not connect):", 9, "#8b949e")
    label("\n".join(local_ips()), 12)
    label(textvariable=status, color="#60a5fa")

    def refresh():
        if latest:
            status.set(latest.pop())
        root.after(200, refresh)

    refresh()
    root.mainloop()


if __name__ == "__main__":
    main()
