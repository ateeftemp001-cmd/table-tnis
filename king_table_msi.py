import os
import sys
import time
import ctypes
import threading
from datetime import datetime
from collections import deque
import tkinter as tk
import cv2
import numpy as np
import mss
import win32gui
import win32api

# Enable Per-Monitor DPI awareness so 125%/150% Windows scaling never shifts mouse coordinates
try:
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
except Exception:
    try:
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass

PUL = ctypes.POINTER(ctypes.c_ulong)

class MouseInput(ctypes.Structure):
    _fields_ = [
        ("dx", ctypes.c_long),
        ("dy", ctypes.c_long),
        ("mouseData", ctypes.c_ulong),
        ("dwFlags", ctypes.c_ulong),
        ("time", ctypes.c_ulong),
        ("dwExtraInfo", PUL),
    ]

class InputI(ctypes.Union):
    _fields_ = [("mi", MouseInput)]

class Input(ctypes.Structure):
    _fields_ = [("type", ctypes.c_ulong), ("ii", InputI)]

MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_ABSOLUTE = 0x8000
VK_F8 = 0x77

def resource_path(rel_name):
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, rel_name)

def send_mouse(x, y, down=None):
    sw = win32api.GetSystemMetrics(0)
    sh = win32api.GetSystemMetrics(1)
    abs_x = int(max(0, min(65535, (x * 65535) / max(1, sw - 1))))
    abs_y = int(max(0, min(65535, (y * 65535) / max(1, sh - 1))))
    flags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE
    if down is True:
        flags |= MOUSEEVENTF_LEFTDOWN
    elif down is False:
        flags |= MOUSEEVENTF_LEFTUP
    extra = ctypes.c_ulong(0)
    ii_ = InputI()
    ii_.mi = MouseInput(abs_x, abs_y, 0, flags, 0, ctypes.pointer(extra))
    inp = Input(ctypes.c_ulong(0), ii_)
    ctypes.windll.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(inp))

def find_msi_game_rect():
    best_rect = None
    best_area = 0

    def enum_cb(hwnd, _):
        nonlocal best_rect, best_area
        if not win32gui.IsWindowVisible(hwnd):
            return
        title = win32gui.GetWindowText(hwnd).lower()
        cls = win32gui.GetClassName(hwnd).lower()
        if any(k in title for k in ("real use", "msi", "bluestacks")) or "bluestacks" in cls:
            left, top, right, bottom = win32gui.GetClientRect(hwnd)
            w, h = right - left, bottom - top
            if w >= 260 and h >= 420:
                sx, sy = win32gui.ClientToScreen(hwnd, (0, 0))
                # Trim MSI outer chrome if full window was returned (landscape-ish ratio)
                if w / float(h) > 0.62:
                    trim_r = int(w * 0.085)
                    trim_t = int(h * 0.035)
                    w -= trim_r
                    sy += trim_t
                    h -= trim_t
                area = w * h
                if area > best_area:
                    best_area = area
                    best_rect = {"left": sx, "top": sy, "width": w, "height": h}

    win32gui.EnumWindows(enum_cb, None)
    return best_rect

