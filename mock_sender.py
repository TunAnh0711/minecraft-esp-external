#!/usr/bin/env python3
"""Mock 60Hz UDP ESP v2.2 sender (3D wireframe boxes, nametags + held items, waypoints, trajectories) for testing ExternalEspOverlay."""
import argparse, ctypes, ctypes.wintypes as wt, json, math, os, socket, sys, time


def find_pid_by_title(substr: str) -> int:
    user32 = ctypes.windll.user32
    found = [0]
    needle = substr.lower()

    @ctypes.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)
    def enum_cb(hwnd, _):
        if not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        if needle in buf.value.lower():
            pid = wt.DWORD()
            user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            found[0] = pid.value
            return False
        return True

    user32.EnumWindows(enum_cb, 0)
    return found[0]


def project_box_3d(cx: float, cy: float, cz: float, hx: float, hy: float, hz: float, yaw: float, pitch: float = 0.22):
    """Project an axis-aligned 3D box rotated by yaw/pitch into normalized [0..1] screen coords + 2D bounds."""
    cyw, syw = math.cos(yaw), math.sin(yaw)
    cpt, spt = math.cos(pitch), math.sin(pitch)
    focal_x, focal_y = 0.95, 1.35
    corners = []
    xs, ys = [], []
    for i in range(8):
        lx = -hx if (i & 1) == 0 else hx
        ly = -hy if (i & 2) == 0 else hy
        lz = -hz if (i & 4) == 0 else hz
        # Rotate around Y (yaw), then X (pitch)
        rx = lx * cyw - lz * syw
        rz = lx * syw + lz * cyw
        ry = ly * cpt - rz * spt
        rz = ly * spt + rz * cpt
        wx, wy, wz = cx + rx, cy + ry, max(0.5, cz + rz)
        sx = 0.5 + (wx / wz) * focal_x
        sy = 0.5 - (wy / wz) * focal_y
        corners.extend((round(sx, 4), round(sy, 4)))
        xs.append(sx)
        ys.append(sy)
    x0, y0 = max(0.0, min(xs)), max(0.0, min(ys))
    x1, y1 = min(1.0, max(xs)), min(1.0, max(ys))
    return round(x0, 4), round(y0, 4), round(max(0.01, x1 - x0), 4), round(max(0.01, y1 - y0), 4), corners


def make_box_item(cx, cy, cz, hx, hy, hz, yaw, color, label, kind, dist, hp=None, mhp=None, it=None):
    x, y, w, h, p = project_box_3d(cx, cy, cz, hx, hy, hz, yaw)
    item = {"x": x, "y": y, "w": w, "h": h, "c": color, "l": label, "k": kind, "d": dist, "p": p}
    if hp is not None and mhp is not None:
        item["hp"] = hp
        item["mhp"] = mhp
    if it:
        item["it"] = it
    return item


def make_pearl_trail(t: float) -> dict:
    """Animated parabolic Ender Pearl trajectory arc with moving impact point."""
    end_x = 0.62 + 0.16 * math.sin(t * 0.9)
    end_y = 0.42 + 0.08 * math.cos(t * 1.1)
    start_x, start_y = 0.50, 0.86
    arc_lift = 0.26 + 0.04 * math.sin(t * 1.5)
    pts = []
    steps = 18
    for i in range(steps + 1):
        u = i / steps
        px = start_x + (end_x - start_x) * u
        py = start_y + (end_y - start_y) * u - 4.0 * arc_lift * u * (1.0 - u)
        pts.extend((round(px, 4), round(py, 4)))
    return {
        "c": "#00FFFF",
        "pts": pts,
        "hit": [round(end_x, 4), round(end_y, 4)],
        "hl": "Pearl 24m",
    }


_FRAME_SEQ = 0


