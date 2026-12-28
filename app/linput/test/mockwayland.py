"""A Wayland compositor that offers a program without focus nothing, like GNOME's. For portal.sh.

    mockwayland.py SOCKET
"""
import socket, struct, sys, threading


def text(s): b = s.encode() + b"\0"; return struct.pack("<I", len(b)) + b + b"\0" * (-len(b) % 4)
def message(obj, op, body): return struct.pack("<II", obj, (8 + len(body)) << 16 | op) + body


def serve(c):
    data = b""
    while part := c.recv(4096):
        data += part
        while len(data) >= 8 and len(data) >= (size := struct.unpack_from("<I", data, 4)[0] >> 16):
            obj, head = struct.unpack_from("<II", data)
            body, data = data[8:size], data[size:]
            if obj != 1: continue
            new, = struct.unpack("<I", body)
            if head & 0xFFFF == 1:  # wl_display.get_registry
                for i, name in enumerate(["wl_compositor", "wl_seat", "xdg_wm_base"], 1):
                    c.sendall(message(new, 0, struct.pack("<I", i) + text(name) + struct.pack("<I", 1)))
            else: c.sendall(message(new, 0, struct.pack("<I", 1)))  # wl_display.sync


s = socket.socket(socket.AF_UNIX)
s.bind(sys.argv[1])
s.listen()
while True: threading.Thread(target=serve, args=(s.accept()[0],), daemon=True).start()
