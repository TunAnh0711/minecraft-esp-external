<div align="center">

# External Stream-Proof ESP for Minecraft

**Overlay ESP chạy độc lập ngoài tiến trình Minecraft — hoàn toàn vô hình trước OBS & Stream**

[![Minecraft 26.3](https://img.shields.io/badge/Minecraft-26.3%20%7C%201.21.11-52A535?style=for-the-badge&logo=minecraft&logoColor=white)](https://fabricmc.net/)
[![Fabric Mod](https://img.shields.io/badge/Loader-Fabric-DBD0B4?style=for-the-badge)](https://fabricmc.net/)
[![.NET 10 Windows](https://img.shields.io/badge/Overlay-.NET%2010%20Win32-512BD4?style=for-the-badge&logo=dotnet&logoColor=white)](https://dotnet.microsoft.com/)
[![Stream Proof](https://img.shields.io/badge/OBS-WDA__EXCLUDEFROMCAPTURE-00C853?style=for-the-badge)](#chống-lộ-stream-fail-closed)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=for-the-badge)](LICENSE)

*Dành cho quay phim machinima, dựng kịch bản, điều phối góc máy và chơi game mà không bao giờ lộ overlay lên livestream hay bản ghi OBS.*

</div>

---

## Tổng quan kiến trúc

Thay vì vẽ trực tiếp lên khung hình OpenGL/Vulkan của Minecraft (dễ bị OBS Game Capture quay dính), hệ thống tách làm 2 tiến trình nhẹ giao tiếp qua UDP nội bộ:

```
┌─────────────────────────────────┐    UDP 127.0.0.1:42069 (≤240Hz)    ┌──────────────────────────────────────┐
│   Minecraft + Fabric Bridge     │ ─────────────────────────────────► │   ExternalEspOverlay.exe (.NET 10)   │
│  • Chiếu 3D→2D & cắt cận cảnh   │   JSON v2 (≤60KB, seq, priority)   │  • Vẽ tức thì qua WM_ESP_FRAME (<1ms)│
│  • Quét chunk tăng dần (6/frame)│                                    │  • Win32 WDA_EXCLUDEFROMCAPTURE      │
│  • AutoSwap (ưu tiên Rìu)       │ ◄───────────────────────────────── │  • Director Menu (F9) song ngữ VI/EN │
│  • AutoShield & Hitbox Expand   │   ~/.external-esp-config.json      │  • Ẩn hoàn toàn khỏi OBS & Capture   │
└─────────────────────────────────┘    (atomic write / async poll)     └──────────────────────────────────────┘
```

- **Không inject DLL, không đọc/ghi bộ nhớ ngoài tiến trình.**
- **Fail-closed chống lộ stream:** Cả cửa sổ Overlay lẫn **Director Menu (`F9`)** đều áp dụng `SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE)` và kiểm tra ngược lại bằng `GetWindowDisplayAffinity` mỗi tick — nếu DWM/driver làm mất cờ bảo vệ mà không khôi phục được, ứng dụng sẽ tự ẩn và thoát ngay lập tức.

---

## Tính năng nổi bật (v2.3)

### Hiển thị & Độ mượt (Overlay + Bridge 26.3)
| Nhóm | Tính năng |
|---|---|
| **Hiệu năng & Độ mượt** | Gửi dữ liệu tới **240 FPS**, overlay vẽ tức thì khi nhận gói UDP (`WM_ESP_FRAME`, độ trễ `< 1ms`), parse JSON không cấp phát (`Utf8JsonReader`), tự reset `seq` khi restart Minecraft, vẽ theo chiều sâu (xa → gần), chống chồng chữ nhãn và tự scale font theo DPI màn hình. |
| **Khung 3D chuẩn & Iris** | Vẽ khung hộp 3D đúng phối cảnh 8 góc / 12 cạnh, tự cắt cạnh sát mặt phẳng gần (`near-plane clipping`) và tự bù rung `bobView`/`bobHurt` khi bật shader Iris trên MC 26.3. |
| **Status HUD ẩn stream** | Thanh trạng thái gọn ở góc trên bên trái hiện FPS thực tế, số đối tượng, trạng thái `HB+`, `AS`, `SHD` — nằm trong lớp `WDA_EXCLUDEFROMCAPTURE` (vô hình với OBS). |
| **Player Nametags & Held Item** | Huy hiệu tối hiển thị tên, khoảng cách `[m]`, thanh máu đổi màu + Absorption vàng, vật phẩm tay chính / tay phụ (vd: `Mace \| Totem`), và ký hiệu `[S]` + đổi màu cyan khi người chơi đang lén (sneak). |
| **Hostile Mini HP Bar** | Hiển thị mini thanh máu ngay trên đầu quái thù địch khi bật Nametags. |
| **Tracers (Snaplines)** | Vẽ đường dẫn tới **Players**, **Waypoints** và **Storage** với 2 tùy chọn điểm gốc: **Đáy màn hình (`bottom`)** hoặc **Tâm ngắm (`center`)**. |
| **Director Waypoints / Cues** | Đánh dấu điểm hẹn / góc quay kịch bản xa tới `10.000m` với khung 3D và huy hiệu `◆ Tên [m]`. Hỗ trợ cú pháp `Scene1:100,64,-200;BossGate:0,70,0:#FF55FF`. |

### Quét Thực thể, Khối & Quỹ đạo
| Nhóm | Tính năng |
|---|---|
| **Entity ESP & Khoảng cách** | Bật/tắt riêng **Players**, **Hostiles**, **Passives**, **Items** (hiện số lượng stack như `Golden Apple x12`), lọc từ khóa tên/ID và chỉnh **Khoảng cách ESP tối đa** (`16..512` block). |
| **Block ESP (12 nhóm quặng)** | Quét tăng dần theo từng chunk (tối đa **6 chunk/frame**, ưu tiên gần người chơi) giúp bán kính `16..96` block mượt không khựng FPS. Tick nhanh 12 nhóm (Diamond, Debris, Emerald, Gold, Iron, Copper, Lapis, Redstone, Coal, Quartz, Spawner/Trial Spawner, Amethyst) hoặc nhập thêm ID tùy ý; có nút ẩn/hiện tên block. |
| **Lava ESP & Storage ESP** | Lọc bỏ dung nham bị bao kín cả 6 mặt, dựng khung đúng mực chất lỏng. Storage ESP gộp 2 nửa rương thành một khung `Double Chest` / `Double Trapped Chest` duy nhất (hỗ trợ Chest, Barrel, Shulker, Ender Chest, Hopper, Furnace, Crafter, Brewing Stand...). |
| **Dự đoán quỹ đạo (Trajectories)** | Mô phỏng vật lý (cản không khí, cản nước, va chạm block/entity) cho **Bow**, **Crossbow** (gồm **Multishot** 3 tia `-10° / 0° / +10°`), **Ender Pearl**, **Wind Charge**, **Splash/Lingering Potion** (đúng góc nâng `-20°`), **XP Bottle**, **Trident**, **Snowball**, **Egg** và các vật thể đang bay. |

### Hỗ trợ Chiến đấu & Tiện ích (Client-side)
| Nhóm | Tính năng |
|---|---|
| **AutoSwap Tool + Ưu tiên Rìu** | Tự chọn công cụ đào tối ưu (tính cả tốc độ phù phép **Efficiency** $\text{eff}^2 + 1$ và ưu tiên **Fortune / Silk Touch**), tránh dùng kiếm phá lá/cỏ, bảo vệ công cụ còn `≤ 1` độ bền và tự trả về slot cũ sau khi đào. Khi **tấn công mục tiêu**, tự chuyển sang vũ khí tốt nhất trên hotbar với **ưu tiên Rìu cao hơn Kiếm** và giữ nguyên rìu để tiếp tục giao tranh. |
| **Auto Shield (Tự động giơ khiên)** | Tự nhận diện đạn/tên bay tới, Creeper sắp nổ, quái áp sát hoặc người chơi đang vung vũ khí gần; tự giơ khiên từ tay phụ hoặc **tự đổi sang slot khiên trên hotbar chính**, chặn xong sẽ hạ khiên và **trả về đúng slot cũ** (ví dụ đang cầm đuốc). Có mục bật/tắt riêng trong Menu F9. |
| **Hitbox Expand (26.3 gồm Giáo)** | Nới vùng hit-test client-side trên raycast ngắm bắn (`LocalPlayer#raycastHitResult`), `AttackRange`, vũ khí đâm xuyên / giáo 26.3 (`ProjectileUtil`) và hiển thị khung `F3+B` (`0.00..1.00`, tùy chọn `Chỉ người chơi`). Cô lập hoàn toàn khỏi ESP và quỹ đạo đạn. |

---

## Phím tắt & Cấu hình

| Phím tắt | Chức năng |
|---|---|
| **`F8`** | Bật / tắt ESP tức thì (tự lưu cấu hình và đồng bộ giữa Overlay, Menu & Mod). |
| **`F9`** | Mở / ẩn **Director Menu** (chuyển nhanh **Tiếng Việt `VI` / English `EN`**, ẩn khỏi OBS). |
| **`Ctrl + C`** | Thoát tiến trình overlay từ terminal. |

- **Tệp cấu hình dùng chung (26 khóa JSON):** `~/.external-esp-config.json` (`%USERPROFILE%\.external-esp-config.json`).
  - Đổi đường dẫn tùy ý: `--config <path>` (overlay) và `-DexternalEsp.config=<path>` (JVM Minecraft).
  - Đổi cổng UDP: `--port <N>` (overlay) và `-DexternalEsp.port=<N>` (JVM Minecraft).
- Xem đặc tả chi tiết tại [PROTOCOL.md](PROTOCOL.md) và [config.schema.json](config.schema.json).

---

## Cài đặt & Sử dụng nhanh (Quick Start)

### Yêu cầu hệ thống
- **Hệ điều hành:** Windows 10 (build 2004+) hoặc Windows 11.
- **Overlay:** [.NET 10 SDK / Desktop Runtime](https://dotnet.microsoft.com/download/dotnet/10.0) (Windows).
- **Minecraft 26.3:** Java **25+**, Fabric Loader **`>= 0.19.5`**.
- **Minecraft 1.21.11:** Java **21+**, Fabric Loader **`>= 0.16.14`**.

### 1. Build từ mã nguồn
```powershell
# 1. Build External Overlay (Release)
dotnet build overlay/ExternalEspOverlay.csproj -c Release

# 2. Build Fabric Mod cho Minecraft 26.3
cd fabric-mod
.\gradlew.bat build

# (Tùy chọn) Build Fabric Mod cho Minecraft 1.21.11
cd ..\fabric-mod-1.21.11
.\gradlew.bat build
```

### 2. Cài mod & chạy Overlay
1. Copy đúng file `.jar` vào thư mục `.minecraft/mods/` của instance tương ứng (không cài nhầm giữa 26.3 và 1.21.11):
   - **MC 26.3:** `fabric-mod/build/libs/external-esp-bridge-26.3-1.2.0.jar`
   - **MC 1.21.11:** `fabric-mod-1.21.11/build/libs/external-esp-bridge-1.21.11-1.2.0.jar`
2. Chạy Overlay:
   ```powershell
   .\overlay\bin\Release\net10.0-windows\ExternalEspOverlay.exe
   ```
3. Mở Minecraft ở chế độ **Windowed** hoặc **Borderless Fullscreen**, bấm **`F9`** để mở Menu điều khiển và **`F8`** để bật/tắt ESP.

---

## Kiểm thử & Demo Offline (không cần mở Minecraft)

### Chạy Demo trực quan với `mock_sender.py`
Mở 2 cửa sổ PowerShell:
```powershell
# Terminal 1: khởi chạy overlay
.\overlay\bin\Release\net10.0-windows\ExternalEspOverlay.exe

# Terminal 2: mở cửa sổ demo phát gói v2 60Hz (3D Box, Held Item, Waypoint, Lava, Pearl Trail)
python mock_sender.py --demo
```
Click vào cửa sổ demo để xem trực tiếp overlay vẽ đè lên cửa sổ đó và thử phím `F8` / `F9`.

### Chạy toàn bộ Automated Tests
```powershell
# Overlay self-test (60 assertions: Utf8JsonReader, seq/PID reset, depth sort, 26-key config, EN/VI menu, WDA_EXCLUDEFROMCAPTURE)
.\overlay\bin\Release\net10.0-windows\ExternalEspOverlay.exe --self-test

# JUnit tests cho Minecraft 26.3 (31 tests)
cd fabric-mod && .\gradlew.bat test

# JUnit tests cho Minecraft 1.21.11 (26 tests)
cd ..\fabric-mod-1.21.11 && .\gradlew.bat test
```

---

## Chống lộ Stream (Fail-Closed) & Lưu ý OBS

- **Chế độ màn hình Minecraft:** Bắt buộc dùng **Windowed** hoặc **Borderless Fullscreen**. Chế độ *Exclusive Fullscreen* bỏ qua trình tổng hợp DWM của Windows nên cửa sổ overlay ngoài không thể hiển thị đè lên.
- **Tương thích OBS:** Vô hình với cả **OBS Game Capture**, **Window Capture** lẫn **Display Capture** trên Windows 10 2004+ / Windows 11 (áp dụng cho cả khung ESP, Status HUD và Director Menu `F9`).
- **Tự ẩn thông minh:** Tự ẩn khi bạn Alt-Tab khỏi Minecraft (trừ khi đang mở Director Menu `F9`), khi thu nhỏ game, hoặc khi ngưng nhận gói UDP quá `250ms`.

---

## Cấu trúc thư mục

```text
minecraft-esp-external/
├── fabric-mod/              # Fabric mod cho Minecraft 26.3 (Java 25, bản đầy đủ v2.3)
├── fabric-mod-1.21.11/      # Fabric mod cho Minecraft 1.21.11 (Java 21)
├── overlay/                 # Ứng dụng Win32/.NET 10 External Overlay & Director Menu (F9)
├── mock_sender.py           # Công cụ giả lập UDP v2 để test overlay không cần mở Minecraft
├── PROTOCOL.md              # Đặc tả giao thức UDP v2 & giới hạn gói tin 60KB
├── config.schema.json       # JSON Schema chuẩn hóa 26 khóa cấu hình dùng chung
├── CHANGELOG.md             # Lịch sử thay đổi
└── LICENSE                  # Giấy phép MIT
```

## Giấy phép

Phát hành theo giấy phép [MIT](LICENSE).