def make_payload(pid: int, t: float) -> bytes:
    global _FRAME_SEQ
    _FRAME_SEQ += 1
    items = [
        make_box_item(
            cx=0.35 * math.sin(t * 0.8), cy=0.10, cz=5.2,
            hx=0.35, hy=0.90, hz=0.35, yaw=t * 1.1,
            color="#00FF88", label="Steve", kind="player", dist=12, hp=16.5, mhp=20.0,
            it="Mace | Totem",
        ),
        make_box_item(
            cx=1.20 + 0.15 * math.sin(t * 0.4), cy=0.55, cz=7.4,
            hx=0.30, hy=0.90, hz=0.30, yaw=t * 0.35,
            color="#FF66FF", label="Scene 1 Cue", kind="waypoint", dist=38,
        ),
        make_box_item(
            cx=-1.75 + 0.30 * math.cos(t * 1.0), cy=-0.05, cz=5.6,
            hx=0.35, hy=0.90, hz=0.35, yaw=-t * 0.9,
            color="#FF4444", label="Zombie", kind="hostile", dist=9, hp=12.0, mhp=20.0,
        ),
        make_box_item(
            cx=1.65, cy=-0.35, cz=5.4,
            hx=0.45, hy=0.45, hz=0.45, yaw=t * 0.7,
            color="#FFAA00", label="Chest", kind="storage", dist=6,
        ),
        make_box_item(
            cx=-0.95, cy=-0.65, cz=6.2,
            hx=0.48, hy=0.48, hz=0.48, yaw=t * 0.6 + 0.5,
            color="#00EEFF", label="Diamond Ore", kind="block", dist=18,
        ),
        make_box_item(
            cx=-0.15 + 0.10 * math.sin(t * 2.0), cy=-0.78 + 0.06 * math.sin(t * 3.2), cz=4.8,
            hx=0.20, hy=0.20, hz=0.20, yaw=t * 1.8,
            color="#FFD700", label="Golden Apple x12", kind="item", dist=7,
        ),
        make_box_item(
            cx=0.45, cy=-1.18, cz=6.0,
            hx=0.50, hy=0.22, hz=0.50, yaw=t * 0.5 + 1.2,
            color="#FF5500", label="Lava", kind="lava", dist=11,
        ),
    ]
    payload = {
        "pid": pid,
        "ts": int(time.time() * 1000),
        "v": 2,
        "seq": _FRAME_SEQ,
        "items": items,
        "trails": [make_pearl_trail(t)],
    }
    return json.dumps(payload, separators=(",", ":")).encode("utf-8")


def main() -> int:
    ap = argparse.ArgumentParser(description="Mock 60Hz UDP ESP v2.2 sender")
    ap.add_argument("--port", type=int, default=42069)
    group = ap.add_mutually_exclusive_group(required=True)
    group.add_argument("--pid", type=int, help="Target process PID")
    group.add_argument("--title", type=str, help="Find visible window PID by title substring")
    group.add_argument("--demo", action="store_true", help="Spawn a local tkinter target window")
    args = ap.parse_args()

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    addr = ("127.0.0.1", args.port)
    t0 = time.perf_counter()

    if args.demo:
        import tkinter as tk
        root = tk.Tk()
        root.title("ESP Mock Target (Focus me!)")
        root.geometry("900x560")
        root.configure(bg="#1e1e2e")
        tk.Label(
            root,
            text="Focus this window to see Stream-Proof ESP v2.2 (3D Boxes + Held Items + Waypoints + Tracers)\nF8: Toggle ESP   |   F9: Toggle Stream-Proof Director Menu",
            fg="#cdd6f4", bg="#1e1e2e", font=("Segoe UI", 12),
        ).pack(expand=True)
        pid = os.getpid()
        print(f"[MOCK] Demo window PID={pid} -> udp://127.0.0.1:{args.port}")

        def tick():
            sock.sendto(make_payload(pid, time.perf_counter() - t0), addr)
            root.after(16, tick)

        root.after(16, tick)
        root.mainloop()
        return 0

    pid = args.pid if args.pid else find_pid_by_title(args.title)
    if not pid:
        print(f"[ERROR] No visible window found matching title: {args.title}", file=sys.stderr)
        return 1

    print(f"[MOCK] Streaming 60Hz ESP v2 for PID={pid} -> udp://127.0.0.1:{args.port} (Ctrl+C to stop)")
    try:
        while True:
            sock.sendto(make_payload(pid, time.perf_counter() - t0), addr)
            time.sleep(1.0 / 60.0)
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