class KingOfTableMsiApp:
    def __init__(self):
        self.auto_mode = False
        self.show_preview = False
        self.recording = False
        self.running = True
        self.recalibrate_bat = False

        self.video_writer = None
        self.rec_path = ""
        self.rec_size = (0, 0)
        self.last_rec_t = 0.0

        self.status_str = "60fps | SEARCH MSI..."
        self.window_pos_set = False

        self.root = tk.Tk()
        self.root.title("King of Table MSI")
        self.root.overrideredirect(True)
        self.root.attributes("-topmost", True)
        self.root.configure(bg="#18181B")

        ico = resource_path("icon.ico")
        if os.path.exists(ico):
            try:
                self.root.iconbitmap(ico)
            except Exception:
                pass

        bar = tk.Frame(self.root, bg="#18181B", highlightbackground="#38BDF8", highlightthickness=2, padx=8, pady=5)
        bar.pack()

        self.lbl_status = tk.Label(bar, text=self.status_str, fg="#FFFFFF", bg="#18181B", font=("Segoe UI", 9, "bold"))
        self.lbl_status.pack(side=tk.LEFT, padx=(2, 8))

        self.btn_mode = tk.Button(
            bar, text="GUIDE [F8]", bg="#FBBF24", fg="#000000",
            font=("Segoe UI", 8, "bold"), relief=tk.FLAT, padx=8, pady=2, command=self.toggle_mode
        )
        self.btn_mode.pack(side=tk.LEFT, padx=3)

        self.btn_bat = tk.Button(
            bar, text="BAT", bg="#27272A", fg="#38BDF8",
            font=("Segoe UI", 8, "bold"), relief=tk.FLAT, padx=8, pady=2, command=self.trigger_bat_sync
        )
        self.btn_bat.pack(side=tk.LEFT, padx=3)

        self.btn_rec = tk.Button(
            bar, text="REC", bg="#3F3F46", fg="#FFFFFF",
            font=("Segoe UI", 8, "bold"), relief=tk.FLAT, padx=8, pady=2, command=self.toggle_recording
        )
        self.btn_rec.pack(side=tk.LEFT, padx=3)

        self.btn_view = tk.Button(
            bar, text="VIEW", bg="#27272A", fg="#A1A1AA",
            font=("Segoe UI", 8, "bold"), relief=tk.FLAT, padx=7, pady=2, command=self.toggle_preview
        )
        self.btn_view.pack(side=tk.LEFT, padx=3)

        btn_quit = tk.Button(
            bar, text="X", bg="#27272A", fg="#F87171",
            font=("Segoe UI", 8, "bold"), relief=tk.FLAT, padx=6, pady=2, command=self.quit_app
        )
        btn_quit.pack(side=tk.LEFT, padx=(3, 0))

        bar.bind("<Button-1>", self._start_drag)
        bar.bind("<B1-Motion>", self._on_drag)
        self.lbl_status.bind("<Button-1>", self._start_drag)
        self.lbl_status.bind("<B1-Motion>", self._on_drag)

        self.root.geometry("+40+40")
        threading.Thread(target=self.vision_loop, daemon=True).start()
        self.ui_tick()

    def _start_drag(self, event):
        self._drag_x = event.x
        self._drag_y = event.y

    def _on_drag(self, event):
        x = self.root.winfo_x() + (event.x - self._drag_x)
        y = self.root.winfo_y() + (event.y - self._drag_y)
        self.root.geometry(f"+{x}+{y}")

    def toggle_mode(self):
        self.auto_mode = not self.auto_mode
        if self.auto_mode:
            self.btn_mode.config(text="AUTO [F8]", bg="#4ADE80", fg="#000000")
        else:
            self.btn_mode.config(text="GUIDE [F8]", bg="#FBBF24", fg="#000000")

    def trigger_bat_sync(self):
        self.recalibrate_bat = True
        self.btn_bat.config(text="BAT OK", bg="#38BDF8", fg="#000000")
        self.root.after(1200, lambda: self.btn_bat.config(text="BAT", bg="#27272A", fg="#38BDF8"))

    def toggle_preview(self):
        self.show_preview = not self.show_preview
        if self.show_preview:
            self.btn_view.config(bg="#2563EB", fg="#FFFFFF")
        else:
            self.btn_view.config(bg="#27272A", fg="#A1A1AA")
            try:
                cv2.destroyAllWindows()
            except Exception:
                pass

    def toggle_recording(self):
        if self.recording:
            self.recording = False
            if self.video_writer is not None:
                self.video_writer.release()
                self.video_writer = None
            self.btn_rec.config(text="SAVED", bg="#16A34A")
            self.root.after(1800, lambda: self.btn_rec.config(text="REC", bg="#3F3F46"))
        else:
            out_dir = os.path.join(os.path.expanduser("~"), "Videos", "KingOfTableBot")
            os.makedirs(out_dir, exist_ok=True)
            stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
            self.rec_path = os.path.join(out_dir, f"KingOfTable_MSI_{stamp}.mp4")
            self.video_writer = None
            self.recording = True
            self.btn_rec.config(text="STOP", bg="#DC2626")

    def quit_app(self):
        self.running = False
        if self.video_writer is not None:
            self.video_writer.release()
        try:
            cv2.destroyAllWindows()
        except Exception:
            pass
        self.root.destroy()

    def ui_tick(self):
        if not self.running:
            return
        self.lbl_status.config(text=self.status_str)
        self.root.after(60, self.ui_tick)

    def detect_ball(self, frame, w, h, pred_x, pred_y, has_lock):
        y0, y1 = int(h * 0.22), int(h * 0.66)
        x0, x1 = int(w * 0.05), int(w * 0.95)
        roi = frame[y0:y1, x0:x1]

        b, g, r = cv2.split(roi)
        white_mask = (r > 205) & (g > 205) & (b > 200) & (r.astype(int) >= b.astype(int) - 18)
        orange_mask = (r > 215) & (g >= 130) & (g <= 225) & (b < 110)
        mask = (white_mask | orange_mask).astype(np.uint8) * 255

        net_local = int(h * 0.452) - y0
        band = max(4, int(h * 0.011))
        mask[max(0, net_local - band):min(mask.shape[0], net_local + band), :] = 0

        num_labels, _, stats, centroids = cv2.connectedComponentsWithStats(mask)
        best_pt = None
        best_score = -1e9

        for i in range(1, num_labels):
            area = stats[i, cv2.CC_STAT_AREA]
            bw = stats[i, cv2.CC_STAT_WIDTH]
            bh = stats[i, cv2.CC_STAT_HEIGHT]
            if area < 6 or area > 1200 or bw > int(w * 0.07) or bh > int(h * 0.07):
                continue
            aspect = bw / max(1, bh)
            if not (0.50 <= aspect <= 2.0):
                continue
            fill = area / max(1, bw * bh)
            if fill < 0.42:
                continue

            cx = float(centroids[i][0]) + x0
            cy = float(centroids[i][1]) + y0
            dist_pen = 0.0
            if has_lock:
                dist = np.hypot(cx - pred_x, cy - pred_y)
                if dist > w * 0.24:
                    continue
                dist_pen = dist * 0.05

            score = fill * 25.0 + min(area, 80) - dist_pen
            if score > best_score:
                best_score = score
                best_pt = (cx, cy)

        return best_pt

    def detect_player_x(self, frame, w, h, fallback_x):
        y0, y1 = int(h * 0.45), int(h * 0.70)
        x0, x1 = int(w * 0.03), int(w * 0.97)
        roi = frame[y0:y1, x0:x1]
        b, g, r = cv2.split(roi)
        red_bat = (r > 165) & (r.astype(int) > g.astype(int) + 55) & (r.astype(int) > b.astype(int) + 65)
        gold_bat = (r > 195) & (g >= 115) & (g <= 210) & (b < 85)
        ys, xs = np.where(red_bat | gold_bat)
        if len(xs) >= 15:
            return float(np.mean(xs)) + x0
        return fallback_x

    def detect_rival_x(self, frame, w, h, fallback_x):
        y0, y1 = int(h * 0.22), int(h * 0.32)
        x0, x1 = int(w * 0.18), int(w * 0.82)
        roi = frame[y0:y1, x0:x1]
        b, g, r = cv2.split(roi)

        not_bg = ~((r < 70) & (g < 85) & (b < 105))
        warm = (r > 155) & (b < 135)
        purple = (r > 115) & (b > 130) & (g < 115)
        cyan = (b > 140) & (g > 115) & (r < 130)
        green = (g > 135) & (r < 130) & (b < 135)
        ys, xs = np.where(not_bg & (warm | purple | cyan | green))
        if len(xs) >= 12:
            return float(np.mean(xs)) + x0
        return fallback_x

    def vision_loop(self):
        f8_was_down = False
        mouse_holding = False
        virtual_x = -1.0
        last_flick_t = 0.0

        history = deque(maxlen=6)
        locked_ball = None
        last_ball_t = 0.0
        vx, vy = 0.0, 0.0
        missed = 0
        smooth_ix = -1.0
        last_rival_x = -1.0
        last_player_x = -1.0
        was_incoming = False

        with mss.mss() as sct:
            fps_t0 = time.time()
            frames = 0
            fps = 60

            while self.running:
                f8_down = (win32api.GetAsyncKeyState(VK_F8) & 0x8000) != 0
                if f8_down and not f8_was_down:
                    self.root.after(0, self.toggle_mode)
                f8_was_down = f8_down

                if not self.auto_mode and mouse_holding:
                    send_mouse(virtual_x, 0, down=False)
                    mouse_holding = False

                rect = find_msi_game_rect()
                if not rect:
                    self.status_str = "WAITING FOR MSI..."
                    time.sleep(0.2)
                    continue

                if not self.window_pos_set:
                    self.window_pos_set = True
                    wx, wy = rect["left"] + 12, rect["top"] + 12
                    self.root.after(0, lambda: self.root.geometry(f"+{wx}+{wy}"))

                raw = np.array(sct.grab(rect))
                frame = cv2.cvtColor(raw, cv2.COLOR_BGRA2BGR)
                h, w = frame.shape[:2]
                now = time.time()

                frames += 1
                if now - fps_t0 >= 1.0:
                    fps = frames
                    frames = 0
                    fps_t0 = now

                if self.recalibrate_bat:
                    self.recalibrate_bat = False
                    last_player_x = -1.0
                    virtual_x = -1.0
                    if mouse_holding:
                        send_mouse(rect["left"] + w * 0.5, rect["top"] + h * 0.72, down=False)
                        mouse_holding = False

                last_player_x = self.detect_player_x(frame, w, h, last_player_x)
                dt_pred = min(0.08, max(0.008, now - last_ball_t))
                pred_bx = (locked_ball[0] + vx * dt_pred) if locked_ball else w * 0.5
                pred_by = (locked_ball[1] + vy * dt_pred) if locked_ball else h * 0.4

                ball = self.detect_ball(frame, w, h, pred_bx, pred_by, locked_ball is not None and missed <= 2)

                if ball is None:
                    missed += 1
                    if missed > 3:
                        locked_ball = None
                        history.clear()
                        smooth_ix = -1.0
                        was_incoming = False
                        bat_tag = "BAT OK" if last_player_x > 0 else "SCAN"
                        self.status_str = f"{fps}fps | {bat_tag}"

                        if mouse_holding:
                            send_mouse(rect["left"] + w * 0.5, rect["top"] + h * 0.72, down=False)
                            mouse_holding = False

                        px, py = int(w * 0.80), int(h * 0.835)
                        if self.auto_mode and np.all(frame[py, px] > 220):
                            send_mouse(rect["left"] + px, rect["top"] + py, down=True)
                            time.sleep(0.03)
                            send_mouse(rect["left"] + px, rect["top"] + py, down=False)
                            time.sleep(0.4)
                else:
                    missed = 0
                    bx, by = ball
                    if locked_ball is not None and now > last_ball_t:
                        dt = max(0.008, now - last_ball_t)
                        vx = (bx - locked_ball[0]) / dt
                        vy = (by - locked_ball[1]) / dt
                    locked_ball = (bx, by)
                    last_ball_t = now

                    if last_rival_x < 0:
                        last_rival_x = w * 0.5
                    last_rival_x = self.detect_rival_x(frame, w, h, last_rival_x)

                    if len(history) >= 2:
                        prev_dy = history[-1][2] - history[-2][2]
                        curr_dy = by - history[-1][2]
                        if (prev_dy < -3 and curr_dy > 3) or (prev_dy > 3 and curr_dy < -3):
                            history.clear()
                            if curr_dy > 3:
                                last_rival_x = bx

                    history.append((now, bx, by))

                    slope_dx_dy = 0.0
                    curve_offset = 0.0
                    is_incoming = False
                    speed_y = 0.0

                    if len(history) >= 2:
                        newest = history[-1]
                        start = history[-3] if len(history) >= 3 else history[0]
                        r_dy = newest[2] - start[2]
                        r_dx = newest[1] - start[1]
                        dt_s = max(0.016, newest[0] - start[0])
                        is_incoming = r_dy > 6.0
                        speed_y = r_dy / dt_s
                        if abs(r_dy) > 5.0:
                            slope_dx_dy = np.clip(r_dx / r_dy, -1.85, 1.85)

                        if len(history) >= 4:
                            oldest = history[0]
                            mid = history[len(history) // 2]
                            s1 = (mid[1] - oldest[1]) / max(5.0, mid[2] - oldest[2])
                            s2 = (newest[1] - mid[1]) / max(5.0, newest[2] - mid[2])
                            curve_offset = np.clip((s2 - s1) * (h * 0.11), -w * 0.09, w * 0.09)

                    is_fast_serve = is_incoming and by < h * 0.42 and speed_y > h * 0.65
                    base_y = h * (0.548 if (is_incoming and not is_fast_serve and speed_y < h * 0.35) else 0.608)
                    far_y = h * 0.345
                    min_x, max_x = w * 0.055, w * 0.945

                    aim_left = last_rival_x >= w * 0.49
                    corner_x = w * (0.27 if aim_left else 0.73)
                    slice_shift = w * (0.032 if aim_left else -0.032)

                    if is_incoming and by < base_y:
                        rem_dy = max(0.0, base_y - by)
                        land_x = bx + slope_dx_dy * rem_dy + curve_offset
                        raw_tx = np.clip(land_x + slice_shift, min_x, max_x)
                    else:
                        ready_x = w * 0.50 + (w * 0.50 - last_rival_x) * 0.25
                        raw_tx = np.clip(bx * 0.42 + ready_x * 0.58, min_x, max_x)

                    alpha = 1.0 if (smooth_ix < 0 or (is_incoming and not was_incoming)) else (0.80 if is_fast_serve else 0.55)
                    smooth_ix = raw_tx if alpha >= 1.0 else smooth_ix + (raw_tx - smooth_ix) * alpha
                    was_incoming = is_incoming

                    tag = "SRV" if is_fast_serve else ("IN" if is_incoming else "WAIT")
                    side = "L" if aim_left else "R"
                    self.status_str = f"{fps}fps | {tag}->{side}"

                    # Burn guide lines onto frame (for preview & MP4 recording)
                    cv2.line(frame, (int(smooth_ix), int(base_y)), (int(corner_x), int(far_y)), (74, 222, 128), 2)
                    cv2.circle(frame, (int(corner_x), int(far_y)), int(w * 0.04), (74, 222, 128), 2)
                    cv2.line(frame, (int(bx), int(by)), (int(smooth_ix), int(base_y)), (248, 189, 56), 2)
                    cv2.circle(frame, (int(bx), int(by)), 12, (248, 189, 56), 2)
                    cv2.circle(frame, (int(smooth_ix), int(base_y)), int(w * 0.065), (248, 189, 56), 2)

                    if self.auto_mode:
                        drag_y = rect["top"] + h * 0.72
                        target_screen_x = rect["left"] + np.clip(smooth_ix, min_x, max_x)
                        if last_player_x > 0:
                            real_screen_x = rect["left"] + last_player_x
                            if virtual_x < 0 or abs(virtual_x - real_screen_x) > w * 0.14:
                                virtual_x = real_screen_x
                        elif virtual_x < 0:
                            virtual_x = target_screen_x

                        dist_y = base_y - by
                        if is_incoming and (-25 <= dist_y <= h * 0.095) and (now - last_flick_t >= 0.21):
                            last_flick_t = now
                            flick_dir = -1.0 if corner_x < smooth_ix else 1.0
                            flick_x = np.clip(target_screen_x + flick_dir * (w * 0.095), rect["left"] + min_x, rect["left"] + max_x)
                            if not mouse_holding:
                                send_mouse(virtual_x, drag_y, down=True)
                            send_mouse(flick_x, drag_y - h * 0.045)
                            send_mouse(flick_x, drag_y - h * 0.045, down=False)
                            mouse_holding = False
                            virtual_x = flick_x
                        else:
                            if not mouse_holding:
                                send_mouse(target_screen_x, drag_y, down=True)
                                mouse_holding = True
                            else:
                                send_mouse(target_screen_x, drag_y)
                            virtual_x = target_screen_x

                if self.recording and (now - self.last_rec_t >= 0.032):
                    self.last_rec_t = now
                    if self.video_writer is None:
                        self.rec_size = (w, h)
                        fourcc = cv2.VideoWriter_fourcc(*"mp4v")
                        self.video_writer = cv2.VideoWriter(self.rec_path, fourcc, 30.0, self.rec_size)
                    rec_frame = cv2.resize(frame, self.rec_size) if (w, h) != self.rec_size else frame
                    self.video_writer.write(rec_frame)

                if self.show_preview:
                    cv2.imshow("KingOfTable MSI Guide", frame)
                    if cv2.waitKey(1) & 0xFF == ord("q"):
                        self.root.after(0, self.toggle_preview)

        if mouse_holding:
            send_mouse(virtual_x, 0, down=False)

    def run(self):
        self.root.mainloop()

if __name__ == "__main__":
    KingOfTableMsiApp().run()
